"""HTTP correlation, stable errors, metrics, and access-log middleware."""

from __future__ import annotations

import logging
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from time import perf_counter
from typing import Final, cast

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from starlette.exceptions import HTTPException as StarletteHttpException
from starlette.responses import JSONResponse
from starlette.types import ASGIApp, Message, Receive, Scope, Send

from autplay.domain.privacy_deletion import DeletionEvidenceError

from .database_failures import transient_database_failure
from .diagnostic_history import VERSION_HEADER
from .metrics import RuntimeMetrics
from .request_context import (
    bind_request_id,
    normalize_or_create_request_id,
    reset_request_id,
)
from .resource_io_deadline import IoStopped
from .resource_io_scope import resource_io_disconnected

REQUEST_ID_HEADER: Final = "X-Request-ID"
# P09 sync push is a separately validated protocol body with an 8 MiB contract cap.
MAX_REQUEST_BODY_BYTES: Final = 8_388_608
MAX_REQUEST_BODY_FRAMES: Final = 1_024
_UPLOAD_CHUNK_BYTES: Final = 1_048_576
_RESOURCE_REQUEST_BYTES: Final = 4_096
DEFERRED_LOGOUT_REQUEST_BYTES: Final = 2_048
WAVE_ANSWER_REQUEST_BYTES: Final = 8_192
_REQUEST_ID_HEADER_BYTES: Final = b"x-request-id"
_CONTENT_LENGTH_HEADER_BYTES: Final = b"content-length"
_HTTP_METHODS: Final = frozenset(
    {"CONNECT", "DELETE", "GET", "HEAD", "OPTIONS", "PATCH", "POST", "PUT", "TRACE"}
)
_LOGGER = logging.getLogger("autplay.http")


class _RequestBodyTooLarge(Exception):
    pass


@dataclass(frozen=True, slots=True)
class _BodyPolicy:
    maximum: int
    error_code: str
    status_code: int
    stream: bool = False


_DEFAULT_BODY = _BodyPolicy(MAX_REQUEST_BODY_BYTES, "request_body_too_large", 413)
_UPLOAD_BODY = _BodyPolicy(_UPLOAD_CHUNK_BYTES, "upload_limit_exceeded", 422, stream=True)
_RESOURCE_BODY = _BodyPolicy(_RESOURCE_REQUEST_BYTES, "resource_request_invalid", 400)
_DEFERRED_LOGOUT_BODY = _BodyPolicy(DEFERRED_LOGOUT_REQUEST_BYTES, "invalid_request", 413)
_WAVE_ANSWER_BODY = _BodyPolicy(WAVE_ANSWER_REQUEST_BYTES, "wave_answer_too_large", 413)
_DIAGNOSTIC_BODY = _BodyPolicy(8192, "diagnostic_report_too_large", 413)
_VERSION_HEADER = VERSION_HEADER.encode("ascii")


def _android_version(scope: Scope) -> str:
    versions: list[bytes] = [
        value for name, value in scope.get("headers", []) if name.lower() == _VERSION_HEADER
    ]
    if len(versions) != 1 or len(versions[0]) > 11:
        return "unknown"
    return versions[0].decode("ascii", "replace")


@dataclass(frozen=True, slots=True)
class ApiError(Exception):
    """An expected API failure with a stable public contract."""

    code: str
    message: str
    status_code: int
    retryable: bool = False
    headers: dict[str, str] | None = None
    details: dict[str, object] | None = None


def error_response(
    *,
    request_id: str,
    code: str,
    message: str,
    status_code: int,
    retryable: bool,
    headers: dict[str, str] | None = None,
    details: dict[str, object] | None = None,
) -> JSONResponse:
    """Build the uniform, user-safe error envelope."""

    response_headers = {"Cache-Control": "no-store", "Pragma": "no-cache"}
    if headers is not None:
        response_headers.update(headers)
    return JSONResponse(
        status_code=status_code,
        content={
            "error": {
                "code": code,
                "message": message,
                "retryable": retryable,
                "request_id": request_id,
            }
            | (details or {})
        },
        headers=response_headers,
    )


def _record_database_failure(
    scope: Scope, request_id: str, failure: tuple[str, str | None]
) -> None:
    reason, state = failure
    _LOGGER.warning(
        "request_database_unavailable",
        extra={"request_id": request_id, "reason_code": reason, "sqlstate": state},
    )
    scope["state"]["api_error_code"] = (
        "database_timeout"
        if reason.endswith("_timeout") or reason in {"lock_wait", "query_canceled"}
        else "server_unavailable"
    )


def _database_unavailable(scope: Scope, request_id: str) -> JSONResponse:
    # A previous unit of work may have committed even if the request later failed.
    # Never replay a mutation or tell a generic client to replay it.
    safe = _method_label(scope) in {"GET", "HEAD", "OPTIONS"}
    headers = {"Cache-Control": "private, no-store, max-age=0", "Vary": "Authorization"}
    if safe:
        headers["Retry-After"] = "5"
    return error_response(
        request_id=request_id,
        code="server_unavailable",
        message="The server is temporarily unavailable.",
        status_code=503,
        retryable=safe,
        headers=headers,
    )


class RequestRuntimeMiddleware:
    """Pure ASGI middleware safe for future streaming response bodies."""

    def __init__(self, app: ASGIApp, *, metrics: RuntimeMetrics) -> None:
        self._app = app
        self._metrics = metrics

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            await self._app(scope, receive, send)
            return

        request_id = normalize_or_create_request_id(_incoming_request_id(scope))
        scope.setdefault("state", {})["request_id"] = request_id
        token = bind_request_id(request_id)
        started = perf_counter()
        status_code = 500
        response_started = False
        response_finished = False
        disconnected = False
        failed = False

        async def receive_observed() -> Message:
            nonlocal disconnected
            message = await receive()
            if message["type"] == "http.disconnect" and not response_finished:
                disconnected = True
            return message

        async def send_with_request_id(message: Message) -> None:
            nonlocal response_started, response_finished, status_code, disconnected
            if message["type"] == "http.response.start":
                response_started = True
                status_code = int(message["status"])
                headers = [
                    (name, value)
                    for name, value in message.get("headers", [])
                    if name.lower() != _REQUEST_ID_HEADER_BYTES
                ]
                headers.append((_REQUEST_ID_HEADER_BYTES, request_id.encode("ascii")))
                message["headers"] = headers
            elif message["type"] == "http.response.body" and not message.get("more_body"):
                response_finished = True
            try:
                await send(message)
            except OSError:
                disconnected = True
                raise

        try:
            try:
                policy = _request_body_policy(scope)
                if _declared_body_too_large(scope, policy.maximum):
                    raise _RequestBodyTooLarge
                bounded_receive = _BoundedReceive(receive_observed, policy.maximum)
                if policy.stream:
                    # The route must authenticate and acquire its permit before its
                    # first receive. Buffering here would already consume the bytes.
                    await self._app(scope, bounded_receive, send_with_request_id)
                else:
                    buffered_messages = await _read_bounded_request(bounded_receive)
                    next_message = 0

                    async def receive_buffered() -> Message:
                        nonlocal next_message
                        if next_message < len(buffered_messages):
                            message = buffered_messages[next_message]
                            next_message += 1
                            return message
                        return await bounded_receive()

                    await self._app(scope, receive_buffered, send_with_request_id)
            except _RequestBodyTooLarge:
                if response_started:
                    raise
                response = error_response(
                    request_id=request_id,
                    code=policy.error_code,
                    message="The request body exceeds a limit.",
                    status_code=policy.status_code,
                    retryable=False,
                    headers={"Cache-Control": "no-store"},
                )
                await response(scope, receive, send_with_request_id)
            except Exception as error:
                failure = transient_database_failure(error)
                if failure is not None and scope["path"].startswith("/api/v1/"):
                    _record_database_failure(scope, request_id, failure)
                    if response_started:
                        # The peer already has a status. Let the server close the
                        # interrupted transfer without writing a second response.
                        failed = True
                        raise
                    response = _database_unavailable(scope, request_id)
                    await response(scope, receive, send_with_request_id)
                    return
                failed = True
                if isinstance(error, IoStopped) and resource_io_disconnected(scope):
                    # The outer I/O boundary owns teardown. Never attempt a fallback response.
                    _LOGGER.info("resource_io_disconnected", extra={"request_id": request_id})
                    raise
                _LOGGER.error(
                    "unhandled_request_error",
                    exc_info=(type(error), error, error.__traceback__),
                    extra={"error_code": "internal_error", "request_id": request_id},
                )
                if response_started:
                    raise
                response = error_response(
                    request_id=request_id,
                    code="internal_error",
                    message="An internal error occurred.",
                    status_code=500,
                    retryable=False,
                )
                await response(scope, receive, send_with_request_id)
        finally:
            duration_seconds = max(0.0, perf_counter() - started)
            method = _method_label(scope)
            route = _route_template(scope)
            self._metrics.observe_http(
                method=method,
                route=route,
                status_code=status_code,
                duration_seconds=duration_seconds,
                api_request=route != "unmatched" and scope["path"].startswith("/api/v1/"),
                kind=scope.get("path_params", {}).get("kind"),
                code=scope["state"].get("api_error_code"),
                disconnected=disconnected or resource_io_disconnected(scope),
                failed=failed,
                version=_android_version(scope),
            )
            _LOGGER.info(
                "request_completed",
                extra={
                    "duration_ms": round(duration_seconds * 1_000, 3),
                    "method": method,
                    "request_id": request_id,
                    "route": route,
                    "status_code": status_code,
                },
            )
            reset_request_id(token)


def install_error_handlers(
    app: FastAPI,
    *,
    deletion_evidence_failed: Callable[[], None] | None = None,
) -> None:
    """Install stable handlers for expected framework/application failures."""

    @app.exception_handler(DeletionEvidenceError)
    async def handle_deletion_evidence_error(
        request: Request,
        error: DeletionEvidenceError,
    ) -> JSONResponse:
        # Never log the exception chain: adapter context can contain private paths.
        del error
        if deletion_evidence_failed is not None:
            deletion_evidence_failed()
        return error_response(
            request_id=_request_id(request),
            code="deletion_evidence_unavailable",
            message="Deletion evidence is unavailable.",
            status_code=503,
            retryable=True,
        )

    @app.exception_handler(ApiError)
    async def handle_api_error(request: Request, error: ApiError) -> JSONResponse:
        request.state.api_error_code = error.code
        # Deletion routers preserve their existing domain mapping. Their stable
        # evidence error must invalidate the same runtime snapshot too.
        if error.code == "deletion_evidence_unavailable" and deletion_evidence_failed is not None:
            deletion_evidence_failed()
        return error_response(
            request_id=_request_id(request),
            code=error.code,
            message=error.message,
            status_code=error.status_code,
            retryable=error.retryable,
            headers=error.headers,
            details=error.details,
        )

    @app.exception_handler(RequestValidationError)
    async def handle_validation_error(
        request: Request, error: RequestValidationError
    ) -> JSONResponse:
        del error
        return error_response(
            request_id=_request_id(request),
            code="request_validation_failed",
            message="The request is invalid.",
            status_code=422,
            retryable=False,
        )

    @app.exception_handler(StarletteHttpException)
    async def handle_http_error(request: Request, error: StarletteHttpException) -> JSONResponse:
        code, message = _http_error_contract(error.status_code)
        safe_headers = _safe_http_headers(error.headers)
        return error_response(
            request_id=_request_id(request),
            code=code,
            message=message,
            status_code=error.status_code,
            retryable=error.status_code in {429, 502, 503, 504},
            headers=safe_headers,
        )


def _incoming_request_id(scope: Scope) -> str | None:
    values = [
        cast(bytes, value)
        for name, value in scope.get("headers", [])
        if name.lower() == _REQUEST_ID_HEADER_BYTES
    ]
    if len(values) != 1:
        return None
    try:
        return values[0].decode("ascii")
    except UnicodeDecodeError:
        return None


def _request_body_policy(scope: Scope) -> _BodyPolicy:
    path = str(scope.get("path", ""))
    root = str(scope.get("root_path", ""))
    if root and path.startswith(root + "/"):
        path = path[len(root) :]
    # Include the slash redirect without weakening the cap on the actual route.
    path = path.rstrip("/")
    if path == "/api/v1/diagnostics/network":
        return _DIAGNOSTIC_BODY
    if path == "/api/v1/account/sessions/deferred-logout":
        return _DEFERRED_LOGOUT_BODY
    upload_prefix = "/api/v1/vault/uploads/"
    if (
        scope.get("method") == "PATCH"
        and path.startswith(upload_prefix)
        and "/" not in path[len(upload_prefix) :]
        and bool(path[len(upload_prefix) :])
    ):
        return _UPLOAD_BODY
    resource_prefix = "/api/v1/account/resource-admissions"
    if path == resource_prefix or path.startswith(resource_prefix + "/"):
        return _RESOURCE_BODY
    answers_prefix = "/api/v1/wave-answers/v1"
    if path == answers_prefix or path.startswith(answers_prefix + "/"):
        return _WAVE_ANSWER_BODY
    return _DEFAULT_BODY


def _declared_body_too_large(scope: Scope, maximum: int) -> bool:
    values = [
        value
        for name, value in scope.get("headers", [])
        if name.lower() == _CONTENT_LENGTH_HEADER_BYTES
    ]
    if not values:
        return False
    if len(values) != 1:
        return True
    try:
        declared = int(values[0].decode("ascii"))
    except UnicodeDecodeError, ValueError:
        return True
    return declared < 0 or declared > maximum


class _BoundedReceive:
    """Count wire frames and bytes before returning each frame to the consumer."""

    def __init__(self, receive: Receive, maximum: int) -> None:
        self._receive = receive
        self._maximum = maximum
        self._size = 0
        self._frames = 0

    async def __call__(self) -> Message:
        message = await self._receive()
        if message["type"] == "http.request":
            self._frames += 1
            self._size += len(message.get("body", b""))
            if self._frames > MAX_REQUEST_BODY_FRAMES or self._size > self._maximum:
                raise _RequestBodyTooLarge
        elif message["type"] != "http.disconnect":
            raise RuntimeError("unexpected ASGI request message")
        return message


async def _read_bounded_request(receive: Receive) -> list[Message]:
    body = bytearray()
    while True:
        message = await receive()
        if message["type"] == "http.disconnect":
            if not body:
                return [message]
            return [
                {"type": "http.request", "body": bytes(body), "more_body": True},
                message,
            ]
        if message["type"] != "http.request":
            raise RuntimeError("unexpected ASGI request message")
        chunk = message.get("body", b"")
        body.extend(chunk)
        if not message.get("more_body", False):
            return [{"type": "http.request", "body": bytes(body), "more_body": False}]


def _method_label(scope: Scope) -> str:
    method = str(scope.get("method", "")).upper()
    return method if method in _HTTP_METHODS else "OTHER"


def _route_template(scope: Scope) -> str:
    route = scope.get("route")
    template = getattr(route, "path", None)
    if isinstance(template, str) and template.startswith("/") and len(template) <= 500:
        return template
    return "unmatched"


def _request_id(request: Request) -> str:
    state_value = getattr(request.state, "request_id", None)
    if isinstance(state_value, str):
        return state_value
    return normalize_or_create_request_id(None)


def _http_error_contract(status_code: int) -> tuple[str, str]:
    if status_code == 404:
        return "not_found", "The requested resource was not found."
    if status_code == 405:
        return "method_not_allowed", "The request method is not allowed."
    if status_code == 401:
        return "authentication_required", "Authentication is required."
    if status_code == 403:
        return "forbidden", "The operation is not permitted."
    return "http_error", "The request could not be completed."


def _safe_http_headers(headers: Mapping[str, str] | None) -> dict[str, str] | None:
    if headers is None:
        return None
    allowed = {
        key: value
        for key, value in headers.items()
        if key.lower() in {"allow", "retry-after", "www-authenticate"}
    }
    return allowed or None


__all__ = (
    "DEFERRED_LOGOUT_REQUEST_BYTES",
    "MAX_REQUEST_BODY_BYTES",
    "MAX_REQUEST_BODY_FRAMES",
    "REQUEST_ID_HEADER",
    "WAVE_ANSWER_REQUEST_BYTES",
    "ApiError",
    "RequestRuntimeMiddleware",
    "error_response",
    "install_error_handlers",
)

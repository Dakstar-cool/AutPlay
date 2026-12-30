"""Signed previews for the private AdminWeb and the short-lived recovery console."""

from __future__ import annotations

import hashlib
import hmac
import sqlite3
from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from time import time
from typing import TYPE_CHECKING
from uuid import UUID, uuid4

from fastapi import APIRouter, Request
from sqlalchemy.exc import SQLAlchemyError
from starlette.concurrency import run_in_threadpool
from starlette.responses import HTMLResponse, RedirectResponse, Response

from autplay.adapters.postgresql.service_control import ServiceAuthorizations
from autplay.application.service_control import (
    NORMAL,
    RESCUE,
    SERVICES,
    Command,
    Control,
    ControlError,
    LocalControl,
)
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.runtime.web_security import (
    MAX_FORM_BYTES,
    WebCookieProfile,
    apply_admin_security_headers,
    decode_request_integrity_token,
    encode_request_integrity_token,
    parse_urlencoded_form,
    require_exact_origin,
)
from autplay.web.presentation import NavigationItem
from autplay.web.renderer import resolve_locale

if TYPE_CHECKING:
    from .admin_web_http import WebAdminHttp

PANEL = "/admin/maintenance/services"
RESCUE_PANEL = "/admin/rescue"


@dataclass(frozen=True)
class Access:
    csrf: bytes
    binding: str
    control: Control | None
    approve: Callable[[bytes, Command], None]
    navigation: tuple[NavigationItem, ...] = ()
    rotated: bytes | None = None


type Authenticate = Callable[[Request], Access]


def owner_access(
    web: WebAdminHttp,
    origin: str,
    authorize: ServiceAuthorizations | None,
    path: Path | None,
    navigation: Callable[[str, WebActor], tuple[NavigationItem, ...]],
) -> Authenticate:
    cookies = WebCookieProfile.for_origin(origin)

    def access(request: Request) -> Access:
        bearer = request.cookies.get(cookies.session_name, "").encode()
        auth = (
            web.authenticate(bearer, mutation=True)
            if request.method == "POST"
            else web.authenticate_safe_get(bearer, head=request.method == "HEAD")
        )
        actor = auth.actor
        if actor.role is not AccountRole.OWNER:
            raise ControlError("forbidden")

        def approve(csrf: bytes, command: Command) -> None:
            web.validate_csrf(actor, csrf, command.operation)
            if authorize is None:
                raise ControlError("forbidden")
            authorize.approve(actor, command)

        return Access(
            auth.csrf,
            f"{actor.server_instance_id}|{actor.user_id}|{actor.web_session_id}|{actor.token_generation}",
            LocalControl(path, actor.server_instance_id) if path and authorize else None,
            approve,
            navigation("maintenance", actor),
            auth.rotated_bearer,
        )

    return access


async def small_form(request: Request, fields: frozenset[str]) -> dict[str, str]:
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > MAX_FORM_BYTES:
            raise ValueError("too_large")
        body.extend(chunk)
    return parse_urlencoded_form(
        request.headers.get("content-type"), bytes(body), allowed_fields=fields
    )


def service_router(
    *,
    origin: str,
    secret: bytes,
    access: Authenticate,
    render: Callable[..., str],
    rescue: bool = False,
) -> APIRouter:
    router = APIRouter()
    path = RESCUE_PANEL if rescue else PANEL
    route = path if rescue else path.removeprefix("/admin")
    allowed = RESCUE if rescue else NORMAL
    cookies = None if rescue else WebCookieProfile.for_origin(origin)

    def locale(req: Request) -> str:
        return resolve_locale(req.query_params.get("lang"), req.headers.get("accept-language"))

    def proof(auth: Access, command: Command, issued: int) -> str:
        message = f"{path}|{auth.binding}|{issued}|{command.digest().hex()}"
        return hmac.new(secret, message.encode(), hashlib.sha256).hexdigest()

    def page(req: Request, auth: Access | None, *, status: int = 200, **data: object) -> Response:
        values: dict[str, object] = {
            "path": path,
            "rescue": rescue,
            "page_title_key": "svc_rescue" if rescue else "svc_title",
            "authenticated": bool(auth and not rescue),
            "navigation": auth.navigation if auth else (),
            "language_url": f"{path}?lang={'en' if locale(req) == 'ru' else 'ru'}",
            "close_csrf": encode_request_integrity_token(auth.csrf) if auth and rescue else None,
            "preview": None,
            "overview": None,
            "problem": None,
            "lookup": None,
            "services": SERVICES,
            "allowed": allowed,
            "date_at": lambda stamp: datetime.fromtimestamp(stamp, UTC),
            **data,
        }
        result = apply_admin_security_headers(
            HTMLResponse(render("services.html", req, **values), status_code=status)
        )
        if auth and auth.rotated and cookies:
            cookies.set_session(result, auth.rotated.decode(), max_age=1800)
        return result

    @router.get(route)
    @router.head(route, include_in_schema=False)
    def overview(request: Request) -> Response:
        try:
            auth = access(request)
        except WebAdminError:
            response = apply_admin_security_headers(
                RedirectResponse(
                    f"/admin/rescue/login?lang={locale(request)}" if rescue else "/admin/login",
                    status_code=303,
                )
            )
            if cookies:
                cookies.clear_session(response)
            return response
        except ControlError:
            return page(request, None, status=403, problem="forbidden")
        except SQLAlchemyError:
            return page(request, None, status=503, problem="database")
        if request.method == "HEAD":
            return apply_admin_security_headers(Response())
        query = request.query_params
        lookup = None
        if auth.control is None:
            return page(request, auth, problem="disabled")
        try:
            preview = query.get("preview")
            if (
                len(query) != len(query.multi_items())
                or set(query) - {"preview", "operation", "lang"}
                or (preview is not None and (preview not in allowed or "operation" in query))
            ):
                raise ValueError("invalid action")
            if "operation" in query:
                lookup = UUID(query["operation"])
            current = auth.control.overview(lookup)
            if preview and current.recent and current.recent[0].state == "running":
                return page(
                    request, auth, status=409, problem="busy", lookup=current.recent[0].operation
                )
            if lookup and (current.selected is None or current.selected.operation != lookup):
                return page(request, auth, problem="unknown_result", lookup=lookup)
            fields: dict[str, object] = {}
            language = "en" if locale(request) == "ru" else "ru"
            suffix = f"&operation={lookup}" if lookup else ""
            if preview:
                action = preview
                plan = current.plans.get(action)
                if plan is None:
                    raise ControlError("unavailable")
                suffix = f"&preview={action}"
                command = Command(operation=uuid4(), action=action, revision=plan.revision)
                issued = int(time())
                fields.update(
                    plan=plan,
                    command=command,
                    issued=issued,
                    proof=proof(auth, command, issued),
                    csrf_token=encode_request_integrity_token(auth.csrf),
                )
            return page(
                request,
                auth,
                overview=current,
                preview=preview,
                lookup=lookup,
                language_url=f"{path}?lang={language}{suffix}",
                status=200,
                **fields,
            )
        except ValueError:
            return page(request, auth, status=400, problem="changed")
        except ControlError, OSError, sqlite3.Error:
            return page(request, auth, status=503, problem="unavailable", lookup=lookup)

    @router.post(route)
    async def submit(request: Request) -> Response:
        auth = None
        lookup = None
        try:
            require_exact_origin(request.scope, origin)
            fields = await small_form(
                request,
                frozenset({"csrf_token", "action", "revision", "operation_id", "issued", "proof"}),
            )
            auth = await run_in_threadpool(access, request)
            if auth.control is None or fields["action"] not in allowed:
                raise ControlError("forbidden")
            command = Command(
                operation=UUID(fields["operation_id"]),
                action=fields["action"],
                revision=fields["revision"],
            )
            issued = int(fields["issued"])
            if not fields["proof"].isascii() or not hmac.compare_digest(
                fields["proof"], proof(auth, command, issued)
            ):
                raise ControlError("forbidden")
            if not 0 <= time() - issued <= 90:
                raise ControlError("changed")
            await run_in_threadpool(
                auth.approve, decode_request_integrity_token(fields["csrf_token"]), command
            )
            lookup = command.operation
            await run_in_threadpool(auth.control.submit, command)
            return apply_admin_security_headers(
                RedirectResponse(
                    f"{path}?lang={locale(request)}&operation={lookup}", status_code=303
                )
            )
        except WebAdminError, ValueError:
            return page(request, auth, status=403, problem="forbidden")
        except ControlError as failure:
            status = (
                403
                if failure.code == "forbidden"
                else 503
                if failure.code == "unavailable"
                else 409
            )
            return page(
                request,
                auth,
                status=status,
                problem=failure.code,
                lookup=lookup if status == 503 else None,
            )
        except OSError, SQLAlchemyError, sqlite3.Error:
            return page(request, auth, status=503, problem="unavailable", lookup=lookup)

    return router

"""Authorized direct HTTP streaming routes for immutable Vault bytes."""

from __future__ import annotations

from collections.abc import AsyncGenerator, Callable
from threading import BoundedSemaphore
from typing import Protocol
from uuid import UUID

from anyio import CancelScope
from fastapi import APIRouter, Depends, Request
from sqlalchemy.exc import SQLAlchemyError
from starlette.concurrency import run_in_threadpool
from starlette.responses import Response, StreamingResponse
from starlette.types import Receive, Scope, Send

from autplay.adapters.filesystem.vault_child import ChildProtocolError
from autplay.application.vault_streaming import AuthorizedStream
from autplay.domain.auth import OwnedObjectNotFoundError, Principal
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.vault import ByteRange, VaultError
from autplay.entrypoints.opus_http import opus_response
from autplay.entrypoints.resource_admission_http import resource_admission_error
from autplay.entrypoints.resource_io_http import require_resource_io_headers
from autplay.entrypoints.resource_stream_http import ProcessStreamGateway
from autplay.entrypoints.stream import select_range
from autplay.ports.vault import RangeReader, VaultStorage
from autplay.runtime.http import ApiError
from autplay.runtime.resource_io_scope import resource_io_scope


class StreamLookup(Protocol):
    """Application boundary that authorizes an audio variant before I/O."""

    def resolve(
        self, principal: Principal, audio_variant_id: UUID, *, direct_read: bool = False
    ) -> AuthorizedStream:
        """Return an authorized immutable representation or a masked miss."""


def create_stream_router(
    lookup: StreamLookup,
    storage: VaultStorage | None,
    *,
    authenticated: Callable[[Request], None],
    process_gateway: ProcessStreamGateway | None = None,
) -> APIRouter:
    """Build streaming routes; parsing never occurs before authorization."""

    router = APIRouter(dependencies=[Depends(authenticated)])
    encoders = BoundedSemaphore(4)

    @router.api_route("/stream/audio-variants/{audio_variant_id}", methods=["GET", "HEAD"])
    async def stream_audio_variant(audio_variant_id: UUID, request: Request) -> Response:
        principal = _principal(request)
        try:
            authorized = await run_in_threadpool(
                lookup.resolve,
                principal,
                audio_variant_id,
                direct_read=process_gateway is None and request.method == "GET",
            )
        except ResourceAdmissionError as error:
            raise resource_admission_error(error.code) from None
        except SQLAlchemyError:
            raise resource_admission_error("resource_service_unavailable") from None
        except OwnedObjectNotFoundError as error:
            raise _not_found() from error
        except Exception as error:
            if getattr(error, "code", None) == "vault_resource_not_found":
                raise _not_found() from error
            raise
        if "autplay-audio" in request.headers or "autplay-start-ms" in request.headers:
            return opus_response(
                request, authorized, storage if process_gateway is None else None, encoders
            )
        etag = f'"sha256-{authorized.sha256.hex}"'
        try:
            selected = select_range(
                range_header=request.headers.get("range"),
                if_range=request.headers.get("if-range"),
                etag=etag,
                size=authorized.byte_size,
            )
        except ValueError as error:
            raise ApiError(
                code="range_not_satisfiable",
                message="The requested byte range is not satisfiable.",
                status_code=416,
                headers={
                    "Accept-Ranges": "bytes",
                    "Content-Range": f"bytes */{authorized.byte_size}",
                    "Cache-Control": "private, no-store",
                },
            ) from error
        headers = {
            "Accept-Ranges": "bytes",
            "Cache-Control": "private, no-store",
            "Content-Length": str(selected.length),
            "ETag": etag,
            "Vary": "AutPlay-Audio, AutPlay-Start-Ms",
        }
        status_code = 206 if selected.partial else 200
        if selected.partial:
            headers["Content-Range"] = (
                f"bytes {selected.start}-{selected.end}/{authorized.byte_size}"
            )
        if request.method == "HEAD":
            return Response(
                status_code=status_code,
                headers=headers,
                media_type=authorized.media_type,
            )
        try:
            if process_gateway is not None:
                resource_headers = require_resource_io_headers(
                    request, allowed=frozenset({"PLAY_INSTANCE", "DOWNLOAD_INTENT"})
                )
                body = await process_gateway.open(
                    principal,
                    resource_headers,
                    audio_variant_id,
                    authorized,
                    ByteRange(start=selected.start, end=selected.end),
                    on_bind=resource_io_scope(request.scope).bind,
                )
                return StreamingResponse(
                    body,
                    status_code=status_code,
                    headers=headers,
                    media_type=authorized.media_type,
                )
            if storage is None:
                raise RuntimeError("stream storage dependency is missing")
            reader = await run_in_threadpool(
                storage.open_range,
                authorized.storage_key,
                ByteRange(start=selected.start, end=selected.end),
                expected_size=authorized.byte_size,
                verified_at=authorized.verified_at,
            )
        except ResourceAdmissionError as error:
            # A previous range can still occupy a worker or permit during cleanup.
            # Retrying the same GET is safe. Stale activations must still fail closed.
            if error.code in {"resource_execution_busy", "resource_io_busy"}:
                raise resource_admission_error("resource_service_unavailable") from None
            raise resource_admission_error(error.code) from None
        except SQLAlchemyError:
            raise resource_admission_error("resource_service_unavailable") from None
        except (VaultError, ChildProtocolError) as error:
            raise ApiError(
                code="vault_stream_unavailable",
                message="The requested audio representation is temporarily unavailable.",
                status_code=503,
                retryable=True,
            ) from error
        return _DirectStreamResponse(
            reader,
            request,
            status_code=status_code,
            headers=headers,
            media_type=authorized.media_type,
        )

    return router


class _DirectStreamResponse(StreamingResponse):
    def __init__(
        self,
        reader: RangeReader,
        request: Request,
        *,
        status_code: int,
        headers: dict[str, str],
        media_type: str,
    ) -> None:
        self.reader = reader
        super().__init__(_stream(reader, request), status_code, headers, media_type)

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        # A cancelled header send never enters the body generator. A cancelled
        # body send can leave it suspended at yield until garbage collection.
        try:
            await super().__call__(scope, receive, send)
        finally:
            with CancelScope(shield=True):
                await run_in_threadpool(self.reader.close)


async def _stream(reader: RangeReader, request: Request) -> AsyncGenerator[bytes]:
    iterator = await run_in_threadpool(iter, reader)
    while not await request.is_disconnected():
        # Storage can be a slow disk/NAS. Keep one demand-pulled block in flight and
        # never block other stream/HEAD/auth requests on its synchronous read.
        payload = await run_in_threadpool(next, iterator, None)
        if payload is None:
            break
        yield payload


def _principal(request: Request) -> Principal:
    principal = request.state.principal
    if not isinstance(principal, Principal):
        raise RuntimeError("authenticated request is missing its principal")
    return principal


def _not_found() -> ApiError:
    return ApiError(
        code="not_found",
        message="The requested resource was not found.",
        status_code=404,
    )


__all__ = ("AuthorizedStream", "StreamLookup", "create_stream_router")

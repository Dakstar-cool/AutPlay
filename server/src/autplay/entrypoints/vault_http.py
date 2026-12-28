"""Owner-scoped resumable Vault upload HTTP contract."""

from __future__ import annotations

import hashlib
import re
from collections.abc import Callable
from dataclasses import dataclass
from typing import Protocol, runtime_checkable
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy.exc import SQLAlchemyError
from starlette.concurrency import run_in_threadpool
from starlette.responses import JSONResponse, Response

from autplay.domain.auth import OwnedObjectNotFoundError, Principal
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.vault import ChunkIntegrityError, UploadLimitError, UploadOffsetError
from autplay.entrypoints.resource_admission_http import resource_admission_error
from autplay.entrypoints.resource_io_http import require_resource_io_headers
from autplay.runtime.http import ApiError
from autplay.runtime.resource_io_scope import resource_io_scope
from autplay.runtime.vault_io import VaultIoCoordinator, VaultIoSession, retry_transfer_conflict

_MAX_OBJECT_BYTES = 2 * 1024 * 1024 * 1024
_MAX_CHUNK_BYTES = 1024 * 1024
_SHA256 = re.compile(r"[a-f0-9]{64}\Z")


class CreateUploadRequest(BaseModel):
    model_config = ConfigDict(extra="forbid", frozen=True)

    recording_id: UUID
    expected_size: int = Field(ge=1, le=_MAX_OBJECT_BYTES)
    declared_sha256: str | None = Field(default=None, pattern=r"^[a-f0-9]{64}$")


@dataclass(frozen=True, slots=True)
class UploadView:
    """Safe resumable-session projection returned by the application layer."""

    upload_id: UUID
    offset: int
    expected_size: int
    state: str


@dataclass(frozen=True, slots=True)
class AdmittedChunk:
    principal: Principal
    upload_id: UUID
    offset: int
    chunk_index: int
    payload: bytes
    payload_sha256: str


@runtime_checkable
class AdmittedUploadService(Protocol):
    def append_admitted(self, command: AdmittedChunk, io: VaultIoSession) -> int:
        """Own the whole upload UoW in the coordinator worker and commit with its guard."""


class UploadService(Protocol):
    """Application ownership boundary for resumable upload state."""

    def create(
        self,
        principal: Principal,
        *,
        recording_id: UUID,
        expected_size: int,
        declared_sha256: str | None,
        idempotency_key: str,
    ) -> tuple[UploadView, bool]: ...

    def status(self, principal: Principal, upload_id: UUID) -> UploadView: ...

    def append(
        self,
        principal: Principal,
        upload_id: UUID,
        *,
        offset: int,
        chunk_index: int,
        payload: bytes,
        payload_sha256: str,
    ) -> int: ...

    def complete(self, principal: Principal, upload_id: UUID) -> UploadView: ...

    def cancel(self, principal: Principal, upload_id: UUID) -> None: ...

    def resolve_playback_variant(self, principal: Principal, user_track_ref_id: UUID) -> UUID: ...


def create_vault_router(
    service: UploadService,
    *,
    authenticated: Callable[[Request], None],
    coordinator: VaultIoCoordinator | None = None,
    admitted: AdmittedUploadService | None = None,
) -> APIRouter:
    """Build bounded, no-store upload routes around one application service."""

    if (coordinator is None) != (admitted is None):
        raise ValueError("admitted uploads require both a coordinator and a transaction adapter")
    router = APIRouter(prefix="/vault", dependencies=[Depends(authenticated)])

    @router.post("/uploads", response_model=None)
    def create_upload(body: CreateUploadRequest, request: Request) -> JSONResponse:
        principal = _principal(request)
        key = _single_header(request, "idempotency-key", max_length=200)
        try:
            view, created = service.create(
                principal,
                recording_id=body.recording_id,
                expected_size=body.expected_size,
                declared_sha256=body.declared_sha256,
                idempotency_key=key,
            )
        except Exception as error:
            _raise_upload_error(error)
        return JSONResponse(
            _view_document(view), status_code=201 if created else 200, headers=_no_store()
        )

    @router.get("/user-tracks/{user_track_ref_id}/playback-variant", response_model=None)
    def playback_variant(user_track_ref_id: UUID, request: Request) -> JSONResponse:
        try:
            audio_variant_id = service.resolve_playback_variant(
                _principal(request), user_track_ref_id
            )
        except Exception as error:
            _raise_upload_error(error)
        return JSONResponse({"audio_variant_id": str(audio_variant_id)}, headers=_no_store())

    @router.head("/uploads/{upload_id}", response_model=None)
    def head_upload(upload_id: UUID, request: Request) -> Response:
        try:
            view = service.status(_principal(request), upload_id)
        except Exception as error:
            _raise_upload_error(error)
        return Response(status_code=204, headers={**_no_store(), **_offset_headers(view)})

    @router.patch("/uploads/{upload_id}", status_code=204, response_model=None)
    async def append_upload(upload_id: UUID, request: Request) -> Response:
        _require_content_type(request, "application/offset+octet-stream")
        content_length = _content_length(request)
        if content_length > _MAX_CHUNK_BYTES:
            raise _limit_error()
        offset = _nonnegative_header(request, "upload-offset")
        chunk_index = _nonnegative_header(request, "upload-chunk-index")
        chunk_hash = _single_header(request, "x-chunk-sha256", max_length=64)
        if _SHA256.fullmatch(chunk_hash) is None:
            raise _chunk_error()
        io: VaultIoSession | None = None
        try:
            if coordinator is None and isinstance(service, AdmittedUploadService):
                raise ResourceAdmissionError("capability_missing")
            if coordinator is not None:
                resource = require_resource_io_headers(
                    request, allowed=frozenset({"UPLOAD_INTENT"})
                )
                io = await coordinator.open(
                    _principal(request),
                    resource.fence,
                    resource_type=resource.resource_type,
                    target_id=upload_id,
                    on_bind=resource_io_scope(request.scope).bind,
                )
                payload = await io.deadline.run(request.body)
            else:
                payload = await request.body()
            if len(payload) != content_length or hashlib.sha256(payload).hexdigest() != chunk_hash:
                raise _chunk_error()
            if io is not None and admitted is not None:
                command = AdmittedChunk(
                    _principal(request), upload_id, offset, chunk_index, payload, chunk_hash
                )
                next_offset = await io.perform(lambda: admitted.append_admitted(command, io))
            else:
                next_offset = await run_in_threadpool(
                    service.append,
                    _principal(request),
                    upload_id,
                    offset=offset,
                    chunk_index=chunk_index,
                    payload=payload,
                    payload_sha256=chunk_hash,
                )
            response = Response(
                status_code=204, headers={**_no_store(), "Upload-Offset": str(next_offset)}
            )
            return response
        except BaseException as error:
            if io is not None:
                if isinstance(error, Exception):
                    io.deadline.freeze_error()
                io.finish()
            if isinstance(error, Exception):
                _raise_upload_error(error)
            raise

    def after_chunk[T](action: Callable[[], T]) -> T:
        # Both endpoints run in the sync thread pool. Direct uploads have no retained writer.
        if coordinator is None:
            return action()
        return retry_transfer_conflict(action, busy_code="resource_execution_busy")

    @router.post("/uploads/{upload_id}/complete", status_code=202, response_model=None)
    def complete_upload(upload_id: UUID, request: Request) -> JSONResponse:
        try:
            view = after_chunk(lambda: service.complete(_principal(request), upload_id))
        except Exception as error:
            _raise_upload_error(error)
        return JSONResponse(_view_document(view), status_code=202, headers=_no_store())

    @router.get("/uploads/{upload_id}", response_model=None)
    def get_upload(upload_id: UUID, request: Request) -> JSONResponse:
        try:
            view = service.status(_principal(request), upload_id)
        except Exception as error:
            _raise_upload_error(error)
        return JSONResponse(_view_document(view), headers=_no_store())

    @router.delete("/uploads/{upload_id}", status_code=204, response_model=None)
    def cancel_upload(upload_id: UUID, request: Request) -> Response:
        try:
            after_chunk(lambda: service.cancel(_principal(request), upload_id))
        except Exception as error:
            _raise_upload_error(error)
        return Response(status_code=204, headers=_no_store())

    return router


def _view_document(view: UploadView) -> dict[str, object]:
    return {
        "upload_id": str(view.upload_id),
        "offset": view.offset,
        "expected_size": view.expected_size,
        "state": view.state,
    }


def _offset_headers(view: UploadView) -> dict[str, str]:
    return {"Upload-Offset": str(view.offset), "Upload-Length": str(view.expected_size)}


def _principal(request: Request) -> Principal:
    principal = request.state.principal
    if not isinstance(principal, Principal):
        raise RuntimeError("authenticated request is missing its principal")
    return principal


def _single_header(request: Request, name: str, *, max_length: int) -> str:
    values = request.headers.getlist(name)
    if len(values) != 1 or not values[0] or len(values[0]) > max_length:
        raise ApiError("request_validation_failed", "The request is invalid.", 422)
    return values[0]


def _nonnegative_header(request: Request, name: str) -> int:
    value = _single_header(request, name, max_length=20)
    try:
        number = int(value)
    except ValueError:
        raise ApiError("request_validation_failed", "The request is invalid.", 422) from None
    if number < 0:
        raise ApiError("request_validation_failed", "The request is invalid.", 422)
    return number


def _content_length(request: Request) -> int:
    return _nonnegative_header(request, "content-length")


def _require_content_type(request: Request, expected: str) -> None:
    if request.headers.get("content-type") != expected:
        raise ApiError("request_validation_failed", "The request is invalid.", 422)


def _raise_upload_error(error: Exception) -> None:
    if isinstance(error, ResourceAdmissionError):
        raise resource_admission_error(error.code) from None
    if isinstance(error, SQLAlchemyError):
        raise resource_admission_error("resource_service_unavailable") from None
    if (
        isinstance(error, UploadOffsetError)
        or getattr(error, "code", None) == "upload_offset_mismatch"
    ):
        raise ApiError(
            "upload_offset_mismatch", "The upload offset does not match.", 409
        ) from error
    if isinstance(error, (ChunkIntegrityError,)) or getattr(error, "code", None) in {
        "upload_chunk_hash_mismatch",
        "upload_chunk_length_mismatch",
    }:
        raise _chunk_error() from error
    if (
        isinstance(error, UploadLimitError)
        or getattr(error, "code", None) == "upload_limit_exceeded"
    ):
        raise _limit_error() from error
    if isinstance(error, OwnedObjectNotFoundError) or getattr(error, "code", None) in {
        "vault_resource_not_found",
        "owned_object_not_found",
    }:
        raise ApiError("not_found", "The requested resource was not found.", 404) from error
    if getattr(error, "code", None) == "idempotency_key_conflict":
        raise ApiError("idempotency_key_conflict", "The idempotency key conflicts.", 409) from error
    if getattr(error, "code", None) == "upload_idempotency_conflict":
        raise ApiError(
            "upload_idempotency_conflict", "The idempotency key conflicts.", 409
        ) from error
    if getattr(error, "code", None) == "upload_invalid_state":
        raise ApiError(
            "upload_invalid_state", "The upload state does not allow this action.", 409
        ) from error
    if getattr(error, "code", None) == "vault_capacity_low":
        raise ApiError(
            "vault_capacity_low",
            "The Vault does not have enough free capacity.",
            507,
            retryable=True,
        ) from error
    if getattr(error, "code", None) == "vault_storage_unavailable":
        raise ApiError(
            "vault_storage_unavailable",
            "Vault storage is temporarily unavailable.",
            503,
            retryable=True,
        ) from error
    if getattr(error, "code", None) == "vault_storage_unsafe":
        raise ApiError(
            "vault_storage_unsafe",
            "Vault storage failed a safety check.",
            500,
        ) from error
    raise error


def _chunk_error() -> ApiError:
    return ApiError("upload_chunk_invalid", "The upload chunk is invalid.", 422)


def _limit_error() -> ApiError:
    return ApiError("upload_limit_exceeded", "The upload exceeds a limit.", 422)


def _no_store() -> dict[str, str]:
    return {"Cache-Control": "no-store", "Pragma": "no-cache"}


__all__ = ("CreateUploadRequest", "UploadService", "UploadView", "create_vault_router")

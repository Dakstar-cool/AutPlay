"""Authenticated reset requests are scoped to the caller's own account."""

from collections.abc import Callable
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, ConfigDict

from autplay.application.music_account_reset import MusicAccountReset, MusicResetConflict
from autplay.entrypoints.auth_http import _principal
from autplay.runtime.http import ApiError


class ResetRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    operation_id: UUID
    expected_reset_id: UUID | None


class ResetAcknowledgement(BaseModel):
    model_config = ConfigDict(extra="forbid")

    reset_id: UUID
    journal_epoch: UUID


def create_music_account_reset_router(
    service: MusicAccountReset, authenticated: Callable[[Request], None]
) -> APIRouter:
    router = APIRouter(prefix="/account/music-reset", dependencies=[Depends(authenticated)])

    def conflict() -> ApiError:
        return ApiError("account_music_reset_conflict", "Refresh the account reset status.", 409)

    @router.get("")
    def status(request: Request) -> dict[str, object]:
        try:
            return service.status(_principal(request))
        except MusicResetConflict:
            raise conflict() from None

    @router.post("")
    def reset(body: ResetRequest, request: Request) -> dict[str, object]:
        try:
            return service.start(_principal(request), body.operation_id, body.expected_reset_id)
        except MusicResetConflict:
            raise conflict() from None

    @router.put("")
    def acknowledge(body: ResetAcknowledgement, request: Request) -> dict[str, object]:
        try:
            return service.acknowledge(_principal(request), body.reset_id, body.journal_epoch)
        except MusicResetConflict:
            raise conflict() from None

    return router

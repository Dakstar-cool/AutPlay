"""Authenticated personal playback ownership and queue transfer."""

from __future__ import annotations

from collections.abc import Callable
from typing import Literal, cast
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from pydantic import BaseModel, ConfigDict, Field, model_validator

from autplay.adapters.postgresql.online_playback import OnlinePlaybackAction, OnlinePlaybackService
from autplay.domain.auth import Principal


class PlaybackItem(BaseModel):
    model_config = ConfigDict(extra="forbid")

    entry_id: UUID
    track_ref_id: UUID | None = None
    recording_id: UUID | None = None
    title: str | None = Field(default=None, max_length=256)
    artist: str | None = Field(default=None, max_length=256)
    album_track: bool = False


class PlaybackCheckpoint(BaseModel):
    model_config = ConfigDict(extra="forbid")

    items: list[PlaybackItem] = Field(min_length=1, max_length=1000)
    current_entry_id: UUID
    position_ms: int = Field(ge=0, le=2**53 - 1)
    repeat_mode: Literal["OFF", "ONE", "ONCE", "ALL"] = "OFF"
    wave_mode: Literal["GENERAL", "WORK", "SLEEP"] | None = None
    genre: str | None = Field(default=None, pattern=r"^[a-z_]{1,24}$")
    album_title: str | None = Field(default=None, min_length=1, max_length=256)
    album_artist: str | None = Field(default=None, max_length=256)

    @model_validator(mode="after")
    def validate_queue(self) -> PlaybackCheckpoint:
        ids = {item.entry_id for item in self.items}
        if len(ids) != len(self.items) or self.current_entry_id not in ids:
            raise ValueError("Invalid playback queue")
        return self


class PlaybackCommand(BaseModel):
    model_config = ConfigDict(extra="forbid")

    action: OnlinePlaybackAction
    lease_id: UUID | None = None
    checkpoint: PlaybackCheckpoint | None = None


def create_online_playback_router(
    service: OnlinePlaybackService,
    authenticated: Callable[[Request], None],
) -> APIRouter:
    router = APIRouter(prefix="/online-playback", dependencies=[Depends(authenticated)])

    @router.get("")
    def status(request: Request) -> dict[str, object]:
        return service.status(cast(Principal, request.state.principal))

    @router.post("")
    def change(request: Request, body: PlaybackCommand) -> dict[str, object]:
        return service.change(
            cast(Principal, request.state.principal),
            body.action,
            body.lease_id,
            body.checkpoint.model_dump(mode="json") if body.checkpoint is not None else None,
        )

    return router

"""Recipient-bound personal Wave HTTP routes and a public, data-free link landing page."""

from collections.abc import Callable, Mapping
from datetime import UTC, datetime
from typing import Literal
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from fastapi.responses import HTMLResponse, JSONResponse
from pydantic import BaseModel, ConfigDict

from autplay.application.social import SocialError, SocialService
from autplay.domain.auth import Principal
from autplay.domain.recommendations import ReplayInputUnavailable
from autplay.runtime.http import ApiError

type SharedWaveRanker = Callable[
    [UUID, Callable[[tuple[UUID, ...]], Mapping[UUID, bool]]], tuple[tuple[UUID, bool], ...]
]

PRIVATE_HEADERS = {"Cache-Control": "no-store"}


class IssueWaveShareBody(BaseModel):
    model_config = ConfigDict(extra="forbid")

    friend_account_id: UUID
    action: Literal["share", "request"]


class ChangeWaveShareBody(BaseModel):
    model_config = ConfigDict(extra="forbid")

    action: Literal["approve", "decline", "revoke"]


def create_wave_share_router(
    service: SocialService,
    rank: SharedWaveRanker,
    *,
    authenticated: Callable[[Request], None],
) -> APIRouter:
    router = APIRouter(prefix="/social/wave-shares")
    account = [Depends(authenticated)]

    def principal(request: Request) -> Principal:
        value = request.state.principal
        if not isinstance(value, Principal):
            raise RuntimeError("principal missing")
        return value

    def now() -> datetime:
        return datetime.now(UTC)

    def private(call: Callable[[], dict[str, object]]) -> JSONResponse:
        try:
            return JSONResponse(call(), headers=PRIVATE_HEADERS)
        except SocialError as error:
            status = {
                "auth_attention_required": 401,
                "rate_limited": 429,
            }.get(error.code, 404)
            raise ApiError(error.code, "Personal Wave is unavailable.", status) from None
        except ReplayInputUnavailable:
            raise ApiError("wave_share_unavailable", "Personal Wave is unavailable.", 503) from None

    @router.get("", dependencies=account)
    def list_shares(request: Request) -> JSONResponse:
        return private(lambda: service.wave_shares(principal(request), now()))

    @router.post("", dependencies=account)
    def issue(request: Request, body: IssueWaveShareBody) -> JSONResponse:
        return private(
            lambda: service.issue_wave_share(
                principal(request),
                body.friend_account_id,
                request=body.action == "request",
                now=now(),
            )
        )

    @router.post("/{share_id}/change", dependencies=account)
    def change(request: Request, share_id: UUID, body: ChangeWaveShareBody) -> JSONResponse:
        return private(
            lambda: service.change_wave_share(principal(request), share_id, body.action, now())
        )

    @router.get("/{share_id}", dependencies=account)
    def preview(request: Request, share_id: UUID) -> JSONResponse:
        def load() -> dict[str, object]:
            _, name = service.open_wave_share(principal(request), share_id, now())
            return {"owner_display_name": name}

        return private(load)

    @router.post("/{share_id}/play", dependencies=account)
    def play(request: Request, share_id: UUID) -> JSONResponse:
        def load() -> dict[str, object]:
            listener = principal(request)
            owner, _ = service.open_wave_share(listener, share_id, now(), for_playback=True)
            items = rank(
                owner, lambda ids: service.wave_recording_access(listener, share_id, ids, now())
            )
            return {
                "items": [
                    {"recording_id": str(recording_id), "vault": vault}
                    for recording_id, vault in items
                ]
            }

        return private(load)

    @router.get("/open/{share_id}", response_class=HTMLResponse)
    def landing(share_id: UUID) -> HTMLResponse:
        return HTMLResponse(
            '<!doctype html><html lang="en"><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            "<title>AutPlay · Shared Wave</title>"
            "<style>body{font:1rem/1.5 system-ui;max-width:32rem;margin:4rem auto;padding:0 1rem}"
            "a{display:inline-block;padding:.75rem 1rem;background:#243a68;color:white;"
            "border-radius:.5rem}</style>"
            "<main><h1>Shared Wave</h1>"
            f'<p><a href="autplay://wave-share/{share_id}">Open AutPlay</a></p>'
            "<p>Open on a device signed in to the AutPlay account invited by your friend.</p>"
            "</main></html>",
            headers={
                **PRIVATE_HEADERS,
                "Referrer-Policy": "no-referrer",
                "X-Robots-Tag": "noindex, nofollow",
                "X-Content-Type-Options": "nosniff",
                "Content-Security-Policy": (
                    "default-src 'none'; style-src 'unsafe-inline'; "
                    "frame-ancestors 'none'; base-uri 'none'"
                ),
            },
        )

    return router

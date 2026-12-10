"""First-login artist choices belong to the authenticated account."""

from collections.abc import Callable
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel, ConfigDict, Field

from autplay.adapters.postgresql.artist_onboarding import ArtistOnboarding
from autplay.runtime.http import ApiError


class BrowseArtists(BaseModel):
    model_config = ConfigDict(extra="forbid")
    parent: UUID | None = None
    query: str = Field("", max_length=120)
    seen: list[UUID] = Field(default_factory=list, max_length=350)


class ArtistChoices(BaseModel):
    model_config = ConfigDict(extra="forbid")
    artists: list[UUID] = Field(max_length=60)


class ChooseArtists(ArtistChoices):
    require_minimum: bool = False


def artist_onboarding_router(
    service: ArtistOnboarding, authenticate: Callable[[Request], None]
) -> APIRouter:
    router = APIRouter(prefix="/artist-onboarding", dependencies=[Depends(authenticate)])
    headers = {"Cache-Control": "private, no-store"}

    @router.get("")
    def status(request: Request) -> JSONResponse:
        return JSONResponse(service.status(request.state.principal.user_id), headers=headers)

    @router.post("/browse")
    def browse(request: Request, body: BrowseArtists) -> JSONResponse:
        return JSONResponse(
            {
                "artists": service.browse(
                    request.state.principal.user_id, body.parent, body.query.strip(), body.seen
                )
            },
            headers=headers,
        )

    @router.post("/finish")
    def finish(request: Request, body: ChooseArtists) -> JSONResponse:
        try:
            service.finish(
                request.state.principal.user_id,
                list(dict.fromkeys(body.artists)),
                require_minimum=body.require_minimum,
            )
        except ValueError as error:
            if str(error) == "more_artists_required":
                raise ApiError(
                    "more_artists_required", "Choose more artists to continue.", 409
                ) from error
            raise ApiError("artist_unavailable", "Refresh the available artists.", 409) from error
        return JSONResponse({"pending": False}, headers=headers)

    @router.get("/wheel-profile")
    def wheel_profile(request: Request) -> JSONResponse:
        return JSONResponse(service.wheel_profile(request.state.principal.user_id), headers=headers)

    @router.get("/preferences")
    def preferences(request: Request) -> JSONResponse:
        return JSONResponse(
            {"artists": service.saved_artists(request.state.principal.user_id)}, headers=headers
        )

    @router.put("/preferences")
    def update_preferences(request: Request, body: ArtistChoices) -> JSONResponse:
        try:
            service.finish(
                request.state.principal.user_id,
                list(dict.fromkeys(body.artists)),
                replace_existing=True,
            )
        except ValueError as error:
            raise ApiError("artist_unavailable", "Refresh the available artists.", 409) from error
        return JSONResponse({"pending": False}, headers=headers)

    return router

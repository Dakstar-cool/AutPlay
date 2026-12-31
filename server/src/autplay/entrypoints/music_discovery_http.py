"""Metadata-only catalogue cards and track navigation, separate from download snapshots."""

import json
from base64 import b64encode
from collections.abc import Callable
from typing import Annotated, Literal
from uuid import UUID

from fastapi import APIRouter, BackgroundTasks, Depends, Path, Query, Request, Response
from pydantic import BaseModel, ConfigDict, Field

from autplay.adapters.postgresql.artist_portrait_overrides import ArtistPortraitOverrides
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.domain.auth import Principal
from autplay.domain.music_discovery import MusicDiscoveryKind
from autplay.entrypoints.music_http import MusicRoute
from autplay.runtime.http import ApiError


class ArtistSubscriptionBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    subscribed: bool = Field(strict=True)
    expected: UUID | None = None


class ReleaseAudienceArtist(BaseModel):
    artist_mbid: UUID
    subscribed: bool = Field(strict=True)


class ReleaseAudiencePage(BaseModel):
    artists: list[ReleaseAudienceArtist] = Field(max_length=100)
    next: UUID | None


class CatalogDownloadBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    operation_id: UUID
    target_kind: Literal["recording", "release", "artist"]
    entity_id: UUID
    alternatives: bool = False
    deep_check: bool = False


class YandexArtistQuery(BaseModel):
    model_config = ConfigDict(extra="forbid")

    name: str = Field(min_length=1, max_length=160, strict=True)


class ArtistPortraitChoice(BaseModel):
    model_config = ConfigDict(extra="forbid")

    track_ref_id: UUID
    sha256: Annotated[str, Field(pattern=r"^[a-f0-9]{64}$")]


def create_music_discovery_router(
    service: MusicDiscoveryService | None,
    *,
    authenticated: Callable[[Request], None],
    enabled: bool = False,
    yandex_artist_lookup: bool = False,
    downloads: CatalogDownloads | None = None,
    subscriptions: ArtistSubscriptions | None = None,
    follow_refresh: Callable[[Principal, UUID], None] | None = None,
    portraits: ArtistPortraitOverrides | None = None,
) -> APIRouter:
    router = APIRouter(
        prefix="/music/discovery", dependencies=[Depends(authenticated)], route_class=MusicRoute
    )

    def available() -> MusicDiscoveryService:
        if not enabled or service is None:
            raise ApiError(
                "music_discovery_disabled", "Catalogue search is unavailable on this server.", 503
            )
        return service

    def principal(request: Request) -> Principal:
        value = request.state.principal
        if not isinstance(value, Principal):
            raise RuntimeError("authenticated request is missing its principal")
        return value

    def follows() -> ArtistSubscriptions:
        if not enabled or subscriptions is None:
            raise ApiError("subscriptions_disabled", "Subscriptions unavailable.", 404)
        return subscriptions

    @router.get("/artist-subscriptions")
    def followed(request: Request, after: UUID | None = None) -> dict[str, object]:
        return follows().page(principal(request), after)

    @router.get("/artist-release-audience", response_model=ReleaseAudiencePage)
    def artist_release_audience(request: Request, after: UUID | None = None) -> dict[str, object]:
        return follows().release_audience(principal(request), after)

    @router.get("/artist-subscriptions/{artist}")
    def subscription(request: Request, artist: UUID) -> dict[str, object]:
        return follows().state(principal(request), artist)

    @router.put("/artist-subscriptions/{artist}")
    def follow(request: Request, artist: UUID, body: ArtistSubscriptionBody) -> dict[str, object]:
        return follows().state(
            principal(request), artist, subscribe=body.subscribed, expected=body.expected
        )

    def download_service() -> CatalogDownloads:
        if not enabled or downloads is None:
            raise ApiError("music_discovery_disabled", "Catalogue downloads are unavailable.", 503)
        return downloads

    @router.post("/downloads/preview")
    def preview(request: Request, body: CatalogDownloadBody) -> dict[str, object]:
        return download_service().preview(
            principal(request),
            body.operation_id,
            body.target_kind,
            body.entity_id,
            body.alternatives,
            **({"deep_check": True} if body.deep_check else {}),
        )

    @router.get("/downloads/{operation}")
    def download_status(request: Request, operation: UUID) -> dict[str, object]:
        return download_service().command(principal(request), operation, "status")

    @router.post("/downloads/{operation}/device-files")
    def device_files(
        request: Request, operation: UUID, offset: Annotated[int, Query(ge=0)] = 0
    ) -> dict[str, object]:
        return download_service().device_files(principal(request), operation, offset)

    @router.post("/downloads/{operation}/{action}")
    def download_command(
        request: Request,
        operation: UUID,
        action: Literal["advance", "start", "pause", "resume", "cancel"],
    ) -> dict[str, object]:
        return download_service().command(principal(request), operation, action)

    def image_response(data: bytes | None) -> Response:
        if data is None:
            return Response(status_code=202, headers={"Retry-After": "2"})
        return Response(
            data, media_type="image/png" if data.startswith(b"\x89PNG") else "image/jpeg"
        )

    @router.get("/releases/{release_id}/cover")
    def cover(
        request: Request,
        release_id: UUID,
        background_tasks: BackgroundTasks,
        deferred: bool = False,
    ) -> Response:
        service, owner = available(), principal(request)
        return image_response(
            service.deferred_artwork(owner, "release", release_id, background_tasks.add_task)
            if deferred
            else service.release_cover(owner, release_id)
        )

    @router.get("/discogs/releases/{release_id}/cover")
    def discogs_cover(
        request: Request,
        release_id: Annotated[int, Path(ge=1, lt=10**16)],
        background_tasks: BackgroundTasks,
        deferred: bool = False,
    ) -> Response:
        service, owner = available(), principal(request)
        return image_response(
            service.deferred_artwork(owner, "discogs", release_id, background_tasks.add_task)
            if deferred
            else service.discogs_release_cover(owner, release_id)
        )

    def uncached_image(data: bytes | None) -> Response:
        response = image_response(data) if data is not None else Response(status_code=204)
        response.headers["Cache-Control"] = "private, no-store"
        response.headers["Vary"] = "Authorization"
        response.headers["X-Content-Type-Options"] = "nosniff"
        return response

    if portraits is not None:
        portrait_store = portraits

        @router.get("/artist-portraits/access")
        def portrait_access(
            artist_id: UUID | None = None, musicbrainz: bool = False
        ) -> dict[str, bool]:
            return (
                {"can_edit": True}
                if artist_id is None
                else portrait_store.access(artist_id, musicbrainz)
            )

        @router.get("/artist-portraits/{artist_id}/image")
        def chosen_portrait(
            artist_id: UUID, musicbrainz: bool = False, include_catalog: bool = False
        ) -> Response:
            return uncached_image(
                portrait_store.artwork(artist_id, musicbrainz, include_catalog=include_catalog)
            )

        @router.get("/artist-portraits/{artist_id}/choices")
        def portrait_choices(
            request: Request,
            artist_id: UUID,
            musicbrainz: bool = False,
            offset: Annotated[int, Query(ge=0, le=1_000_000)] = 0,
            limit: Annotated[int, Query(ge=1, le=48)] = 24,
        ) -> dict[str, object]:
            return portrait_store.choices(principal(request), artist_id, musicbrainz, offset, limit)

        @router.put("/artist-portraits/{artist_id}", status_code=204)
        def select_portrait(
            request: Request,
            artist_id: UUID,
            body: ArtistPortraitChoice,
            musicbrainz: bool = False,
        ) -> Response:
            portrait_store.choose(
                principal(request), artist_id, musicbrainz, body.track_ref_id, body.sha256
            )
            return Response(status_code=204)

        @router.delete("/artist-portraits/{artist_id}", status_code=409)
        def reset_portrait(artist_id: UUID) -> Response:
            raise portrait_store.locked()

    @router.get("/artists/{artist_id}/portrait")
    def artist_portrait(
        request: Request,
        artist_id: UUID,
        background_tasks: BackgroundTasks,
        deferred: bool = False,
        automatic: bool = False,
    ) -> Response:
        if portraits is not None and not automatic:
            chosen = portraits.artwork(artist_id, musicbrainz=True)
            if chosen is not None:
                return uncached_image(chosen)
        service, owner = available(), principal(request)
        data = (
            service.deferred_artwork(owner, "artist", artist_id, background_tasks.add_task)
            if deferred
            else service.artist_portrait(owner, artist_id)
        )
        response = image_response(data)
        if data and (credit := service.artist_portrait_credit(artist_id, data)):
            response.headers["X-AutPlay-Image-Credit"] = b64encode(
                json.dumps(credit, ensure_ascii=False).encode()
            ).decode("ascii")
        return response

    @router.post("/yandex/artists")
    def yandex_artists(request: Request, body: YandexArtistQuery) -> dict[str, object]:
        if not yandex_artist_lookup:
            raise ApiError(
                "music_discovery_disabled", "Artist lookup is disabled on this server.", 503
            )
        return available().yandex_artists(principal(request), body.name)

    @router.get("/artist-identity")
    def artist_identity(
        request: Request, name: Annotated[str, Query(min_length=1, max_length=500)]
    ) -> dict[str, str | None]:
        return {"artist_mbid": available().artist_by_name(principal(request), name, None, None)}

    @router.get("/library-artists/{artist_id}/ranking")
    def artist_ranking(
        artist_id: UUID,
        request: Request,
        name: Annotated[str | None, Query(max_length=500)] = None,
        country: Annotated[str | None, Query(max_length=2)] = None,
        note: Annotated[str | None, Query(max_length=500)] = None,
    ) -> dict[str, object]:
        return available().artist_ranking(principal(request), artist_id, name, country, note)

    @router.get("/search")
    def search(
        request: Request,
        q: Annotated[str, Query(min_length=1, max_length=200)],
        kind: MusicDiscoveryKind,
        background_tasks: BackgroundTasks,
        limit: Annotated[int, Query(ge=1, le=50)] = 25,
        offset: Annotated[int, Query(ge=0, le=1000)] = 0,
    ) -> dict[str, object]:
        return available().search(
            principal(request),
            q,
            kind,
            limit=limit,
            offset=offset,
            schedule=background_tasks.add_task,
        )

    @router.get("/artists/{artist_id}/overview")
    def artist_overview(
        artist_id: UUID,
        request: Request,
        background_tasks: BackgroundTasks,
        baseline: UUID | None = None,
    ) -> dict[str, object]:
        actor = principal(request)
        page = available().artist_overview(actor, artist_id, background_tasks.add_task, baseline)
        if subscriptions is not None and follow_refresh is not None:
            # Run after D01 commits its new page. Only the server can authorize additions.
            background_tasks.add_task(follow_refresh, actor, artist_id)
        return page

    @router.get("/artists/{artist_id}/releases")
    def artist_releases(
        artist_id: UUID,
        request: Request,
        background_tasks: BackgroundTasks,
        limit: Annotated[int, Query(ge=1, le=50)] = 25,
        offset: Annotated[int, Query(ge=0, le=1_000_000)] = 0,
    ) -> dict[str, object]:
        return available().artist_releases(
            principal(request),
            artist_id,
            limit=limit,
            offset=offset,
            schedule=background_tasks.add_task,
        )

    @router.get("/artists/{artist_id}/tracks")
    def artist_tracks(
        artist_id: UUID,
        request: Request,
        background_tasks: BackgroundTasks,
        limit: Annotated[int, Query(ge=1, le=50)] = 25,
        offset: Annotated[int, Query(ge=0, le=1_000_000)] = 0,
    ) -> dict[str, object]:
        return available().artist_tracks(
            principal(request),
            artist_id,
            limit=limit,
            offset=offset,
            schedule=background_tasks.add_task,
        )

    @router.get("/releases/{release_id}/tracks")
    def release_tracks(
        release_id: UUID,
        request: Request,
        background_tasks: BackgroundTasks,
        limit: Annotated[int, Query(ge=1, le=50)] = 25,
        offset: Annotated[int, Query(ge=0, le=1_000_000)] = 0,
    ) -> dict[str, object]:
        return available().release_tracks(
            principal(request),
            release_id,
            limit=limit,
            offset=offset,
            schedule=background_tasks.add_task,
        )

    @router.get("/album-tracklist")
    def album_tracklist(
        request: Request,
        mbid: UUID | None = None,
        discogs_id: Annotated[int | None, Query(ge=1, le=9_999_999_999_999_999)] = None,
        title: Annotated[str, Query(max_length=500)] = "",
        artist: Annotated[str, Query(max_length=500)] = "",
        year: Annotated[int | None, Query(ge=1, le=9999)] = None,
    ) -> dict[str, object]:
        return available().album_tracklist(
            principal(request), mbid, discogs_id, title.strip(), artist.strip(), year
        )

    return router

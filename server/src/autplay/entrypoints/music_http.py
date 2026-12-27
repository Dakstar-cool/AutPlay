"""Private owner-authenticated music selection and phone-upload commands."""

import asyncio
import json
from collections.abc import AsyncIterator, Callable, Coroutine, Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import asynccontextmanager, suppress
from queue import SimpleQueue
from threading import BoundedSemaphore
from typing import Any
from uuid import UUID

from fastapi import APIRouter, Depends, FastAPI, Path, Query, Request, Response
from pydantic import BaseModel, ConfigDict, Field
from starlette.responses import StreamingResponse

from autplay.application.internet_music import InternetMusicService
from autplay.application.music_library import MusicError
from autplay.application.search_bar import LABELS
from autplay.domain.auth import Principal
from autplay.entrypoints.discovery_automation_api import _PrivateAutomationRoute
from autplay.runtime.http import ApiError


class SearchBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    query: str = Field(min_length=1, max_length=200)
    operation_id: UUID
    catalogue_context_id: UUID | None = None


_search_workers = ThreadPoolExecutor(max_workers=8, thread_name_prefix="bar-pages")
_search_slots = BoundedSemaphore(8)


def _stream_search(
    service: InternetMusicService,
    principal: Principal,
    body: SearchBody,
    limit: int,
    early_actions: bool,
) -> Response | None:
    # Under load, keep the ordinary synchronous path. Never queue unbounded work.
    if not _search_slots.acquire(blocking=False):
        return None
    pages: SimpleQueue[bytes | None] = SimpleQueue()
    sent = 0
    choices: dict[str, dict[str, Any]] = {}

    def frame(data: dict[str, Any], complete: bool) -> bytes:
        result = {**data, "complete": complete, "candidates": data["candidates"][:limit]}
        return (json.dumps(result, ensure_ascii=False, allow_nan=False) + "\n").encode()

    def preview(rows: list[dict[str, Any]]) -> None:
        nonlocal sent
        if sent >= min(limit, len(rows), 8):
            return
        sent = min(limit, len(rows), 8)
        visible = rows[:sent]
        fresh = [row for row in visible if row["candidate_id"] not in choices]
        receipt = None
        if early_actions and fresh:
            receipt = service.save_search_page(
                principal, body.operation_id, body.query, sent, fresh
            )
        # A previous choice keeps its original receipt and artwork until the final frame.
        # Never pass private metadata or provider artwork handles to the phone.
        items = []
        for row in visible:
            identity = row["candidate_id"]
            if identity not in choices:
                item = {key: row[key] for key in ("candidate_id", "title", "artist", "duration_ms")}
                item["provider"] = LABELS[row["_search_source"]]
                if receipt is not None:
                    item["action_search_id"] = str(receipt)
                    if "_search_art" in row:
                        item["has_cover"] = True
                    choices[identity] = item
            else:
                item = choices[identity]
            items.append(item)
        pages.put(
            frame(
                {
                    "contract_version": "internet-music-v1",
                    "search_id": str(body.operation_id),
                    "candidates": items,
                },
                False,
            )
        )

    def produce() -> dict[str, Any]:
        try:
            return service.search(
                principal, body.query, body.operation_id, search_bar=True, progress=preview
            )
        finally:
            pages.put(None)
            _search_slots.release()

    try:
        job = _search_workers.submit(produce)
    except RuntimeError:
        _search_slots.release()
        raise
    first = pages.get()
    if first is None:
        # Keep normal HTTP errors, retries and cached operation replays intact.
        result = job.result()
        return Response(frame(result, True), media_type="application/x-ndjson")

    def blocks(initial: bytes) -> Iterator[bytes]:
        yield initial
        while (part := pages.get()) is not None:
            yield part
        # A truncated stream has no final frame. Retrying the same operation
        # replays its single immutable receipt if it has already committed.
        if job.exception() is None:
            yield frame(job.result(), True)

    return StreamingResponse(
        blocks(first), media_type="application/x-ndjson", headers={"X-Accel-Buffering": "no"}
    )


class SelectBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    search_id: UUID
    candidate_id: str = Field(pattern=r"^([A-Za-z0-9_-]{11}|agent-[0-9a-f]{32})$")


class PublishBody(BaseModel):
    model_config = ConfigDict(extra="forbid")
    upload_id: UUID


class MusicRoute(_PrivateAutomationRoute):
    def get_route_handler(self) -> Callable[[Request], Coroutine[Any, Any, Response]]:
        handler = super().get_route_handler()

        async def run(request: Request) -> Response:
            try:
                return await handler(request)
            except MusicError as error:
                headers = {"Cache-Control": "private, no-store", "Vary": "Authorization"}
                if error.retry_after_seconds is not None:
                    headers["Retry-After"] = str(error.retry_after_seconds)
                raise ApiError(
                    error.code,
                    error.message,
                    error.status_code,
                    retryable=error.retryable,
                    headers=headers,
                ) from error

        return run


def create_music_router(
    service: InternetMusicService,
    *,
    authenticated: Callable[[Request], None],
    internet_enabled: bool = False,
) -> APIRouter:
    @asynccontextmanager
    async def lifespan(_: FastAPI) -> AsyncIterator[None]:
        if not internet_enabled:
            yield
            return
        # A cold or unavailable external catalogue must not delay API readiness.
        warmup = asyncio.create_task(asyncio.to_thread(service.warm_search_bar))
        try:
            yield
        finally:
            with suppress(Exception):
                await warmup
            await asyncio.to_thread(service.close_search_bar)

    router = APIRouter(
        prefix="/music",
        dependencies=[Depends(authenticated)],
        route_class=MusicRoute,
        lifespan=lifespan,
    )

    @router.post("/user-tracks/{ref_id}/prepare-upload")
    def prepare(ref_id: UUID, request: Request) -> dict[str, str]:
        return {"recording_id": str(service.library.prepare(request.state.principal, ref_id))}

    @router.post("/user-tracks/{ref_id}/publish-upload")
    def publish(ref_id: UUID, body: PublishBody, request: Request) -> dict[str, str]:
        return {
            "audio_variant_id": str(
                service.library.publish(request.state.principal, ref_id, body.upload_id)
            )
        }

    @router.post("/internet/search", response_model=dict[str, Any])
    def search(
        body: SearchBody,
        request: Request,
        limit: int = Query(5, ge=1, le=25),
        search_bar: bool = False,
        progressive: bool = False,
        early_actions: bool = False,
    ) -> dict[str, Any] | Response:
        if not internet_enabled:
            raise ApiError(
                "music_search_disabled", "Internet search is unavailable on this server.", 503
            )
        if search_bar and body.catalogue_context_id is None:
            if progressive:
                response = _stream_search(
                    service, request.state.principal, body, limit, early_actions
                )
                if response is not None:
                    return response
            result = service.search(
                request.state.principal, body.query, body.operation_id, search_bar=True
            )
        elif body.catalogue_context_id is None:
            result = service.search(request.state.principal, body.query, body.operation_id)
        else:
            result = service.search(
                request.state.principal, body.query, body.operation_id, body.catalogue_context_id
            )
        return {**result, "candidates": result["candidates"][:limit]}

    @router.get("/internet/search/{search_id}/covers/{candidate_id}")
    def search_cover(
        request: Request,
        search_id: UUID,
        candidate_id: str = Path(pattern=r"^agent-[0-9a-f]{32}$"),
    ) -> Response:
        data = (
            service.search_cover(request.state.principal, search_id, candidate_id)
            if internet_enabled
            else None
        )
        headers = {
            "Cache-Control": "private, no-store",
            "Vary": "Authorization",
            "X-Content-Type-Options": "nosniff",
        }
        if not data:
            return Response(status_code=404, headers=headers)
        return Response(content=data, media_type="image/jpeg", headers=headers)

    @router.post("/internet/acquisitions")
    def select(body: SelectBody, request: Request) -> dict[str, Any]:
        if not internet_enabled:
            raise ApiError(
                "music_search_disabled", "Internet search is unavailable on this server.", 503
            )
        return service.select(request.state.principal, body.search_id, body.candidate_id)

    @router.get("/internet/acquisitions/{identity}")
    def status(identity: UUID, request: Request) -> dict[str, Any]:
        return service.status(request.state.principal, identity)

    return router

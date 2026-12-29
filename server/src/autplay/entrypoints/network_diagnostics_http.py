"""Authenticated, bounded Android network reports. No free text or stable identifier."""

from __future__ import annotations

import json
from collections.abc import Callable
from time import time
from uuid import UUID

from fastapi import APIRouter, Depends, Request
from sqlalchemy.exc import SQLAlchemyError
from starlette.concurrency import run_in_threadpool
from starlette.responses import Response

from autplay.runtime.api_diagnostics import STAGES
from autplay.runtime.diagnostic_history import (
    NETWORK_REASONS,
    DiagnosticSample,
    DiagnosticStore,
    valid_version,
)
from autplay.runtime.http import ApiError

_NO_STORE = {"Cache-Control": "no-store"}


def _unique(items: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("duplicate key")
    return result


def _parse(payload: bytes, now: int) -> tuple[UUID, tuple[DiagnosticSample, ...]]:
    data = json.loads(payload.decode("utf-8"), object_pairs_hook=_unique)
    if not isinstance(data, dict) or set(data) != {"batch_id", "events"}:
        raise ValueError("invalid batch")
    raw_id = data["batch_id"]
    if not isinstance(raw_id, str):
        raise ValueError("invalid batch id")
    batch = UUID(raw_id)
    if batch.version != 4 or str(batch) != raw_id:
        raise ValueError("invalid batch id")
    events = data["events"]
    if not isinstance(events, list) or not 1 <= len(events) <= 32:
        raise ValueError("invalid event count")
    rows = []
    seen = set()
    for event in events:
        if not isinstance(event, dict) or set(event) != {
            "minute",
            "version",
            "stage",
            "reason",
            "count",
        }:
            raise ValueError("invalid event")
        minute, version = event["minute"], event["version"]
        stage, reason, count = event["stage"], event["reason"], event["count"]
        if (
            type(minute) is not int
            or not now - 7 * 1440 <= minute <= now + 5
            or not valid_version(version)
            or not isinstance(stage, str)
            or stage not in STAGES
            or not isinstance(reason, str)
            or reason not in NETWORK_REASONS
            or type(count) is not int
            or not 1 <= count <= 1000
        ):
            raise ValueError("invalid event fields")
        key = (minute, version, stage, reason)
        if key in seen:
            raise ValueError("duplicate event")
        seen.add(key)
        rows.append(
            DiagnosticSample(min(now, minute), "android", stage, reason, 0, version, count, 0, 0)
        )
    return batch, tuple(rows)


def network_diagnostics_router(
    store: DiagnosticStore, authenticated: Callable[[Request], None]
) -> APIRouter:
    router = APIRouter()

    @router.post("/diagnostics/network", dependencies=[Depends(authenticated)], status_code=204)
    async def accept(request: Request) -> Response:
        try:
            if (
                request.headers.get("content-type", "").partition(";")[0].strip().lower()
                != "application/json"
            ):
                raise ValueError("invalid content type")
            batch, rows = _parse(await request.body(), int(time()) // 60)
        except ValueError, RecursionError:
            raise ApiError(
                "invalid_report", "Invalid diagnostic report.", 400, headers=_NO_STORE
            ) from None
        try:
            accepted = await run_in_threadpool(store.append, rows, batch_id=batch)
        except SQLAlchemyError:
            raise ApiError(
                "diagnostics_unavailable",
                "Diagnostics unavailable.",
                503,
                retryable=True,
                headers=_NO_STORE,
            ) from None
        if not accepted:
            raise ApiError(
                "rate_limited",
                "Too many reports.",
                429,
                retryable=True,
                headers={**_NO_STORE, "Retry-After": "60"},
            )
        return Response(status_code=204, headers=_NO_STORE)

    return router

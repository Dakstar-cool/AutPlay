"""Loopback Sona fixture for Android acceptance. Run from the worktree's server/."""

import asyncio
import base64
import json
import sys
import threading
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from pathlib import Path
from uuid import UUID, uuid4

import uvicorn
from fastapi import FastAPI, HTTPException, Request

sys.path.insert(0, str(Path.cwd() / "tests"))
sys.path.insert(0, str(Path.cwd() / "src"))
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
    recommendation_availability_snapshot_document,
    recommendation_input_snapshot_document,
    recommendation_policy_snapshot_document,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.recommendations import RecommendationInputSnapshot, RecommendationSnapshotRef
from autplay.entrypoints.recommendation_http import create_recommendation_router
from test_recommendations import _MemoryPackRepository, _MemoryRuntime, _track

USER = UUID("22222222-2222-4222-8222-222222222222")
DEVICE = UUID("33333333-3333-4333-8333-333333333333")
AUTH = "Bearer wave-fixture"
HOST, PORT = "127.0.0.1", 18761
BASE = "/api/v1"
PIPELINE = baseline_pipeline_definition("5")


def track_id(i, prefix="2"):
    return UUID(f"{prefix * 8}-0000-4000-8000-{i:012d}")


BY_ID = {track_id(i): i for i in range(101)}


def track(i):
    artist = f"project-{i // 4}" if i < 32 else f"solo-{i}"
    row = _track(
        track_id(i),
        artist=artist,
        preference="LIKED" if i < 32 or i >= 98 else "NEUTRAL",
        added=1_780_000_000_000 + i * 1000,
    )
    return replace(
        row, user_track_ref_id=track_id(i, "1"), artist_acts=(artist,), diversity_artist_key=artist
    )


def digest(document):
    return sha256(
        json.dumps(document, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode()
    ).hexdigest()


def snapshot():
    rows = tuple(track(i) for i in reversed(range(101)))
    inputs = recommendation_input_snapshot_document(
        USER, interaction_watermark=0, tracks=rows, policy_version="6"
    )
    ref = RecommendationSnapshotRef(
        uuid4(),
        digest(inputs),
        0,
        1,
        digest(recommendation_availability_snapshot_document(rows)),
        digest(recommendation_policy_snapshot_document(rows)),
    )
    return RecommendationInputSnapshot(ref, rows, datetime.now(UTC) + timedelta(days=30), "6")


def publish(path, document):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(document, indent=2), encoding="utf-8")
    temp.replace(path)


class Fixture(_MemoryRuntime):
    def __init__(self, path):
        super().__init__(snapshot())
        self.path = path
        self.lock = threading.Lock()
        self.calls = []

    def capture(self, user_id, **kwargs):
        if user_id != USER:
            raise ValueError("Unexpected user")
        return self.snapshot

    def record(self, response, pack=False):
        request = response.request
        query = request.query
        excluded = [BY_ID[value] for value in query.excluded_recording_ids]
        with self.lock:
            self.calls.append(
                dict(
                    requestId=str(request.recommendation_request_id),
                    kind="pack" if pack else "more" if excluded else "start",
                    seed=query.seed,
                    pipeline=request.pipeline.version,
                    pipelineKey=request.pipeline.pipeline_key,
                    excluded=excluded,
                    order=[BY_ID[item.recording_id] for item in response.items],
                )
            )
            publish(self.path, {"calls": self.calls})


def make_app(path):
    fixture = Fixture(path)
    service = RecommendationService(
        snapshots=fixture,
        traces=fixture,
        packs=_MemoryPackRepository(),
        registry=StaticRecommendationVersionRegistry(PIPELINE),
        ids=uuid4,
        clock=lambda: datetime.now(UTC),
    )
    principal = Principal(USER, DEVICE, uuid4(), AccountRole.OWNER)

    def authenticate(request: Request):
        if request.headers.get("authorization") != AUTH:
            raise HTTPException(401)
        request.state.principal = principal

    class Observed:
        def recommend(self, *args, **kwargs):
            result = service.recommend(*args, **kwargs)
            fixture.record(result)
            return result

        def offline_pack(self, *args, **kwargs):
            pack = service.offline_pack(*args, **kwargs)
            fixture.record(service.exact_replay(USER, pack.recommendation_request_id), pack=True)
            return pack

        def __getattr__(self, name):
            return getattr(service, name)

    app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
    app.include_router(
        create_recommendation_router(Observed(), authenticated=authenticate), prefix=BASE
    )
    return app


async def run(folder):
    folder.mkdir(parents=True, exist_ok=True)
    if any((folder / f).exists() for f in ("stop", "ready.json", "server.json")):
        raise RuntimeError("Use a fresh protocol directory")
    config = uvicorn.Config(
        make_app(folder / "server.json"),
        host=HOST,
        port=PORT,
        access_log=False,
        log_level="critical",
        proxy_headers=False,
        timeout_graceful_shutdown=2,
    )
    server = uvicorn.Server(config)
    task = asyncio.create_task(server.serve())
    deadline = asyncio.get_running_loop().time() + 238
    ready = False
    try:
        while not task.done() and asyncio.get_running_loop().time() < deadline:
            if (folder / "stop").exists():
                break
            if server.started and not ready:
                publish(folder / "ready.json", dict(host=HOST, port=PORT, pipeline="5", policy="6"))
                ready = True
            await asyncio.sleep(0.1)
    finally:
        server.should_exit = True
        await task


def smoke(path: Path) -> None:
    from fastapi.testclient import TestClient

    if path.exists():
        raise FileExistsError("Use a new report file")
    rec = BASE + "/recommendations"
    body = {"limit": 50, "seed": -28375, "context": "GENERAL", "exploration": 0.2}
    with TestClient(make_app(path)) as client:
        assert client.post(rec, json=body).status_code == 401
        client.headers.update({"Authorization": AUTH})
        assert client.post(rec, json=dict(body, wave_session={})).status_code == 422
        served = client.post(rec, json=body).raise_for_status().json()
        link = rec + "/" + served["recommendation_request_id"]
        assert client.get(link).raise_for_status().json()["items"] == served["items"]
        assert client.post(link + "/replay").raise_for_status().json()["items"] == served["items"]
        omitted = [
            i["recording_id"] for i in served["items"] if BY_ID[UUID(i["recording_id"])] < 99
        ]
        client.post(rec, json=dict(body, exclude_recording_ids=omitted)).raise_for_status()
        pack = client.post(BASE + "/recommendation-packs", json=body).raise_for_status().json()
        assert (
            sha256(base64.b64decode(pack["payload_base64"])).hexdigest() == pack["payload_sha256"]
        )
    calls = json.loads(path.read_text(encoding="utf-8"))["calls"]
    assert [c["kind"] for c in calls] == ["start", "more", "pack"]
    for call in calls:
        order = call["order"]
        print(call["kind"], len(order), sum(i < 32 for i in order), order[:22])
        assert len(order) == 50 and sum(i < 32 for i in order) == 16
        assert set(order).isdisjoint(call["excluded"])
    assert all({98, 99, 100} <= set(c["order"]) for c in calls[::2])


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "--smoke":
        smoke(Path(sys.argv[2]))
    elif len(sys.argv) == 2 and not sys.argv[1].startswith("-"):
        asyncio.run(run(Path(sys.argv[1])))
    else:
        raise SystemExit("Usage: sona.py OUTPUT_DIRECTORY | --smoke NEW_JSON_FILE")

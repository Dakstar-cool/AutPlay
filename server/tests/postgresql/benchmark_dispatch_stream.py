"""Opt-in synthetic Stream checks. Times include process startup and in-process ASGI."""

import hashlib
import json
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Barrier
from time import perf_counter, sleep
from typing import cast
from uuid import uuid4

import pytest
from autplay.application.auth import AuthService
from autplay.domain.auth import Principal
from autplay.domain.resource_admission import AdmissionState, ResourceKind, ResourceRequest
from autplay.domain.vault import VaultLimits
from autplay.entrypoints.composition import build_stream_lookup
from autplay.entrypoints.resource_stream_http import ProcessStreamGateway
from autplay.entrypoints.stream import create_stream_app
from autplay.runtime.dispatch_monitor import DispatchMonitor
from autplay.runtime.settings import StreamSettings
from autplay.runtime.vault_io import VaultIoCoordinator
from prometheus_client import CollectorRegistry
from pydantic import SecretStr
from starlette.testclient import TestClient

from . import test_resource_stream_http as stream
from .resource_io_support import InProcessResourceTransport
from .test_resource_admission_runtime import AdmissionHarness, admission, fence, play

__all__ = ["admission"]


class Listeners:
    def __init__(self) -> None:
        self.users: dict[str, Principal] = {}

    def authenticate_access(self, token: str) -> Principal:
        return self.users[token]


@pytest.mark.parametrize("repeat", range(1, 4))
@pytest.mark.parametrize(("streams", "transfers"), [(1, 1), (2, 2), (4, 2)])
def test_concurrent_ranges(
    admission: AdmissionHarness,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    streams: int,
    transfers: int,
    repeat: int,
) -> None:
    h = admission
    h.budget(playbacks=streams, transfers=transfers)
    auth = Listeners()
    requests = []
    grants = []
    total = streams + transfers
    for i in range(total):
        actor = h.actor()
        token = f"synthetic-{i}"
        auth.users[token] = actor
        content = hashlib.shake_256(token.encode()).digest(1024 * 1024)
        monkeypatch.setattr(stream, "PAYLOAD", content)
        variant, recording = stream.seed_variant(h, actor, tmp_path)
        intent = (
            play()
            if i < streams
            else ResourceRequest(
                uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), variant
            )
        )
        grant = fence(h.service.acquire(actor, intent))
        grants.append((actor, grant))
        if i < streams:
            h.service.attach(actor, grant, 0, recording, None)
        headers = {
            "Authorization": "Bearer " + token,
            "AutPlay-Resource-Type": intent.resource_type,
            "AutPlay-Operation-ID": str(grant.operation_id),
            "AutPlay-Activation-ID": str(grant.activation_id),
            "AutPlay-Generation": str(grant.generation),
            "If-Range": '"sha256-' + hashlib.sha256(content).hexdigest() + '"',
        }
        requests.append((f"/api/v1/stream/audio-variants/{variant}", headers, content))

    next_user = h.actor()
    follow = play()
    assert h.service.acquire(next_user, follow).operation.state == AdmissionState.WAITING
    coordinator = VaultIoCoordinator(h.service, maximum=total)
    app = create_stream_app(
        StreamSettings(
            database_url=SecretStr("postgresql+psycopg://test:test@127.0.0.1:1/test"),
            auth_signing_secret=SecretStr("synthetic-stream-signing-secret-at-least-32"),
        ),
        lookup=build_stream_lookup(h.engine),
        auth_service=cast(AuthService, auth),
        process_gateway=ProcessStreamGateway(
            coordinator, root=tmp_path, limits=VaultLimits(io_block_bytes=32768)
        ),
    )
    app.add_middleware(InProcessResourceTransport)
    registry = CollectorRegistry()
    monitor = DispatchMonitor(h.engine, registry, shadow=True)
    gate = Barrier(total + 1)
    peak = 0

    def request(i: int) -> float:
        url, headers, content = requests[i]
        offset = 17 + 131071 * i
        end = offset + 262143
        gate.wait(timeout=10)
        before = perf_counter()
        response = client.get(url, headers={**headers, "Range": f"bytes={offset}-{end}"})
        elapsed = round(1000 * (perf_counter() - before), 3)
        assert response.status_code == 206, response.status_code
        assert response.headers["content-range"] == f"bytes {offset}-{end}/{len(content)}"
        assert response.content == content[offset : end + 1]
        return elapsed

    with TestClient(app) as client, ThreadPoolExecutor(max_workers=total) as pool:
        futures = [pool.submit(request, i) for i in range(total)]
        gate.wait(timeout=10)
        monitor.sample()
        for kind, capacity in (("transfer", transfers), ("playback", streams)):
            assert (
                registry.get_sample_value(
                    "autplay_dispatch_sample", {"signal": "charged", "scope": kind}
                )
                == capacity
            )
        until = perf_counter() + 60
        while not all(task.done() for task in futures):
            assert perf_counter() < until, "range requests did not settle"
            peak = max(peak, len(coordinator.supervisor.snapshot()))
            sleep(0.005)
        elapsed = [task.result() for task in futures]
        stream.idle(coordinator)
        assert not coordinator.supervisor.snapshot()
    for actor, grant in grants:
        assert fence(h.service.renew(actor, grant)) == grant
        h.service.release(actor, grant)
    promoted = fence(h.service.poll(next_user, follow.operation_id))
    h.service.release(next_user, promoted)
    monitor.sample()
    assert 2 <= peak <= total, "insufficient overlap for this rehearsal"
    for kind in ("transfer", "playback"):
        assert (
            registry.get_sample_value(
                "autplay_dispatch_sample", {"signal": "charged", "scope": kind}
            )
            == 0
        )
    print(
        "STREAM_LOAD",
        json.dumps(
            dict(
                streams=streams,
                transfers=transfers,
                repeat=repeat,
                peak_handles=peak,
                range_ms=elapsed,
            )
        ),
        flush=True,
    )

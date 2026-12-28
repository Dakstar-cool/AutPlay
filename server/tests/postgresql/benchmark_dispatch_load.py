"""Short synthetic rehearsal. Run this file explicitly on the disposable PostgreSQL fixture.

The service time is simulated. Never use these timings to set deployment budgets.
"""

import json
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from itertools import pairwise
from threading import Barrier, Event
from time import perf_counter, sleep
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import JobRow
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB
from autplay.application.track_metadata import METADATA_JOB
from autplay.domain.jobs import JobKey, JobLease, LeaseTransition
from autplay.domain.resource_admission import AdmissionState, ResourceKind, ResourceRequest
from autplay.runtime.dispatch_monitor import DispatchMonitor
from prometheus_client import CollectorRegistry
from sqlalchemy import text

from .test_resource_admission_runtime import AdmissionHarness, admission, fence, play

__all__ = ["admission"]


def _seed(
    h: AdmissionHarness, owners: tuple[UUID, UUID], key: JobKey, n: int, priority: int
) -> None:
    with h.sessions.begin() as session:
        for i in range(n):
            wake = priority == 3 and i < 20
            session.add(
                JobRow(
                    job_type=key.job_type,
                    schema_version=key.schema_version,
                    priority=priority,
                    user_id=owners[1 if priority == 2 else i // (n // 2)],
                    state="RETRY_WAIT" if wake else "QUEUED",
                    resource_waiting=wake,
                    resource_wake_until=datetime.now(UTC) + timedelta(seconds=30) if wake else None,
                    payload={
                        "acquisition_id"
                        if key == INTERNET_ACQUIRE_JOB
                        else "user_track_ref_id": str(uuid4())
                    },
                )
            )


def _take(h: AdmissionHarness, key: JobKey, worker: int) -> JobLease | None:
    with h.sessions.begin() as session:
        batch = PostgresJobRepository(session).claim(
            worker_id=f"synthetic-{worker}",
            supported=(key,),
            lease_interval=timedelta(minutes=1),
            limit=1,
        )
    return batch[0] if batch else None


def _finish(h: AdmissionHarness, lease: JobLease) -> None:
    with h.sessions.begin() as session:
        if lease.key == INTERNET_ACQUIRE_JOB and lease.priority == 3:
            assert (
                session.scalar(
                    text(
                        "SELECT count(*) FROM jobs.job WHERE state='RUNNING' AND "
                        "job_type='music.internet.acquire' AND priority<>2"
                    )
                )
                == 1
            )
        assert PostgresJobRepository(session).complete(lease.fence) == LeaseTransition.APPLIED


def _ms(start: float) -> float:
    return round(1000 * (perf_counter() - start), 3)


@pytest.mark.parametrize("repeat", range(1, 4))
@pytest.mark.parametrize("workers", [1, 2])
def test_mixed_queue(admission: AdmissionHarness, workers: int, repeat: int) -> None:
    h = admission
    owners = h.actor().user_id, h.actor().user_id
    _seed(h, owners, METADATA_JOB, 300, 4)
    _seed(h, owners, INTERNET_ACQUIRE_JOB, 500, 3)
    # One bulk slot is already occupied when the second account requests work.
    start = perf_counter()
    first = _take(h, INTERNET_ACQUIRE_JOB, 0)
    first_ms = _ms(start)
    assert first and first.priority == 3
    _seed(h, owners, INTERNET_ACQUIRE_JOB, 12, 2)
    arrival = perf_counter()
    ready = Event()
    stop = Event()
    samples: list[tuple[UUID, int, int, float, float]] = []
    idle: list[float] = []

    def drain(worker: int) -> None:
        try:
            if worker == 0:
                if workers == 2:
                    assert ready.wait(timeout=10)
                _finish(h, first)
            while not stop.is_set():
                assert perf_counter() - arrival < 180
                before = perf_counter()
                lease = _take(h, INTERNET_ACQUIRE_JOB, worker)
                elapsed = _ms(before)
                if lease is None:
                    idle.append(elapsed)
                    if len(samples) >= 511:
                        break
                    sleep(0.020)
                    continue
                assert lease.user_id in owners
                samples.append(
                    (
                        lease.fence.job_id,
                        lease.priority,
                        owners.index(lease.user_id),
                        elapsed,
                        _ms(arrival),
                    )
                )
                ready.set()
                sleep(0.002)
                _finish(h, lease)
        finally:
            stop.set()

    with ThreadPoolExecutor(max_workers=workers) as pool:
        list(pool.map(drain, range(workers)))
    total = _ms(arrival)
    assert len(samples) == 511
    assert len({first.fence.job_id, *(r[0] for r in samples)}) == 512
    assert [r[1] for r in samples] == [2] * 12 + [3] * 499
    turns = [owners.index(first.user_id), *(r[2] for r in samples if r[1] == 3)]
    assert turns.count(0) == turns.count(1) == 250
    assert all(a != b for a, b in pairwise(turns))
    with h.sessions() as session:
        assert (
            session.scalar(
                text(
                    "SELECT count(*) FROM jobs.job WHERE job_type='music.metadata.enrich' "
                    "AND state='QUEUED' AND attempt_count=0"
                )
            )
            == 300
        )

    # A single metadata consumer comes online. Simulate completion, never call a provider.
    meta_start = perf_counter()
    for _ in range(300):
        item = _take(h, METADATA_JOB, 2)
        assert item is not None
        _finish(h, item)
    meta_ms = _ms(meta_start)
    with h.sessions() as session:
        assert (
            session.scalar(
                text("SELECT count(*) FROM jobs.job WHERE state='COMPLETED' AND attempt_count=1")
            )
            == 812
        )
        assert session.scalar(text("SELECT count(*) FROM jobs.job_attempt")) == 812
    print(
        "DISPATCH_LOAD",
        json.dumps(
            dict(
                workers=workers,
                repeat=repeat,
                first_claim_ms=first_ms,
                drain_ms=total,
                claim_ms=[x[3] for x in samples],
                manual_wait_ms=[x[4] for x in samples[:12]],
                owner_last_ms=[
                    max(x[4] for x in samples if x[2] == i and x[1] == 3) for i in range(2)
                ],
                empty_ms=idle,
                metadata_ms=meta_ms,
            )
        ),
        flush=True,
    )


@pytest.mark.parametrize("repeat", range(1, 4))
def test_saturation(admission: AdmissionHarness, repeat: int) -> None:
    h = admission
    registry = CollectorRegistry()
    monitor = DispatchMonitor(h.engine, registry, shadow=True)

    def read(signal: str, scope: str) -> float | None:
        return registry.get_sample_value(
            "autplay_dispatch_sample", {"signal": signal, "scope": scope}
        )

    def step(streams: int, transfers: int) -> None:
        h.budget(playbacks=streams, transfers=transfers)
        actors = [h.actor() for _ in range(streams + transfers + 2)]
        requests = [play() for _ in range(streams + 1)]
        for i, actor in enumerate(actors[streams + 1 :]):
            requests.append(
                ResourceRequest(
                    uuid4(),
                    ResourceKind.TRANSFER,
                    "UPLOAD_INTENT" if i % 2 else "DOWNLOAD_INTENT",
                    uuid4(),
                    h.upload(actor) if i % 2 else h.variant(actor),
                )
            )
        gate = Barrier(len(actors))
        durations: list[float] = []

        def compete(i: int) -> bool:
            gate.wait(timeout=10)
            start = perf_counter()
            status = h.service.acquire(actors[i], requests[i])
            durations.append(_ms(start))
            return status.operation.state == AdmissionState.ACTIVE

        with ThreadPoolExecutor(max_workers=len(actors)) as pool:
            acquired = list(pool.map(compete, range(len(actors))))
        monitor.sample()
        for kind, cap in (("transfer", transfers), ("playback", streams)):
            assert read("waiting", kind) == 1
            assert read("charged", kind) == cap
        for active in (True, False):
            for i, granted in enumerate(acquired):
                if granted == active:
                    token = fence(h.service.poll(actors[i], requests[i].operation_id))
                    assert fence(h.service.renew(actors[i], token)) == token
                    h.service.release(actors[i], token)
        monitor.sample()
        for kind in ("transfer", "playback"):
            assert read("charged", kind) == read("waiting", kind) == 0
        print(
            "DISPATCH_SAT",
            json.dumps(
                dict(repeat=repeat, streams=streams, transfers=transfers, acquire_ms=durations)
            ),
            flush=True,
        )

    for streams in (1, 2, 4):
        for transfers in (1, 2):
            step(streams, transfers)

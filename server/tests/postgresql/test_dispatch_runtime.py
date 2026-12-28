"""Cross-process ordering and limits, including idle workers and blocked children."""

import json
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Barrier
from time import time
from uuid import UUID, uuid4

from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import JobRow
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB, InternetMusicService
from autplay.domain.jobs import JobKey, JobLease
from autplay.ports.jobs import EnqueueJob
from sqlalchemy import text

from .test_music_library import Provider
from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


def _add(
    harness: AdmissionHarness,
    owner: UUID,
    priority: int,
    *,
    wake: bool = False,
    key: JobKey = INTERNET_ACQUIRE_JOB,
) -> UUID:
    with harness.sessions.begin() as session:
        queued = PostgresJobRepository(session).enqueue(
            EnqueueJob(
                key=key, user_id=owner, payload={"acquisition_id": str(uuid4())}, priority=priority
            )
        )
        if wake:
            job = session.get_one(JobRow, queued.job_id)
            job.state = "RETRY_WAIT"
            job.resource_waiting = True
            job.resource_wake_until = datetime.now(UTC) + timedelta(seconds=30)
        return queued.job_id


def _claim(
    harness: AdmissionHarness, *, limit: int = 1, keys: tuple[JobKey, ...] = (INTERNET_ACQUIRE_JOB,)
) -> tuple[JobLease, ...]:
    with harness.sessions.begin() as session:
        return PostgresJobRepository(session).claim(
            worker_id=str(uuid4()), supported=keys, lease_interval=timedelta(minutes=1), limit=limit
        )


def test_ready_manual_beats_awakened_background_and_preserves_dependency(
    admission: AdmissionHarness,
) -> None:
    owner = admission.actor().user_id
    automated = JobKey("discovery.acquire", 1)
    background = _add(admission, owner, 4, wake=True, key=automated)
    blocked = _add(admission, owner, 2)
    manual = _add(admission, owner, 2)
    with admission.sessions.begin() as session:
        session.execute(
            text(
                "INSERT INTO jobs.job_dependency(job_id,depends_on_job_id) VALUES (:child,:parent)"
            ),
            {"child": blocked, "parent": background},
        )
    batch = _claim(admission, limit=5, keys=(INTERNET_ACQUIRE_JOB, automated))
    assert [x.fence.job_id for x in batch] == [manual, background]
    assert not _claim(admission)
    with admission.sessions.begin() as session:
        PostgresJobRepository(session).complete(batch[1].fence)
    assert _claim(admission)[0].fence.job_id == blocked


def test_two_workers_reserve_a_slot_and_next_bulk_turn_rotates(admission: AdmissionHarness) -> None:
    a, b = admission.actor(), admission.actor()
    first = _add(admission, a.user_id, 3)
    _add(admission, a.user_id, 3)
    other = _add(admission, b.user_id, 3)
    start = Barrier(2)

    def take(_: int) -> tuple[JobLease, ...]:
        start.wait(timeout=10)
        return _claim(admission)

    with ThreadPoolExecutor(max_workers=2) as pool:
        running = [x for batch in pool.map(take, range(2)) for x in batch]
    assert [x.fence.job_id for x in running] == [first]
    interactive = _add(admission, b.user_id, 2)
    user_job = _claim(admission)[0]
    assert user_job.fence.job_id == interactive
    with admission.sessions.begin() as session:
        repository = PostgresJobRepository(session)
        repository.complete(user_job.fence)
        repository.complete(running[0].fence)
    # Work from one account must not exhaust the bulk pool. Interactive work is a separate class.
    assert _claim(admission)[0].fence.job_id == other


def test_shadow_reads_shared_limits_and_ready_jobs_without_a_claim(
    admission: AdmissionHarness,
) -> None:
    from autplay.runtime.dispatch_monitor import DispatchMonitor
    from prometheus_client import CollectorRegistry, generate_latest

    registry = CollectorRegistry()
    monitor = DispatchMonitor(admission.engine, registry, shadow=True)
    monitor.sample()
    assert monitor.last_reason == "unconfigured"
    admission.budget(transfers=2)
    actor = admission.actor()
    identity = _add(admission, actor.user_id, 2)
    monitor.sample()
    assert monitor.last_reason == "missing"
    assert (
        registry.get_sample_value("autplay_dispatch_sample", {"signal": "ready", "scope": "p1"})
        == 1
    )
    assert (
        registry.get_sample_value(
            "autplay_dispatch_sample", {"signal": "limit", "scope": "transfer"}
        )
        == 2
    )
    assert str(actor.user_id).encode() not in generate_latest(registry)
    assert _claim(admission)[0].fence.job_id == identity
    monitor.sample()
    assert (
        registry.get_sample_value(
            "autplay_dispatch_sample", {"signal": "overdue", "scope": "internet"}
        )
        == 0
    )


def test_measured_cold_start_reaches_control_and_shadow_metrics(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    from autplay.runtime.dispatch_monitor import DispatchMonitor
    from prometheus_client import CollectorRegistry

    audio = tmp_path / "audio.json"
    registry = CollectorRegistry()
    monitor = DispatchMonitor(admission.engine, registry, shadow=True, audio_sample=audio)
    for ms, cold in [(1500, True), (1756, True), (1756, False)]:
        window = dict(sampled_at=time(), seek_ms=200, first_audio_ms=ms, underruns=0)
        if cold:
            window["cold_start"] = True
        audio.write_text(json.dumps(window))
        sample = monitor.pressure()
        assert sample.cold_start is cold and sample.first_audio_ms == ms
        monitor.sample()
        for key, value in [("cold_start", cold), ("first_audio_over_target", ms > 1500)]:
            labels = {"signal": key, "scope": "api"}
            assert registry.get_sample_value("autplay_dispatch_sample", labels) == int(value)


def test_manual_selection_promotes_existing_bulk_without_second_job(
    admission: AdmissionHarness,
) -> None:
    actor = admission.actor()
    service = InternetMusicService(admission.sessions, object(), Provider())
    search = UUID(service.search(actor, "test", uuid4())["search_id"])
    older = _add(admission, actor.user_id, 3)
    bulk = service.select(actor, search, "candidate00", bulk=True, catalog_operation=uuid4())
    assert service.select(actor, search, "candidate00") == bulk
    leases = _claim(admission, limit=3)
    assert [lease.priority for lease in leases] == [2, 3]
    assert leases[0].payload["acquisition_id"] == bulk["acquisition_id"]
    assert leases[1].fence.job_id == older


def test_audio_and_host_are_separate_and_missing_host_clears_samples(
    admission: AdmissionHarness, tmp_path: Path
) -> None:
    import json
    from math import isnan
    from time import time

    from autplay.runtime.dispatch_monitor import DispatchMonitor
    from prometheus_client import CollectorRegistry

    registry = CollectorRegistry()
    audio, host = tmp_path / "audio", tmp_path / "host"
    now = time()
    audio.write_text(json.dumps(dict(sampled_at=now, first_audio_ms=245, seek_ms=123, underruns=1)))
    host.write_text(
        json.dumps(
            dict(
                sampled_at=now,
                generation=1,
                memory_free_bytes=4096,
                cpu_stall_percent=0,
                memory_stall_percent=None,
                io_stall_percent=3,
                host_network=[50, 100],
                vault=[50, 200],
                nas=None,
            )
        )
    )
    monitor = DispatchMonitor(
        admission.engine, registry, shadow=False, audio_sample=audio, host_sample=host
    )

    def sample(signal: str, scope: str) -> float:
        value = registry.get_sample_value(
            "autplay_dispatch_sample", {"signal": signal, "scope": scope}
        )
        assert value is not None
        return value

    monitor.sample()
    assert sample("underruns", "api") == 1 and sample("memory_free_bytes", "host") == 4096
    assert sample("cpu_stall_percent", "host") == 0 and isnan(
        sample("read_bytes_per_second", "nas")
    )
    host.write_text("{}")
    monitor.sample()
    assert isnan(sample("memory_free_bytes", "host"))
    assert sample("seek_ms", "api") == 123 and sample("first_audio_ms", "api") == 245

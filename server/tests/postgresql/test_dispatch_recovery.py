"""Shadow monitor failure isolation and coordinated database restore rehearsal."""

import asyncio
import json
from pathlib import Path
from threading import Event
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.resource_admission import (
    SqlAlchemyResourceAdmissionUnitOfWorkFactory,
)
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB
from autplay.application.resource_admission import ResourceAdmissionService
from autplay.domain.jobs import LeaseTransition, RetryPolicy
from autplay.domain.resource_admission import (
    AdmissionState,
    ResourceAdmissionError,
    ResourceKind,
    ResourceRequest,
)
from autplay.domain.resource_execution import (
    ExecutionState,
    ExitKind,
    ProcessExitEvidence,
    ProcessIdentity,
)
from autplay.runtime import dispatch_monitor
from autplay.runtime.dispatch_monitor import DispatchMonitor, Snapshot
from prometheus_client import CollectorRegistry
from sqlalchemy import Connection, create_engine, event, text
from sqlalchemy.orm import sessionmaker

from .conftest import DatabaseHarness
from .test_dispatch_runtime import _add, _claim
from .test_resource_admission_runtime import AdmissionHarness, admission, fence, play
from .test_resource_execution import shift_clock, upload_ticket

__all__ = ["admission"]


def _value(registry: CollectorRegistry, name: str, scope: str = "api") -> float | None:
    return registry.get_sample_value("autplay_dispatch_sample", {"signal": name, "scope": scope})


def test_lost_replica_and_stale_audio_never_restart_playback(
    admission: AdmissionHarness, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    h = admission
    h.budget(playbacks=1, transfers=2)
    user = h.actor()
    grant = fence(h.service.acquire(user, play()))
    track = h.recording(user)
    h.service.attach(user, grant, 0, track, None)
    permit = h.service.open_io(user, grant, track)
    bulk = _add(h, user.user_id, 3)
    assert _claim(h)[0].fence.job_id == bulk
    manual = _add(h, h.actor().user_id, 2)

    wall = 1000.0
    monkeypatch.setattr(dispatch_monitor, "time", lambda: wall)
    for name, value in {
        "cpu.max": "100000 100000",
        "cpu.stat": "usage_usec 5",
        "memory.max": "2048",
        "memory.current": "512",
        "io.pressure": "some avg10=0.0",
    }.items():
        (tmp_path / name).write_text(value, encoding="ascii")
    audio = tmp_path / "aggregate.json"
    audio.write_text(
        json.dumps(dict(sampled_at=wall, first_audio_ms=200, seek_ms=100, underruns=1))
    )
    registry = CollectorRegistry()
    engine = create_engine(h.engine.url)
    replica = DispatchMonitor(engine, registry, shadow=True, root=tmp_path, audio_sample=audio)
    healthy = DispatchMonitor(
        h.engine, CollectorRegistry(), shadow=True, root=tmp_path, audio_sample=audio
    )
    try:
        for monitor in (healthy, replica):
            monitor.sample()
            monitor.sample()
            assert monitor.last_reason == "reduce_p3"
        assert _value(registry, "charged", "playback") == 1
        assert _value(registry, "valid_until") == wall + 60

        # Sever only the private pool connection on the next database read.
        def disconnect(conn: Connection, *args: object) -> None:
            driver = conn.connection.driver_connection
            assert driver is not None
            driver.close()

        event.listen(engine, "before_cursor_execute", disconnect, once=True)
        asyncio.run(replica._tick())
        assert replica.last_reason == "unavailable"
        assert replica.previous is None
        assert _value(registry, "available") == 0
        assert _value(registry, "charged", "playback") is None
        assert _value(registry, "sampled_at") is None
        assert _claim(h)[0].fence.job_id == manual
        assert not _claim(h)
        assert fence(h.service.renew(user, grant)) == grant
        wall += 30
        healthy.sample()
        assert healthy.previous is not None and healthy.previous.valid_until == 1060
        asyncio.run(replica._tick())
        assert _value(registry, "available") == 1
        assert _value(registry, "valid_until") == 1060
        wall += 30
        replica.sample()
        assert replica.last_reason == "missing"
        assert _value(registry, "valid_until") == wall
        audio.write_text("{")
        healthy.sample()
        assert healthy.last_reason == "missing"
        audio.write_text(
            json.dumps(dict(sampled_at=wall, first_audio_ms=210, seek_ms=105, underruns=1))
        )
        replica.sample()
        assert _value(registry, "suggested_transfer_limit", "p3") == 0
        assert h.service.renew_io(user, permit).fence == grant
        h.service.close_io(permit)
        h.service.release(user, grant)
    finally:
        engine.dispose()


@pytest.mark.parametrize("timeout", [False, True])
def test_late_sample_cannot_resurrect_stopped_monitor(
    admission: AdmissionHarness, monkeypatch: pytest.MonkeyPatch, timeout: bool
) -> None:
    registry = CollectorRegistry()
    monitor = DispatchMonitor(admission.engine, registry, shadow=True)
    monitor.sample()
    assert _value(registry, "available") == 1
    started, release = Event(), Event()
    collect = monitor._collect

    def blocked() -> Snapshot:
        result = collect()
        started.set()
        assert release.wait(timeout=10)
        return result

    monkeypatch.setattr(monitor, "_collect", blocked)
    if timeout:
        monkeypatch.setattr(dispatch_monitor, "INTERVAL_SECONDS", 0.05)

    async def cancel() -> None:
        task = asyncio.create_task(monitor.run())
        try:
            assert await asyncio.to_thread(started.wait, 5)
            if timeout:
                async with asyncio.timeout(5):
                    while monitor.last_reason != "unavailable":
                        await asyncio.sleep(0.01)
                assert _value(registry, "available") == 0
            task.cancel()
            with pytest.raises(asyncio.CancelledError):
                await task
        finally:
            release.set()

    asyncio.run(cancel())
    assert monitor.last_reason == "stopped"
    assert monitor.previous is None
    assert _value(registry, "available") == 0
    assert _value(registry, "sampled_at") is None


@pytest.mark.parametrize("observe", [False, True])
def test_restore_preserves_manual_actions_and_unconfirmed_writer(
    admission: AdmissionHarness,
    database_harness: DatabaseHarness,
    database_name: str,
    monkeypatch: pytest.MonkeyPatch,
    observe: bool,
) -> None:
    h = admission
    h.budget(transfers=1)
    actor = h.actor()
    downloads = CatalogDownloads(h.sessions, Mock(), Mock(), Mock())
    paused, cancelled = uuid4(), uuid4()
    for key in (paused, cancelled):
        downloads.preview(actor, key, "artist", uuid4(), False)
    assert downloads.command(actor, paused, "pause")["phase"] == "paused"
    assert downloads.command(actor, cancelled, "cancel")["phase"] == "cancelled"
    retry = _add(h, actor.user_id, 2)
    abort = _add(h, actor.user_id, 2)
    leases = _claim(h, limit=2)
    assert len(leases) == 2
    with h.sessions.begin() as s:
        PostgresJobRepository(s).request_cancel_for_owner(job_id=abort, owner_user_id=actor.user_id)
    ticket = upload_ticket(h, actor)
    child = ProcessIdentity(12345, b"p" * 32)
    h.service.prepare_execution(actor, ticket)
    h.service.start_execution(actor, ticket, child)

    # Close all clients before making a consistent copy of this disposable database.
    h.engine.dispose()
    clone = database_harness.create_database(template=database_name)
    engine = create_engine(database_harness.database_url(clone))
    try:
        sessions = sessionmaker(engine, expire_on_commit=False)
        service = ResourceAdmissionService(SqlAlchemyResourceAdmissionUnitOfWorkFactory(sessions))
        restored = AdmissionHarness(engine, sessions, service)
        if observe:
            DispatchMonitor(engine, CollectorRegistry(), shadow=True).sample()
        shifted = CatalogDownloads(sessions, Mock(), Mock(), Mock())
        assert shifted.command(actor, paused, "advance")["phase"] == "paused"
        assert shifted.command(actor, cancelled, "resume")["phase"] == "cancelled"
        assert shifted.command(actor, cancelled, "cancel")["phase"] == "cancelled"
        shift_clock(monkeypatch, 60)
        service.sweep()
        assert service.inspect_execution(ticket).state == ExecutionState.ORPHANED
        other = restored.actor()
        wanted = ResourceRequest(
            uuid4(), ResourceKind.TRANSFER, "UPLOAD_INTENT", uuid4(), restored.upload(other)
        )
        waiting = service.acquire(other, wanted)
        assert waiting.operation.state == AdmissionState.WAITING and waiting.usage.server == 1
        with pytest.raises(ResourceAdmissionError):
            service.renew_io(actor, ticket.permit)
        exit_proof = ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"x" * 32, 0, child)
        service.confirm_execution_exit(ticket, exit_proof)
        service.close_io(ticket.permit)
        fresh = fence(service.poll(other, wanted.operation_id))
        service.release(other, fresh)

        with sessions.begin() as s:
            s.execute(
                text(
                    "UPDATE jobs.job SET lease_deadline=now()-interval '1 second' "
                    "WHERE state='RUNNING'"
                )
            )
            repo = PostgresJobRepository(s)
            for count in (2, 0):
                recovered = repo.recover_expired(
                    supported=(INTERNET_ACQUIRE_JOB,), limit=5, policy=RetryPolicy()
                )
                assert len(recovered) == count
            for lease in leases:
                assert repo.complete(lease.fence) == LeaseTransition.LOST_LEASE
            s.execute(text("UPDATE jobs.job SET scheduled_at=now() WHERE state='RETRY_WAIT'"))
        (again,) = _claim(restored, limit=2)
        assert again.fence.job_id == retry and again.fence.attempt_no == 2
        with sessions.begin() as s:
            repo = PostgresJobRepository(s)
            assert repo.complete(again.fence) == LeaseTransition.APPLIED
            assert repo.complete(again.fence) == LeaseTransition.LOST_LEASE
            assert (
                s.scalar(text("SELECT count(*) FROM jobs.job_attempt WHERE outcome='SUCCESS'")) == 1
            )
            assert (
                s.scalar(text("SELECT state FROM jobs.job WHERE job_id=:id"), {"id": abort})
                == "CANCELLED"
            )
        assert not _claim(restored)
    finally:
        engine.dispose()
        database_harness.drop_database(clone)

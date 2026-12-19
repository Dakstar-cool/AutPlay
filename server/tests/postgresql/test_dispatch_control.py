"""Cross-process enforcement and authorized Web Admin under real PostgreSQL locks."""

import hashlib
from concurrent.futures import ThreadPoolExecutor
from datetime import timedelta
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.dispatch_control import choose, confirm, plan, publish, rollout
from autplay.adapters.postgresql.dispatch_limits import job_counts, read_control
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import JobRow
from autplay.adapters.postgresql.resource_limits import require_unmeasured_vault
from autplay.application.music_preservation import PRESERVE
from autplay.application.playlist_vault import (
    COLLECTION_TRACK,
    FAVORITES_ARTIST,
    FAVORITES_PLAN,
    PLAYLIST_ARTIST,
    PLAYLIST_PLAN,
    PLAYLIST_TRACK,
)
from autplay.application.popular_releases import POPULAR_RELEASE_JOB
from autplay.domain.dispatch import Pressure
from autplay.domain.jobs import JobKey
from autplay.domain.resource_admission import (
    AdmissionState,
    ResourceAdmissionError,
    ResourceKind,
    ResourceRequest,
)
from autplay.entrypoints.composition import build_vault_http_service
from autplay.runtime.dispatch_host import PROFILE, Watchdog
from autplay.runtime.settings import ApiSettings
from pydantic import SecretStr
from sqlalchemy import text

from .test_dispatch_runtime import _add, _claim
from .test_resource_admission_runtime import fence, play
from .test_resource_policy import PolicyHarness
from .test_resource_policy import policy as policy
from .test_resource_policy_web import _client
from .test_vault_ingest_fence import IngestFixture
from .test_vault_ingest_fence import ingest as ingest


class SimulatedGroups:
    fail = False
    applied: str | None = None

    def apply(self, mode: str) -> dict[str, str]:
        result = dict.fromkeys(PROFILE, "ok")
        if self.fail:
            result["stream"] = "cpu"
        else:
            self.applied = mode
        return result


def configure(policy: PolicyHarness) -> None:
    policy.admissions.budget(playbacks=1, transfers=2)
    with policy.sessions.begin() as s:
        s.execute(
            text("""
            UPDATE account.internal_io_policy SET active_limit=2,measured_ceiling=2,
              server_instance_id=(SELECT server_instance_id FROM account.server_instance),
              identity_epoch=1,environment_sha256=repeat('a',64),workload_version=2,
              workload_sha256=repeat('b',64),report_sha256=repeat('c',64),
              playback_ceiling=16,transfer_ceiling=16,initialized_at=now(),
              updated_at=now(),revision=2 WHERE singleton_id=1
        """)
        )
        choose(s, "B")


def request_dynamic(policy: PolicyHarness) -> None:
    with policy.sessions.begin() as s:
        choose(s, "C")
        s.flush()
        view = read_control(s)
        assert view is not None
        # Simulate just the previous two stable windows, not the admission or lease.
        t = view.now
        view.row.snapshot = {
            **view.row.snapshot,
            "sample": t - 31,
            "evaluated": t - 31,
            "deadline": t + 29,
            "stable": 2,
        }
        s.flush()
        assert publish(s, view.row.serial, Pressure(t, 10, 10, 0, 10, 5, 50, 50, 0))


def test_dashboard_identifies_worker_held_by_another_tier(policy: PolicyHarness) -> None:
    configure(policy)
    h = policy.admissions
    watch = Watchdog(h.sessions, SimulatedGroups())
    assert watch.tick() == "B"
    owner = h.actor().user_id
    manual = _add(h, owner, 2)
    bulk = _add(h, owner, 3)
    _add(h, owner, 4, key=JobKey("discovery.acquire", 1))
    lease = _claim(h)[0]
    assert lease.fence.job_id == manual
    assert not _claim(h)
    with _client(policy) as client:
        page = client.get("/admin/quotas?lang=en")
        assert page.status_code == 200
        assert page.text.count("Worker busy · music.internet.acquire") == 1
        assert "Awaiting dispatch" in page.text
        with h.sessions.begin() as session:
            PostgresJobRepository(session).complete(lease.fence)
        released = client.get("/admin/quotas?lang=en")
        assert released.status_code == 200
        assert "Worker busy" not in released.text
    assert _claim(h)[0].fence.job_id == bulk


def test_late_apply_partial_and_manual_hold(policy: PolicyHarness) -> None:
    configure(policy)
    h = policy.admissions
    groups = SimulatedGroups()
    watch = Watchdog(h.sessions, groups)
    assert watch.tick() == "B"
    with h.sessions.begin() as s:
        choose(s, "C")
    with h.sessions.begin() as s:
        before = plan(s)
    with h.sessions.begin() as s:
        v = read_control(s)
        assert v is not None
        assert publish(s, v.row.serial, Pressure(v.now, 20, 20, 0, 20, 8, 200, 100, 0))
    with h.sessions.begin() as s:
        assert not confirm(s, before, groups.apply("B"), success=True)
        assert not publish(s, before.serial, None)
        choose(s, "B")
    groups.fail = True
    assert watch.tick() == "partial"
    key = JobKey("music.metadata.enrich", 1)
    job = _add(h, h.actor().user_id, 3, key=key)
    assert not _claim(h, keys=(key,))
    with _client(policy) as client:
        page = client.get("/admin/quotas?lang=ru")
        assert page.status_code == 200
        assert "partial" in page.text and "stream" in page.text
    groups.fail = False
    assert Watchdog(h.sessions, groups).tick() == "B"
    assert _claim(h, keys=(key,))[0].fence.job_id == job
    with h.sessions.begin() as s:
        current = read_control(s)
        assert current and current.row.selected == "B"
        assert not publish(s, current.row.serial, None)


@pytest.mark.parametrize("writer_lost", [False, True])
def test_replica_race_and_draining(policy: PolicyHarness, writer_lost: bool) -> None:
    configure(policy)
    h = policy.admissions
    groups = SimulatedGroups()
    watch = Watchdog(h.sessions, groups)
    assert watch.tick() == "B"
    actors = [h.actor() for _ in range(3)]
    requests = [
        ResourceRequest(
            uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), h.variant(actor)
        )
        for actor in actors
    ]
    with ThreadPoolExecutor(3) as pool:
        statuses = list(pool.map(h.service.acquire, actors, requests))
    assert sum(r.operation.state == AdmissionState.ACTIVE for r in statuses) == 1
    request_dynamic(policy)
    assert watch.tick() == "C"
    with _client(policy) as client:
        for language in ("ru", "en"):
            page = client.get("/admin/quotas?lang=" + language)
            assert page.status_code == 200
            assert "max CPU · 512 MiB" in page.text and "P1 · transfer" in page.text
    statuses = [h.service.poll(a, r.operation_id) for a, r in zip(actors, requests, strict=True)]
    active = [i for i, r in enumerate(statuses) if r.operation.state == AdmissionState.ACTIVE]
    assert len(active) == 2
    if writer_lost:
        watch.close()
        with h.sessions() as s:
            lost = read_control(s)
            assert lost and lost.limits.mode == "partial" and lost.limits.reason == "writer_missing"
            assert lost.limits.transfer == lost.limits.internal == 1
    else:
        with h.sessions.begin() as s:
            choose(s, "B")
        assert watch.tick() == "B"
    waiting = next(i for i in range(3) if i not in active)
    first, second = active
    h.service.release(actors[first], fence(statuses[first]))
    assert (
        h.service.poll(actors[waiting], requests[waiting].operation_id).operation.state
        == AdmissionState.WAITING
    )
    assert fence(h.service.renew(actors[second], fence(statuses[second]))) == fence(
        statuses[second]
    )
    if writer_lost:
        with h.sessions.begin() as s:
            choose(s, "B")
        assert watch.tick() == "B"
    h.service.release(actors[second], fence(statuses[second]))
    fence(h.service.poll(actors[waiting], requests[waiting].operation_id))


def test_unverified_budget_cannot_enable_control(policy: PolicyHarness) -> None:
    with policy.sessions.begin() as s, pytest.raises(ValueError):
        choose(s, "C")


def test_partial_stops_background_but_preserves_authority_and_playback(
    policy: PolicyHarness,
) -> None:
    from autplay.adapters.postgresql.provider_maintenance import (
        PostgresProviderMaintenanceRepository,
    )
    from autplay.domain.resource_admission import ResourceAdmissionError

    from .test_internal_io import inventory_ticket
    from .test_resource_admission_runtime import play

    configure(policy)
    h = policy.admissions
    devices = [h.actor(), h.actor()]
    groups = SimulatedGroups()
    watch = Watchdog(h.sessions, groups)
    assert watch.tick() == "B"
    groups.fail = True
    assert watch.tick() == "partial"
    task = PostgresProviderMaintenanceRepository(h.sessions)
    with pytest.raises(ResourceAdmissionError, match="internal_io_busy"):
        task.prepare(inventory_ticket())
    upload = ResourceRequest(
        uuid4(), ResourceKind.TRANSFER, "UPLOAD_INTENT", uuid4(), h.upload(devices[0])
    )
    assert h.service.acquire(devices[0], upload).operation.state == AdmissionState.WAITING
    download = ResourceRequest(
        uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), h.variant(devices[1])
    )
    with pytest.raises(ResourceAdmissionError):
        h.service.acquire(devices[0], download)
    p0 = fence(h.service.acquire(devices[0], play()))
    p1 = fence(h.service.acquire(devices[1], download))
    groups.fail = False
    assert watch.tick() == "B"
    task.prepare(inventory_ticket())
    h.service.release(devices[1], p1)
    fence(h.service.poll(devices[0], upload.operation_id))
    assert fence(h.service.renew(devices[0], p0)) == p0


def test_stale_host_readiness_and_concurrent_claims(policy: PolicyHarness) -> None:
    from autplay.adapters.postgresql.dispatch_limits import background_allowed

    configure(policy)
    h = policy.admissions
    g = SimulatedGroups()
    watch = Watchdog(h.sessions, g)
    assert watch.tick() == "B"
    key = JobKey("vault.ingest", 1)
    for _ in range(3):
        _add(h, h.actor().user_id, 2, key=key)
    with h.sessions.begin() as s:
        v = read_control(s)
        assert v is not None
        v.row.snapshot = {**v.row.snapshot, "checked": v.now - 16}
    with h.sessions() as s:
        assert not background_allowed(s, 2)
    assert not _claim(h, keys=(key,))
    assert watch.tick() == "B"
    with ThreadPoolExecutor(3) as pool:
        results = list(pool.map(lambda _: _claim(h, keys=(key,), limit=3), range(3)))
    assert sum(map(len, results)) == 1


def test_watchdog_falls_back_while_db_is_blocked(
    policy: PolicyHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    from threading import Event

    import autplay.runtime.dispatch_host as host
    from autplay.adapters.postgresql.dispatch_control import Plan

    restored = Event()

    class Groups:
        def apply(self, mode: str) -> dict[str, str]:
            assert mode == "B"
            restored.set()
            return dict.fromkeys(PROFILE, "ok")

    def hang(*args: object, **kwargs: object) -> Plan:
        assert restored.wait(8)
        return Plan(99, "C", 0)

    monkeypatch.setattr(host, "plan", hang)
    assert Watchdog(policy.sessions, Groups()).tick() == "partial"


def test_reject_foreign_serial_after_new_operator_choice(policy: PolicyHarness) -> None:
    configure(policy)
    watch = Watchdog(policy.sessions, SimulatedGroups())
    assert watch.tick() == "B"
    with policy.sessions.begin() as s:
        choose(s, "C")
    with policy.sessions.begin() as s:
        old = plan(s)
    with policy.sessions.begin() as s:
        choose(s, "B")
    with policy.sessions.begin() as s:
        assert not confirm(s, old, dict.fromkeys(PROFILE, "ok"), success=True)
        assert not publish(s, old.serial, None)
        current = read_control(s)
        assert current and current.row.selected == "B"


@pytest.mark.parametrize("stage", ["plan", "confirm"])
def test_db_return_does_not_report_a_restart(
    policy: PolicyHarness, monkeypatch: pytest.MonkeyPatch, stage: str
) -> None:
    import autplay.runtime.dispatch_host as host
    from sqlalchemy.exc import SQLAlchemyError

    configure(policy)
    groups = SimulatedGroups()
    watch = Watchdog(policy.sessions, groups)
    assert watch.tick() == "B"
    request_dynamic(policy)

    def offline(*args: object, **kwargs: object) -> None:
        raise SQLAlchemyError()

    try:
        assert (watch.tick(), groups.applied) == ("C", "C")
        with monkeypatch.context() as patch:
            patch.setattr(host, stage, offline)
            assert watch.tick() == "partial"
            assert groups.applied == "B"
            # Reconnection can precede the next tick. The old writer must be gone.
            with policy.sessions() as s:
                lost = read_control(s)
                assert lost and not lost.live and lost.limits.mode == "partial"
                assert lost.limits.transfer == lost.limits.internal == 1
    finally:
        watch.close()
    assert watch.tick() == "B"
    with policy.sessions() as s:
        current = read_control(s)
        assert current and current.state.reason == "database_unavailable"
        assert current.row.selected == "C" and current.limits.mode == "B"
        assert not current.state.stable and not current.state.deadline


@pytest.mark.parametrize("target", ["B", "C"])
def test_failed_stream_quota_requires_verified_b_before_recovery(
    policy: PolicyHarness, target: str
) -> None:
    configure(policy)
    groups = SimulatedGroups()
    watch = Watchdog(policy.sessions, groups)
    try:
        assert watch.tick() == "B"
        request_dynamic(policy)
        if target == "B":
            assert watch.tick() == "C"
            with policy.sessions.begin() as s:
                view = read_control(s)
                assert view and publish(s, view.row.serial, None)

        previous = groups.applied
        assert previous == ("C" if target == "B" else "B")
        groups.fail = True
        assert watch.tick() == "partial"
        assert groups.applied == previous
        with policy.sessions() as s:
            failed = read_control(s)
            assert failed and failed.row.selected == "C"
            assert failed.limits.mode == "partial" and failed.limits.reason == "quota_failed"
            assert failed.limits.transfer == failed.limits.internal == 1
            assert failed.limits.jobs == (1, 0, 0, 0)
            assert failed.state.services == {**dict.fromkeys(PROFILE, "ok"), "stream": "cpu"}
            assert not failed.live and not failed.state.stable and not failed.state.deadline

        groups.fail = False
        assert watch.tick() == "B"
        assert groups.applied == "B"
        with policy.sessions() as s:
            restored = read_control(s)
            assert restored and restored.row.selected == "C" and restored.limits.mode == "B"
            assert restored.state.last_failure == "stream"
            assert restored.state.services == dict.fromkeys(PROFILE, "ok")
            assert not restored.state.stable and not restored.state.deadline
    finally:
        watch.close()


@pytest.mark.parametrize("internal", [False, True])
@pytest.mark.parametrize("loss", ["before_lock", "commit", "after_commit", "lost_response"])
def test_dynamic_slot_lost_before_lock_or_at_commit(
    policy: PolicyHarness,
    ingest: IngestFixture,
    internal: bool,
    loss: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from autplay.adapters.postgresql import dispatch_limits, dispatch_witness
    from autplay.adapters.postgresql.ingest_execution import PostgresIngestExecutionRepository
    from autplay.adapters.postgresql.internal_io import internal_io_usage
    from autplay.adapters.postgresql.provider_maintenance import (
        PostgresProviderMaintenanceRepository,
    )
    from autplay.adapters.postgresql.resource_limits import (
        RESOURCE_ADMISSION_LOCK,
        holds_resource_admission_lock,
    )
    from autplay.domain.resource_admission import ResourceAdmissionError
    from sqlalchemy import Connection, event
    from sqlalchemy.exc import DBAPIError
    from sqlalchemy.orm import Session

    from .test_ingest_execution import ticket_for
    from .test_internal_io import inventory_ticket

    configure(policy)
    h = policy.admissions
    watch = Watchdog(h.sessions, SimulatedGroups())
    assert watch.tick() == "B"
    actors = [h.actor(), h.actor()]
    requests = [
        ResourceRequest(
            uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), h.variant(actor)
        )
        for actor in actors
    ]
    first = fence(h.service.acquire(actors[0], requests[0]))
    if internal:
        PostgresIngestExecutionRepository(ingest.sessions).prepare(ticket_for(ingest))
    request_dynamic(policy)
    # Exercise a loss at the intended phase, even when CI delays authorization.
    # Rotate real locks once per probe interval. Keep the 120 ms observation window,
    # lock acquisition checks and required two further rotations on slow paths.
    monkeypatch.setattr(dispatch_witness, "_INTERVAL", dispatch_witness._POLL)
    assert watch.tick() == "C"
    with h.sessions() as probe:
        view = read_control(probe)
        assert view is not None and view.limits.mode == "C"
        writer = view.state.writer_pid, view.state.writer_channel
        assert dispatch_witness.progressed(probe, *writer) is not None

    ticket = inventory_ticket()

    def lose_writer(connection: Connection) -> None:
        assert connection.scalar(text("SELECT current_setting('autplay.extra_grant', true)"))
        pending = connection.execute(
            text("SELECT scope, operation_id, generation FROM account.dispatch_pending")
        ).one()
        expected = (
            ("provider_maintenance", ticket.execution_id, 0)
            if internal
            else ("TRANSFER", requests[1].operation_id, 1)
        )
        assert tuple(pending) == expected
        watch.close()

    observed = 0
    progress = dispatch_witness.progressed

    def outside(session: Session, pid: int, channel: int) -> int:
        nonlocal observed
        assert not holds_resource_admission_lock(session)
        # Close rolls back the probe. Only the admission writer should fire
        # the engine-level commit hook used below.
        with h.sessions() as peer:
            assert peer.scalar(
                text("SELECT pg_try_advisory_xact_lock(:k)"), {"k": RESOURCE_ADMISSION_LOCK}
            )
        sequence = progress(session, pid, channel)
        assert sequence is not None
        observed += 1
        if loss == "before_lock":
            watch.close()
        return sequence

    monkeypatch.setattr(dispatch_limits, "progressed", outside)
    if loss == "before_lock":
        try:
            if internal:
                with pytest.raises(ResourceAdmissionError, match="internal_io_busy"):
                    PostgresProviderMaintenanceRepository(h.sessions).prepare(inventory_ticket())
            else:
                status = h.service.acquire(actors[1], requests[1])
                assert status.operation.state == AdmissionState.WAITING
                assert status.operation.generation == 0
            assert observed == 1
            with h.sessions() as s:
                assert internal_io_usage(s) == int(internal)
            assert fence(h.service.renew(actors[0], first)) == first
        finally:
            watch.close()
        return

    if loss in ("after_commit", "lost_response"):
        from autplay.adapters.postgresql import dispatch_pending
        from autplay.domain.resource_admission import ActivationFence
        from autplay.domain.resource_execution import ExitKind, ProcessExitEvidence, ProcessIdentity

        blocked: list[ActivationFence] = []

        def lost(session: Session, pid: int, channel: int) -> int | None:
            assert not holds_resource_admission_lock(session)
            with h.sessions() as peer:
                assert peer.scalar(
                    text("SELECT pg_try_advisory_xact_lock(:k)"), {"k": RESOURCE_ADMISSION_LOCK}
                )
                item = peer.execute(
                    text(
                        "SELECT operation_id,activation_id,generation FROM account.dispatch_pending"
                    )
                ).one()
                if not internal:
                    blocked.append(ActivationFence(item[0], item[1], item[2]))
            watch.close()
            if loss == "lost_response":
                raise OSError("interrupted after reservation commit")
            return progress(session, pid, channel)

        monkeypatch.setattr(dispatch_pending, "progressed", lost)
        maintenance = PostgresProviderMaintenanceRepository(h.sessions)
        try:
            if internal:
                with pytest.raises(OSError if loss == "lost_response" else ResourceAdmissionError):
                    maintenance.prepare(ticket)
            elif loss == "lost_response":
                with pytest.raises(OSError):
                    h.service.acquire(actors[1], requests[1])
            else:
                status = h.service.acquire(actors[1], requests[1])
                assert status.operation.state == AdmissionState.WAITING
                assert status.operation.generation == 0 and status.operation.fence is None
            assert observed == 1
        finally:
            watch.close()
        monkeypatch.setattr(dispatch_limits, "progressed", progress)
        with h.sessions.begin() as s:
            choose(s, "B")
        assert watch.tick() == "B"
        if internal:
            with pytest.raises(ResourceAdmissionError, match="internal_io_busy"):
                maintenance.prepare(ticket)
            with pytest.raises(ResourceAdmissionError, match="internal_io_busy"):
                maintenance.start(ticket, ProcessIdentity(12345, b"x" * 32))
            maintenance.confirm(ticket, ProcessExitEvidence(ExitKind.NOT_STARTED, b"n" * 32))
        else:
            assert len(blocked) == 1
            with h.sessions() as s:
                # An unpublished reservation cannot use up the owner's fair turn.
                assert not s.scalar(
                    text(
                        "SELECT last_grant FROM account.resource_grant_cursor "
                        "WHERE kind='TRANSFER' AND user_id=:owner"
                    ),
                    {"owner": actors[1].user_id},
                )
            with pytest.raises(ResourceAdmissionError):
                h.service.renew(actors[1], blocked[0])
            target = requests[1].target_id
            assert target is not None
            with pytest.raises(ResourceAdmissionError):
                h.service.open_io(actors[1], blocked[0], target)
            for status in (
                h.service.poll(actors[1], requests[1].operation_id),
                h.service.acquire(actors[1], requests[1]),
            ):
                assert status.operation.state == AdmissionState.WAITING
                assert status.operation.fence is None and status.operation.generation == 0
        assert fence(h.service.renew(actors[0], first)) == first
        with h.sessions() as s:
            assert not s.scalar(text("SELECT count(*) FROM account.dispatch_pending"))
            assert internal_io_usage(s) == int(internal)
        if not internal:
            h.service.release(actors[0], first)
            replacement = fence(h.service.poll(actors[1], requests[1].operation_id))
            assert replacement != blocked[0]
            with h.sessions() as s:
                assert (
                    s.scalar(
                        text(
                            "SELECT last_grant FROM account.resource_grant_cursor "
                            "WHERE kind='TRANSFER' AND user_id=:owner"
                        ),
                        {"owner": actors[1].user_id},
                    )
                    == 2
                )
            with pytest.raises(ResourceAdmissionError):
                h.service.renew(actors[1], blocked[0])
        return

    event.listen(h.engine, "commit", lose_writer)
    try:
        with pytest.raises(DBAPIError) as rejected:
            if internal:
                PostgresProviderMaintenanceRepository(h.sessions).prepare(ticket)
            else:
                h.service.acquire(actors[1], requests[1])
        assert getattr(rejected.value.orig, "sqlstate", None) == "AP008"
        assert observed == 1
    finally:
        event.remove(h.engine, "commit", lose_writer)
        watch.close()

    with h.sessions() as s:
        assert internal_io_usage(s) == int(internal)
        assert not s.scalar(
            text("SELECT count(*) FROM account.resource_admission WHERE operation_id=:op"),
            {"op": requests[1].operation_id},
        )
        assert not s.scalar(text("SELECT count(*) FROM account.dispatch_pending"))
        assert not s.scalar(text("SELECT current_setting('autplay.extra_grant', true)"))
    assert fence(h.service.renew(actors[0], first)) == first
    monkeypatch.setattr(dispatch_limits, "progressed", progress)
    retry = h.service.acquire(actors[1], requests[1])
    assert retry.operation.state == AdmissionState.WAITING and retry.operation.generation == 0


def test_offline_close_retires_only_proven_pending_work(policy: PolicyHarness) -> None:
    from autplay.adapters.offline_process_evidence import (
        OfflineProcessEvidence,
        OfflineProcessEvidenceProbe,
    )
    from autplay.adapters.postgresql.models.resource_admission import DispatchPendingRow
    from autplay.adapters.postgresql.offline_execution_drain import PostgresOfflineExecutionDrain
    from autplay.adapters.postgresql.provider_maintenance import (
        PostgresProviderMaintenanceRepository,
    )
    from autplay.domain.resource_admission import ResourceAdmissionError
    from autplay.domain.resource_execution import ExecutionState

    from .test_internal_io import inventory_ticket

    class Evidence(OfflineProcessEvidenceProbe):
        empty = False

        def verify(self, pids: tuple[int, ...]) -> OfflineProcessEvidence:
            assert not pids
            if not self.empty:
                raise ResourceAdmissionError("offline_process_still_running")
            return OfflineProcessEvidence(b"e" * 32, (), ())

    configure(policy)
    sessions = policy.sessions
    assert Watchdog(sessions, SimulatedGroups()).tick() == "B"
    maintenance = PostgresProviderMaintenanceRepository(sessions)
    ticket = inventory_ticket()
    assert maintenance.prepare(ticket).state == ExecutionState.PREPARED
    with sessions.begin() as s:
        # A transfer may share the same UUID. Its reservation belongs to its own caller.
        for scope, generation in (("provider_maintenance", 0), ("TRANSFER", 1)):
            s.add(
                DispatchPendingRow(
                    scope=scope,
                    operation_id=ticket.execution_id,
                    activation_id=uuid4(),
                    generation=generation,
                )
            )
    evidence = Evidence(None)
    drain = PostgresOfflineExecutionDrain(sessions, evidence)
    with pytest.raises(ResourceAdmissionError, match="offline_process_still_running"):
        drain.close_restored_reservations()
    with pytest.raises(ResourceAdmissionError, match="internal_io_busy"):
        maintenance.prepare(ticket)
    evidence.empty = True
    assert drain.close_restored_reservations().maintenance_executions == 1
    assert drain.close_restored_reservations().maintenance_executions == 0
    assert maintenance.prepare(ticket).state == ExecutionState.CLOSED
    with sessions() as s:
        assert s.scalars(text("SELECT scope FROM account.dispatch_pending")).all() == ["TRANSFER"]


def test_admission_time_is_local_to_the_outer_transaction(policy: PolicyHarness) -> None:
    from autplay.adapters.postgresql.resource_limits import (
        admission_acquired_at,
        lock_resource_admission,
    )

    with policy.sessions() as session:
        with session.begin():
            with session.begin_nested() as savepoint:
                lock_resource_admission(session)
                assert admission_acquired_at(session) is None
                savepoint.rollback()
            assert admission_acquired_at(session) is None
            lock_resource_admission(session)
            first = admission_acquired_at(session)
            assert first is not None
            lock_resource_admission(session)
            assert admission_acquired_at(session) == first
        with session.begin():
            assert admission_acquired_at(session) is None


def test_rollout_stages_drain_and_live_direct_writer(policy: PolicyHarness, tmp_path: Path) -> None:
    h = policy.admissions
    owner = h.actor()
    settings = ApiSettings(
        database_url=SecretStr(h.engine.url.render_as_string(hide_password=False)),
        auth_signing_secret=SecretStr("synthetic-upload-signing-secret-at-least-32"),
        public_access_source_hmac_secret=SecretStr("synthetic-upload-source-secret-at-least-32"),
        vault_root=tmp_path,
        vault_low_disk_bytes=0,
        direct_vault_upload_enabled=True,
    )
    direct = build_vault_http_service(settings, h.engine)
    target = h.upload(owner)
    with h.sessions() as session:
        require_unmeasured_vault(session)
    configure(policy)
    with pytest.raises(ResourceAdmissionError, match="capability_missing"):
        direct.append(
            owner,
            target,
            offset=0,
            chunk_index=0,
            payload=b"a" * 100,
            payload_sha256=hashlib.sha256(b"a" * 100).hexdigest(),
        )
    with pytest.raises(ResourceAdmissionError, match="capability_missing"):
        direct.complete(owner, target)
    with pytest.raises(ResourceAdmissionError, match="capability_missing"):
        direct.create(
            owner,
            recording_id=h.recording(owner),
            expected_size=100,
            declared_sha256=None,
            idempotency_key=str(uuid4()),
        )
    assert not list((tmp_path / "staging").glob("*"))
    key = JobKey("vault.ingest", 1)
    ingest = _add(h, owner.user_id, 2, key=key)
    with h.sessions.begin() as s, pytest.raises(ResourceAdmissionError, match="capability_missing"):
        PostgresJobRepository(s, direct_vault=True).claim(
            worker_id="compat", supported=(key,), lease_interval=timedelta(minutes=1), limit=1
        )
    with h.sessions() as s:
        assert s.get_one(JobRow, ingest).attempt_count == 0

    groups = SimulatedGroups()
    watch = Watchdog(h.sessions, groups)
    meta = JobKey("music.metadata.enrich", 1)
    try:
        assert watch.tick() == "B"
        with h.sessions.begin() as s:
            rollout(s, "enrichment", False)
        with h.sessions.begin() as s, pytest.raises(ValueError, match="dynamic transfer"):
            rollout(s, "extra_internet", True)
        metadata = _add(h, owner.user_id, 4, key=meta)
        assert not _claim(h, keys=(meta,))
        # A previous software version must not receive new assignments during handover.
        with h.sessions.begin() as s:
            v = read_control(s)
            assert v is not None
            previous = v.row.snapshot
            v.row.snapshot = {**previous, "version": "qa-previous"}
        assert not _claim(h, keys=(key,))
        with h.sessions.begin() as s:
            v = read_control(s)
            assert v is not None
            v.row.snapshot = previous
        with h.sessions.begin() as s:
            s.execute(
                text("UPDATE account.internal_io_policy SET workload_version=3,revision=revision+1")
            )
        request_dynamic(policy)
        assert watch.tick() == "C"
        bulk = _add(h, owner.user_id, 3)
        active = _claim(h)[0]
        assert active.fence.job_id == bulk
        manual = _add(h, h.actor().user_id, 2)
        assert not _claim(h)
        with h.sessions.begin() as s:
            rollout(s, "extra_internet", True)
        assert not _claim(h, keys=(meta,))
        with ThreadPoolExecutor(2) as pool:
            batches = list(pool.map(lambda _: _claim(h), range(2)))
        picked = [job for batch in batches for job in batch]
        assert [job.fence.job_id for job in picked] == [manual]
        with h.sessions.begin() as s:
            rollout(s, "extra_internet", False)
            rollout(s, "enrichment", True)
        enriched = _claim(h, keys=(meta,))[0]
        assert enriched.fence.job_id == metadata
        with h.sessions.begin() as s:
            rollout(s, "assignments", False)
        with h.sessions.begin() as s:
            for lease in (active, picked[0], enriched):
                assert PostgresJobRepository(s).complete(lease.fence) == "APPLIED"
        assert not _claim(h, keys=(key,))
        # Stopping job claims must leave admission and the measured ceilings intact.
        with h.sessions() as s:
            assert s.get_one(JobRow, ingest).attempt_count == 0
        playback = fence(h.service.acquire(owner, play()))
        assert h.service.release(owner, playback).usage.server == 0
        with h.sessions.begin() as s:
            choose(s, "B")
        assert watch.tick() == "B"
        assert not _claim(h, keys=(key,))
        with h.sessions.begin() as s:
            rollout(s, "assignments", True)
        assert _claim(h, keys=(key,))[0].fence.job_id == ingest
    finally:
        watch.close()


def test_collection_workers_share_one_background_slot_and_drain(policy: PolicyHarness) -> None:
    configure(policy)
    h = policy.admissions
    owner = h.actor().user_id
    keys = (
        COLLECTION_TRACK,
        PLAYLIST_TRACK,
        PLAYLIST_ARTIST,
        PLAYLIST_PLAN,
        FAVORITES_PLAN,
        FAVORITES_ARTIST,
        PRESERVE,
        POPULAR_RELEASE_JOB,
    )
    ids = {_add(h, owner, 2, key=key) for key in keys}
    watch = Watchdog(h.sessions, SimulatedGroups())
    try:
        assert watch.tick() == "B"
        with h.sessions.begin() as s:
            rollout(s, "assignments", False)
        assert not _claim(h, keys=keys, limit=len(keys))
        with h.sessions.begin() as s:
            assert job_counts(s)[3] == (0, len(keys))
            assert all(s.get_one(JobRow, identity).attempt_count == 0 for identity in ids)
            rollout(s, "assignments", True)
        (active,) = _claim(h, keys=(COLLECTION_TRACK,))
        assert not _claim(h, keys=keys[1:])
        with h.sessions.begin() as s:
            assert job_counts(s)[3] == (1, len(keys) - 1)
            rollout(s, "assignments", False)
        with h.sessions.begin() as s:
            assert PostgresJobRepository(s).complete(active.fence) == "APPLIED"
        assert not _claim(h, keys=keys)
    finally:
        watch.close()

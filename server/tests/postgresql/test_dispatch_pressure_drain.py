"""An admitted second operation may drain without reopening lower priority work."""

from collections.abc import Iterator
from contextlib import contextmanager
from threading import get_ident
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.dispatch_control import publish
from autplay.adapters.postgresql.dispatch_limits import job_counts, read_control
from autplay.adapters.postgresql.ingest_execution import PostgresIngestExecutionRepository
from autplay.adapters.postgresql.internal_io import internal_io_usage
from autplay.adapters.postgresql.models.resource_admission import DispatchPendingRow
from autplay.adapters.postgresql.provider_maintenance import PostgresProviderMaintenanceRepository
from autplay.application.track_metadata import METADATA_JOB, TrackMetadataService
from autplay.domain.dispatch import COOLDOWN_SECONDS, INTERVAL_SECONDS, STALE_SECONDS, Pressure
from autplay.domain.resource_admission import (
    ActivationFence,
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
from autplay.runtime.dispatch_host import Watchdog
from sqlalchemy import event, select

from .test_dispatch_control import SimulatedGroups, configure, request_dynamic
from .test_dispatch_runtime import _claim
from .test_ingest_execution import ticket_for
from .test_internal_io import inventory_ticket
from .test_resource_admission_runtime import fence
from .test_resource_policy import PolicyHarness
from .test_resource_policy import policy as policy
from .test_vault_ingest_fence import IngestFixture
from .test_vault_ingest_fence import ingest as ingest


@contextmanager
def _dynamic(policy: PolicyHarness, level: int) -> Iterator[Watchdog]:
    configure(policy)
    watch = Watchdog(policy.sessions, SimulatedGroups())
    try:
        assert watch.tick() == "B"
        request_dynamic(policy)
        assert watch.tick() == "C"
        # Seed the pressure history before either grant. Keep the actual writer,
        # selected profile, host confirmation and measured budget throughout.
        with policy.sessions.begin() as s:
            view = read_control(s, exclusive=True)
            assert view and view.live and view.limits.mode == "C"
            previous = view.now - INTERVAL_SECONDS - 1
            view.row.snapshot = {
                **view.row.snapshot,
                "changed": view.now - 4 * COOLDOWN_SECONDS,
                "adjusted": view.now - COOLDOWN_SECONDS - 1,
                "sample": previous,
                "evaluated": previous,
                "deadline": previous + STALE_SECONDS,
                "level": level,
                "stable": 0,
                "reason": "overload",
            }
        yield watch
    finally:
        watch.close()


def _overload(policy: PolicyHarness, pending: str | None = None) -> None:
    with policy.sessions.begin() as s:
        view = read_control(s)
        assert view and view.live and view.limits.mode == "C"
        assert s.scalars(select(DispatchPendingRow.scope)).all() == ([pending] if pending else [])
        assert publish(s, view.row.serial, Pressure(view.now, 20, 20, 0, 10, 5, 200, 100, 1))


def _check_drain(policy: PolicyHarness, watch: Watchdog, level: int, operation: UUID) -> None:
    h = policy.admissions
    owner = h.actor()
    h.recording(owner)
    assert TrackMetadataService(h.sessions).enqueue_missing(owner.user_id) == 1
    _overload(policy)
    assert watch.tick() == "C"
    with h.sessions() as s:
        first = read_control(s)
        assert first and first.state.level == level - 1 and first.state.reason == "pressure"
        assert (first.limits.internal if level == 4 else first.limits.transfer) == 1
        assert first.limits.jobs[3] == 0 and job_counts(s)[4] == (0, 1)
    assert not _claim(h, keys=(METADATA_JOB,))
    # A second overload during cooldown must not open the queue via static fallback.
    _overload(policy)
    assert watch.tick() == "C"
    assert not _claim(h, keys=(METADATA_JOB,))
    with h.sessions() as s:
        current = read_control(s)
        assert current and current.limits.jobs == first.limits.jobs
        assert current.limits.internal == first.limits.internal
        assert current.limits.transfer == first.limits.transfer

    # A pending record of the other resource can even share this operation UUID.
    scope = "TRANSFER" if level == 4 else "provider_maintenance"
    with h.sessions.begin() as s:
        s.add(
            DispatchPendingRow(
                scope=scope,
                operation_id=operation,
                activation_id=uuid4(),
                generation=int(scope == "TRANSFER"),
            )
        )
    _overload(policy, scope)
    assert watch.tick() == "C"
    with h.sessions() as s:
        current = read_control(s)
        assert current and current.limits.jobs == first.limits.jobs
        assert s.get(DispatchPendingRow, (scope, operation)) is not None


def test_transfer_drain_respects_closed_job_classes(policy: PolicyHarness) -> None:
    h = policy.admissions
    actors = [h.actor(), h.actor()]
    requests = [
        ResourceRequest(uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), h.variant(a))
        for a in actors
    ]
    with _dynamic(policy, 1) as watch:
        grants = [fence(h.service.acquire(a, r)) for a, r in zip(actors, requests, strict=True)]
        for actor, grant in zip(actors, grants, strict=True):
            assert fence(h.service.renew(actor, grant)) == grant
        _check_drain(policy, watch, 1, grants[1].operation_id)
        for actor, grant in zip(actors, grants, strict=True):
            assert fence(h.service.renew(actor, grant)) == grant
            h.service.release(actor, grant)


def test_internal_drain_respects_closed_job_classes(
    policy: PolicyHarness, ingest: IngestFixture
) -> None:
    work = PostgresIngestExecutionRepository(ingest.sessions)
    maintenance = PostgresProviderMaintenanceRepository(policy.sessions)
    ticket, scanner = ticket_for(ingest), inventory_ticket()
    one, two = ProcessIdentity(122, b"w" * 32), ProcessIdentity(123, b"i" * 32)
    with _dynamic(policy, 4) as watch:
        work.prepare(ticket)
        assert work.start(ticket, one).state == ExecutionState.RUNNING
        maintenance.prepare(scanner)
        assert maintenance.start(scanner, two).state == ExecutionState.RUNNING
        _check_drain(policy, watch, 4, scanner.execution_id)
        with policy.sessions() as s:
            assert internal_io_usage(s) == 2
        maintenance.confirm(scanner, ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"m" * 32, 0, two))
        work.confirm(ticket, ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"j" * 32, 0, one))


@contextmanager
def _lose_confirmation(policy: PolicyHarness) -> Iterator[None]:
    # The first COMMIT is real. Interrupt the following DB call on this thread
    # only, leaving the independent writer and its checks untouched.
    caller = get_ident()
    committed = False

    def remember(*_args: object) -> None:
        nonlocal committed
        if get_ident() == caller:
            committed = True

    def interrupt(*_args: object) -> None:
        nonlocal committed
        if get_ident() == caller and committed:
            committed = False
            raise OSError("reservation committed without confirmation")

    engine = policy.admissions.engine
    event.listen(policy.sessions, "after_commit", remember)
    event.listen(engine, "before_cursor_execute", interrupt)
    try:
        with pytest.raises(OSError, match="reservation committed without confirmation"):
            yield
    finally:
        event.remove(engine, "before_cursor_execute", interrupt)
        event.remove(policy.sessions, "after_commit", remember)


def _require_fallback(policy: PolicyHarness, watch: Watchdog, scope: str) -> None:
    _overload(policy, scope)
    assert watch.tick() == "C"
    with policy.sessions() as s:
        lowered = read_control(s)
        assert lowered and lowered.state.reason == "pressure"
        assert (lowered.limits.transfer if scope == "TRANSFER" else lowered.limits.internal) == 1
    _overload(policy, scope)
    assert watch.tick() == "B"
    with policy.sessions() as s:
        current = read_control(s)
        assert current and current.limits.mode == "B" and current.state.reason == "unreconciled"


def test_pending_extra_transfer_cannot_be_treated_as_confirmed_drain(policy: PolicyHarness) -> None:
    h = policy.admissions
    a, b = h.actor(), h.actor()
    first = ResourceRequest(
        uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), h.variant(a)
    )
    target = h.variant(b)
    second = ResourceRequest(uuid4(), ResourceKind.TRANSFER, "DOWNLOAD_INTENT", uuid4(), target)
    with _dynamic(policy, 1) as watch:
        live = fence(h.service.acquire(a, first))
        with _lose_confirmation(policy):
            h.service.acquire(b, second)
        _require_fallback(policy, watch, "TRANSFER")
        with h.sessions() as s:
            row = s.get_one(DispatchPendingRow, ("TRANSFER", second.operation_id))
            pending = ActivationFence(row.operation_id, row.activation_id, row.generation)
        with pytest.raises(ResourceAdmissionError):
            h.service.open_io(b, pending, target)
        result = h.service.poll(b, second.operation_id)
        assert result.operation.state == AdmissionState.WAITING and result.operation.fence is None
        assert fence(h.service.renew(a, live)) == live


def test_pending_extra_internal_cannot_be_treated_as_confirmed_drain(
    policy: PolicyHarness, ingest: IngestFixture
) -> None:
    work = PostgresIngestExecutionRepository(ingest.sessions)
    maintenance = PostgresProviderMaintenanceRepository(policy.sessions)
    ticket, scanner = ticket_for(ingest), inventory_ticket()
    with _dynamic(policy, 4) as watch:
        work.prepare(ticket)
        with _lose_confirmation(policy):
            maintenance.prepare(scanner)
        _require_fallback(policy, watch, "provider_maintenance")
        with pytest.raises(ResourceAdmissionError, match="internal_io_busy"):
            maintenance.start(scanner, ProcessIdentity(123, b"i" * 32))
        with policy.sessions() as s:
            assert internal_io_usage(s) == 2
        proof = ProcessExitEvidence(ExitKind.NOT_STARTED, b"n" * 32)
        maintenance.confirm(scanner, proof)
        work.confirm(ticket, proof)


def test_running_p4_prevents_headroom_credit_during_drain(policy: PolicyHarness) -> None:
    h = policy.admissions
    owner = h.actor()
    h.recording(owner)
    with _dynamic(policy, 4) as watch:
        assert TrackMetadataService(h.sessions).enqueue_missing(owner.user_id) == 1
        assert len(_claim(h, keys=(METADATA_JOB,))) == 1
        _overload(policy)
        assert watch.tick() == "C"
        with h.sessions.begin() as s:
            lowered = read_control(s)
            assert lowered and lowered.limits.jobs[3] == 0 and job_counts(s)[4] == (1, 0)
            assert internal_io_usage(s) == 0
            good = Pressure(lowered.now, 20, 20, 0, 10, 5, 200, 100, 0)
            assert good.band(lowered.now) == "headroom"
            assert publish(s, lowered.row.serial, good)
        with h.sessions() as s:
            current = read_control(s)
            assert current and current.state.reason == "draining" and current.state.stable == 0
            assert current.limits.jobs[3] == 0 and job_counts(s)[4] == (1, 0)

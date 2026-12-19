"""A committed reservation is not a permission until the same writer advances again."""

from collections.abc import Iterator
from contextlib import contextmanager
from time import monotonic
from uuid import UUID, uuid4

from sqlalchemy import delete
from sqlalchemy.orm import Session, sessionmaker

from autplay.domain.dispatch_control import HOST_TTL, RETURN_MARGIN
from autplay.domain.resource_admission import ResourceAdmissionError

from .dispatch_limits import ExtraCheck, read_control
from .dispatch_witness import PROGRESS_WINDOW, progressed
from .models.resource_admission import DispatchPendingRow
from .resource_limits import lock_resource_admission

_INTERNAL_CHECK = "autplay.internal_dispatch_check"


def record_internal_check(session: Session, check: ExtraCheck) -> None:
    session.info[_INTERNAL_CHECK] = check


def lock_after_commit(session: Session, check: ExtraCheck, *, internal: bool) -> bool:
    """Observe *after* COMMIT and outside admission. Return with admission held even on loss."""
    if check.transaction.is_active or session.in_transaction():
        raise ResourceAdmissionError("resource_activation_stale")
    sequence = progressed(session, *check.writer)
    completed = monotonic()
    lock_resource_admission(session)
    if sequence is None or sequence <= check.sequence or monotonic() - completed >= PROGRESS_WINDOW:
        return False
    current = read_control(session)
    if current is None or current.limits.mode != "C" or current.sequence is None:
        return False
    state = current.state
    return (
        current.row.serial == check.serial
        and current.budget == check.budget
        and state.deadline == check.deadline
        and current.now < min(check.deadline - RETURN_MARGIN, state.checked + HOST_TTL)
        and (state.writer_pid, state.writer_channel) == check.writer
        and (current.limits.internal if internal else current.limits.transfer) > 1
        and current.sequence >= sequence
        and (monotonic() - completed < PROGRESS_WINDOW or current.sequence >= sequence + 2)
    )


def require_confirmed(session: Session, scope: str, execution_id: UUID) -> None:
    if session.get(DispatchPendingRow, (scope, execution_id), populate_existing=True) is not None:
        raise ResourceAdmissionError("internal_io_busy")


@contextmanager
def preparing(sessions: sessionmaker[Session], scope: str, execution_id: UUID) -> Iterator[Session]:
    """PREPARED still charges its slot. Only confirmation may authorize spawn/start."""
    token = uuid4()
    with sessions.begin() as session:
        yield session
        check = session.info.pop(_INTERNAL_CHECK, None)
        if not isinstance(check, ExtraCheck) or check.transaction is not session.get_transaction():
            # Includes idempotent prepare from another worker or a lost response.
            require_confirmed(session, scope, execution_id)
            return
        session.add(
            DispatchPendingRow(
                scope=scope, operation_id=execution_id, activation_id=token, generation=0
            )
        )
    with sessions() as confirmation:
        if not lock_after_commit(confirmation, check, internal=True):
            # Leave ownership and accounting intact for normal exit reconciliation.
            raise ResourceAdmissionError("internal_io_busy")
        pending = confirmation.get(DispatchPendingRow, (scope, execution_id))
        if pending is None or pending.activation_id != token:
            raise ResourceAdmissionError("internal_io_busy")
        confirmation.delete(pending)
        confirmation.commit()


@contextmanager
def closing(sessions: sessionmaker[Session], scope: str, execution_id: UUID) -> Iterator[Session]:
    """Only existing successful close paths may discard an abandoned preparation."""
    with sessions.begin() as session:
        yield session
        session.execute(
            delete(DispatchPendingRow).where(
                DispatchPendingRow.scope == scope, DispatchPendingRow.operation_id == execution_id
            )
        )

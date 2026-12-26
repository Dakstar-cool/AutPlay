"""One private state and owner-scoped request receipts. Never a training event."""

from uuid import UUID

from sqlalchemy import select
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import (
    DeviceSyncCursorRow,
    WaveAnswerReceiptRow,
    WaveAnswerRow,
)
from autplay.adapters.postgresql.wave_answer_authority import (
    WaveAnswerAccessDenied,
    require_wave_answer_access,
    require_wave_owner,
)
from autplay.domain.auth import Principal
from autplay.domain.wave_answer import (
    WaveAnswer,
    WaveAnswerState,
    WaveAnswerStatus,
    WaveAnswerTarget,
    decide_wave_answer,
)


def _state(row: WaveAnswerRow | None) -> WaveAnswerState | None:
    if row is None:
        return None
    return WaveAnswerState(
        row.revision,
        WaveAnswer(
            str(row.event_id),
            str(row.recording_id),
            row.theme,
            row.revision - 1,
            row.choice,
            row.answered_at_ms,
            row.shown_at_ms,
            row.algorithm_version,
            row.position,
        ),
    )


def _current(
    session: Session, actor: Principal, request: WaveAnswer | WaveAnswerTarget
) -> WaveAnswerRow | None:
    recording = UUID(request.recording_id)
    # Acquires the same transaction-scoped owner lock as music reset and sync.
    # This serializes even absent rows and a reused event across different themes.
    require_wave_answer_access(session, actor, recording)
    return session.get(WaveAnswerRow, (actor.user_id, recording, request.theme))


class WaveAnswers:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    def read(self, actor: Principal, target: WaveAnswerTarget) -> WaveAnswerState | None:
        with self.sessions.begin() as session:
            return _state(_current(session, actor, target))

    def page(self, actor: Principal, offset: int) -> tuple[list[WaveAnswerState], int | None]:
        """Bound each lock set. A later pass picks up concurrent inserts before the offset."""
        with self.sessions.begin() as session:
            require_wave_owner(session, actor)
            keys = session.execute(
                select(WaveAnswerRow.recording_id, WaveAnswerRow.theme)
                .where(WaveAnswerRow.user_id == actor.user_id)
                .order_by(WaveAnswerRow.recording_id, WaveAnswerRow.theme)
                .offset(offset)
                .limit(9)
            ).all()
            states = []
            for recording, theme in keys[:8]:
                try:
                    row = _current(session, actor, WaveAnswerTarget(str(recording), theme))
                except WaveAnswerAccessDenied:
                    continue
                state = _state(row)
                if state is not None:
                    states.append(state)
            require_wave_owner(session, actor)
            return states, offset + 8 if len(keys) > 8 else None

    def write(
        self, actor: Principal, request: WaveAnswer, journal_epoch: UUID
    ) -> tuple[WaveAnswerStatus, WaveAnswerState | None]:
        with self.sessions.begin() as session:
            # Reset and sync both acquire the cursor before the owner's publish lock.
            # Keep its shared lock through commit, including replay and conflict replies.
            cursor_epoch = session.scalar(
                select(DeviceSyncCursorRow.journal_epoch)
                .where(
                    DeviceSyncCursorRow.device_id == actor.device_id,
                    DeviceSyncCursorRow.user_id == actor.user_id,
                )
                .with_for_update(read=True)
            )
            row = _current(session, actor, request)
            # A delayed write can authenticate after reset + acknowledgement in the same
            # session. The live cursor, not the reset ID, identifies its current journal.
            if cursor_epoch is None or cursor_epoch != journal_epoch:
                raise WaveAnswerAccessDenied()
            event = UUID(request.event_id)
            receipt = session.get(WaveAnswerReceiptRow, (actor.user_id, event))
            status, state = decide_wave_answer(
                request,
                current=_state(row),
                accepted_digest=None if receipt is None else receipt.digest,
            )
            if status is WaveAnswerStatus.APPLIED and state is not None:
                if row is None:
                    row = WaveAnswerRow(
                        user_id=actor.user_id,
                        recording_id=UUID(request.recording_id),
                        theme=request.theme,
                    )
                    session.add(row)
                row.revision = state.revision
                row.event_id = event
                row.choice = request.choice
                row.answered_at_ms = request.answered_at_ms
                row.shown_at_ms = request.shown_at_ms
                row.algorithm_version = request.algorithm_version
                row.position = request.position
                session.add(
                    WaveAnswerReceiptRow(
                        user_id=actor.user_id, event_id=event, digest=request.receipt()
                    )
                )
            return status, state

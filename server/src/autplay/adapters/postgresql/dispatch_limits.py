"""Short reads inside existing Sona transactions. No local or replica allowance."""

import json
from dataclasses import dataclass
from datetime import datetime
from time import monotonic

from sqlalchemy import case, func, select, text
from sqlalchemy.orm import Session, SessionTransaction
from sqlalchemy.sql.elements import ColumnElement

from autplay.domain.dispatch_control import HOST_TTL, RETURN_MARGIN, VERSION, Control, Envelope
from autplay.domain.resource_admission import ResourceAdmissionError

from .dispatch_witness import PROGRESS_WINDOW, progressed, sample
from .models.jobs import JobRow
from .models.resource_admission import DispatchControlRow, ResourceAdmissionRow
from .resource_limits import admission_acquired_at, holds_resource_admission_lock

JOB_TYPES = (
    "music.internet.acquire",
    "vault.ingest",
    "discovery.acquire",
    "music.metadata.enrich",
    "audio.standard_analysis",
    # All job families claimed by the bridge's playlist_worker share the P3 lane.
    "music.collection.track",
    "music.playlist.track",
    "music.playlist.artist",
    "music.playlist.plan",
    "music.favorites.plan",
    "music.favorites.artist",
    "music.preservation.original",
    "music.popular-release.track",
    "music.personal-release.track",
)

JOB_CLASS_SQL = """CASE
                 WHEN j.job_type='music.internet.acquire' AND j.priority=2 THEN 1
                 WHEN j.job_type='vault.ingest' AND j.priority=1 THEN 1
                 WHEN j.job_type='music.internet.acquire' AND j.priority=3 THEN 2
                 WHEN j.job_type='vault.ingest' AND j.priority=2 THEN 2
                 WHEN j.job_type='discovery.acquire' AND j.schema_version=1
                  AND j.priority IN (2,3) THEN j.priority-1
                 WHEN j.job_type='music.metadata.enrich' AND j.priority=0 THEN 3
                 WHEN j.job_type IN ('music.metadata.enrich','audio.standard_analysis') THEN 4
                 ELSE 3
               END"""


def admission_tier() -> ColumnElement[int]:
    row = ResourceAdmissionRow
    acquisition = (row.resource_type == "INTERNET_ACQUISITION") | (
        (row.resource_type == "DISCOVERY_ACQUISITION")
        & row.policy_id.is_(None)
        & (JobRow.schema_version == 1)
    )
    return case(
        (row.kind == "PLAYBACK", 0),
        (row.resource_type == "DOWNLOAD_INTENT", 1),
        ((row.resource_type == "UPLOAD_INTENT") & (row.authority_kind == "DEVICE_SESSION"), 2),
        (acquisition & (JobRow.priority == 2), 1),
        (acquisition & (JobRow.priority == 3), 2),
        else_=3,
    )


_BUDGET = text("""
SELECT (
SELECT concat_ws('/',q.revision,i.revision,i.identity_epoch,i.server_instance_id)
FROM account.resource_quota_policy q
JOIN account.internal_io_policy i USING (singleton_id)
JOIN account.server_instance s USING (server_instance_id,identity_epoch)
WHERE q.global_playbacks IS NOT NULL AND q.global_transfers IS NOT NULL
AND i.active_limit IS NOT NULL AND i.workload_version>=2
AND i.playback_ceiling >= q.playback_ceiling AND i.transfer_ceiling >= q.transfer_ceiling
), clock_timestamp()
""")


@dataclass(frozen=True)
class View:
    row: DispatchControlRow
    state: Control
    now: float
    budget: str
    sequence: int | None = None

    @property
    def live(self) -> bool:
        return self.sequence is not None

    @property
    def assigning(self) -> bool:
        return self.state.version == VERSION and self.state.assignments is True

    @property
    def second_internet(self) -> bool:
        # A second worker may serve a manual selection beside one bulk transfer.
        return (
            self.assigning
            and self.state.extra_internet is True
            and self.limits.mode == "C"
            and self.limits.transfer > 1
        )

    @property
    def limits(self) -> Envelope:
        caps = self.state.envelope(self.row.selected, self.now, self.budget)
        if caps.mode == "C" and not self.live:
            return Envelope(1, 1, (1, 0, 0, 0), "partial", "writer_missing")
        return caps


def read_control(session: Session, *, exclusive: bool = False) -> View | None:
    row = session.get(DispatchControlRow, 1, with_for_update=exclusive, populate_existing=True)
    if row is None:
        return None
    budget, now = session.execute(_BUDGET).one()
    if not isinstance(now, datetime):
        raise ResourceAdmissionError()
    state = Control(**row.snapshot)
    sequence = (
        sample(session, state.writer_pid, state.writer_channel) if state.applied == "C" else None
    )
    return View(row, state, now.timestamp(), str(budget or ""), sequence)


# No extra slot on an unupgraded database. The transaction-local marker
# arms only the deferred veto. It never replaces normal admission checks.
_ARM = text("""
SELECT pg_catalog.set_config('autplay.extra_grant', :proof, true)
WHERE pg_catalog.to_regclass('account.dispatch_pending') IS NOT NULL AND 6 = (
    SELECT count(*) FROM pg_catalog.pg_trigger
    WHERE tgname='dispatch_extra_commit' AND tgenabled IN ('O','A')
    AND tgdeferrable AND tginitdeferred
    AND tgrelid IN ('account.resource_admission'::regclass, 'vault.ingest_execution'::regclass,
        'vault.ingest_cleanup_execution'::regclass, 'vault.provider_maintenance'::regclass,
        'library.metadata_execution'::regclass, 'ml.training_execution'::regclass)
)
""")


@dataclass(frozen=True)
class ExtraCheck:
    transaction: SessionTransaction
    serial: int
    budget: str
    deadline: float
    writer: tuple[int, int]
    completed: float
    sequence: int


def prepare_extra(
    session: Session, *, internal: bool, demand: ColumnElement[bool]
) -> ExtraCheck | None:
    """Observe progress before taking admission. This read never reserves capacity."""
    if session.in_nested_transaction() or holds_resource_admission_lock(session):
        return None
    d = DispatchControlRow
    row = session.execute(
        select(d.serial, d.snapshot, func.clock_timestamp()).where(
            d.singleton_id == 1, d.selected == "C", demand
        )
    ).one_or_none()
    if row is None:
        return None
    serial, snapshot, now = row
    state = Control(**snapshot)
    caps = state.envelope("C", now.timestamp(), state.budget)
    if (caps.internal if internal else caps.transfer) <= 1:
        return None
    tx = session.get_transaction()
    writer = state.writer_pid, state.writer_channel
    if tx is None or (sequence := progressed(session, *writer)) is None:
        return None
    return ExtraCheck(tx, serial, state.budget, state.deadline, writer, monotonic(), sequence)


def allow_extra(session: Session, view: View, check: ExtraCheck | None) -> bool:
    """No sleeps under admission. Only a recent observation from this transaction counts."""
    serial = view.row.serial
    writer = view.state.writer_pid, view.state.writer_channel
    acquired = admission_acquired_at(session)
    if (
        check is None
        or check.transaction is not session.get_transaction()
        or acquired is None
        or not 0 <= acquired - check.completed < PROGRESS_WINDOW
        or check.serial != serial
        or check.budget != view.budget
        or check.deadline != view.state.deadline
        or check.writer != writer
        or view.limits.mode != "C"
    ):
        return False
    current = read_control(session)
    if not (
        current is not None
        and current.row.serial == serial
        and current.budget == view.budget
        and (current.state.writer_pid, current.state.writer_channel) == writer
        and current.state.deadline == view.state.deadline
        and current.limits.mode == "C"
        and current.sequence is not None
        and current.sequence >= check.sequence
        # If authorization took another observation window, require two
        # more rotations during the work. Never wait here.
        and (
            monotonic() - check.completed < PROGRESS_WINDOW
            or current.sequence >= check.sequence + 2
        )
    ):
        return False
    state = current.state
    proof = json.dumps(
        {
            "serial": serial,
            "pid": state.writer_pid,
            "channel": state.writer_channel,
            "until": min(state.deadline - RETURN_MARGIN, state.checked + HOST_TTL),
        },
        allow_nan=False,
    )
    armed = session.scalar(_ARM, {"proof": proof})
    return isinstance(armed, str) and armed == proof


def job_counts(session: Session) -> dict[int, tuple[int, int]]:
    rows = session.execute(
        text(f"""
        SELECT {JOB_CLASS_SQL} AS tier,
               count(*) FILTER (WHERE j.state='RUNNING'),
               count(*) FILTER (WHERE j.state<>'RUNNING' AND j.cancel_requested_at IS NULL)
        FROM jobs.job j WHERE j.job_type=ANY(:types)
        AND j.state IN ('RUNNING','QUEUED','RETRY_WAIT') GROUP BY 1
        """),
        {"types": list(JOB_TYPES)},
    )
    return {tier: (used, waiting) for tier, used, waiting in rows}


def background_allowed(session: Session, tier: int) -> bool:
    view = read_control(session)
    return view is None or (view.assigning and bool(view.limits.jobs[tier - 1]))

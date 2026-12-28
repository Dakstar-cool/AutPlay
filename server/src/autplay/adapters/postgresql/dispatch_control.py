"""Persist selection, decisions and readback separately. Never hold a lock over host I/O."""

from dataclasses import asdict, dataclass, replace
from datetime import UTC, datetime
from typing import Literal

from sqlalchemy import func, select, text
from sqlalchemy.orm import Session

from autplay.domain.dispatch import STATIC_PROFILE, Pressure
from autplay.domain.dispatch_control import HOST_TTL, PROFILE, RETURN_MARGIN, VERSION, Control
from autplay.domain.resource_admission import ResourceAdmissionError

from .dispatch_limits import (
    JOB_CLASS_SQL,
    JOB_TYPES,
    View,
    admission_tier,
    job_counts,
    read_control,
)
from .dispatch_witness import sample
from .internal_io import internal_io_policy, internal_io_usage
from .models.jobs import JobRow
from .models.resource_admission import (
    DispatchControlRow,
    DispatchPendingRow,
    ResourceAdmissionRow,
    ResourceQuotaPolicyRow,
)
from .resource_admission import SqlAlchemyResourceAdmissionRepository
from .resource_limits import lock_resource_admission


def _locked(session: Session) -> View:
    lock_resource_admission(session)
    view = read_control(session, exclusive=True)
    if view is None:
        raise ResourceAdmissionError("dispatch_not_configured")
    return view


def _snapshot(state: Control) -> dict[str, object]:
    snapshot = asdict(state)
    # Preserve the existing document when no rollout override is in use.
    for field in ("assignments", "enrichment", "extra_internet"):
        if snapshot[field] is getattr(Control(), field):
            snapshot.pop(field)
    if not state.writer_pid:
        snapshot.pop("writer_pid")
        snapshot.pop("writer_channel")
    return snapshot


def _save(view: View, state: Control, *, advance: bool = True) -> None:
    view.row.snapshot = _snapshot(state)
    if advance:
        view.row.serial += 1


def choose(session: Session, mode: str) -> None:
    """Trusted local operator only. A new deployment must verify B first."""
    if mode not in ("B", "C"):
        raise ValueError("invalid mode")
    lock_resource_admission(session)
    view = read_control(session, exclusive=True)
    if view is None:
        if mode != "B":
            raise ValueError("enroll B first")
        now = session.scalar(select(func.clock_timestamp()))
        assert isinstance(now, datetime)
        session.add(
            DispatchControlRow(
                singleton_id=1,
                selected="B",
                serial=1,
                snapshot=_snapshot(Control(changed=now.timestamp())),
            )
        )
        return
    if mode == view.row.selected:
        return
    if mode == "C" and (view.limits.mode != "B" or not view.budget):
        raise ValueError("verified B and measured budgets required")
    view.row.selected = mode
    reason = "operator_static" if mode == "B" else "warming"
    _save(view, replace(view.state.stop(view.now, reason), budget=view.budget, changed=view.now))


def rollout(session: Session, feature: str, enabled: bool) -> None:
    """Apply one operator choice under the same row lock as job claims."""
    if feature not in ("assignments", "extra_internet", "enrichment") or type(enabled) is not bool:
        raise ValueError("invalid rollout option")
    view = _locked(session)
    if enabled and view.state.version != VERSION:
        raise ValueError("incompatible dispatch policy")
    if enabled and feature == "extra_internet":
        quota = session.get_one(ResourceQuotaPolicyRow, 1, populate_existing=True)
        if (
            not view.assigning
            or view.limits.mode != "C"
            or view.limits.transfer < 2
            or (quota.global_transfers or 0) < 2
            or internal_io_policy(session).workload_version < 3
        ):
            raise ValueError("verified dynamic transfer budget v3 required")
    if (
        enabled
        and feature == "enrichment"
        and (
            not view.assigning
            or view.limits.mode == "partial"
            or internal_io_policy(session).workload_version < 2
        )
    ):
        raise ValueError("verified metadata budget required")
    state = view.state
    if feature == "assignments":
        state = replace(state, assignments=enabled, extra_internet=enabled and state.extra_internet)
    elif feature == "extra_internet":
        state = replace(state, extra_internet=enabled)
    else:
        state = replace(state, enrichment=enabled)
    if state != view.state:
        _save(view, state)


def _charges(session: Session, now: float) -> tuple[int, int, int, int]:
    row = ResourceAdmissionRow
    at = datetime.fromtimestamp(now, UTC)
    charged = SqlAlchemyResourceAdmissionRepository.charged(at)
    waiting = SqlAlchemyResourceAdmissionRepository.waiting(at)
    counts = session.execute(
        select(
            func.count().filter(charged, row.kind == "PLAYBACK"),
            func.count().filter(waiting, row.kind == "PLAYBACK"),
            func.count().filter(charged, row.kind == "TRANSFER"),
            func.count().filter(waiting, row.kind == "TRANSFER"),
        ).select_from(row)
    ).one()
    return counts[0], counts[1], counts[2], counts[3]


def _occupancy(session: Session, view: View) -> Literal["invalid", "draining", "ready"]:
    if not view.budget:
        return "invalid"
    quota = session.get_one(ResourceQuotaPolicyRow, 1, populate_existing=True)
    p, _, t, _ = _charges(session, view.now)
    active = internal_io_usage(session)
    io = internal_io_policy(session)
    uncertain = session.scalar(
        text("""
        SELECT EXISTS (SELECT FROM jobs.job WHERE job_type=ANY(:types)
        AND state='RUNNING' AND (lease_deadline IS NULL OR lease_deadline<=clock_timestamp()))
        OR EXISTS (SELECT FROM account.resource_io_execution e
          JOIN account.resource_admission a USING (operation_id)
          WHERE e.closed_at IS NULL AND (a.state<>'ACTIVE' OR a.lease_until<=clock_timestamp()))
        """),
        {"types": list(JOB_TYPES)},
    )
    limits = view.limits
    jobs = job_counts(session)
    # Compare committed work with the verified ceiling first. A lower admission
    # limit is not evidence that an existing C grant lost its authority.
    ceiling = 2 if limits.mode == "C" else 1
    if (
        uncertain
        or p > (quota.global_playbacks or 0)
        or t > min(ceiling, quota.global_transfers or 0)
        or active > min(ceiling, io.active_limit or 0)
        or any(n > 1 for n, _ in jobs.values())
    ):
        return "invalid"
    if limits.mode == "C" and (
        t > limits.transfer
        or active > limits.internal
        or any(n > limits.jobs[tier - 1] for tier, (n, _) in jobs.items())
    ):
        # A committed reservation still awaiting its second writer check is
        # charged, but cannot prove a previously confirmed extra grant.
        pending = DispatchPendingRow
        if t > limits.transfer and session.scalar(
            select(pending.operation_id).where(pending.scope == "TRANSFER").limit(1)
        ):
            return "invalid"
        if active > limits.internal and session.scalar(
            select(pending.operation_id).where(pending.scope != "TRANSFER").limit(1)
        ):
            return "invalid"
        return "draining"
    return "ready"


def publish(session: Session, serial: int, sample: Pressure | None) -> bool:
    view = _locked(session)
    if view.row.selected != "C" or view.row.serial != serial:
        return False
    state = view.state.target("C", view.now, view.budget)
    if view.state.applied == "C" and not view.live:
        result = state.stop(view.now, "writer_missing")
    elif sample is None:
        result = state.stop(view.now, "metrics_unavailable")
    else:
        occupancy = _occupancy(session, view)
        result = state.evaluate(
            sample, view.now, reconciled=occupancy != "invalid", draining=occupancy == "draining"
        )
    _save(view, result)
    return True


@dataclass(frozen=True)
class Plan:
    serial: int
    mode: str
    deadline: float


def plan(session: Session, *, reset_reason: str | None = None) -> Plan:
    view = _locked(session)
    state = view.state.target(view.row.selected, view.now, view.budget)
    if reset_reason and view.row.selected == "C":
        reason = "expired" if state.reason == "expired" else reset_reason
        state = state.stop(view.now, reason)
    if state != view.state:
        _save(view, state)
    return Plan(view.row.serial, state.requested, state.deadline)


def confirm(
    session: Session,
    proposal: Plan,
    services: dict[str, str],
    *,
    success: bool,
    writer: tuple[int, int] = (0, 0),
) -> bool:
    view = _locked(session)
    state = view.state.target(view.row.selected, view.now, view.budget)
    if (
        proposal.serial != view.row.serial
        or proposal.mode != state.requested
        or proposal.deadline != state.deadline
    ):
        return False
    if success and proposal.mode == "C":
        if sample(session, *writer) is None:
            return False
        if view.state.applied == "C" and (
            not view.live or writer != (view.state.writer_pid, view.state.writer_channel)
        ):
            return False
    else:
        writer = (0, 0)
    applied = proposal.mode if success else "partial"
    if not success:
        failed = ",".join(sorted(k for k, v in services.items() if v != "ok"))
        state = replace(state.stop(view.now, "quota_failed"), last_failure=failed)
    changed = state.applied != applied
    _save(
        view,
        replace(
            state,
            applied=applied,
            writer_pid=writer[0],
            writer_channel=writer[1],
            checked=view.now,
            services=services,
            changed=view.now if changed else state.changed,
        ),
        advance=changed or not success,
    )
    return True


def _worker_blocks(session: Session, view: View) -> dict[str, str]:
    # The claim gate also serializes work of the same type across tiers.
    # Only attribute a whole queue to a worker when every pending job uses it.
    rows = session.execute(
        text(f"""
        SELECT {JOB_CLASS_SQL} AS tier, min(j.job_type)
        FROM jobs.job j
        WHERE j.job_type=ANY(:types) AND j.state IN ('QUEUED','RETRY_WAIT')
          AND j.cancel_requested_at IS NULL
        GROUP BY 1
        HAVING min(j.job_type)=max(j.job_type) AND max(j.scheduled_at)<=now()
           AND min(j.job_type) IN (
               SELECT active.job_type FROM jobs.job active
               WHERE active.state='RUNNING' AND active.job_type=ANY(:types)
           )
        """),
        {"types": list(JOB_TYPES)},
    )
    return {
        f"P{tier}": f"worker:{kind}"
        for tier, kind in rows
        if not (tier == 1 and kind == "music.internet.acquire" and view.second_internet)
    }


def dashboard(session: Session) -> dict[str, object] | None:
    view = read_control(session)
    if view is None:
        return None
    caps = view.limits
    state = view.state
    p, pw, t, tw = _charges(session, view.now)
    jobs = job_counts(session)
    blockers = (
        _worker_blocks(session, view)
        if any(used for used, _ in jobs.values()) and any(queued for _, queued in jobs.values())
        else {}
    )
    quota = session.get_one(ResourceQuotaPolicyRow, 1)
    transfers = min(caps.transfer, quota.global_transfers or 0)
    try:
        internal = min(caps.internal, internal_io_policy(session).active_limit or 0)
    except ResourceAdmissionError:
        internal = 0
    used_io = internal_io_usage(session)
    at = datetime.fromtimestamp(view.now, UTC)
    row = ResourceAdmissionRow
    tier = admission_tier()
    classes = {
        index: (used, queued)
        for index, used, queued in session.execute(
            select(
                tier,
                func.count().filter(SqlAlchemyResourceAdmissionRepository.charged(at)),
                func.count().filter(SqlAlchemyResourceAdmissionRepository.waiting(at)),
            )
            .select_from(row)
            .outerjoin(JobRow, JobRow.job_id == row.job_id)
            .where(row.kind == "TRANSFER")
            .group_by(tier)
        )
    }
    services = {}
    for name, spec in PROFILE.items():
        result = (state.services or {}).get(name)
        if result is None:
            services[name] = "—"
            continue
        cpu = (
            "max" if name == "stream" and state.applied == "C" else f"{int(spec.quota) / 100000:g}"
        )
        services[name] = (
            f"{cpu} CPU · {spec.memory_mib} MiB · {spec.pids} PID · ok"
            if result == "ok" and state.confirmed(view.now) and (state.applied != "C" or view.live)
            else ("unconfirmed" if result == "ok" else result)
        )

    def line(
        name: str, limit: int, used: int, waiting: int | None, *, shared: bool = False
    ) -> tuple[str, int, int, int | str, str]:
        cause = "—"
        if name in {"P1", "P2", "P3", "P4"} and not view.assigning:
            cause = "assignments_off"
            limit = 0
        elif limit == 0:
            cause = caps.reason
        elif shared and t >= transfers:
            cause = "transfer"
        elif used >= limit:
            cause = name
        elif waiting:
            cause = blockers.get(name, "queue")
        return name, limit, used, waiting if waiting is not None else "—", cause

    # The browser must stop showing confirmed readings as soon as the host proof
    # expires, or earlier when the coordinator has reached its return margin.
    ttl = float(HOST_TTL)
    if state.confirmed(view.now):
        ttl = min(ttl, state.checked + HOST_TTL - view.now)
    if caps.mode == "C":
        ttl = min(ttl, state.deadline - RETURN_MARGIN - view.now)
    return dict(
        ttl_ms=max(0, int(ttl * 1000)),
        observed=at.isoformat(timespec="seconds"),
        host_confirmed=state.confirmed(view.now) and (state.applied != "C" or view.live),
        selected=view.row.selected,
        actual=caps.mode if view.budget else "unverified",
        reason=caps.reason,
        profile=STATIC_PROFILE.version,
        version=VERSION,
        changed=datetime.fromtimestamp(state.changed, UTC).isoformat(timespec="seconds"),
        age=int(view.now - state.sample) if 0 < state.sample <= view.now else None,
        services=services,
        failure=state.last_failure,
        rows=[
            line("P0", quota.global_playbacks or 0, p, pw),
            *(line(f"P{i}", cap, *jobs.get(i, (0, 0))) for i, cap in enumerate(caps.jobs, 1)),
            line("transfer", transfers, t, tw),
            *(
                line(
                    f"P{i} · transfer",
                    transfers if caps.jobs[i - 1] else 0,
                    *classes.get(i, (0, 0)),
                    shared=True,
                )
                for i in range(1, 4)
            ),
            line("internal", internal, used_io, None),
        ],
    )

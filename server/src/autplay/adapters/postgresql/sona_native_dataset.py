"""Bounded counts-only native dataset audit; no owner payload leaves the process."""

from __future__ import annotations

from collections import Counter
from datetime import datetime
from uuid import UUID

from sqlalchemy import ColumnElement, func, select, text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models.sona_native_capture import SonaNativeCaptureRow
from autplay.application.sona_native_dataset import (
    MAX_BATCH_BYTES,
    MAX_CAPTURES,
    R15_BASELINES,
    CaptureRejected,
    NativeCapture,
    NativeCaptureRow,
    NativeDatasetRejected,
    build_native_training_cases,
    decode_native_capture,
    validate_history_start,
)
from autplay.application.training_consent import TrainingConsentService
from autplay.domain.recommendations import JsonValue
from autplay.domain.sona_training import SONA_MAX_LABEL_DELAY_MS
from autplay.domain.training_consent import TrainingConsentHistory


def _r15_inventory(
    captures: list[NativeCapture], *, validation_end_ms: int, inspected_ms: int
) -> dict[str, int]:
    # A closed window alone does not establish an attributed outcome or dataset approval.
    counts: Counter[tuple[str, str]] = Counter()
    closed: Counter[tuple[str, str]] = Counter()
    for capture in captures:
        cpu = capture.document["request"]["pipeline"]["version"]
        pair = (cpu, capture.baseline.policy_version)
        if pair not in R15_BASELINES:
            continue
        counts[pair] += 1
        served_ms = int(capture.row.created_at.timestamp() * 1000)
        if validation_end_ms <= served_ms < inspected_ms - SONA_MAX_LABEL_DELAY_MS:
            closed[pair] += 1
    # Preserve the original CPU 5 / snapshot 6 field for existing reports.
    report = {"closed_test_windows": closed["5", "6"]}
    for cpu, policy in R15_BASELINES:
        prefix = f"cpu{cpu}_snapshot{policy}"
        report[f"{prefix}_count"] = counts[cpu, policy]
        report[f"{prefix}_closed_test_windows"] = closed[cpu, policy]
    return report


def audit_native_dataset(
    session: Session,
    *,
    consent: TrainingConsentService,
    history: TrainingConsentHistory,
    train_end_ms: int,
    validation_end_ms: int,
    excluded_event_ids: frozenset[UUID] = frozenset(),
    history_start: datetime | None = None,
) -> dict[str, JsonValue]:
    """Caller supplies a repeatable read, read-only transaction and proven ledger."""
    if (
        session.scalar(text("SHOW transaction_read_only")) != "on"
        or session.scalar(text("SHOW transaction_isolation")) != "repeatable read"
    ):
        raise NativeDatasetRejected("READ_ONLY_SNAPSHOT_REQUIRED")
    now = session.scalar(text("SELECT transaction_timestamp()"))
    if not isinstance(now, datetime):
        raise NativeDatasetRejected("DATABASE_CLOCK_UNAVAILABLE")
    row = SonaNativeCaptureRow
    bounds: tuple[ColumnElement[bool], ...] = ()
    if history_start is not None:
        validate_history_start(history_start, now)
        if not int(history_start.timestamp() * 1000) < train_end_ms < validation_end_ms:
            raise NativeDatasetRejected("INVALID_SPLIT_BOUNDARIES")
        # Apply the same lower bound before counting, consent checks and payload reads.
        bounds = (row.created_at >= history_start, row.created_at <= now, row.retained_until > now)
    count, size = session.execute(
        select(func.count(), func.coalesce(func.sum(func.octet_length(row.payload)), 0)).where(
            *bounds
        )
    ).one()
    if count > MAX_CAPTURES or size > MAX_BATCH_BYTES:
        raise NativeDatasetRejected("BATCH_LIMIT")
    # Inspect owners/revisions before loading any retained owner-bearing payload.
    metadata = session.execute(
        select(row.request_id, row.user_id, row.consent_revision)
        .where(*bounds)
        .order_by(row.created_at, row.request_id)
    ).all()
    revisions = {
        owner: consent.inspect_grant(session, owner, history)
        for owner in {m.user_id for m in metadata}
    }
    approved_ids = [m.request_id for m in metadata if revisions[m.user_id] == m.consent_revision]
    rejected: Counter[str] = Counter()
    diagnostics: Counter[str] = Counter()
    if len(approved_ids) != len(metadata):
        rejected["CURRENT_CONSENT_UNPROVEN"] += len(metadata) - len(approved_ids)
    captures: list[NativeCapture] = []
    for value in session.scalars(
        select(row)
        .where(*bounds, row.request_id.in_(approved_ids))
        .order_by(row.created_at, row.request_id)
    ):
        revision = revisions[value.user_id]
        assert revision is not None
        try:
            captures.append(
                decode_native_capture(
                    NativeCaptureRow(
                        request_id=value.request_id,
                        owner_user_id=value.user_id,
                        consent_revision=value.consent_revision,
                        created_at=value.created_at,
                        retained_until=value.retained_until,
                        payload=value.payload,
                        payload_sha256=value.payload_sha256.hex(),
                    ),
                    current_revision=revision,
                    now=now,
                    history_start=history_start,
                )
            )
        except CaptureRejected as error:
            rejected[str(error)] += 1
            diagnostics[error.diagnostic] += 1
    _, report = build_native_training_cases(
        captures,
        train_end_ms=train_end_ms,
        validation_end_ms=validation_end_ms,
        excluded_event_ids=excluded_event_ids,
    )
    report["stored_capture_count"] = count
    report["stored_capture_bytes"] = size
    report["capture_decode_rejections"] = dict(sorted(rejected.items()))
    report["capture_decode_diagnostics"] = dict(sorted(diagnostics.items()))
    report["inspected_at_utc"] = now.isoformat()
    report["owner_payload_exported"] = False
    if history_start is not None:
        report["scope_verified"] = len(captures)
        report.update(
            _r15_inventory(
                captures,
                validation_end_ms=validation_end_ms,
                inspected_ms=int(now.timestamp() * 1000),
            )
        )
        report["model_comparison_started"] = False
    return report

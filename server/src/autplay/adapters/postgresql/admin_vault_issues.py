"""Bounded diagnostic groups; upload errors remain scoped to the acting account."""

from __future__ import annotations

from collections import defaultdict

from sqlalchemy import and_, case, func, literal, or_, select, tuple_, union_all
from sqlalchemy.orm import Session
from sqlalchemy.sql import Subquery

from autplay.adapters.postgresql.models.catalog import ArtistCreditRow, RecordingRow
from autplay.adapters.postgresql.models.vault import (
    UploadSessionRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.domain.admin_vault import VAULT_ERROR_REASONS
from autplay.domain.admin_views import AdminVaultIssue, AdminVaultUploadCase
from autplay.domain.web_admin import WebActor


def vault_replica_findings() -> Subquery:
    # A physical observation can disagree with the streaming gate. Count it
    # once, including a committed local object whose index row is absent.
    obj, replica = VaultObjectRow, VaultReplicaRow
    tracked = and_(
        obj.commit_status == "COMMITTED",
        or_(
            replica.vault_replica_id.is_(None),
            and_(
                replica.storage_backend == "LOCAL_FILESYSTEM",
                replica.storage_key == func.encode(obj.sha256, "hex"),
                replica.replica_status.not_in(("QUARANTINED", "COPYING")),
            ),
        ),
    )
    status = case(
        (
            tracked,
            case(
                {
                    "vault.missing": "MISSING",
                    "vault.corrupt": "CORRUPT",
                    "vault.reindex_required": "REINDEX_REQUIRED",
                },
                value=obj.verification_error,
                else_=replica.replica_status,
            ),
        ),
        else_=replica.replica_status,
    ).label("effective_status")
    return (
        select(status, func.greatest(obj.updated_at, replica.updated_at).label("observed_at"))
        .select_from(obj)
        .outerjoin(replica, replica.vault_object_id == obj.vault_object_id)
        .subquery()
    )


def vault_issue_groups(
    session: Session, actor: WebActor
) -> tuple[tuple[AdminVaultIssue, ...], bool]:
    upload_code = case(
        (UploadSessionRow.error_code.in_(tuple(VAULT_ERROR_REASONS)), UploadSessionRow.error_code),
        else_="vault_error_unknown",
    )
    object_code = case(
        (
            VaultObjectRow.verification_error.in_(tuple(VAULT_ERROR_REASONS)),
            VaultObjectRow.verification_error,
        ),
        else_="vault_error_unknown",
    )
    findings = vault_replica_findings()
    status = findings.c.effective_status
    groups = union_all(
        select(
            literal("upload").label("scope"),
            UploadSessionRow.state.label("state"),
            upload_code.label("error_code"),
            func.count().label("issue_count"),
            func.max(UploadSessionRow.completed_at).label("last_occurred_at"),
        )
        .where(
            UploadSessionRow.user_id == actor.user_id,
            UploadSessionRow.state.in_(("FAILED", "QUARANTINED")),
        )
        .group_by(UploadSessionRow.state, upload_code),
        select(
            literal("object"),
            VaultObjectRow.commit_status,
            object_code,
            func.count(),
            func.max(VaultObjectRow.updated_at),
        )
        .where(VaultObjectRow.commit_status == "QUARANTINED")
        .group_by(
            VaultObjectRow.commit_status,
            object_code,
        ),
        select(
            literal("replica"),
            status,
            literal("vault_error_unknown"),
            func.count(),
            func.max(findings.c.observed_at),
        )
        .where(status.in_(("MISSING", "CORRUPT", "QUARANTINED", "REINDEX_REQUIRED")))
        .group_by(status),
    ).subquery()
    rows = session.execute(
        select(groups)
        .order_by(
            groups.c.last_occurred_at.desc().nulls_last(),
            groups.c.scope,
            groups.c.state,
            groups.c.error_code,
        )
        .limit(51)
    ).all()
    keys = [(row.state, row.error_code) for row in rows[:50] if row.scope == "upload"]
    uploads: dict[tuple[str, str], list[AdminVaultUploadCase]] = defaultdict(list)
    if keys:
        timestamp = func.coalesce(UploadSessionRow.completed_at, UploadSessionRow.updated_at)
        cases = (
            select(
                UploadSessionRow.upload_session_id,
                UploadSessionRow.target_recording_id,
                UploadSessionRow.state,
                upload_code.label("error_code"),
                timestamp.label("occurred_at"),
                func.row_number()
                .over(
                    partition_by=(UploadSessionRow.state, upload_code),
                    order_by=(timestamp.desc(), UploadSessionRow.upload_session_id.desc()),
                )
                .label("position"),
            )
            .where(
                UploadSessionRow.user_id == actor.user_id,
                tuple_(UploadSessionRow.state, upload_code).in_(keys),
            )
            .subquery()
        )
        for row in session.execute(
            select(cases, RecordingRow.title, ArtistCreditRow.display_name)
            .join(RecordingRow, RecordingRow.recording_id == cases.c.target_recording_id)
            .join(
                ArtistCreditRow, ArtistCreditRow.artist_credit_id == RecordingRow.artist_credit_id
            )
            .where(cases.c.position <= 5)
            .order_by(cases.c.position)
        ):
            uploads[row.state, row.error_code].append(
                AdminVaultUploadCase(
                    row.upload_session_id,
                    row.display_name,
                    row.title,
                    row.occurred_at,
                )
            )
    return tuple(
        AdminVaultIssue(
            row.scope,
            row.state,
            row.error_code,
            int(row.issue_count),
            row.last_occurred_at,
            tuple(uploads.get((row.state, row.error_code), ())) if row.scope == "upload" else (),
        )
        for row in rows[:50]
    ), len(rows) > 50

"""Owner-private archive projection and version-specific decisions."""

import hashlib
import json
import re
from typing import Any
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.application.preservation_copies import copy_report
from autplay.application.preservation_monitor import changes, source_status
from autplay.application.preservation_origin import attach_origins

Document = dict[str, Any]


def fingerprint(document: object) -> str:
    return hashlib.sha256(json.dumps(document, sort_keys=True).encode()).hexdigest()


def revision_for(row: Document) -> str:
    return fingerprint(
        [
            row.get(key)
            for key in (
                "event",
                "source",
                "artist",
                "title",
                "version",
                "edition_id",
                "release_id",
                "recording_id",
                "isrc",
                "year",
                "track_number",
                "tracklist",
                "fingerprint",
                "duration_ms",
                "grant_id",
                "sha256",
                "object_id",
                *(
                    ("provider", "provider_object_id")
                    if row.get("provider") or row.get("provider_object_id")
                    else ()
                ),
            )
        ]
    )


def review_version(
    session: Session, owner: UUID, event: str, decision: str, basis: str, revision: str
) -> bool:
    """A human decision never grants storage rights or bypasses byte verification."""
    basis = basis.strip()
    if (
        decision not in {"confirm", "reject", "remove"}
        or not 1 <= len(basis) <= 240
        or re.search(r"(?i)://|[/\\]|[\x00-\x1f]|bearer\s|(?:token|secret|password)\s*[:=]", basis)
    ):
        return False
    args = dict(owner=owner, event=event, revision=revision, decision=decision, basis=basis)
    updated = session.execute(
        text("""
        UPDATE discovery.preservation_version SET decision=:decision,basis=:basis,
            removed_at=CASE WHEN :decision='remove' THEN now() END
        WHERE owner=:owner AND event=:event AND revision=:revision AND removed_at IS NULL
          AND (decision,basis) IS DISTINCT FROM (:decision,:basis)
        RETURNING digest,document->>'grant_id' AS grant_id
    """),
        args,
    ).first()
    if not updated:
        return False
    if decision == "remove" and updated.digest:
        session.execute(
            text("""
            UPDATE discovery.preservation_version SET removed_at=now(),
                decision='remove',basis=:basis
            WHERE owner=:owner AND digest=:digest AND removed_at IS NULL
              AND (document->>'grant_id') IS NOT DISTINCT FROM CAST(:grant AS text)
        """),
            {**args, "digest": updated.digest, "grant": updated.grant_id},
        )
        session.execute(
            text("""
                DELETE FROM discovery.preservation_copy c
                WHERE owner=:owner AND digest=:digest AND proof='registry'
                AND NOT EXISTS (
                    SELECT FROM discovery.preservation_version v
                    WHERE v.owner=c.owner AND v.digest=c.digest AND v.removed_at IS NULL
                      AND lower(v.document->>'provider')=c.provider
                      AND (c.publication_id='' OR
                           v.document->>'provider_object_id'=c.publication_id)
                      AND v.decision IS DISTINCT FROM 'reject'
                )
            """),
            {**args, "digest": updated.digest},
        )
    session.execute(
        text("""
        INSERT INTO discovery.preservation_decision(owner,event,revision,decision,basis)
        VALUES (:owner,:event,:revision,:decision,:basis)
    """),
        args,
    )
    return True


def removed(session: Session, owner: UUID, entry: Document) -> bool:
    return bool(
        session.scalar(
            text("""
        SELECT EXISTS(SELECT FROM discovery.preservation_version
        WHERE owner=:owner AND digest=:digest AND removed_at IS NOT NULL
          AND (document->>'grant_id') IS NOT DISTINCT FROM CAST(:grant AS text))
    """),
            dict(owner=owner, digest=entry.get("sha256"), grant=entry.get("grant_id")),
        )
    )


def record_version(
    session: Session,
    owner: UUID,
    row: Document,
    reason: str | None,
) -> Document:
    revision = revision_for(row)
    result = (
        session.execute(
            text("""
        INSERT INTO discovery.preservation_version AS v
            (owner,event,revision,document,digest,reason)
        VALUES (:owner,:event,:revision,CAST(:doc AS jsonb),:digest,:reason)
        ON CONFLICT(owner,event,revision) DO UPDATE SET
          document=excluded.document, reason=excluded.reason, seen_at=now()
        RETURNING revision,decision,object_id,variant_id,removed_at,corrupt,verified_at
    """),
            dict(
                owner=owner,
                event=row["event"],
                revision=revision,
                doc=json.dumps(row),
                digest=row.get("sha256") or None,
                reason=reason,
            ),
        )
        .mappings()
        .one()
    )
    return dict(result)


def _version(row: Document) -> Document:
    doc = row.pop("document")
    status = "unknown"
    reason = row["reason"]
    if row["removed_at"]:
        status, reason = "removed", "removed"
    elif row["corrupt"]:
        status, reason = "corrupt", "corrupt"
    elif row["object_id"]:
        status = (
            "restored" if row["restored_at"] else "verified" if row["verified_at"] else "in_vault"
        )
    if row["decision"] == "reject":
        reason = "conflict"
    reviewed = row["decision"] == "reject" or (
        row["decision"] == "confirm"
        and reason in {"unconfirmed", "missing_edition", "edition_unconfirmed"}
    )
    review = bool(reason or row["job_state"] in ("FAILED", "CANCELLED"))
    return {
        **row,
        "reason": reason,
        "status": status,
        "metadata": doc,
        "needs_review": review and not reviewed and status != "removed",
        "source": doc.get("source", "legacy"),
        "sha256": row["digest"],
        **{key: doc.get(key) for key in ("artist", "title", "version", "duration_ms")},
    }


def archive_report(session: Session, owner: UUID) -> Document:
    args = {"owner": owner}
    runtime = (
        session.execute(
            text("""
        SELECT mode, registry, CASE WHEN mode!='enabled' THEN 'disabled'
          WHEN worker_at>now()-interval '3 minutes' THEN 'online' ELSE 'offline' END AS worker
        FROM discovery.preservation_runtime WHERE owner=:owner
    """),
            args,
        )
        .mappings()
        .first()
    )
    dates = (
        session.execute(
            text("""
        WITH runs AS (
          SELECT finished_at,source_filter,
            EXISTS(SELECT FROM jsonb_each_text(sources) s WHERE s.value!='ok') AS partial
          FROM discovery.preservation_run WHERE owner=:owner
        )
        SELECT max(finished_at) FILTER(WHERE NOT partial AND source_filter IS NULL) AS last_full,
               max(finished_at) FILTER(WHERE partial) AS last_partial FROM runs
    """),
            args,
        )
        .mappings()
        .one()
    )
    versions = session.execute(
        text("""
        SELECT v.*,j.state AS job_state,j.error_code
        FROM discovery.preservation_version v
        LEFT JOIN jobs.job j ON j.job_id=v.job_id AND j.user_id=v.owner
        WHERE v.owner=:owner ORDER BY v.seen_at,v.event,v.revision
    """),
        args,
    ).mappings()
    items = [_version(dict(row)) for row in versions]
    attach_origins(session, owner, items)
    return {
        **(runtime or {"mode": "report", "registry": "missing", "worker": "disabled"}),
        **dates,
        "versions": items,
        "copies": copy_report(session, owner),
        "sources": source_status(session, owner),
        "changes": changes(session, owner),
    }

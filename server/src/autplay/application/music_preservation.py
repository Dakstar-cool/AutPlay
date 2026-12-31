"""Weekly monitoring and original-edition checks, independent of recommendation serving."""

import json
import re
from collections import Counter
from collections.abc import Callable, Iterable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Protocol
from uuid import UUID, uuid4

from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.media.preservation_acoustics import full_chromaprint
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.preservation_sources import adapters, https, read_document
from autplay.application.job_worker import JobExecutionContext
from autplay.application.preservation_archive import (
    fingerprint,
    record_version,
    removed,
)
from autplay.application.preservation_backup import verify_backup
from autplay.application.preservation_copies import record_registry_copy, refresh_receipt_prints
from autplay.application.preservation_monitor import request_source, scan_sources, schedule_retries
from autplay.application.preservation_origin import (
    archive_mode,
    record_print,
    refresh_origins,
    search_configuration,
)
from autplay.application.preservation_registry import ProbeCache, resolve_original, scan_registry
from autplay.application.preservation_vault import (
    OriginalStore,
    audit_originals,
    held_file,
    link_file,
    retain_uploads,
    verified,
)
from autplay.domain.jobs import JobKey, JobLease, RetryableJobError, TerminalJobError
from autplay.ports.jobs import EnqueueJob

PRESERVE = JobKey("music.preservation.original", 1)
_DIGEST = re.compile("[0-9a-f]{64}")


def read_grants(root: Path) -> dict[str, Any]:
    try:
        grants = read_document(root / "originals.json")
    except FileNotFoundError:
        return {}
    if not isinstance(grants, dict) or len(grants) > 10000:
        raise ValueError("invalid_originals_file")
    for event, grant in grants.items():
        if (
            not isinstance(grant, dict)
            or not event
            or event.startswith(("mpw2-", "upload-"))
            or not re.fullmatch(r"[a-z0-9][a-z0-9.-]{0,95}", event)
            or "source" in grant
            or any(
                not isinstance(grant.get(k), str) or not grant[k].strip()
                for k in (
                    "artist",
                    "title",
                    "version",
                    "sha256",
                    "candidate_id",
                    "rights_url",
                    "expires_at",
                )
            )
            or not _DIGEST.fullmatch(grant["sha256"])
            or not re.fullmatch(r"[A-Za-z0-9_-]{11}", grant["candidate_id"])
            or type(grant.get("duration_ms")) is not int
            or not 0 < grant["duration_ms"] <= 3600000
            or type(grant.get("allow_vault")) is not bool
            or datetime.fromisoformat(grant["expires_at"]).tzinfo is None
        ):
            raise ValueError("invalid_originals_file")
        https(grant["rights_url"])
    return grants


def authorized_source(row: dict[str, Any], grants: dict[str, Any]) -> dict[str, Any] | None:
    entry = grants.get(row["event"])
    if not isinstance(entry, dict) or any(
        entry.get(k) != row[k] for k in ("artist", "title", "version")
    ):
        return None
    if not isinstance(entry.get("sha256"), str) or not _DIGEST.fullmatch(entry["sha256"]):
        return None
    if row.get("original_sha256", entry["sha256"]) != entry["sha256"]:
        return None
    return entry


def may_acquire(row: dict[str, Any], entry: dict[str, Any] | None) -> bool:
    if (
        row["confidence"] != "confirmed"
        or row["kind"] != "track"
        or row["status"] in {"restored", "retracted"}
        or not entry
        or entry.get("allow_vault") is not True
        or entry.get("revoked")
        or not re.fullmatch(r"[A-Za-z0-9_-]{11}", str(entry.get("candidate_id", "")))
        or type(entry.get("duration_ms")) is not int
        or not 0 < entry["duration_ms"] <= 3600000
    ):
        return False
    try:
        https(entry.get("rights_url"))
        until = datetime.fromisoformat(entry["expires_at"])
        return until.tzinfo is not None and until > datetime.now(UTC)
    except ValueError, KeyError, TypeError:
        return False


def request_run(session: Session, owner: UUID, run: UUID, *, weekly: bool = False) -> None:
    if not weekly:
        session.execute(
            text("""
            UPDATE discovery.preservation_run SET source_filter=NULL
            WHERE owner=:owner AND finished_at IS NULL AND source_filter IS NOT NULL
              AND NOT EXISTS (SELECT FROM discovery.preservation_run
                              WHERE owner=:owner AND run_id=:run)
        """),
            dict(owner=owner, run=run),
        )
    session.execute(
        text("""INSERT INTO discovery.preservation_run(owner,run_id)
        SELECT :owner,:run WHERE NOT :weekly OR NOT EXISTS (
          SELECT FROM discovery.preservation_run WHERE owner=:owner
          AND source_filter IS NULL AND finished_at > now()-interval '7 days')
        ON CONFLICT DO NOTHING"""),
        {"owner": owner, "run": run, "weekly": weekly},
    )


class PreservationPublisher(Protocol):
    def acquire(
        self,
        candidate: dict[str, Any],
        context: JobExecutionContext,
        *,
        supplemental: bool,
        original_guard: Callable[[], None],
    ) -> UUID | None: ...


class PreservationWatcher:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        owner: UUID,
        root: Path,
        *,
        store: OriginalStore | None = None,
        provider_enabled: bool = True,
    ) -> None:
        self.sessions, self.owner, self.root = sessions, owner, root
        self.store = store
        self.probe_cache = ProbeCache()
        self.provider_enabled = provider_enabled

    def heartbeat(self) -> bool:
        mode = archive_mode(self.root)
        with self.sessions.begin() as session:
            session.execute(
                text("""
                INSERT INTO discovery.preservation_runtime(owner,mode,worker_at)
                VALUES (:owner,:mode,now()) ON CONFLICT(owner) DO UPDATE SET
                  worker_at=now(), mode=excluded.mode
            """),
                dict(owner=self.owner, mode=mode),
            )
        return mode == "enabled"

    def tick(
        self, sources: Iterable[tuple[str, Callable[[], Iterable[dict[str, Any]]]]] | None = None
    ) -> None:
        full_scan = self._scan(sources)
        if archive_mode(self.root) != "paused":
            refresh_origins(self.sessions, self.owner, self.root, full_scan=full_scan)

    def _scan(
        self, sources: Iterable[tuple[str, Callable[[], Iterable[dict[str, Any]]]]] | None
    ) -> bool:
        mode = archive_mode(self.root)
        connected = (self.root / "connections.json").exists() or (
            self.root / "registry.json"
        ).exists()
        legacy = (self.root / "originals.json").exists()
        registry = "ok" if connected or legacy else "missing"
        grants: dict[str, Any] = {}
        library: list[dict[str, Any]] | str | None = None
        try:
            grants = read_grants(self.root)
            if connected:
                records = scan_registry(
                    self.root, self.owner, publish=mode == "enabled", cache=self.probe_cache
                )
                library = list(records.values())
                grants.update(records)
        except (OSError, ValueError, TypeError) as error:
            registry = {
                "registry_owner_mismatch": "owner_mismatch",
                "registry_unavailable": "unavailable",
            }.get(str(error), "invalid")
            grants = {}
            library = registry if connected else None
        try:
            search_settings = search_configuration(self.root, self.owner)
        except OSError, ValueError, RecursionError:
            search_settings = None
        stamp = fingerprint([registry, grants, mode, self.provider_enabled, search_settings])
        with self.sessions.begin() as session:
            request_run(session, self.owner, uuid4(), weekly=True)
            prior = session.scalar(
                text("SELECT stamp FROM discovery.preservation_runtime WHERE owner=:owner"),
                dict(owner=self.owner),
            )
            if prior != stamp:
                if connected:
                    request_source(session, self.owner, uuid4(), "library")
                else:
                    request_run(session, self.owner, uuid4())
            schedule_retries(session, self.owner)
        with self.sessions.begin() as session:
            run = session.scalar(
                text("""SELECT run_id FROM discovery.preservation_run WHERE owner=:owner
                AND finished_at IS NULL FOR UPDATE SKIP LOCKED"""),
                {"owner": self.owner},
            )
            if mode == "enabled" and archive_mode(self.root) == "enabled":
                retain_uploads(session, self.owner)
                refresh_receipt_prints(session, self.owner)
            if not run:
                return False
            results, new, observed = scan_sources(
                session,
                self.owner,
                run,
                adapters(self.root) if sources is None else sources,
                library=library,
            )
            if search_settings is None:
                results["origin-search"] = "InvalidResponse"
            if registry != "ok":
                results["originals"] = registry
            selection = session.scalar(
                text(
                    "SELECT source_filter FROM discovery.preservation_run "
                    "WHERE owner=:owner AND run_id=:run"
                ),
                dict(owner=self.owner, run=run),
            )
            proofs: dict[str, tuple[bool, bool]] = {}
            if self.store and not selection:
                proofs = audit_originals(session, self.owner, self.store.storage, self.root)
            cases = session.scalars(
                text(
                    "SELECT document FROM discovery.preservation_case "
                    "WHERE owner=:owner ORDER BY event"
                ),
                {"owner": self.owner},
            )
            for row in cases:
                event = row["event"]
                if selection and event not in observed and prior == stamp:
                    continue
                outcome, job = self.check(
                    session, row, grants, run, mode, registry, proofs, event in observed
                )
                session.execute(
                    text("""INSERT INTO discovery.preservation_check
                    (owner,run_id,event,document,is_new,outcome,job_id)
                    VALUES (:owner,:run,:event,cast(:doc AS jsonb),:new,:outcome,:job)"""),
                    {
                        "owner": self.owner,
                        "run": run,
                        "event": event,
                        "doc": json.dumps({**row, "observed": event in observed}),
                        "new": event in new,
                        "outcome": outcome,
                        "job": job,
                    },
                )
            session.execute(
                text("""
                INSERT INTO discovery.preservation_runtime(owner,mode,registry,stamp,checked_at)
                VALUES (:owner,:mode,:registry,:stamp,clock_timestamp())
                ON CONFLICT(owner) DO UPDATE SET mode=excluded.mode,registry=excluded.registry,
                    stamp=excluded.stamp,checked_at=excluded.checked_at
            """),
                dict(owner=self.owner, mode=mode, registry=registry, stamp=stamp),
            )
            session.execute(
                text("""UPDATE discovery.preservation_run
                SET finished_at=clock_timestamp(),sources=cast(:sources AS jsonb)
                WHERE owner=:owner AND run_id=:run"""),
                {"sources": json.dumps(results), "owner": self.owner, "run": run},
            )

        return not selection

    def collection_status(self, session: Session, row: dict[str, Any]) -> str | None:
        if not row.get("collection_event"):
            return None
        parent = session.scalar(
            text(
                "SELECT document FROM discovery.preservation_case "
                "WHERE owner=:owner AND event=:event"
            ),
            {"owner": self.owner, "event": row["collection_event"]},
        )
        if (
            not parent
            or row["event"] not in parent.get("track_events", ())
            or parent["status"] in {"restored", "retracted"}
        ):
            return "historical"
        return (
            "review" if parent["confidence"] == "review" or parent.get("source_conflict") else None
        )

    def check(
        self,
        session: Session,
        row: dict[str, Any],
        grants: dict[str, Any],
        run: UUID,
        mode: str,
        registry: str,
        proofs: dict[str, tuple[bool, bool]],
        observed: bool,
    ) -> tuple[str, UUID | None]:
        if row.get("source") == "upload":
            return "review", None
        collection = self.collection_status(session, row)
        if collection:
            return collection, None
        if row["kind"] != "track" or row["status"] in {"retracted", "restored"}:
            return "review" if row["confidence"] == "review" else "historical", None
        event = row["event"]
        entry = authorized_source(row, grants)
        automatic = row.get("source") in {"local", "library"}
        if automatic:
            # Even a denied record is visible to the owner, but never a grant.
            entry = grants.get(event)
            doc = entry or row
        else:
            doc = {
                k: row[k]
                for k in (
                    "event",
                    "artist",
                    "title",
                    "version",
                    "isrc",
                    "recording_id",
                    "release_id",
                    "edition_id",
                )
                if k in row
            }
            doc.update(
                source="legacy",
                provenance="originals",
                sha256=row.get("original_sha256") or (entry or {}).get("sha256"),
                duration_ms=(entry or {}).get("duration_ms"),
                expires_at=(entry or {}).get("expires_at"),
                grant_id=fingerprint([entry["candidate_id"], entry["rights_url"]])
                if entry
                else None,
            )
        reason = None
        if row.get("source_conflict"):
            reason = "conflict"
            doc = {**doc, "comparison": row["source_conflict"]}
        elif registry != "ok":
            reason = "registry_missing" if registry == "missing" else "registry_invalid"
        elif automatic and entry and entry.get("review_reason"):
            reason = entry["review_reason"]
        elif row["confidence"] == "review":
            reason = "unconfirmed"
        elif not doc.get("sha256"):
            reason = "conflict" if event in grants else "missing_hash"
        elif not entry or not entry.get("allow_vault"):
            reason = "no_permission"
        elif automatic:
            if row != entry:
                reason = "conflict"
        elif not may_acquire(row, entry):
            reason = "revoked" if entry.get("revoked") else "expired"
        elif not self.provider_enabled:
            reason = "unavailable"
        version = record_version(session, self.owner, doc, reason)
        args = dict(owner=self.owner, event=event, revision=version["revision"])
        if version["removed_at"] or removed(session, self.owner, doc):
            session.execute(
                text("""UPDATE discovery.preservation_version SET
                removed_at=coalesce(removed_at,now()) WHERE owner=:owner AND event=:event
                AND revision=:revision"""),
                args,
            )
            return "historical", None
        if version["decision"] == "reject" or version["corrupt"]:
            return "review", None
        if observed and automatic and entry and entry.get("allow_vault"):
            record_print(session, self.owner, event, version["revision"], entry)
        if reason or not entry:
            return (
                "review" if reason == "conflict" or row["confidence"] == "review" else "unavailable"
            ), None
        digest = entry["sha256"]

        def capture(variant: UUID, grant: dict[str, Any]) -> None:
            if mode != "enabled" or grant.get("provenance") != "trusted_catalog":
                return

            def measure() -> bytes | None:
                try:
                    return full_chromaprint(resolve_original(self.root, self.owner, grant), digest)
                except OSError, ValueError:
                    return None

            if archive_mode(self.root) == "enabled":
                record_registry_copy(
                    session,
                    self.owner,
                    event,
                    version["revision"],
                    variant,
                    digest,
                    measured=measure,
                    permitted=lambda: archive_mode(self.root) == "enabled",
                )

        if version["object_id"] and version["verified_at"]:
            capture(version["variant_id"], entry)
            return "present", None
        present = held_file(session, self.owner, digest)
        if present:
            if digest not in proofs:
                proofs[digest] = (
                    bool(self.store and verified(self.store.storage, digest)),
                    bool(self.store and mode == "enabled" and verify_backup(self.root, digest)),
                )
            valid, restored = proofs[digest]
            if mode != "enabled":
                # A report must not pin a previously unprotected playback variant.
                return ("review" if self.store and not valid else "present"), None
            session.execute(
                text("""
                UPDATE discovery.preservation_version SET object_id=:object,variant_id=:variant,
                  restored_at=CASE WHEN :restored THEN clock_timestamp() END,
                  verified_at=CASE WHEN :verified THEN clock_timestamp() END,corrupt=:corrupt
                WHERE owner=:owner AND event=:event AND revision=:revision
            """),
                {
                    **args,
                    "object": present[0],
                    "variant": present[1],
                    "verified": valid,
                    "restored": restored,
                    "corrupt": self.store is not None and not valid,
                },
            )
            if valid:
                capture(present[1], entry)
            return ("review" if self.store and not valid else "present"), None
        if mode != "enabled" or archive_mode(self.root) != "enabled":
            return "unavailable", None
        job = session.scalar(
            text("""SELECT j.job_id FROM jobs.job j WHERE j.job_type=:kind AND j.user_id=:owner
            AND j.payload->>'sha256'=:digest
            AND j.state IN ('QUEUED','RUNNING','RETRY_WAIT','PAUSED') LIMIT 1"""),
            {"kind": PRESERVE.job_type, "owner": self.owner, "digest": digest},
        )
        outcome = "pending"
        if job is None:
            outcome = "queued"
            job = (
                PostgresJobRepository(session)
                .enqueue(
                    EnqueueJob(
                        key=PRESERVE,
                        user_id=self.owner,
                        priority=1,
                        payload={"event": event, "sha256": digest, "revision": version["revision"]},
                        idempotency_scope=f"preservation:{self.owner}",
                        idempotency_key=f"{run}:{digest}",
                    )
                )
                .job_id
            )
        session.execute(
            text("""
            UPDATE discovery.preservation_version SET job_id=:job
            WHERE owner=:owner AND event=:event AND revision=:revision
        """),
            {**args, "job": job},
        )
        return outcome, job

    def acquire(
        self, context: JobExecutionContext, lease: JobLease, publisher: PreservationPublisher | None
    ) -> None:
        if lease.user_id != self.owner:
            raise TerminalJobError("preservation.source_not_authorized")
        event = lease.payload.get("event")
        digest = lease.payload.get("sha256")
        if (
            not isinstance(event, str)
            or not isinstance(digest, str)
            or not _DIGEST.fullmatch(digest)
        ):
            raise TerminalJobError("preservation.source_not_authorized")

        def authorized() -> dict[str, Any]:
            context.raise_if_cancelled()
            if archive_mode(self.root) != "enabled":
                raise RetryableJobError("preservation.paused")
            with self.sessions() as session:
                item = session.execute(
                    text("""
                    SELECT v.document,v.decision,v.removed_at,v.reason,c.document AS current_case
                    FROM discovery.preservation_version v
                    JOIN discovery.preservation_case c USING(owner,event)
                    WHERE v.owner=:owner AND v.event=:event AND v.revision=:revision
                      AND v.digest=:digest AND v.job_id=:job
                """),
                    dict(
                        owner=self.owner,
                        event=event,
                        revision=lease.payload.get("revision"),
                        digest=digest,
                        job=lease.fence.job_id,
                    ),
                ).first()
                if item and item.reason in {
                    "permission_revoked",
                    "permission_expired",
                    "file_changed",
                    "registry_invalid",
                    "registry_missing",
                    "file_missing",
                }:
                    raise TerminalJobError("preservation." + item.reason)
                if not item or item.decision == "reject" or item.removed_at or item.reason:
                    raise TerminalJobError("preservation.source_not_authorized")
                if item.current_case.get("source_conflict"):
                    raise TerminalJobError("preservation.version_conflict")
                if self.collection_status(session, item.current_case):
                    raise TerminalJobError("preservation.collection_changed")
                if item.current_case["status"] in {"retracted", "restored"}:
                    raise TerminalJobError("preservation.revoked")
                if item.document["source"] != "legacy":
                    return dict(item.document)
                try:
                    entry = authorized_source(item.current_case, read_grants(self.root))
                except OSError, ValueError, TypeError:
                    raise TerminalJobError("preservation.registry_invalid") from None
                if (
                    not self.provider_enabled
                    or not entry
                    or not may_acquire(item.current_case, entry)
                    or entry["sha256"] != digest
                    or entry["duration_ms"] != item.document["duration_ms"]
                    or fingerprint([entry["candidate_id"], entry["rights_url"]])
                    != item.document["grant_id"]
                ):
                    raise TerminalJobError("preservation.source_not_authorized")
                return entry

        entry = authorized()
        store = self.store
        if not store:
            raise RetryableJobError("preservation.vault_pending")
        if entry.get("source") in {"local", "library"}:

            def guard() -> Path:
                try:
                    return resolve_original(self.root, self.owner, authorized())
                except ValueError as error:
                    code = str(error)
                    if code not in {
                        "permission_revoked",
                        "permission_expired",
                        "permission_unconfirmed",
                        "file_changed",
                        "file_missing",
                        "source_changed",
                        "version_conflict",
                        "invalid_audio",
                        "hash_unknown",
                        "edition_unconfirmed",
                    }:
                        code = "registry_invalid"
                    raise TerminalJobError("preservation." + code) from None

            store.publish(self.sessions, self.owner, lease, context, entry, guard)
            return
        if not publisher:
            raise RetryableJobError("preservation.unavailable")
        with self.sessions.begin() as session:
            existing = held_file(session, self.owner, digest)
            if existing and verified(store.storage, digest):
                link_file(session, self.owner, digest, existing, lease)
                return

        def legacy_guard() -> None:
            if authorized() != entry:
                raise TerminalJobError("preservation.source_changed")

        publisher.acquire(entry, context, supplemental=False, original_guard=legacy_guard)
        legacy_guard()
        with self.sessions.begin() as session:
            ids = held_file(session, self.owner, digest)
            if not ids or not verified(store.storage, digest):
                raise RetryableJobError("preservation.vault_pending")
            link_file(session, self.owner, digest, ids, lease)


def reports(session: Session, owner: UUID) -> list[dict[str, Any]]:
    runs = session.execute(
        text("""SELECT run_id,requested_at,finished_at,sources FROM discovery.preservation_run
        WHERE owner=:owner ORDER BY requested_at DESC LIMIT 12"""),
        {"owner": owner},
    ).mappings()
    reports = []
    for run in runs:
        checks = session.execute(
            text("""SELECT c.event,c.document,c.is_new,c.outcome,j.state,j.error_code,
                   j.checkpoint,p.discovered_at
            FROM discovery.preservation_check c
            JOIN discovery.preservation_case p USING(owner,event)
            LEFT JOIN jobs.job j ON j.job_id=c.job_id AND j.user_id=c.owner
            WHERE c.owner=:owner AND c.run_id=:run ORDER BY c.event"""),
            {"owner": owner, "run": run["run_id"]},
        ).mappings()
        counts: Counter[str] = Counter()
        details = []
        for check in checks:
            counts["new"] += int(check["is_new"])
            outcome = check["outcome"]
            if check["state"] == "COMPLETED":
                outcome = (
                    "downloaded"
                    if (check["checkpoint"] or {}).get("downloaded") and outcome == "queued"
                    else "present"
                )
            elif check["state"] in ("FAILED", "CANCELLED"):
                outcome = "error"
            counts[outcome] += 1
            details.append(
                (
                    {**check["document"], "first_seen": check["discovered_at"]},
                    outcome,
                    check["error_code"],
                )
            )
        reports.append({**run, "counts": dict(counts), "details": details})
    return reports

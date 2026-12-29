"""Operator-only recovery of owner library entries from already present Vault audio and receipts.

The database is authoritative. Never enqueue a provider request or mutate an old job. The
staging directory is optional. Only publication checkpoints change there on apply.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import time
from collections import Counter, defaultdict
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from uuid import UUID

import acquisition_vault_bridge as bridge
from autplay.adapters.media.tools import ChromaprintTool, FfprobeInspector
from autplay.domain.acquisition_policy import album_edit_conflict
from autplay.domain.import_identity import extract_version_markers, normalize_text
from autplay.domain.recording_upgrade import compare
from autplay.domain.vault import VaultError
from sqlalchemy import create_engine, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

# Restrict recovery to still saved, liked collection members. A cancelled job is never
# re-opened. Its original candidate (if any) may point to a complete local transfer.
_REQUESTS = """
WITH favorites AS MATERIALIZED (
    SELECT DISTINCT ON (e.user_track_ref_id) e.user_track_ref_id, e.import_entry_id,
           nullif(e.raw_payload->'fields'->>'version','') AS edition
    FROM importing.import_entry e JOIN importing.collection_import c USING(import_job_id)
    WHERE c.owner=:owner AND c.action='FAVORITES' AND c.state='SAVED'
      {entry_filter}
    ORDER BY e.user_track_ref_id,edition NULLS LAST,e.import_entry_id
), plans AS MATERIALIZED (
    SELECT j.job_id,j.payload->>'ref' AS source_ref,j.state,j.checkpoint->'candidates' AS plan
    FROM jobs.job j WHERE j.user_id=:owner AND j.job_type='music.collection.track'
      AND (j.state IN ('FAILED','COMPLETED') OR (:cancelled AND j.state='CANCELLED'))
      {job_filter}
)
SELECT u.user_track_ref_id AS ref, u.raw_artist, u.raw_title, u.raw_duration_ms,
       u.raw_album, j.state, j.plan, e.import_entry_id,j.job_id,e.edition,
       i.source_recording_id AS target
FROM favorites e JOIN plans j ON j.source_ref=e.user_track_ref_id::text
JOIN library.user_track_ref u USING(user_track_ref_id)
JOIN library.library_entry l USING(user_id,user_track_ref_id)
JOIN library.user_track_preference p USING(user_track_ref_id)
LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
WHERE u.user_id=:owner AND l.source='IMPORT' AND l.removed_at IS NULL
 AND u.deleted_at IS NULL AND u.recording_id IS NULL
 AND ((NOT :linked AND l.availability_status='PENDING' AND i.source_recording_id IS NULL)
   OR (:linked AND l.availability_status='VAULT' AND i.source_recording_id IS NOT NULL))
 AND p.preference='LIKED' AND NOT p.excluded_from_taste
ORDER BY u.user_track_ref_id
"""

# Only active and playable recordings belonging to this owner. Use complete fingerprints,
# never a recommendation vector or a prefix from a remote metadata service.
_AUDIO = """
SELECT r.recording_id, a.normalized_name AS artist, r.normalized_title AS title,
       r.version_text, r.recording_kind, v.duration_ms, o.sha256, o.byte_size,
       fp.fingerprint_payload AS fingerprint
FROM library.library_entry l JOIN library.user_track_ref u USING(user_id,user_track_ref_id)
JOIN vault.recording_canonical_variant c USING(recording_id)
JOIN vault.audio_variant v USING(recording_id,audio_variant_id)
JOIN catalog.recording r USING(recording_id)
JOIN catalog.artist_credit a USING(artist_credit_id)
JOIN vault.vault_object o USING(vault_object_id)
LEFT JOIN vault.audio_fingerprint fp ON fp.audio_variant_id=v.audio_variant_id
 AND fp.algorithm='chromaprint' AND fp.algorithm_version='1.6.1'
WHERE u.user_id=:owner AND l.removed_at IS NULL AND l.availability_status='VAULT'
 AND u.resolution_status='RESOLVED' AND u.deleted_at IS NULL AND r.deleted_at IS NULL
 AND v.validation_status='VALID' AND v.deleted_at IS NULL AND o.commit_status='COMMITTED'
 AND NOT EXISTS (SELECT FROM identity.recording_redirect d
                 WHERE d.source_recording_id=r.recording_id)
 AND EXISTS (SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id=o.vault_object_id
             AND vr.replica_status='AVAILABLE' AND vr.storage_backend='LOCAL_FILESYSTEM'
             AND vr.verified_at IS NOT NULL)
"""


@dataclass(frozen=True)
class Request:
    ref: UUID
    artist: str
    title: str
    duration: int
    album: str | None
    cancelled: bool
    entry: UUID
    job: UUID
    target: UUID | None = None


def key_for(candidate_id: str) -> str:
    return hashlib.sha256(candidate_id.encode()).hexdigest()


def requests(
    session: Session,
    owner: UUID,
    cancelled: bool,
    totals: Counter,
    restrict: list[Request] | None = None,
    *,
    linked: bool = False,
):
    groups = defaultdict(list)
    args = {"owner": owner, "cancelled": cancelled, "linked": linked}
    if restrict is not None:
        args.update(entries=[r.entry for r in restrict], jobs=[r.job for r in restrict])
    query = _REQUESTS.format(
        entry_filter="AND e.import_entry_id=ANY(:entries)" if restrict is not None else "",
        job_filter="AND j.job_id=ANY(:jobs)" if restrict is not None else "",
    )
    for row in session.execute(text(query), args):
        was_cancelled = row.state == "CANCELLED"
        if was_cancelled and not linked:
            totals["cancelled_pending"] += 1
        if row.edition and normalize_text(row.edition) not in normalize_text(row.raw_title or ""):
            totals["cancelled_version" if was_cancelled else "explicit_version"] += 1
            continue
        plan = row.plan
        if not isinstance(plan, list) or len(plan) != 1 or not isinstance(plan[0], dict):
            totals["cancelled_without_plan" if was_cancelled else "without_plan"] += 1
            continue
        item = plan[0]
        identity = item.get("candidate_id")
        duration = item.get("duration_ms")
        if (
            not isinstance(identity, str)
            or not identity
            or type(duration) is not int
            or duration <= 0
            or not row.raw_title
            or not row.raw_artist
            or any(
                not isinstance(item.get(k), str) or normalize_text(item[k]) != normalize_text(v)
                for k, v in (("artist", row.raw_artist), ("title", row.raw_title))
            )
            or not row.raw_duration_ms
            or abs(duration - row.raw_duration_ms) > 2000
        ):
            totals["conflicting_plan"] += 1
            continue
        groups[key_for(identity)].append(
            Request(
                row.ref,
                row.raw_artist,
                row.raw_title,
                row.raw_duration_ms,
                row.raw_album,
                was_cancelled,
                row.import_entry_id,
                row.job_id,
                row.target,
            )
        )
    return groups


def matches(receipt: bridge.Receipt, request: Request) -> bool:
    item = json.loads(receipt.payload)[0]
    native = (receipt.source_metadata or {}).get("fields") or {}
    return (
        not receipt.policy_reasons
        and abs(item["duration_ms"] - request.duration) <= 2000
        and all(
            normalize_text(item[k]) == normalize_text(value)
            for k, value in (("artist", request.artist), ("title", request.title))
        )
        and not album_edit_conflict(item.get("album"), request.title, request.album)
        and not album_edit_conflict(native.get("album"), request.title, request.album)
        and not album_edit_conflict(request.album, request.title, native.get("album"))
        and all(
            isinstance(native.get(k), str) and normalize_text(native[k]) == normalize_text(item[k])
            for k in ("artist", "title")
        )
    )


@dataclass(frozen=True)
class Evidence:
    recording_id: UUID
    artist: str
    title: str
    version_text: str | None
    recording_kind: str
    duration_ms: int
    sha256: bytes
    byte_size: int
    fingerprint: bytes | None


class AudioIndex:
    def __init__(self) -> None:
        self.by_duration = defaultdict(list)
        self.by_bytes = defaultdict(list)
        self.by_label = defaultdict(list)
        self.by_id: dict[UUID, Evidence] = {}

    def add(self, item: Evidence) -> None:
        self.by_id[item.recording_id] = item
        self.by_duration[item.duration_ms // 1000].append(item)
        self.by_bytes[item.sha256].append(item)
        self.by_label[item.artist, item.title].append(item)

    def decide(self, file: Evidence) -> tuple[str, UUID | None]:
        same = self.by_bytes.get(file.sha256, [])
        if same:
            if (
                len(same) == 1
                and same[0].byte_size == file.byte_size
                and same_edition(same[0], file)
            ):
                return "same_bytes", same[0].recording_id
            return "conflicting_bytes", None
        if not file.fingerprint:
            return "missing_print", None
        seconds = file.duration_ms // 1000
        hits = []
        for bucket in range(seconds - 2, seconds + 3):
            for stored in self.by_duration.get(bucket, []):
                if abs(stored.duration_ms - file.duration_ms) > 2000:
                    continue
                if compare(stored.fingerprint, file.fingerprint, duration_ms=file.duration_ms):
                    hits.append(stored)
        if hits:
            if len(hits) == 1 and same_edition(hits[0], file):
                return "same_audio", hits[0].recording_id
            return "ambiguous_audio", None
        if self.by_label.get((file.artist, file.title)):
            return "different_edition", None
        return "new_audio", None


def same_edition(left: Evidence, right: Evidence) -> bool:
    return (
        left.artist == right.artist
        and left.title == right.title
        and abs(left.duration_ms - right.duration_ms) <= 2000
        and not left.version_text
        and left.recording_kind in ("STUDIO", "UNKNOWN")
        and set(extract_version_markers(left.title)) == set(extract_version_markers(right.title))
    )


def examine(receipt: bridge.Receipt, state: dict[str, Any]) -> Evidence:
    bridge.verify_audio(receipt)
    fields = json.loads(receipt.payload)[0]
    actual = FfprobeInspector("ffprobe").inspect(receipt.audio, single_audio=True)
    if abs(actual.duration_ms - fields["duration_ms"]) > 100:
        raise bridge.ReceiptError("receipt_duration_mismatch")
    audio = ChromaprintTool("fpcalc", algorithm_version="1.6.1").fingerprint(receipt.audio)
    if abs(audio.duration_ms - actual.duration_ms) > 1500:
        raise bridge.ReceiptError("fingerprint_duration_mismatch")
    return Evidence(
        UUID(state["recording_id"]),
        normalize_text(fields["artist"]),
        normalize_text(fields["title"]),
        None,
        "UNKNOWN",
        actual.duration_ms,
        bytes.fromhex(receipt.sha256),
        receipt.byte_size,
        audio.payload,
    )


@contextmanager
def publication_lock(engine, file: Evidence):
    # Same lock as PlaylistCatalogPublisher.acquire, including other staging roots.
    token = json.dumps([file.artist, file.title], ensure_ascii=False)
    key = int.from_bytes(hashlib.sha256(token.encode()).digest()[:8], signed=True)
    with engine.connect().execution_options(isolation_level="AUTOCOMMIT") as conn:
        if not conn.scalar(text("SELECT pg_try_advisory_lock(:key)"), {"key": key}):
            raise bridge.ReceiptError("playlist_vault_busy")
        try:
            yield
        finally:
            conn.execute(text("SELECT pg_advisory_unlock(:key)"), {"key": key})


def publish(backend, receipt, state, checkpoint, *, wait_seconds=45):
    # The checkpoint is a cache, not authority. Revalidate each transition. Do not remove
    # the staging file even after success. An interrupted run resumes the replacement session.
    deadline = time.monotonic() + wait_seconds
    while True:
        updated = backend.resume_receipt(receipt, dict(state))
        if updated != state:
            bridge.save(checkpoint, updated)
        if updated["state"] == "PUBLISHED":
            return UUID(updated["recording_id"])
        if time.monotonic() >= deadline:
            return None
        if updated == state:
            time.sleep(0.5)
        state = updated


def inspect_group(work: Path, members: list[Request], counts: Counter):
    path = work / "receipt.json"
    checkpoint = work / "publication.json"
    if work.is_symlink() or not path.is_file() or not checkpoint.is_file():
        counts["no_local_receipt"] += len(members)
        return None
    if checkpoint.is_symlink() or checkpoint.stat().st_size > 32768:
        raise bridge.ReceiptError("invalid_checkpoint")
    state = json.loads(checkpoint.read_bytes())
    if not isinstance(state, dict) or state.get("state") not in (
        "UPLOADING",
        "INGESTING",
        "PUBLISHED",
    ):
        raise bridge.ReceiptError("invalid_checkpoint")
    receipt = bridge.read_receipt(path, work.parent)
    source = receipt.source_metadata or {}
    source_id = source.get("source_id")
    if (
        source.get("provider") != "YOUTUBE"
        or not isinstance(source_id, str)
        or not source_id
        or key_for(source_id) != work.name
    ):
        counts["review_source"] += len(members)
        return None
    eligible = [r for r in members if matches(receipt, r)]
    counts["review_version"] += len(members) - len(eligible)
    if not eligible:
        return None
    return receipt, state, eligible, examine(receipt, state)


def link_receipt(sessions, owner, include_cancelled, key, eligible, target, digest):
    from autplay.application.sync import _acquire_sync_owner_publish_lock
    from autplay.application.vault_recovery import mark_ready

    # A worker may have committed the file and still be projecting its metadata.
    # Only retry the short link transaction. The transfer must never be repeated here.
    for delay in (0, 0.2, 0.6, 1.5, 3):
        if delay:
            time.sleep(delay)
        try:
            with sessions.begin() as s:
                s.execute(text("SET LOCAL lock_timeout='1500ms'"))
                _acquire_sync_owner_publish_lock(s, owner)
                current = requests(s, owner, include_cancelled, Counter(), eligible).get(key, [])
                active = [r for r in eligible if r in current]
                linked = sum(
                    mark_ready(s, owner, r.ref, target, expected_sha256=digest) for r in active
                )
            return Counter(
                linked=linked,
                review_link=len(active) - linked,
                withdrawn=len(eligible) - len(active),
            )
        except OperationalError as error:
            if error.connection_invalidated or getattr(error.orig, "sqlstate", None) != "55P03":
                raise
    return Counter(locked_links=len(eligible))


def recover_files(sessions, owner, root, backend, include_cancelled, limit):
    counts = Counter()
    index = AudioIndex()
    with sessions.begin() as s:
        s.execute(text("SET TRANSACTION READ ONLY"))
        s.execute(text("SET LOCAL statement_timeout='15s'"))
        groups = requests(s, owner, include_cancelled, counts)
        for row in s.execute(text(_AUDIO).execution_options(yield_per=128), {"owner": owner}):
            index.add(Evidence(*row))
    counts["source_groups"] = len(groups)
    counts["processed"] = 0
    for position, (key, members) in enumerate(groups.items(), 1):
        if position % 40 == 0:
            print(
                json.dumps({"checked": position - 1, "counts": counts}, sort_keys=True), flush=True
            )
        work = root / key
        try:
            inspected = inspect_group(work, members, counts)
            if inspected is None:
                continue
            receipt, state, eligible, file = inspected
            action, target = index.decide(file)
            counts[action] += 1
            if target is None and action != "new_audio":
                continue
            if not backend:
                continue
            if counts["processed"] >= limit:
                counts["limit_reached"] += 1
                break
            with publication_lock(backend.engine, file):
                # Stop if the owner withdrew the request during analysis. Recheck the
                # candidate identity too, rather than trusting a previously saved filename.
                with sessions.begin() as s:
                    current = requests(s, owner, include_cancelled, Counter(), eligible).get(
                        key, []
                    )
                eligible = [ref for ref in eligible if ref in current]
                if not eligible:
                    counts["withdrawn"] += 1
                    continue
                counts["processed"] += 1
                if target is None:
                    target = publish(backend, receipt, state, work / "publication.json")
                    if target is None:
                        counts["waiting_ingest"] += 1
                        break
                    index.add(file)
                    counts["uploaded"] += 1
                counts.update(
                    link_receipt(
                        sessions,
                        owner,
                        include_cancelled,
                        key,
                        eligible,
                        target,
                        index.by_id[target].sha256,
                    )
                )
        except OperationalError as error:
            if error.connection_invalidated or getattr(error.orig, "sqlstate", None) != "55P03":
                raise
            counts["locked_transfer"] += 1
        except bridge.ReceiptError as error:
            code = str(error)
            counts[
                code
                if code
                in (
                    "receipt_upload_mismatch",
                    "receipt_recording_conflict",
                    "receipt_checkpoint_invalid",
                    "receipt_duration_mismatch",
                    "committed_upload_mismatch",
                    "upload_not_empty_or_expired",
                    "playlist_vault_busy",
                    "import_ref_missing",
                    "library_entry_removed",
                )
                else "receipt_rejected"
            ] += 1
            if backend and code != "receipt_recording_conflict":
                break
        except (ValueError, KeyError, TypeError, OSError, VaultError) as error:
            counts["error_" + type(error).__name__] += 1
            if backend:
                break
        if backend and counts["processed"] and counts["processed"] % 10 == 0:
            print(json.dumps(dict(counts), sort_keys=True), flush=True)
    return dict(counts)


def check_drafts(sessions, owner, root, include_cancelled, apply, limit):
    """Hide a redundant, unused draft only after full proof against the linked version."""
    from autplay.application.vault_recovery import retire_bridge_draft

    totals = Counter()
    with sessions.begin() as s:
        s.execute(text("SET TRANSACTION READ ONLY"))
        groups = requests(s, owner, include_cancelled, Counter(), linked=True)
        pending = set(
            s.scalars(
                text("""
            SELECT l.user_track_ref_id FROM library.library_entry l
            WHERE l.user_id=:owner AND l.source='IMPORT' AND l.removed_at IS NULL
              AND l.availability_status='PENDING'
        """),
                dict(owner=owner),
            )
        )
    for key, members in groups.items():
        work = root / key
        checkpoint = work / "publication.json"
        if (
            work.is_symlink()
            or checkpoint.is_symlink()
            or not checkpoint.is_file()
            or checkpoint.stat().st_size > 32768
        ):
            continue
        try:
            data = json.loads(checkpoint.read_bytes())
            if not isinstance(data, dict) or data.get("state") != "UPLOADING":
                continue
            draft = UUID(data["ref_id"])
            if draft not in pending:
                continue
            inspected = inspect_group(work, members, totals)
            if inspected is None:
                continue
            receipt, state, eligible, file = inspected
            if data != state or len({r.target for r in eligible}) != 1:
                totals["ambiguous"] += 1
                continue
            wanted = eligible[0]
            with sessions.begin() as s:
                if not apply:
                    s.execute(text("SET TRANSACTION READ ONLY"))
                s.execute(text("SET LOCAL lock_timeout='1500ms'"))
                row = s.execute(
                    text(_AUDIO + " AND r.recording_id=:target"),
                    dict(owner=owner, target=wanted.target),
                ).one_or_none()
                if row is None:
                    totals["changed"] += 1
                    continue
                stored = Evidence(*row)
                index = AudioIndex()
                index.add(stored)
                if (
                    index.decide(file)[1] != wanted.target
                    or stored.recording_id == file.recording_id
                ):
                    totals["changed"] += 1
                    continue
                safe = retire_bridge_draft(
                    s,
                    owner,
                    draft=draft,
                    origin=wanted.ref,
                    target=stored.recording_id,
                    expected_sha256=stored.sha256,
                    receipt_identity=receipt.identity,
                    receipt_sha256=file.sha256,
                    receipt_input_sha256=hashlib.sha256(receipt.payload).digest(),
                    apply=apply,
                )
            if safe:
                totals["eligible"] += 1
                if apply:
                    totals["retired"] += 1
                    if totals["retired"] >= limit:
                        break
            else:
                totals["protected"] += 1
        except ValueError, KeyError, TypeError, AttributeError, OSError, VaultError:
            totals["review_draft"] += 1
    return dict(totals)


def check_writer(root: Path) -> None:
    # Direct upload creates private files (0600). Container exec can default to root
    # even when every application worker has dropped to the Vault owner's UID.
    if os.name == "posix":
        stage = root / "staging"
        if stage.is_symlink() or stage.stat().st_uid != os.geteuid():
            raise PermissionError("use the Vault staging writer's service account")


def run(args) -> None:
    from autplay.application.vault_recovery import reconcile_vault
    from autplay.runtime.settings import load_api_settings

    if args.receipts is not None and (args.receipts.is_symlink() or not args.receipts.is_dir()):
        raise ValueError("invalid_receipts_directory")
    settings = load_api_settings()
    if args.apply:
        check_writer(Path(settings.vault_root))
    engine = create_engine(settings.database_url.get_secret_value(), pool_pre_ping=True)
    sessions = sessionmaker(engine, expire_on_commit=False)
    backend = None
    try:
        with sessions.begin() as session:
            session.execute(text("SET TRANSACTION READ ONLY"))
            owner = session.execute(
                text("""
                SELECT user_id FROM account.user_account
                WHERE role='OWNER' AND status='ACTIVE' AND deleted_at IS NULL
            """)
            ).scalar_one()
        if args.check_drafts:
            result = check_drafts(
                sessions, owner, args.receipts, args.include_cancelled, args.apply, args.limit
            )
            print(json.dumps({"drafts": result}, sort_keys=True), flush=True)
            return
        if args.apply and args.receipts is not None:
            backend = bridge.Backend(owner)
        if not args.files_only:
            with sessions.begin() as session:
                if not args.apply:
                    session.execute(text("SET TRANSACTION READ ONLY"))
                session.execute(text("SET LOCAL lock_timeout='1500ms'"))
                session.execute(text("SET LOCAL statement_timeout='30s'"))
                links = reconcile_vault(
                    session, owner, apply=args.apply, include_cancelled=args.include_cancelled
                )
            print(json.dumps({"apply": args.apply, "links": links}, sort_keys=True), flush=True)
        if args.receipts is not None:
            result = recover_files(
                sessions, owner, args.receipts, backend, args.include_cancelled, args.limit
            )
            print(json.dumps({"local_files": result}, sort_keys=True), flush=True)
    finally:
        if backend is not None:
            backend.close()
        engine.dispose()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--apply",
        action="store_true",
        help="Write confirmed owner links and resume validated local transfers",
    )
    parser.add_argument(
        "--include-cancelled",
        action="store_true",
        help="Also consider explicitly requested cancelled collection items",
    )
    parser.add_argument("--receipts", type=Path, help="Local collection publisher directory")
    parser.add_argument(
        "--check-drafts",
        action="store_true",
        help="Review redundant transfer placeholders after linking",
    )
    parser.add_argument(
        "--files-only", action="store_true", help="Skip general link reconciliation"
    )
    parser.add_argument(
        "--limit",
        type=int,
        default=1,
        help="Maximum local transfers or matches to apply (default one)",
    )
    args = parser.parse_args()
    if args.files_only and not args.receipts:
        parser.error("--files-only requires --receipts")
    if args.check_drafts and (not args.receipts or args.files_only):
        parser.error("--check-drafts requires --receipts and runs separately")
    if not 1 <= args.limit <= 1000:
        parser.error("limit must be between 1 and 1000")
    try:
        run(args)
    except Exception as error:
        # Never log SQL, identifiers, private paths or connection details.
        info = {"error": type(error).__name__}
        cause = getattr(error, "orig", None)
        if cause is not None:
            info["database"] = type(cause).__name__
        print(json.dumps(info), flush=True)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

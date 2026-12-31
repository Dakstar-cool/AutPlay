"""Private original files in Vault. No playback canonical or public catalog publication."""

import hashlib
import json
from collections.abc import Callable
from contextlib import suppress
from dataclasses import asdict
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4, uuid5

from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.media.preservation_acoustics import full_chromaprint
from autplay.adapters.media.tools import (
    FfmpegDecodeValidator,
    FfprobeInspector,
    ValidatedMediaInspector,
)
from autplay.adapters.postgresql.orphan_object_retirement import (
    lock_cas_digest,
    require_cas_unclaimed,
)
from autplay.adapters.postgresql.shared_catalog import OWNER_AUDIO
from autplay.application.job_worker import JobExecutionContext
from autplay.application.preservation_archive import record_version, removed
from autplay.application.preservation_backup import verify_backup
from autplay.application.preservation_copies import record_registry_copy
from autplay.application.preservation_inventory import OWNER_UPLOADS
from autplay.application.preservation_origin import record_print
from autplay.domain.jobs import JobLease, RetryableJobError, TerminalJobError
from autplay.domain.vault import (
    AudioTechnicalMetadata,
    MediaValidationError,
    OpaqueStorageKey,
    Sha256Digest,
    VaultError,
)


def held_file(session: Session, owner: UUID, digest: str) -> tuple[UUID, UUID] | None:
    """An object hash alone conveys neither visibility nor permission to reuse."""
    row = session.execute(
        text(f"""
        SELECT o.vault_object_id, v.audio_variant_id FROM vault.vault_object o
        JOIN vault.audio_variant v USING(vault_object_id)
        WHERE o.sha256=decode(:digest,'hex') AND o.commit_status='COMMITTED'
          AND v.deleted_at IS NULL AND v.validation_status='VALID'
          AND EXISTS (SELECT FROM vault.vault_replica p WHERE p.vault_object_id=o.vault_object_id
                AND p.storage_backend='LOCAL_FILESYSTEM' AND p.storage_key=:digest
                AND p.replica_status='AVAILABLE' AND p.verified_at IS NOT NULL)
          AND (EXISTS (SELECT FROM ({OWNER_AUDIO}) h WHERE h.user_id=:owner
                        AND h.audio_variant_id=v.audio_variant_id)
               OR EXISTS (SELECT FROM ({OWNER_UPLOADS}) u
                    WHERE u.audio_variant_id=v.audio_variant_id
                      AND u.vault_object_id=o.vault_object_id)
               OR EXISTS (SELECT FROM discovery.preservation_version a
                  WHERE a.owner=:owner AND a.variant_id=v.audio_variant_id
                    AND a.object_id=o.vault_object_id AND a.removed_at IS NULL
                    AND a.decision IS DISTINCT FROM 'reject' AND NOT a.corrupt))
        LIMIT 1
    """),
        dict(owner=owner, digest=digest),
    ).first()
    return (row[0], row[1]) if row else None


def _new_variant(
    session: Session, entry: dict[str, Any], size: int, audio: AudioTechnicalMetadata
) -> tuple[UUID, UUID]:
    # Separate recording identities keep an ambiguous title from changing playback
    # or joining a shared release. No external reference or canonical is created.
    params = {
        **asdict(audio),
        "artist": entry["artist"],
        "title": entry["title"],
        "digest": entry["sha256"],
        "size": size,
        "mime": {
            "mov": "audio/mp4",
            "m4a": "audio/mp4",
            "mp3": "audio/mpeg",
            "adts": "audio/aac",
            "matroska": "audio/x-matroska",
        }.get(audio.container, "audio/" + audio.container),
    }
    row = session.execute(
        text("""
        WITH credit AS (
            INSERT INTO catalog.artist_credit(display_name,normalized_name)
            VALUES (:artist,lower(:artist)) RETURNING artist_credit_id
        ), recording AS (
            INSERT INTO catalog.recording(artist_credit_id,title,normalized_title,duration_ms)
            SELECT artist_credit_id,:title,lower(:title),:duration_ms FROM credit
            RETURNING recording_id
        ), obj AS (
            INSERT INTO vault.vault_object(sha256,byte_size,detected_mime_type,
                commit_status,committed_at)
            VALUES (decode(:digest,'hex'),:size,:mime,'COMMITTED',clock_timestamp())
            RETURNING vault_object_id
        ), replica AS (
            INSERT INTO vault.vault_replica(vault_object_id,storage_backend,storage_key,
                replica_status,verified_at)
            SELECT vault_object_id,'LOCAL_FILESYSTEM',:digest,'AVAILABLE',clock_timestamp()
              FROM obj
        )
        INSERT INTO vault.audio_variant(recording_id,vault_object_id,codec,container,
            bitrate_bps,bit_depth,sample_rate_hz,channels,duration_ms,validation_status)
        SELECT recording_id,vault_object_id,:codec,:container,:bitrate_bps,:bit_depth,
            :sample_rate_hz,:channels,:duration_ms,'VALID' FROM recording CROSS JOIN obj
        RETURNING vault_object_id,audio_variant_id
    """),
        params,
    ).one()
    return row[0], row[1]


def link_file(
    session: Session,
    owner: UUID,
    digest: str,
    ids: tuple[UUID, UUID],
    lease: JobLease,
) -> None:
    # Only this event was reauthorized at the publication boundary. Other
    # references to the digest must prove their own grants on reconciliation.
    job_id = lease.fence.job_id
    linked = session.execute(
        text("""
        UPDATE discovery.preservation_version SET object_id=:object_id,variant_id=:variant_id,
          verified_at=clock_timestamp(),corrupt=false,reason=NULL
        WHERE owner=:owner AND digest=:digest AND job_id=:job AND removed_at IS NULL
          AND decision IS DISTINCT FROM 'reject' AND reason IS NULL
          AND event=:event AND revision=:revision
        RETURNING event
    """),
        dict(
            owner=owner,
            digest=digest,
            job=job_id,
            object_id=ids[0],
            variant_id=ids[1],
            event=lease.payload["event"],
            revision=lease.payload["revision"],
        ),
    ).first()
    if not linked:
        raise TerminalJobError("preservation.source_changed")
    session.execute(
        text("""
        UPDATE jobs.job SET checkpoint=coalesce(checkpoint,'{}'::jsonb)
            || jsonb_build_object('downloaded',true) WHERE user_id=:owner AND job_id=:job
    """),
        dict(owner=owner, job=job_id),
    )
    session.execute(
        text("""
        UPDATE discovery.preservation_runtime SET stamp=NULL WHERE owner=:owner AND EXISTS(
          SELECT FROM discovery.preservation_version WHERE owner=:owner AND job_id=:job
            AND object_id IS NULL AND removed_at IS NULL AND reason IS NULL)
    """),
        dict(owner=owner, job=job_id),
    )


def _fence(session: Session, lease: JobLease, revision: str) -> None:
    locked = session.scalar(
        text("""
        SELECT true FROM jobs.job j JOIN account.user_account a ON a.user_id=j.user_id
        JOIN discovery.preservation_version v ON v.owner=j.user_id AND v.job_id=j.job_id
        WHERE j.job_id=:job AND j.user_id=:owner AND j.state='RUNNING'
          AND j.lease_owner=:worker AND j.attempt_count=:attempt
          AND j.cancel_requested_at IS NULL AND j.lease_deadline>clock_timestamp()
          AND a.status='ACTIVE' AND a.deleted_at IS NULL AND a.role='OWNER'
          AND v.event=:event AND v.revision=:revision AND v.removed_at IS NULL
          AND v.decision IS DISTINCT FROM 'reject' AND v.reason IS NULL
        FOR UPDATE OF v,j FOR SHARE OF a
    """),
        dict(
            owner=lease.user_id,
            job=lease.fence.job_id,
            worker=lease.fence.worker_id,
            attempt=lease.fence.attempt_no,
            event=lease.payload["event"],
            revision=revision,
        ),
    )
    if not locked:
        raise TerminalJobError("preservation.source_not_authorized")


def verified(storage: FilesystemVaultStorage, digest: str) -> bool:
    try:
        return storage.verify_object(OpaqueStorageKey(digest)).sha256.hex == digest
    except VaultError:
        return False


class OriginalStore:
    def __init__(
        self,
        storage: FilesystemVaultStorage,
        minimum_free: int = 0,
        *,
        chunk_bytes: int = 1024 * 1024,
    ) -> None:
        self.storage = storage
        self.minimum_free = minimum_free
        self.chunk_bytes = chunk_bytes

    def publish(
        self,
        sessions: sessionmaker[Session],
        owner: UUID,
        lease: JobLease,
        context: JobExecutionContext,
        entry: dict[str, Any],
        guard: Callable[[], Path],
    ) -> None:
        storage = self.storage
        key = OpaqueStorageKey("preserve-" + uuid4().hex)
        try:
            path = guard()
            if storage.available_bytes() < self.minimum_free + path.stat().st_size:
                raise RetryableJobError("preservation.low_space")
            storage.create_staging(key)
            try:
                offset = 0
                with path.open("rb") as stream:
                    while chunk := stream.read(self.chunk_bytes):
                        context.raise_if_cancelled()
                        offset = storage.write_chunk(
                            key,
                            offset=offset,
                            payload=chunk,
                            payload_sha256=Sha256Digest(hashlib.sha256(chunk).digest()),
                        ).next_offset
                proof = storage.verify_staging(key)
                digest = proof.sha256.hex
                if digest != entry["sha256"]:
                    raise TerminalJobError("preservation.original_mismatch")
                audio = ValidatedMediaInspector(
                    FfmpegDecodeValidator("ffmpeg"), FfprobeInspector("ffprobe")
                ).inspect(storage.staging_path_for_media(key))
                if abs(audio.duration_ms - entry["duration_ms"]) > 50:
                    raise TerminalJobError("preservation.version_conflict")
                service = str(entry.get("provider", "")).lower()
                measured = (
                    full_chromaprint(storage.staging_path_for_media(key), digest)
                    if service in {"youtube", "soundcloud"}
                    else None
                )
                context.checkpoint({"stage": "validated"})
                with sessions.begin() as session:
                    lock_cas_digest(session, proof.sha256)
                    require_cas_unclaimed(session, proof.sha256)
                    existing = session.execute(
                        text("""
                        SELECT o.vault_object_id,v.audio_variant_id FROM vault.vault_object o
                        LEFT JOIN vault.audio_variant v ON v.vault_object_id=o.vault_object_id
                          AND v.deleted_at IS NULL AND v.validation_status='VALID'
                          AND o.commit_status='COMMITTED'
                          AND EXISTS(SELECT FROM vault.vault_replica p
                              WHERE p.vault_object_id=o.vault_object_id AND p.storage_key=:digest
                                AND p.storage_backend='LOCAL_FILESYSTEM'
                                AND p.verified_at IS NOT NULL
                                AND p.replica_status='AVAILABLE')
                        WHERE o.sha256=decode(:digest,'hex') FOR UPDATE OF o
                    """),
                        dict(digest=digest),
                    ).first()
                    if existing and not existing[1]:
                        raise RetryableJobError("preservation.vault_pending")
                    guard()
                    _fence(session, lease, str(lease.payload["revision"]))
                    if removed(session, owner, entry):
                        raise TerminalJobError("preservation.removed")
                    if not existing:
                        storage.commit_staging(key, proof)
                    if storage.verify_object(OpaqueStorageKey(digest)) != proof:
                        raise TerminalJobError("preservation.corrupt")
                    ids = (
                        (existing[0], existing[1])
                        if existing
                        else _new_variant(session, entry, proof.byte_size, audio)
                    )
                    link_file(session, owner, digest, ids, lease)
                    if service in {"youtube", "soundcloud"}:
                        record_registry_copy(
                            session,
                            owner,
                            entry["event"],
                            str(lease.payload["revision"]),
                            ids[1],
                            digest,
                            measured=lambda: measured,
                        )
            finally:
                with suppress(VaultError):
                    storage.cleanup_staging(key)
        except MediaValidationError:
            raise TerminalJobError("preservation.invalid_audio") from None
        except OSError, VaultError:
            raise RetryableJobError("preservation.vault_pending") from None


def retain_uploads(session: Session, owner: UUID) -> None:
    """Pin owner uploads once, without guessing an edition from a playback match."""
    args = {"owner": owner, "bridge": uuid5(owner, "autplay-acquisition-vault-bridge-v1")}
    uploads = session.execute(
        text(f"""
        SELECT DISTINCT ON (o.vault_object_id) u.*,r.title,r.version_text,
            c.display_name AS artist,encode(o.sha256,'hex') AS digest
        FROM ({OWNER_UPLOADS}) u JOIN vault.upload_session s USING(upload_session_id)
        JOIN vault.vault_object o ON o.vault_object_id=u.vault_object_id
        JOIN catalog.recording r ON r.recording_id=u.recording_id
        JOIN catalog.artist_credit c ON c.artist_credit_id=r.artist_credit_id
        WHERE s.device_id<>:bridge AND s.source_candidate_id IS NULL
          AND s.source_internet_acquisition_id IS NULL
          AND NOT EXISTS (SELECT FROM discovery.preservation_version a
            WHERE a.owner=:owner AND a.object_id=o.vault_object_id)
        ORDER BY o.vault_object_id,u.completed_at,u.upload_session_id
    """),
        args,
    ).mappings()
    for upload in uploads:
        event = "upload-" + str(upload["upload_session_id"])
        doc = dict(
            event=event,
            artist=upload["artist"],
            title=upload["title"],
            version=upload["version_text"] or "",
            source="upload",
            provenance="upload",
            object_id=str(upload["upload_session_id"]),
            grant_id=str(upload["upload_session_id"]),
            sha256=upload["digest"],
            duration_ms=upload["duration_ms"],
            recording_id=str(upload["recording_id"]),
            kind="track",
            status="active",
            confidence="review",
            reason="edition_unconfirmed",
            date="",
            scope="upload",
            url="",
        )
        session.execute(
            text("""
            INSERT INTO discovery.preservation_case(owner,event,document)
            VALUES (:owner,:event,cast(:doc AS jsonb)) ON CONFLICT DO NOTHING
        """),
            dict(owner=owner, event=event, doc=json.dumps(doc)),
        )
        version = record_version(session, owner, doc, "edition_unconfirmed")
        session.execute(
            text("""
            UPDATE discovery.preservation_version SET object_id=:object_id,variant_id=:variant
            WHERE owner=:owner AND event=:event AND revision=:revision AND removed_at IS NULL
        """),
            dict(
                owner=owner,
                event=event,
                object_id=upload["vault_object_id"],
                variant=upload["audio_variant_id"],
                revision=version["revision"],
            ),
        )
    # A worker can supply the print after the upload was pinned, including for
    # archives created before print history existed. Only hashes leave PostgreSQL.
    prints = session.execute(
        text("""
        SELECT a.event,a.revision,a.document->>'object_id' AS upload_id,
               concat('vault:',f.algorithm,':',f.algorithm_version) AS algorithm,
               encode(sha256(f.fingerprint_payload),'hex') AS digest
        FROM discovery.preservation_version a
        JOIN vault.audio_variant v ON v.audio_variant_id=a.variant_id
            AND v.vault_object_id=a.object_id AND v.validation_status='VALID'
            AND v.deleted_at IS NULL
        JOIN vault.vault_object o ON o.vault_object_id=a.object_id
            AND o.commit_status='COMMITTED' AND encode(o.sha256,'hex')=a.digest
        JOIN vault.audio_fingerprint f ON f.audio_variant_id=v.audio_variant_id
        WHERE a.owner=:owner AND a.document->>'source'='upload'
          AND a.event='upload-' || (a.document->>'object_id')
          AND a.removed_at IS NULL AND a.decision IS DISTINCT FROM 'reject' AND NOT a.corrupt
          AND octet_length(f.fingerprint_payload)>0
          AND f.algorithm ~ '^[A-Za-z0-9._+-]+$' AND f.algorithm_version ~ '^[A-Za-z0-9._+-]+$'
          AND NOT EXISTS (
              SELECT FROM discovery.preservation_print h
              WHERE h.owner=a.owner AND h.source='upload'
                AND h.object_id=a.document->>'object_id'
                AND h.algorithm=concat('vault:',f.algorithm,':',f.algorithm_version)
          )
        ORDER BY a.event,f.algorithm,f.algorithm_version
        FOR UPDATE OF a
    """),
        args,
    )
    for sample in prints:
        record_print(
            session,
            owner,
            sample.event,
            sample.revision,
            dict(
                source="upload",
                object_id=sample.upload_id,
                acoustic_algorithm=sample.algorithm,
                acoustic_hash=sample.digest,
            ),
        )


def audit_originals(
    session: Session, owner: UUID, storage: FilesystemVaultStorage, root: Path
) -> dict[str, tuple[bool, bool]]:
    """Hash each distinct object once and prove backups only by isolated restore."""
    rows = session.execute(
        text("""
        SELECT a.digest, bool_or(o.commit_status='COMMITTED' AND v.validation_status='VALID'
            AND v.deleted_at IS NULL AND o.sha256=decode(a.digest,'hex')
            AND EXISTS (SELECT FROM vault.vault_replica p WHERE p.vault_object_id=a.object_id
              AND p.storage_key=a.digest AND p.storage_backend='LOCAL_FILESYSTEM'
              AND p.replica_status='AVAILABLE' AND p.verified_at IS NOT NULL))
        FROM discovery.preservation_version a
        JOIN vault.vault_object o ON o.vault_object_id=a.object_id
        LEFT JOIN vault.audio_variant v ON v.audio_variant_id=a.variant_id
            AND v.vault_object_id=a.object_id
        WHERE a.owner=:owner AND a.object_id IS NOT NULL AND a.removed_at IS NULL
          AND a.decision IS DISTINCT FROM 'reject'
        GROUP BY a.digest
    """),
        dict(owner=owner),
    ).all()
    proofs = {}
    for digest, available in rows:
        valid = bool(available and verified(storage, digest))
        restored = verify_backup(root, digest)
        proofs[digest] = (valid, restored)
        session.execute(
            text("""
            UPDATE discovery.preservation_version SET corrupt=NOT :valid,
              verified_at=CASE WHEN :valid THEN clock_timestamp() END,
              restored_at=CASE WHEN :restored THEN clock_timestamp() END
            WHERE owner=:owner AND digest=:digest AND object_id IS NOT NULL AND removed_at IS NULL
        """),
            dict(owner=owner, digest=digest, valid=valid, restored=restored),
        )
    return proofs

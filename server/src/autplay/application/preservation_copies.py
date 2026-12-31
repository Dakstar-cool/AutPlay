"""Private, byte-bound publication evidence. Never infer a publication from search hits."""

import binascii
import re
from collections.abc import Callable
from pathlib import Path
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.adapters.media.preservation_acoustics import full_chromaprint
from autplay.application.preservation_inventory import OWNER_UPLOADS
from autplay.domain.recording_upgrade import decode_chromaprint

type Document = dict[str, Any]
_SERVICES = {"yt_dlp": "youtube", "youtube": "youtube", "soundcloud": "soundcloud"}


def publication_id(provider: str, value: object) -> str:
    """SoundCloud permalinks can change. Only the numeric track ID is stable here."""
    if not isinstance(value, str):
        return ""
    if provider == "youtube" and re.fullmatch(r"[A-Za-z0-9_-]{11}", value):
        return value
    if provider == "soundcloud" and re.fullmatch(r"[1-9][0-9]{0,18}", value):
        return value
    return ""


def full_print(payload: bytes | None, duration_ms: int) -> bytes | None:
    """Check the encoded algorithm, the actual frame count and signal diversity."""
    if not isinstance(payload, bytes) or not payload or duration_ms <= 0:
        return None
    try:
        words = decode_chromaprint(payload)
    except ValueError, binascii.Error, StopIteration:
        return None
    expected = round(duration_ms * 11025 / 1365000) - 21
    if expected < 1 or abs(len(words) - expected) > 2 or len(set(words)) < 3:
        return None
    return payload


# A canonical recording can change. Resolve the specific receipt bytes, even after
# an upgrade, and require a verified replica and this owner's own acquisition.
_FILE = """
    SELECT v.duration_ms, o.byte_size, f.fingerprint_payload
    FROM vault.vault_object o JOIN vault.audio_variant v USING(vault_object_id)
    LEFT JOIN vault.audio_fingerprint f ON f.audio_variant_id=v.audio_variant_id
      AND f.algorithm='chromaprint' AND f.algorithm_version='1.6.1'
    WHERE o.sha256=decode(:digest,'hex') AND o.commit_status='COMMITTED'
      AND o.verification_error IS NULL AND v.validation_status='VALID' AND v.deleted_at IS NULL
      AND EXISTS(SELECT FROM account.user_account a WHERE a.user_id=:owner
          AND a.role='OWNER' AND a.status='ACTIVE' AND a.deleted_at IS NULL)
      AND EXISTS(SELECT FROM vault.vault_replica p WHERE p.vault_object_id=o.vault_object_id
          AND p.storage_backend='LOCAL_FILESYSTEM' AND p.storage_key=:digest
          AND p.replica_status='AVAILABLE' AND p.verified_at IS NOT NULL)
"""
_RECEIPT = text(
    _FILE
    + f"""
      AND o.byte_size=:size
      AND (CAST(:variant AS uuid) IS NULL OR v.audio_variant_id=:variant)
      AND EXISTS(SELECT FROM ({OWNER_UPLOADS}) u
          JOIN vault.upload_session s USING(upload_session_id)
          WHERE s.device_id=:bridge AND u.audio_variant_id=v.audio_variant_id
          AND u.vault_object_id=o.vault_object_id)
    ORDER BY f.fingerprint_payload IS NULL, v.audio_variant_id LIMIT 1
"""
)
_REGISTRY = text(
    _FILE
    + """
      AND v.audio_variant_id=:variant
      AND EXISTS(SELECT FROM discovery.preservation_version a
          WHERE a.owner=:owner AND a.variant_id=v.audio_variant_id
          AND a.object_id=o.vault_object_id AND a.digest=:digest
          AND a.event=:event AND a.revision=:revision
          AND a.removed_at IS NULL AND a.decision IS DISTINCT FROM 'reject'
          AND a.reason IS NULL AND NOT a.corrupt AND a.verified_at IS NOT NULL)
"""
)


def _save(
    session: Session,
    owner: UUID,
    provider: str,
    identifier: str,
    digest: str,
    proof: str,
    size: int,
    duration_ms: int,
    payload: bytes | None,
) -> str:
    """One row per publication and file. Fill gaps but never replace a complete print."""
    data = dict(
        owner=owner,
        provider=provider,
        identifier=identifier,
        digest=digest,
        size=size,
        duration=duration_ms,
        proof=proof,
        payload=payload,
    )
    session.execute(
        text("SELECT pg_advisory_xact_lock(hashtextextended(CAST(:owner AS text), 22))"),
        {"owner": owner},
    )
    # A missing ID describes a gap, not an additional publication. Several real
    # publications can legitimately share one set of bytes.
    if payload:
        # Even a receipt without an ID can fill a gap for the same verified bytes.
        session.execute(
            text("""
            UPDATE discovery.preservation_copy
            SET fingerprint_payload=:payload, fingerprint_at=clock_timestamp()
            WHERE owner=:owner AND digest=:digest AND byte_size=:size AND duration_ms=:duration
              AND fingerprint_payload IS NULL AND (provider,publication_id)<>(:provider,:identifier)
        """),
            data,
        )
    else:
        # A concurrent publication may have finished while waiting for the lock.
        data["payload"] = _known_print(session, owner, digest, size, duration_ms)
    if identifier:
        previous = session.scalar(
            text("""
            DELETE FROM discovery.preservation_copy
            WHERE owner=:owner AND digest=:digest AND provider=:provider AND publication_id=''
            RETURNING fingerprint_payload
        """),
            data,
        )
        if not data["payload"] and previous:
            data["payload"] = full_print(previous, duration_ms)
    elif session.scalar(
        text("""SELECT EXISTS(SELECT FROM discovery.preservation_copy
            WHERE owner=:owner AND digest=:digest AND provider=:provider AND publication_id<>'')
        """),
        data,
    ):
        return "unchanged"
    changed = session.execute(
        text("""
        INSERT INTO discovery.preservation_copy AS c
          (owner,provider,publication_id,digest,byte_size,duration_ms,proof,
           fingerprint_payload,fingerprint_at)
        VALUES (:owner,:provider,:identifier,:digest,:size,:duration,:proof,
           :payload,CASE WHEN CAST(:payload AS bytea) IS NOT NULL THEN clock_timestamp() END)
        ON CONFLICT(owner,provider,publication_id,digest) DO UPDATE SET
          fingerprint_payload=coalesce(c.fingerprint_payload,excluded.fingerprint_payload),
          fingerprint_at=coalesce(c.fingerprint_at,excluded.fingerprint_at),
          proof=CASE WHEN excluded.proof='receipt' THEN 'receipt' ELSE c.proof END
        WHERE ((c.fingerprint_payload IS NULL AND excluded.fingerprint_payload IS NOT NULL)
            OR (excluded.proof='receipt' AND c.proof='registry'))
          AND c.byte_size=excluded.byte_size AND c.duration_ms=excluded.duration_ms
        RETURNING publication_id, fingerprint_at
    """),
        data,
    ).first()
    if not changed:
        return "unchanged"
    if not changed.publication_id:
        return "missing_id"
    return "ready" if changed.fingerprint_at else "missing_print"


def _known_print(
    session: Session, owner: UUID, digest: str, size: int, duration: int
) -> bytes | None:
    payload: bytes | None = session.scalar(
        text("""
        SELECT fingerprint_payload FROM discovery.preservation_copy
        WHERE owner=:owner AND digest=:digest AND fingerprint_at IS NOT NULL
          AND byte_size=:size AND duration_ms=:duration LIMIT 1
    """),
        dict(owner=owner, digest=digest, size=size, duration=duration),
    )
    return full_print(payload, duration)


def record_receipt(
    session: Session,
    owner: UUID,
    provider: str,
    metadata: Document | None,
    digest: str,
    size: int,
    *,
    variant: UUID | None = None,
    preview: bool = False,
    audio: Path | None = None,
    permitted: Callable[[], bool] | None = None,
) -> str:
    """Called only for verified publications or entries in the owner's sealed index."""
    service = _SERVICES.get(provider)
    if not service:
        return "unsupported"
    if (
        type(size) is not int
        or size <= 0
        or not isinstance(digest, str)
        or not re.fullmatch("[a-f0-9]{64}", digest)
    ):
        return "invalid"
    identifier = ""
    if metadata and metadata.get("provider") == service.upper():
        identifier = publication_id(service, metadata.get("source_id"))
    row = session.execute(
        _RECEIPT,
        dict(
            owner=owner,
            bridge=uuid5(owner, "autplay-acquisition-vault-bridge-v1"),
            digest=digest,
            size=size,
            variant=variant,
        ),
    ).first()
    if not row:
        return "unverified"
    payload = full_print(row.fingerprint_payload, row.duration_ms)
    if not payload:
        payload = _known_print(session, owner, digest, row.byte_size, row.duration_ms)
    if preview:
        if not identifier:
            return "missing_id"
        return "ready" if payload else "missing_print"
    if permitted and not permitted():
        return "disabled"
    if not payload and audio is not None:
        payload = full_print(full_chromaprint(audio, digest), row.duration_ms)
        if permitted and not permitted():
            return "disabled"
    return _save(
        session,
        owner,
        service,
        identifier,
        digest,
        "receipt",
        row.byte_size,
        row.duration_ms,
        payload,
    )


def refresh_receipt_prints(session: Session, owner: UUID) -> None:
    """Media inspection can finish after the bridge transaction commits."""
    rows = session.execute(
        text(f"""
        SELECT DISTINCT c.digest,c.byte_size,f.fingerprint_payload,c.duration_ms
        FROM discovery.preservation_copy c
        JOIN vault.vault_object o ON o.sha256=decode(c.digest,'hex') AND o.byte_size=c.byte_size
        JOIN ({OWNER_UPLOADS}) u ON u.vault_object_id=o.vault_object_id
        JOIN vault.upload_session s ON s.upload_session_id=u.upload_session_id
          AND s.device_id=:bridge
        JOIN vault.audio_fingerprint f ON f.audio_variant_id=u.audio_variant_id
          AND f.algorithm='chromaprint' AND f.algorithm_version='1.6.1'
        WHERE c.owner=:owner AND c.proof='receipt' AND c.fingerprint_at IS NULL
          AND u.duration_ms=c.duration_ms AND o.verification_error IS NULL
          AND EXISTS(SELECT FROM account.user_account a WHERE a.user_id=c.owner
              AND a.role='OWNER' AND a.status='ACTIVE' AND a.deleted_at IS NULL)
          AND EXISTS(SELECT FROM vault.vault_replica p WHERE p.vault_object_id=o.vault_object_id
              AND p.storage_backend='LOCAL_FILESYSTEM' AND p.storage_key=c.digest
              AND p.replica_status='AVAILABLE' AND p.verified_at IS NOT NULL)
        ORDER BY c.digest
    """),
        dict(owner=owner, bridge=uuid5(owner, "autplay-acquisition-vault-bridge-v1")),
    )
    for row in rows:
        payload = full_print(row.fingerprint_payload, row.duration_ms)
        if payload:
            session.execute(
                text("""
                UPDATE discovery.preservation_copy
                SET fingerprint_payload=:payload, fingerprint_at=clock_timestamp()
                WHERE owner=:owner AND digest=:digest AND byte_size=:size AND duration_ms=:duration
                  AND fingerprint_payload IS NULL
            """),
                dict(
                    owner=owner,
                    digest=row.digest,
                    size=row.byte_size,
                    duration=row.duration_ms,
                    payload=payload,
                ),
            )


def record_registry_copy(
    session: Session,
    owner: UUID,
    event: str,
    revision: str,
    variant: UUID,
    digest: str,
    *,
    measured: Callable[[], bytes | None] | None = None,
    permitted: Callable[[], bool] | None = None,
) -> None:
    doc = session.scalar(
        text("""SELECT document FROM discovery.preservation_version
             WHERE owner=:owner AND event=:event AND revision=:revision
               AND digest=:digest AND variant_id=:variant AND removed_at IS NULL
             FOR UPDATE"""),
        dict(owner=owner, event=event, revision=revision, digest=digest, variant=variant),
    )
    if not doc or doc.get("provenance") != "trusted_catalog" or not doc.get("allow_vault"):
        return
    provider = str(doc.get("provider", "")).lower()
    if provider not in ("youtube", "soundcloud"):
        return
    identifier = publication_id(provider, doc.get("provider_object_id"))
    row = session.execute(
        _REGISTRY, dict(owner=owner, variant=variant, event=event, revision=revision, digest=digest)
    ).first()
    if row:
        payload = full_print(row.fingerprint_payload, row.duration_ms)
        if not payload:
            payload = _known_print(session, owner, digest, row.byte_size, row.duration_ms)
        if not payload and measured:
            payload = full_print(measured(), row.duration_ms)
        if permitted and not permitted():
            return
        _save(
            session,
            owner,
            provider,
            identifier,
            digest,
            "registry",
            row.byte_size,
            row.duration_ms,
            payload,
        )


def copy_report(session: Session, owner: UUID) -> Document:
    """Expose counts and identifiers, never the acoustic payload or a local file path."""
    summary = (
        session.execute(
            text("""
            SELECT count(*) AS total,
                count(*) FILTER(WHERE publication_id<>'' AND fingerprint_at IS NOT NULL) AS ready,
                count(*) FILTER(WHERE publication_id='') AS missing_id,
                count(*) FILTER(WHERE fingerprint_at IS NULL) AS missing_print
            FROM discovery.preservation_copy WHERE owner=:owner
        """),
            dict(owner=owner),
        )
        .mappings()
        .one()
    )
    recent = session.execute(
        text("""
            SELECT provider,publication_id,digest,duration_ms,proof,
              fingerprint_at IS NOT NULL AS "full"
            FROM discovery.preservation_copy WHERE owner=:owner
            ORDER BY created_at DESC,provider,publication_id,digest LIMIT 50
        """),
        dict(owner=owner),
    ).mappings()
    return {**summary, "recent": [dict(r) for r in recent]}

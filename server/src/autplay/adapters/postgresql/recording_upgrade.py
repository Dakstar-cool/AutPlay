"""Route verified owner-bridge upgrades to an existing recording, never by title alone."""

import json
import re
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from uuid import UUID

from sqlalchemy import select, text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import (
    AudioFingerprintRow,
    AudioVariantRow,
    RecordingCanonicalVariantRow,
    VaultObjectRow,
)
from autplay.adapters.postgresql.recording_reference import VERSION, evidence
from autplay.domain.import_identity import normalize_text
from autplay.domain.music_variations import cover_evidence, variation_kind
from autplay.domain.recording_evidence import MIN_SCORE, reference_bitrate
from autplay.domain.recording_upgrade import Audio, compare

POLICY = "acquisition-verified-upload-v1"


class UpgradeReview(ValueError):
    """Matching metadata without sufficient authority or corroborating audio."""


def _review(root: Path | None, digest: str, fields: dict[str, Any], size: int) -> dict[str, Any]:
    if root is None or not re.fullmatch("[a-f0-9]{64}", digest):
        raise UpgradeReview("upgrade_evidence_missing")
    path = root / "reviews" / (digest + ".json")
    if not path.is_file() or path.is_symlink() or path.stat().st_size > 4_000_000:
        raise UpgradeReview("upgrade_evidence_missing")
    try:
        job: dict[str, Any] = json.loads(path.read_bytes())
        if (
            job["sha256"] == digest
            and job["audio_bytes"] == size
            and job["decision"] == "matched"
            and job["status"] == "strong"
            and job["version_check"] == "checked"
            and job["official"] is True
            and job["artist_title"] is True
            and job["conflicting"] is False
            and not job["cover"]
            and not cover_evidence(fields)
            and not cover_evidence(job["tags"])
            and job["signal"]["reasons"] == []
            and type(job["score"]) in (int, float)
            and MIN_SCORE <= job["score"] <= 1
            and reference_bitrate(job["bitrate_bps"])
            and isinstance(job["isrcs"], list)
            and 1 <= len(job["isrcs"]) <= 64
            and all(re.fullmatch("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", i) for i in job["isrcs"])
            and abs(job["seconds"] * 1000 - fields["duration_ms"]) <= 2000
            and all(
                normalize_text(job[k]) == normalize_text(fields[k]) for k in ("artist", "title")
            )
            and not variation_kind(None, False, None, None, fields["title"])
            and isinstance(job["fingerprint"], str)
            and re.fullmatch("[A-Za-z0-9_-]{20,65536}", job["fingerprint"])
        ):
            UUID(job["mbid"])
            return job
    except ValueError, KeyError, TypeError, AttributeError, OverflowError:
        pass
    raise UpgradeReview("upgrade_evidence_invalid")


# Only existing, playable owner entries are eligible. The original acquisition
# must belong to this same bridge device. Never borrow another account's handles.
_TARGETS = """
    SELECT DISTINCT ON (r.recording_id)
        r.recording_id, u.user_track_ref_id, l.library_entry_id,
        v.audio_variant_id, v.bitrate_bps, o.sha256, c.policy_version,
        r.recording_kind, r.version_text, s.upload_session_id
    FROM catalog.recording r
    JOIN catalog.artist_credit a USING(artist_credit_id)
    JOIN library.user_track_ref u ON u.recording_id=r.recording_id
    JOIN library.library_entry l ON l.user_track_ref_id=u.user_track_ref_id
          AND l.user_id=u.user_id
    JOIN vault.recording_canonical_variant c ON c.recording_id=r.recording_id
    JOIN vault.audio_variant v ON v.audio_variant_id=c.audio_variant_id
          AND v.recording_id=c.recording_id
    JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id
    LEFT JOIN vault.upload_session s ON s.audio_variant_id=v.audio_variant_id
          AND s.upload_session_id::text=c.reason->>'upload_session_id'
          AND s.user_id=:owner AND s.device_id=:device
          AND s.state IN ('COMMITTED','REUSED') AND s.computed_sha256=o.sha256
    WHERE a.normalized_name=:artist AND r.normalized_title=:title
      AND u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
      AND l.removed_at IS NULL AND l.availability_status='VAULT'
      AND r.deleted_at IS NULL AND v.deleted_at IS NULL AND v.validation_status='VALID'
      AND o.commit_status='COMMITTED' AND abs(v.duration_ms-:duration)<=2000
      AND NOT EXISTS (SELECT FROM identity.recording_redirect rr
                      WHERE rr.source_recording_id=r.recording_id)
      AND EXISTS (SELECT FROM vault.vault_replica vr WHERE vr.vault_object_id=o.vault_object_id
          AND vr.replica_status='AVAILABLE' AND vr.storage_backend='LOCAL_FILESYSTEM'
          AND vr.verified_at IS NOT NULL)
    ORDER BY r.recording_id, l.library_entry_id
    LIMIT 2
"""


def _print(session: Session, variant: UUID) -> bytes | None:
    return session.scalar(
        select(AudioFingerprintRow.fingerprint_payload).where(
            AudioFingerprintRow.audio_variant_id == variant,
            AudioFingerprintRow.algorithm == "chromaprint",
            AudioFingerprintRow.algorithm_version == "1.6.1",
        )
    )


def route(
    session: Session,
    owner: UUID,
    device: UUID,
    fields: dict[str, Any],
    digest: str,
    size: int,
    acoustic: Path | None,
) -> dict[str, Any] | None:
    rows = (
        session.execute(
            text(_TARGETS),
            dict(
                owner=owner,
                device=device,
                artist=normalize_text(fields["artist"]),
                title=normalize_text(fields["title"]),
                duration=fields["duration_ms"],
            ),
        )
        .mappings()
        .all()
    )
    if not rows:
        return None
    identical = [r for r in rows if r["sha256"].hex() == digest]
    if len(identical or rows) != 1:
        raise UpgradeReview("upgrade_ambiguous_recording")
    row = (identical or rows)[0]
    variant = row["audio_variant_id"]
    target = dict(
        recording_id=str(row["recording_id"]),
        library_id=str(row["library_entry_id"]),
        ref_id=str(row["user_track_ref_id"]),
        previous_variant_id=str(variant),
    )
    if identical:
        return dict(
            target, state="PUBLISHED", variant_id=str(variant), quality_decision="identical"
        )
    if (
        row["policy_version"] != POLICY
        or session.scalar(
            text("""
                SELECT EXISTS(SELECT FROM discovery.preservation_version
                  WHERE variant_id=:old AND removed_at IS NULL
                    AND decision IS DISTINCT FROM 'reject')
            """),
            {"old": variant},
        )
        or not row["upload_session_id"]
        or row["recording_kind"] not in ("STUDIO", "UNKNOWN")
        or row["version_text"]
    ):
        raise UpgradeReview("upgrade_protected_recording")
    job = _review(acoustic, digest, fields, size)
    if acoustic is not None:
        strict = session.execute(
            select(AudioFingerprintRow.quality_flags).where(
                AudioFingerprintRow.audio_variant_id == variant,
                AudioFingerprintRow.algorithm_version == VERSION,
                AudioFingerprintRow.algorithm == "chromaprint",
            )
        ).one_or_none()
        if strict:
            flags = strict[0]
            old = flags.get("recording_reference") if isinstance(flags, dict) else None
            new = evidence(acoustic, digest, fields["artist"], fields["title"])
            if (
                not isinstance(old, dict)
                or not new
                or any(old.get(k) != new[k] for k in ("mbid", "isrc"))
            ):
                raise UpgradeReview("upgrade_reference_conflict")
    if not compare(
        _print(session, variant),
        job["fingerprint"].encode("ascii"),
        duration_ms=fields["duration_ms"],
        preview=True,
    ):
        raise UpgradeReview("upgrade_prefix_mismatch")
    if not row["bitrate_bps"] or job["bitrate_bps"] < row["bitrate_bps"] * 1.05:
        return dict(target, state="PUBLISHED", variant_id=str(variant), quality_decision="kept")
    return dict(target, state="UPLOADING")


def _audio(session: Session, recording: UUID, variant: UUID) -> Audio:
    row = session.scalar(
        select(AudioVariantRow)
        .join(VaultObjectRow, VaultObjectRow.vault_object_id == AudioVariantRow.vault_object_id)
        .where(
            AudioVariantRow.audio_variant_id == variant,
            AudioVariantRow.recording_id == recording,
            AudioVariantRow.validation_status == "VALID",
            AudioVariantRow.deleted_at.is_(None),
            VaultObjectRow.commit_status == "COMMITTED",
        )
        .with_for_update()
    )
    if row is None:
        raise UpgradeReview("upgrade_variant_unavailable")
    return Audio(row.codec, row.bitrate_bps, row.channels, row.sample_rate_hz, row.duration_ms)


def _publish_replacement(session: Session, recording: UUID, old: UUID, new: UUID) -> None:
    # Preserve the UUID used by current playlist handles. A private entry stays
    # private. Only an enabled, exact, operator-published variant can be retargeted.
    session.execute(
        text("""
        UPDATE identity.external_reference x SET external_id=:new, last_seen_at=now()
        FROM identity.source_provider p
        WHERE x.provider_id=p.provider_id AND p.provider_key='autplay.server-catalog'
          AND p.enabled AND p.deleted_at IS NULL AND 'STREAM'=ANY(p.capabilities)
          AND x.external_entity_type='AUDIO_VARIANT' AND x.market_scope='GLOBAL'
          AND x.deleted_at IS NULL AND x.recording_id=:recording AND x.external_id=:old
        """),
        dict(new=str(new), old=str(old), recording=recording),
    )


def upgrade(
    session: Session,
    *,
    owner: UUID,
    device: UUID,
    recording: UUID,
    ref: UUID,
    library: UUID,
    variant: UUID,
    upload: UUID,
    digest: str,
    size: int,
    fields: dict[str, Any],
    acoustic: Path | None,
) -> str:
    """Compare again under the canonical lock. A stale completion cannot downgrade a winner."""
    canonical = session.scalar(
        select(RecordingCanonicalVariantRow)
        .where(RecordingCanonicalVariantRow.recording_id == recording)
        .with_for_update()
    )
    if not canonical or canonical.policy_version != POLICY:
        raise UpgradeReview("upgrade_protected_recording")
    old = canonical.audio_variant_id
    if old == variant:
        return "replayed"
    current = route(session, owner, device, fields, digest, size, acoustic)
    if not current or (
        current["recording_id"],
        current["ref_id"],
        current["library_id"],
        current["previous_variant_id"],
    ) != (str(recording), str(ref), str(library), str(old)):
        raise UpgradeReview("upgrade_target_changed")
    if current["state"] == "PUBLISHED":
        return "kept"
    previous = _audio(session, recording, old)
    candidate = _audio(session, recording, variant)
    if not candidate.improves(previous):
        return "kept"
    match = compare(
        _print(session, old), _print(session, variant), duration_ms=candidate.duration_ms
    )
    if not match:
        raise UpgradeReview("upgrade_full_fingerprint_mismatch")
    # Playback eligibility is not permission to replace a strict reference
    # with an ambiguous edition.
    strict: dict[UUID, dict[str, Any]] = {}
    for identity, flags in session.execute(
        select(AudioFingerprintRow.audio_variant_id, AudioFingerprintRow.quality_flags).where(
            AudioFingerprintRow.audio_variant_id.in_([old, variant]),
            AudioFingerprintRow.algorithm_version == VERSION,
            AudioFingerprintRow.algorithm == "chromaprint",
        )
    ):
        proof = flags.get("recording_reference") if isinstance(flags, dict) else None
        if not isinstance(proof, dict):
            raise UpgradeReview("upgrade_reference_conflict")
        strict[identity] = proof
    if old in strict:
        before, after = strict[old], strict.get(variant, {})
        if any(not before.get(k) or before[k] != after.get(k) for k in ("mbid", "isrc")):
            raise UpgradeReview("upgrade_reference_conflict")
    _publish_replacement(session, recording, old, variant)
    canonical.audio_variant_id = variant
    canonical.selected_at = datetime.now(UTC)
    canonical.reason = {
        "upload_session_id": str(upload),
        "previous_variant_id": str(old),
        "previous_bps": previous.bps,
        "bps": candidate.bps,
        "agreement": round(match.agreement, 6),
        "weakest_third": round(match.weakest, 6),
        "rule": "same-recording-bitrate-v1",
    }
    return "upgraded"

"""Promote verified queue evidence only for an exact, committed Vault object."""

import json
import re
from pathlib import Path
from typing import Any
from uuid import UUID

from sqlalchemy import select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import AudioFingerprintRow, AudioVariantRow, VaultObjectRow
from autplay.domain.music_variations import cover_evidence
from autplay.domain.recording_evidence import MIN_REFERENCE_BPS, MIN_SCORE, key, reference_bitrate

VERSION = "acoustid-120s-v1"


def _validated(
    payload: bytes | None, flags: object, digest: str, artist: str, title: str, duration: int
) -> dict[str, Any] | None:
    if (
        not isinstance(flags, dict)
        or not payload
        or not re.fullmatch(rb"AQ[A-Za-z0-9_-]{18,65534}", payload)
    ):
        return None
    proof = flags.get("recording_reference")
    if not isinstance(proof, dict):
        return None
    try:
        if (
            proof["sha256"] != digest
            or not key(artist)
            or not key(title)
            or key(proof["artist"]) != key(artist)
            or key(proof["title"]) != key(title)
            or type(proof["duration_ms"]) is not int
            or abs(proof["duration_ms"] - duration) > 2000
            or type(proof["score"]) not in (int, float)
            or not MIN_SCORE <= proof["score"] <= 1
            or not re.fullmatch("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", proof["isrc"])
            or cover_evidence(proof)
            or cover_evidence({"artist": artist, "title": title})
        ):
            return None
        identities = {k: str(UUID(proof[k])) for k in ("mbid", "acoustid", "work", "release")}
        return identities | {
            "isrc": proof["isrc"],
            "score": proof["score"],
            "fingerprint": payload.decode("ascii"),
        }
    except ValueError, TypeError, KeyError, AttributeError:
        return None


def lookup_reference(
    session: Session, digest: str, size: int, artist: str, title: str, seconds: float
) -> dict[str, Any] | None:
    """Only reuse a verified reference for the same complete, committed audio object."""
    duration = round(seconds * 1000)
    if not re.fullmatch("[0-9a-f]{64}", digest) or not size or duration <= 0:
        return None
    row = session.execute(
        select(AudioFingerprintRow.fingerprint_payload, AudioFingerprintRow.quality_flags)
        .join(
            AudioVariantRow,
            AudioVariantRow.audio_variant_id == AudioFingerprintRow.audio_variant_id,
        )
        .join(VaultObjectRow, VaultObjectRow.vault_object_id == AudioVariantRow.vault_object_id)
        .where(
            VaultObjectRow.sha256 == bytes.fromhex(digest),
            VaultObjectRow.byte_size == size,
            VaultObjectRow.commit_status == "COMMITTED",
            AudioVariantRow.deleted_at.is_(None),
            AudioVariantRow.validation_status == "VALID",
            AudioVariantRow.duration_ms.between(duration - 2000, duration + 2000),
            AudioVariantRow.bitrate_bps >= MIN_REFERENCE_BPS,
            AudioFingerprintRow.algorithm == "chromaprint",
            AudioFingerprintRow.algorithm_version == VERSION,
            AudioFingerprintRow.duration_ms == AudioVariantRow.duration_ms,
        )
    ).one_or_none()
    if row is None:
        return None
    return _validated(row[0], row[1], digest, artist, title, duration)


def evidence(state: Path, digest: str, artist: str, title: str) -> dict[str, Any] | None:
    if not re.fullmatch("[0-9a-f]{64}", digest):
        return None
    path = state / "reviews" / (digest + ".json")
    if not path.is_file() or path.is_symlink() or path.stat().st_size > 4_000_000:
        return None
    try:
        job = json.loads(path.read_bytes())
        if (
            job["sha256"] != digest
            or not reference_bitrate(job.get("bitrate_bps"))
            or job.get("version_check") != "checked"
            or job["status"] != "strong"
            or job["reference"] is not True
            or job["unique"] is not True
            or job["official"] is not True
            or job["conflicting"] is not False
            or job["decision"] != "matched"
            or job["signal"]["reasons"] != []
            or job["cover"]
            or not MIN_SCORE <= job["score"] <= 1
            or len(job["isrcs"]) != 1
            or not re.fullmatch("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", job["isrcs"][0])
            or not re.fullmatch("[a-zA-Z0-9_-]{20,65536}", job["fingerprint"])
            or key(job["artist"]) != key(artist)
            or key(job["title"]) != key(title)
            or cover_evidence({"artist": artist, "title": title})
            or cover_evidence(job["tags"])
        ):
            return None
        return {k: str(UUID(job[k])) for k in ("mbid", "acoustid", "work", "release")} | {
            "isrc": job["isrcs"][0],
            "score": job["score"],
            "sha256": digest,
            "artist": artist,
            "title": title,
            "fingerprint": job["fingerprint"],
            "duration_ms": round(job["seconds"] * 1000),
            "bitrate_bps": job["bitrate_bps"],
        }
    except ValueError, TypeError, KeyError, AttributeError, OverflowError:
        return None


def promote(
    session: Session, variant: UUID, state: Path, digest: str, artist: str, title: str
) -> bool:
    proof = evidence(state, digest, artist, title)
    if not proof:
        return False
    duration = session.scalar(
        select(AudioVariantRow.duration_ms)
        .join(VaultObjectRow, VaultObjectRow.vault_object_id == AudioVariantRow.vault_object_id)
        .where(
            AudioVariantRow.audio_variant_id == variant,
            AudioVariantRow.bitrate_bps >= MIN_REFERENCE_BPS,
            AudioVariantRow.validation_status == "VALID",
            AudioVariantRow.deleted_at.is_(None),
            VaultObjectRow.commit_status == "COMMITTED",
            VaultObjectRow.sha256 == bytes.fromhex(digest),
        )
        .with_for_update()
    )
    if not duration or abs(duration - proof["duration_ms"]) > 2000:
        return False
    stmt = (
        insert(AudioFingerprintRow)
        .values(
            audio_variant_id=variant,
            algorithm="chromaprint",
            algorithm_version=VERSION,
            duration_ms=duration,
            fingerprint_payload=proof.pop("fingerprint").encode("ascii"),
            quality_flags={"recording_reference": proof},
        )
        .on_conflict_do_nothing(constraint="uq_audio_fingerprint_variant_version")
        .returning(AudioFingerprintRow.audio_fingerprint_id)
    )
    return session.scalar(stmt) is not None

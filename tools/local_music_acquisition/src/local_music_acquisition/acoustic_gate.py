"""Hand a staged file to the private server verifier. No credentials in providers."""

from __future__ import annotations

import errno
import hashlib
import json
import math
import os
import re
import tempfile
import time
from contextvars import ContextVar
from dataclasses import dataclass
from pathlib import Path

from .recording import RecordingMismatch

EXCHANGE = "AUTPLAY_ACOUSTIC_EXCHANGE"


@dataclass
class HitmoCheck:
    """Task-local, never restored from a receipt or a provider response."""

    allow_alternate: bool
    decoded: str | None = None
    evidence: dict[str, object] | None = None


current_check: ContextVar[HitmoCheck | None] = ContextVar("hitmo_check", default=None)


def valid_duration_evidence(proof: object, digest: object, expected: float, actual: float) -> bool:
    if not isinstance(proof, dict):
        return False
    ms, score = proof.get("length_ms"), proof.get("score")
    return (
        isinstance(digest, str)
        and bool(re.fullmatch(r"[a-f0-9]{64}", digest))
        and proof.get("sha256") == digest
        and proof.get("expected") == expected
        and type(ms) is int
        and ms > 0
        and isinstance(score, (int, float))
        and not isinstance(score, bool)
        and 0.99 <= score <= 1
        and bool(
            re.fullmatch(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", str(proof.get("mbid")))
        )
        and bool(re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", str(proof.get("isrc"))))
        and math.isfinite(expected)
        and math.isfinite(actual)
        and 2 < abs(expected - actual) <= 4
        and max(abs(actual - ms / 1000), abs(expected - ms / 1000)) <= 2
    )


def _stage(path: Path, staged: Path, known_digest: str | None) -> str:
    """Link within a private volume. Across mounts, hash the copy as it is written."""
    try:
        os.link(path, staged)
    except OSError as exc:
        if exc.errno not in (errno.EXDEV, errno.ENOTSUP, errno.EPERM, errno.EACCES, errno.ENOSYS):
            raise
        sha = hashlib.sha256()
        with path.open("rb") as source, staged.open("xb") as target:
            while block := source.read(1024 * 1024):
                target.write(block)
                if known_digest is None:
                    sha.update(block)
        return known_digest or sha.hexdigest()
    if known_digest is not None:
        return known_digest
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def check_candidate(
    path: Path,
    artist: str,
    title: str,
    seconds: float,
    provider: str,
    *,
    digest: str | None = None,
    duration_reference: float | None = None,
) -> dict[str, object] | None:
    configured = os.environ.get(EXCHANGE)
    if not configured:
        if duration_reference is not None:
            raise RecordingMismatch("reference_duration_mismatch")
        return None
    root = Path(configured)
    if not root.is_absolute() or not root.is_dir():
        raise RuntimeError("acoustic_verifier_unavailable")
    try:
        with tempfile.TemporaryDirectory(prefix="candidate-", dir=root) as folder:
            request = Path(folder)
            staged = request / "audio"
            digest = _stage(path, staged, digest)
            payload: dict[str, object] = dict(
                artist=artist, title=title, seconds=seconds, sha256=digest, provider=provider
            )
            if duration_reference is not None:
                payload["duration_reference"] = duration_reference
            temp = request / "request.tmp"
            temp.write_text(json.dumps(payload), encoding="utf-8")
            temp.replace(request / "request.json")
            deadline = time.monotonic() + 40
            response = request / "decision.json"
            while not response.exists():
                if time.monotonic() >= deadline:
                    raise RuntimeError("acoustic_verifier_unavailable")
                time.sleep(0.025)
            result = json.loads(response.read_bytes())
            if not isinstance(result, dict) or result.get("sha256") != digest:
                raise RuntimeError("acoustic_response_invalid")
            decision = result.get("decision")
            if decision in ("artist_conflict", "backing_track", "wrong_version"):
                raise RecordingMismatch("acoustic_conflict")
            if decision == "duration_mismatch":
                raise RecordingMismatch("reference_duration_mismatch")
            if decision not in ("matched", "review", "reference"):
                raise RuntimeError("acoustic_verifier_unavailable")
            if duration_reference is not None:
                proof = result.get("duration_evidence")
                if decision != "matched" or not valid_duration_evidence(
                    proof, digest, duration_reference, seconds
                ):
                    raise RecordingMismatch("reference_duration_mismatch")
                return proof
            return None
    except RecordingMismatch:
        raise
    except (OSError, ValueError):
        raise RuntimeError("acoustic_verifier_unavailable") from None

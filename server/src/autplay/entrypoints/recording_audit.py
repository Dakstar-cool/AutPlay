"""Read local queue results without changing the Vault, receipts or source files."""

import argparse
import hashlib
import json
import re
import time
from collections.abc import Sequence
from dataclasses import asdict
from pathlib import Path
from typing import Any

from autplay.adapters.media.recording_audit import (
    MAX_SECONDS,
    Edition,
    acoustid_fingerprint,
    candidate_editions,
    chromaprint,
    embedded_tags,
    inspect_signal,
    match_fragment,
    valid_isrc,
)
from autplay.adapters.public_track_metadata import MusicBrainzMetadataProvider
from autplay.domain.music_variations import cover_evidence
from autplay.domain.vault import MediaValidationError
from autplay.ports.track_metadata import MetadataProviderError
from autplay.runtime.settings import SettingsLoadError, audit_acoustid_keys

_AUDIO = {".mp3", ".aac", ".m4a", ".flac", ".ogg", ".opus", ".wav", ".webm"}


def receipt_fields(path: Path) -> tuple[dict[str, str], str | None]:
    """Only join source labels to the exact bytes named by a sibling queue receipt."""
    manifest = path.parent.parent / "receipt.json"
    if path.parent.name not in {"hitmo", "soundcloud"} or not manifest.is_file():
        return {}, None
    if manifest.is_symlink() or manifest.stat().st_size > 256 * 1024:
        return {}, None
    try:
        data = json.loads(manifest.read_bytes())
    except ValueError:
        return {}, None
    if (
        not isinstance(data, dict)
        or data.get("schema_version") != 1
        or data.get("provider") != path.parent.name
        or data.get("filename") != path.name
        or data.get("bytes") != path.stat().st_size
    ):
        return {}, None
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != data.get("sha256"):
            return {}, None
    source = data.get("source_metadata")
    if not isinstance(source, dict):
        return {}, None
    fields = source.get("fields")
    external = source.get("external_ids")
    code = valid_isrc(external.get("isrc")) if isinstance(external, dict) else None
    if not isinstance(fields, dict):
        return {}, code
    return {k: v for k, v in fields.items() if isinstance(v, str)}, code


def audit_file(path: Path, editions: Sequence[Edition], reference: Path | None) -> dict[str, Any]:
    tags = embedded_tags(path)
    receipt, source_code = receipt_fields(path)
    signal = inspect_signal(path)
    parts = re.split(r"\s+[-\u2013\u2014]\s+", path.stem.replace("_", " "), maxsplit=1)
    names = dict(zip(("artist", "title"), parts, strict=True)) if len(parts) == 2 else {}
    names["filename"] = path.name
    labels = cover_evidence(tags) or cover_evidence(receipt) or cover_evidence(names)
    codes = {code for key in ("isrc", "tsrc") if (code := valid_isrc(tags.get(key)))}
    result: dict[str, Any] = {
        "path": str(path),
        "signal": asdict(signal),
        "cover_evidence": labels,
        "embedded_isrc": sorted(codes),
        "source_isrc": source_code,
        "invalid_isrc": any(k in tags and not valid_isrc(tags[k]) for k in ("isrc", "tsrc")),
        "catalog_candidates": [],
    }
    # Keep filename fallback explicit. It may be a requested name supplied by the
    # downloader, so it cannot serve as confirmation of the recording identity.
    for source, fields in (("tags", tags), ("receipt", receipt), ("filename", names)):
        candidates = candidate_editions(
            editions, fields.get("artist", ""), fields.get("title", ""), signal.seconds
        )
        if candidates:
            result["catalog_basis"] = source
            result["catalog_candidates"] = [asdict(c) for c in candidates]
            break
    if reference is not None:
        match = match_fragment(chromaprint(path), chromaprint(reference))
        result["fragment"] = asdict(match) if match else None
    return result


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", type=Path, help="Local audio file or directory of queue results")
    parser.add_argument("--catalog", type=Path, help="Local JSON array of release candidates")
    parser.add_argument("--reference", type=Path, help="Local excerpt for a single file")
    parser.add_argument(
        "--acoustid",
        action="store_true",
        help="Send fingerprints and durations to AcoustID for lookup",
    )
    args = parser.parse_args(argv)
    path: Path = args.path
    if args.reference and (not path.is_file() or not args.reference.is_file()):
        parser.error("--reference requires two local files")
    if args.reference and path.samefile(args.reference):
        parser.error("reference must be a separate file")
    editions = []
    if args.catalog:
        editions = [Edition(**item) for item in json.loads(args.catalog.read_text("utf-8"))]
    files = (
        [path]
        if path.is_file()
        else sorted(
            p
            for p in path.rglob("*")
            if p.suffix.lower() in _AUDIO and not p.is_symlink() and p.is_file()
        )
    )
    if not files:
        parser.error("no local audio files")
    provider = None
    if args.acoustid:
        try:
            client, user = audit_acoustid_keys()
        except SettingsLoadError:
            parser.error("set AUTPLAY_ACOUSTID_CLIENT_KEY_FILE and AUTPLAY_ACOUSTID_USER_KEY_FILE")
        provider = MusicBrainzMetadataProvider()
    failures = 0
    next_request = 0.0
    blocked = False
    for item in files:
        try:
            row = audit_file(item, editions, args.reference)
        except MediaValidationError, ValueError, OSError:
            row = {"path": str(item), "error": "analysis_failed"}
            failures += 1
        if provider and "signal" in row:
            seconds = int(row["signal"]["seconds"])
            try:
                if blocked or seconds >= MAX_SECONDS:
                    row["acoustid_error"] = "lookup_stopped" if blocked else "duration_truncated"
                    failures += 1
                else:
                    fingerprint = acoustid_fingerprint(item)
                    time.sleep(max(0.0, next_request - time.monotonic()))
                    next_request = time.monotonic() + 0.37
                    row["acoustid"] = provider.acoustid_matches(
                        fingerprint,
                        seconds,
                        client.get_secret_value(),
                        user_key=user.get_secret_value(),
                    )
            except MetadataProviderError as exc:
                row["acoustid_error"] = exc.code
                failures += 1
                if exc.retryable:
                    next_request = time.monotonic() + exc.retry_after_seconds
                else:
                    blocked = True
            except MediaValidationError, OSError:
                row["acoustid_error"] = "fingerprint_failed"
                failures += 1
        print(json.dumps(row, ensure_ascii=True, allow_nan=False), flush=True)
    if provider:
        provider.http.client.close()
    return int(bool(failures))


if __name__ == "__main__":
    raise SystemExit(main())

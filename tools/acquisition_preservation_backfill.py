"""Check historical Vault publication receipts for one owner. Report counts by default."""

import argparse
import json
import re
from pathlib import Path
from typing import Any
from uuid import UUID

from acquisition_vault_handoff import check_directory, fingerprint, separate_paths
from autplay.application.preservation_copies import publication_id, record_receipt
from autplay.application.preservation_origin import archive_mode
from autplay.runtime.settings import load_api_settings
from local_music_acquisition.orchestrator import PlaylistDownloadError
from local_music_acquisition.publication import index_owner, publication
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker

_SERVICES = {"yt_dlp": "youtube", "youtube": "youtube", "soundcloud": "soundcloud"}
_RESULTS = ("ready", "missing_id", "missing_print", "unsupported", "invalid", "unverified")


class ArchiveDisabled(Exception):
    """The operator may not write while the archive is in report or paused mode."""


def _require_enabled(state: Path) -> None:
    root = state / "preservation"
    if not root.is_dir():
        raise ArchiveDisabled
    check_directory(root)
    if not (root / "mode.txt").exists():
        raise ArchiveDisabled
    fingerprint(root / "mode.txt")
    if archive_mode(root) != "enabled":
        raise ArchiveDisabled


def _source(provider: str, raw: object) -> dict[str, str] | None:
    """Only the native provider's typed ID is evidence. Ignore URLs and display metadata."""
    service = _SERVICES[provider]
    if (
        not isinstance(raw, dict)
        or type(raw.get("schema_version")) is not int
        or raw["schema_version"] != 1
        or raw.get("provider") != service.upper()
    ):
        return None
    identifier = publication_id(service, raw.get("source_id"))
    return {"provider": service.upper(), "source_id": identifier} if identifier else None


def _check_json(path: Path, limit: int) -> None:
    """Reject duplicate keys before a JSON decoder can silently select the last ID."""

    def unique(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
        value = dict(pairs)
        if len(pairs) != len(value):
            raise ValueError
        return value

    with path.open("rb") as stream:
        raw = stream.read(limit + 1)
    if len(raw) > limit:
        raise ValueError
    document = json.loads(raw, object_pairs_hook=unique)
    if type(document["schema_version"]) is not int:
        raise ValueError


def _receipt(index: Path, owner: UUID, path: Path) -> dict[str, Any]:
    if not re.fullmatch(r"[a-f0-9]{64}\.json", path.name):
        raise ValueError
    # publication verifies the envelope, track key, receipt digest and byte fields.
    receipt = publication(index, str(owner), path.stem)
    _check_json(path, 128 * 1024)
    if (
        not receipt
        or type(receipt.get("schema_version")) is not int
        or receipt.get("vault_handoff_owner") not in (None, str(owner))
        or not isinstance(receipt.get("provider"), str)
        or not receipt["provider"]
    ):
        raise ValueError
    return receipt


def scan(
    sessions: sessionmaker[Session], owner: UUID, index: Path, state: Path, *, apply: bool = False
) -> dict[str, int]:
    """Read the operator index only. Never use a current playback variant for old bytes."""
    separate_paths([index, state])
    check_directory(state)
    owner_file = index / "owner.json"
    owner_signature = fingerprint(owner_file)
    index_owner(index, str(owner))
    _check_json(owner_file, 1024)
    if apply:
        _require_enabled(state)
    counts = dict.fromkeys(_RESULTS, 0)
    if apply:
        counts["unchanged"] = 0
    for path in index.iterdir():
        if path.name == "owner.json" or path.suffix != ".json":
            continue
        try:
            original = fingerprint(path)
            receipt = _receipt(index, owner, path)
        except (
            OSError,
            KeyError,
            TypeError,
            AttributeError,
            ValueError,
            RecursionError,
            PlaylistDownloadError,
        ):
            counts["invalid"] += 1
            continue
        provider = receipt["provider"]
        if provider not in _SERVICES:
            counts["unsupported"] += 1
            continue
        with sessions() as session:
            if apply:
                _require_enabled(state)
            else:
                session.execute(text("SET TRANSACTION READ ONLY"))
            result = record_receipt(
                session,
                owner,
                provider,
                _source(provider, receipt.get("source_metadata")),
                receipt["sha256"],
                receipt["bytes"],
                preview=not apply,
            )
            if result not in counts:
                raise ValueError
            if apply:
                index_owner(index, str(owner))
                if original != fingerprint(path) or owner_signature != fingerprint(owner_file):
                    raise ValueError
                _require_enabled(state)
                session.commit()
        counts[result] += 1
    return counts


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False, exit_on_error=False)
    parser.add_argument("--owner", type=UUID, required=True)
    parser.add_argument("--index", type=Path, required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--apply", action="store_true", help="Save evidence in enabled mode")
    try:
        args = parser.parse_args(argv)
        settings = load_api_settings()
        engine = create_engine(settings.database_url.get_secret_value(), hide_parameters=True)
        try:
            counts = scan(
                sessionmaker(engine), args.owner, args.index, args.state, apply=args.apply
            )
        finally:
            engine.dispose()
    except argparse.ArgumentError:
        print('{"error":"invalid_arguments"}')
        return 2
    except ArchiveDisabled:
        print('{"error":"archive_not_enabled"}')
        return 2
    except Exception:
        # SQL, settings and filesystem exceptions can contain private values.
        print('{"error":"backfill_failed"}')
        return 1
    print(json.dumps({"apply": args.apply, "counts": counts}, sort_keys=True))
    return int(bool(counts["invalid"]))


if __name__ == "__main__":
    raise SystemExit(main())

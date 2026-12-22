"""Read the owner-specific publication index. Only the Vault operator may write it."""

from __future__ import annotations

import hashlib
import json
import os
import re
import unicodedata
from pathlib import Path
from typing import Any
from uuid import UUID

from .models import PlaylistItem
from .orchestrator import PlaylistDownloadError
from .queue_store import read_json


def track_key(item: PlaylistItem) -> str:
    identity = [
        " ".join(unicodedata.normalize("NFKC", field or "").casefold().split())
        for field in (item.artist, item.title, item.album)
    ]
    if item.catalogue_id is not None:
        identity += [item.catalogue_id, str(item.expected_duration_seconds)]
    return hashlib.sha256(json.dumps(identity, ensure_ascii=True).encode()).hexdigest()


def receipt_digest(receipt: dict[str, Any]) -> str:
    return hashlib.sha256(json.dumps(receipt, sort_keys=True, allow_nan=False).encode()).hexdigest()


def checked_key(receipt: dict[str, Any]) -> str:
    key = track_key(PlaylistItem(**receipt["item"]))
    if (
        receipt.get("schema_version") != 1
        or receipt.get("key") != key
        or not re.fullmatch("[a-f0-9]{64}", receipt["sha256"])
        or type(receipt.get("bytes")) is not int
        or receipt["bytes"] < 1
    ):
        raise ValueError("invalid publication receipt")
    return key


def index_owner(index: Path, owner: str) -> None:
    if (
        not index.is_absolute()
        or ".." in index.parts
        or any(p.is_symlink() or p.is_junction() for p in (index, *index.parents))
        or str(UUID(owner)) != owner
        or read_json(index / "owner.json", max_bytes=1024) != {"schema_version": 1, "owner": owner}
    ):
        raise ValueError("invalid publication index")


def publication(index: Path, owner: str, key: str) -> dict[str, Any] | None:
    path = index / f"{key}.json"
    try:
        path.lstat()
    except FileNotFoundError:
        return None
    record = read_json(path, max_bytes=128 * 1024)
    receipt = record["receipt"]
    if (
        record.get("schema_version") != 1
        or record.get("owner") != owner
        or record.get("state") != "stored_in_vault"
        or not isinstance(receipt, dict)
        or checked_key(receipt) != key
        or record.get("receipt_sha256") != receipt_digest(receipt)
    ):
        raise ValueError("invalid publication")
    return receipt


def configured_owner() -> str | None:
    owner = os.environ.get("ACQUISITION_VAULT_OWNER")
    location = os.environ.get("ACQUISITION_VAULT_INDEX")
    if owner is None and location is None:
        return None
    if not owner or not location:
        raise ValueError("incomplete publication settings")
    index_owner(Path(location), owner)
    return owner


def stored_receipt(directory: Path, key: str) -> dict[str, Any] | None:
    """An ordinary missing file never counts as a successful handoff."""
    try:
        marker = directory / "stored.json"
        if marker.is_symlink() or directory.is_symlink() or directory.is_junction():
            raise ValueError
        marked = marker.exists()
        owner = configured_owner()
        stored = (
            publication(Path(os.environ["ACQUISITION_VAULT_INDEX"]), owner, key) if owner else None
        )
        if marked:
            if (
                stored is None
                or (directory / "receipt.json").exists()
                or read_json(marker, max_bytes=32768) != stored
            ):
                raise ValueError
        elif directory.exists():
            # A local receipt still requires ordinary byte verification.
            return None
        return stored
    except (OSError, KeyError, TypeError, AttributeError, ValueError, PlaylistDownloadError) as exc:
        raise PlaylistDownloadError("queue_vault_publication_unavailable") from exc

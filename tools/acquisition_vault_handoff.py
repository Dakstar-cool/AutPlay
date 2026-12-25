"""Operator-only handoff from completed queue files to the owner's verified Vault.

Run with server/src and tools/local_music_acquisition/src on PYTHONPATH. The
ordinary bridge keeps its read-only mounts. This maintenance process needs only
read access to its checkpoints and the existing Vault. Reporting is the default.
"""

from __future__ import annotations

import argparse
import json
import os
import re
import stat
import time
from collections import Counter
from collections.abc import Callable
from contextlib import nullcontext, suppress
from pathlib import Path
from typing import Any
from uuid import UUID, uuid5

from acquisition_vault_bridge import Receipt, read_receipt, verify_audio
from local_music_acquisition.orchestrator import PlaylistDownloadError
from local_music_acquisition.publication import (
    checked_key,
    index_owner,
    publication,
    receipt_digest,
)
from local_music_acquisition.queue_store import (
    AUDIO_SUFFIXES,
    exclusive_lock,
    make_directory,
    read_json,
    sync_directory,
    write_json,
)


def check_directory(path: Path) -> None:
    if (
        not path.is_absolute()
        or ".." in path.parts
        or any(p.is_symlink() or p.is_junction() for p in (path, *path.parents))
        or not path.is_dir()
    ):
        raise ValueError("unsafe handoff directory")


def initialize_index(index: Path, owner: UUID) -> None:
    if any(p.is_symlink() or p.is_junction() for p in (index, *index.parents)):
        raise ValueError("unsafe index")
    make_directory(index)
    if not any(index.iterdir()):
        write_json(index / "owner.json", {"schema_version": 1, "owner": str(owner)})
    index_owner(index, str(owner))


def verify_publication(
    sessions: Any, storage: Any, owner: UUID, receipt: Receipt, checkpoint: dict[str, Any]
) -> None:
    """Check actual CAS bytes, then resolve this exact account's playable upload."""
    from autplay.adapters.postgresql.models import (
        DeviceRow,
        LibraryEntryRow,
        UploadSessionRow,
        UserAccountRow,
    )
    from autplay.adapters.postgresql.recording_upgrade import route
    from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
    from autplay.domain.vault import OpaqueStorageKey

    verified = storage.verify_object(OpaqueStorageKey(receipt.sha256))
    if verified.byte_size != receipt.byte_size or verified.sha256.hex != receipt.sha256:
        raise ValueError("vault object mismatch")
    with sessions() as session:
        user = session.get(UserAccountRow, owner)
        device = session.get(DeviceRow, uuid5(owner, "autplay-acquisition-vault-bridge-v1"))
        entry = session.get(LibraryEntryRow, UUID(checkpoint["library_id"]))
        variant = UUID(checkpoint["variant_id"])
        if (
            user is None
            or user.deleted_at is not None
            or user.status != "ACTIVE"
            or user.role != "OWNER"
            or device is None
            or device.user_id != owner
            or device.revoked_at is not None
            or entry is None
            or entry.user_id != owner
            or entry.removed_at is not None
            or entry.availability_status != "VAULT"
            or entry.user_track_ref_id != UUID(checkpoint["ref_id"])
            or PostgresVaultRuntime(session).resolve_owner_playback_variant(
                owner, entry.user_track_ref_id
            )
            != variant
        ):
            raise ValueError("vault publication mismatch")
        if checkpoint.get("quality_decision") in {"identical", "upgraded", "replayed"}:
            # 1.1.8 can retain an earlier library ID without creating a new upload.
            current = route(
                session,
                owner,
                device.device_id,
                json.loads(receipt.payload)[0],
                receipt.sha256,
                receipt.byte_size,
                None,
            )
            if (
                not current
                or current.get("quality_decision") != "identical"
                or any(
                    current[k] != checkpoint[k]
                    for k in ("recording_id", "ref_id", "library_id", "variant_id")
                )
            ):
                raise ValueError("changed canonical recording")
            return
        upload = session.get(UploadSessionRow, UUID(checkpoint["upload_id"]))
        if (
            entry.library_entry_id != uuid5(owner, receipt.identity)
            or upload is None
            or upload.user_id != owner
            or upload.device_id != device.device_id
            or upload.state not in {"COMMITTED", "REUSED"}
            or upload.target_recording_id != UUID(checkpoint["recording_id"])
            or upload.computed_sha256 != bytes.fromhex(receipt.sha256)
            or upload.audio_variant_id != variant
        ):
            raise ValueError("vault publication mismatch")


def fingerprint(path: Path) -> tuple[int, ...]:
    info = path.lstat()
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
        raise ValueError("unsafe file")
    return info.st_dev, info.st_ino, info.st_size, info.st_mtime_ns, info.st_ctime_ns


def handoff(
    root: Path,
    path: Path,
    *,
    state: Path,
    index: Path,
    owner: UUID,
    verify: Callable[[Receipt, dict[str, Any]], None],
    apply: bool = False,
    index_only: bool = False,
    include_existing: bool = False,
    legacy_checkpoint: Callable[[dict[str, Any]], bool] | None = None,
    before_release: Callable[[Path, Receipt, dict[str, Any]], None] | None = None,
    retire_empty_directory: bool = False,
) -> str:
    """One idempotent transition. Never infer success from a missing audio file."""
    key = path.parent.name
    if (
        not re.fullmatch("[0-9a-f]{64}", key)
        or path.parent != root / "tracks" / key
        or path.name not in {"receipt.json", "stored.json"}
    ):
        return "unsupported"
    check_directory(path.parent)
    original = fingerprint(path)
    doc = read_json(path, max_bytes=32768)
    target = doc.get("vault_handoff_owner")
    if target != str(owner) and not (target is None and include_existing):
        return "unmanaged"
    if checked_key(doc) != key:
        raise ValueError("wrong track key")
    marker = path.with_name("stored.json")
    if path == marker:
        if path.with_name("receipt.json").exists():
            raise ValueError("conflicting receipt")
        if publication(index, str(owner), key) != doc:
            raise ValueError("unconfirmed archive")
        if not (path.parent / doc["provider"] / doc["filename"]).exists():
            return "stored"
    elif marker.exists() or marker.is_symlink():
        raise ValueError("conflicting marker")
    receipt = read_receipt(path, root)
    check_directory(receipt.audio.parent)
    if receipt.audio.suffix.lower() not in AUDIO_SUFFIXES or receipt.policy_reasons:
        return "review"
    checkpoint_file = state / f"{receipt.identity}.json"
    if not checkpoint_file.exists():
        return "waiting"
    fingerprint(checkpoint_file)
    checkpoint = read_json(checkpoint_file, max_bytes=65536)
    metadata_ready = (
        checkpoint.get("metadata_state") == "SCHEDULED"
        and checkpoint.get("metadata_sha256") == receipt.metadata_sha256
    )
    if (
        not metadata_ready
        and legacy_checkpoint is not None
        and before_release is not None
        and target == str(owner)
        and not any(k.startswith("metadata_") for k in checkpoint)
    ):
        metadata_ready = legacy_checkpoint(checkpoint)
    decision = checkpoint.get("quality_decision")
    if (
        checkpoint.get("state") != "PUBLISHED"
        or decision not in {None, "identical", "upgraded", "replayed"}
        or (decision != "identical" and not metadata_ready)
        or checkpoint.get("sha256") != receipt.sha256
        or checkpoint.get("signature") != list(receipt.signature)
        or (
            decision is None and checkpoint.get("library_id") != str(uuid5(owner, receipt.identity))
        )
    ):
        return "unconfirmed"
    prior = publication(index, str(owner), key)
    if prior is not None and prior != doc:
        return "conflict"
    source = fingerprint(receipt.audio)
    verify_audio(receipt)
    verify(receipt, checkpoint)
    if not (apply or index_only):
        return "eligible"
    # Both processes use the same OS lock. Only the small commit section
    # competes with the acquisition worker. Never hold it while hashing audio.
    with exclusive_lock(root / ".acquisition.lock") if apply else nullcontext():
        check_directory(receipt.audio.parent)
        if (
            original != fingerprint(path)
            or source != fingerprint(receipt.audio)
            or read_json(checkpoint_file, max_bytes=65536) != checkpoint
            or read_json(path, max_bytes=32768) != doc
        ):
            raise ValueError("source changed")
        index_owner(index, str(owner))
        if prior is None:
            write_json(
                index / f"{key}.json",
                {
                    "schema_version": 1,
                    "state": "stored_in_vault",
                    "owner": str(owner),
                    "receipt": doc,
                    "receipt_sha256": receipt_digest(doc),
                },
            )
        if publication(index, str(owner), key) != doc:
            raise ValueError("index not durable")
        if index_only:
            return "indexed"
        if before_release is not None:
            before_release(index / f"{key}.json", receipt, checkpoint)
            if (
                original != fingerprint(path)
                or source != fingerprint(receipt.audio)
                or read_json(checkpoint_file, max_bytes=65536) != checkpoint
                or publication(index, str(owner), key) != doc
            ):
                raise ValueError("publication changed")
        if path != marker:
            if marker.exists() or marker.is_symlink():
                raise ValueError("conflicting marker")
            path.rename(marker)
            sync_directory(marker.parent)
        # A crash after the rename is recoverable from stored.json. Keep
        # attribution files and all other artifacts, even in this provider dir.
        if fingerprint(receipt.audio) != source:
            raise ValueError("source changed")
        receipt.audio.unlink()
        sync_directory(receipt.audio.parent)
        # Manual handoff keeps the provider directory. The watcher may retire
        # an empty directory only. Attribution or any other file keeps it.
        if retire_empty_directory:
            with suppress(OSError):
                receipt.audio.parent.rmdir()
                sync_directory(marker.parent)
    return "released"


def scan(
    roots: list[Path],
    state: Path,
    index: Path,
    owner: UUID,
    verify: Callable[[Receipt, dict[str, Any]], None],
    *,
    apply: bool = False,
    index_only: bool = False,
    include_existing: bool = False,
) -> Counter[str]:
    counts: Counter[str] = Counter()
    if apply and index_only:
        raise ValueError("choose a single handoff mode")
    separate_paths([*roots, state, index])
    check_directory(state)
    for root in roots:
        check_directory(root)
        if (root / ".acquisition.lock").is_symlink():
            raise ValueError("unsafe queue lock")
    writing = apply or index_only
    if writing:
        initialize_index(index, owner)
    elif index.exists():
        index_owner(index, str(owner))
    with exclusive_lock(index / "handoff.lock") if writing else nullcontext():
        for root in roots:
            tracks = root / "tracks"
            if not tracks.exists():
                continue
            check_directory(tracks)
            for folder in tracks.iterdir():
                if folder.is_symlink() or folder.is_junction() or not folder.is_dir():
                    continue
                path = folder / "receipt.json"
                if not path.exists():
                    path = folder / "stored.json"
                    if not path.exists():
                        continue
                try:
                    result = handoff(
                        root,
                        path,
                        state=state,
                        index=index,
                        owner=owner,
                        verify=verify,
                        apply=apply,
                        index_only=index_only,
                        include_existing=include_existing,
                    )
                except PlaylistDownloadError as exc:
                    if str(exc) == "queue_already_running":
                        counts["busy"] += 1
                        break
                    result = "error"
                except Exception:
                    # A failed storage/database check never authorizes removal.
                    # Do not log filenames, connection strings or provider metadata.
                    result = "error"
                counts[result] += 1
    return counts


def separate_paths(paths: list[Path]) -> None:
    for pos, path in enumerate(paths):
        if (
            not path.is_absolute()
            or path.resolve() != path
            or any(path.is_relative_to(other) for i, other in enumerate(paths) if pos != i)
        ):
            raise ValueError("Use separate absolute directories without links")


def main() -> int:
    from functools import partial

    from autplay.adapters.filesystem.vault import FilesystemVaultStorage
    from autplay.runtime.settings import load_api_settings
    from sqlalchemy import create_engine
    from sqlalchemy.orm import sessionmaker

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, action="append", required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--index", type=Path, required=True)
    parser.add_argument("--owner", type=UUID, required=True)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--apply", action="store_true", help="Release verified staging audio")
    mode.add_argument("--index-only", action="store_true", help="Write the index but keep audio")
    parser.add_argument("--include-existing", action="store_true")
    parser.add_argument("--watch", action="store_true")
    args = parser.parse_args()
    settings = load_api_settings()
    separate_paths([*args.root, args.state, args.index, settings.vault_root])
    os.umask(0o077)
    storage = FilesystemVaultStorage.open_existing(settings.vault_root)
    engine = create_engine(settings.database_url.get_secret_value(), pool_pre_ping=True)
    verify = partial(verify_publication, sessionmaker(engine), storage, args.owner)
    try:
        while True:
            counts = scan(
                args.root,
                args.state,
                args.index,
                args.owner,
                verify,
                apply=args.apply,
                index_only=args.index_only,
                include_existing=args.include_existing,
            )
            report = {"apply": args.apply, "index_only": args.index_only, "counts": counts}
            print(json.dumps(report, sort_keys=True), flush=True)
            if not args.watch:
                return int(bool(counts["error"] or counts["conflict"] or counts["busy"]))
            time.sleep(60)
            if args.apply or args.index_only:
                # Never silently replace a lost index or unmounted filesystem.
                index_owner(args.index, str(args.owner))
    finally:
        engine.dispose()


if __name__ == "__main__":
    raise SystemExit(main())

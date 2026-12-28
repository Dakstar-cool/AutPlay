"""Run beside the Sona bridge. Only newly enrolled queue receipts can be retired."""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import time
from collections import Counter
from collections.abc import Callable
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any
from uuid import UUID, uuid5

from acquisition_vault_bridge import Receipt
from acquisition_vault_handoff import check_directory, fingerprint, handoff, separate_paths
from local_music_acquisition.orchestrator import PlaylistDownloadError
from local_music_acquisition.publication import index_owner
from local_music_acquisition.queue_store import exclusive_lock, file_digest, read_json, write_json

LEGACY_FIELDS = frozenset(
    {
        "discovered_at",
        "import_id",
        "library_id",
        "published_at",
        "recording_id",
        "ref_id",
        "sha256",
        "signature",
        "state",
        "upload_id",
        "variant_id",
    }
)
KEY = re.compile("[0-9a-f]{64}")
ROOT = Path("/srv/autplay")
BUNDLE = ROOT / "operator/acquisition/vault-queue-20261223"
ROOTS = tuple(
    ROOT / ("music-downloads-" + name)
    for name in ("xray", "xray-b", "xray-c", "xray-d", "xray-e", "xray-f", "brutalizm", "strykalo")
)
VAULT = Path("/var/lib/docker/volumes/autplay-production_vault-data/_data/objects")
STATE = ROOT / "production/sync-vault-20260916/checkpoints"
CONFIG = Path("/etc/autplay-vault-handoff.json")
STATUS = Path("/run/autplay-vault-handoff/status.json")


def legacy_publication(row: dict[str, Any]) -> bool:
    # Only the exact pre-metadata checkpoint format deployed with this bridge.
    return frozenset(row) == LEGACY_FIELDS and bool(row["published_at"])


def idle(audio: Path) -> bool:
    result = subprocess.run(
        ["/usr/bin/fuser", "-s", str(audio)],
        capture_output=True,
        timeout=10,
        check=False,
    )
    return result.returncode == 1 and not result.stderr


def playback(owner: UUID, receipt: Receipt, checkpoint: dict[str, Any]) -> bool:
    """Verify the exact owner's live canonical upload through the local PostgreSQL socket."""
    device = uuid5(owner, "autplay-acquisition-vault-bridge-v1")
    library = uuid5(owner, receipt.identity)
    ref, upload, recording, variant = (
        UUID(checkpoint[key]) for key in ("ref_id", "upload_id", "recording_id", "variant_id")
    )
    if not KEY.fullmatch(receipt.sha256) or type(receipt.byte_size) is not int:
        return False
    # Values used in this fixed SELECT are UUIDs, a validated lowercase hash and an integer.
    sql = f"""
    BEGIN READ ONLY;
    SELECT count(*) FROM account.user_account ua
    JOIN account.device d ON d.user_id=ua.user_id
    JOIN vault.upload_session u ON u.user_id=ua.user_id AND u.device_id=d.device_id
    JOIN vault.audio_variant a ON a.audio_variant_id=u.audio_variant_id
        AND a.recording_id=u.target_recording_id
    JOIN vault.vault_object v ON v.vault_object_id=a.vault_object_id AND u.computed_sha256=v.sha256
    JOIN vault.vault_replica r ON r.vault_object_id=v.vault_object_id
        AND r.storage_key=encode(v.sha256,'hex')
    JOIN catalog.recording rec ON rec.recording_id=a.recording_id AND rec.deleted_at IS NULL
    JOIN vault.recording_canonical_variant cv ON cv.recording_id=a.recording_id
        AND cv.audio_variant_id=a.audio_variant_id
    JOIN library.user_track_ref t ON t.user_id=u.user_id AND t.recording_id=a.recording_id
        AND t.resolution_status='RESOLVED' AND t.deleted_at IS NULL
    JOIN library.library_entry l ON l.user_id=ua.user_id AND l.user_track_ref_id=t.user_track_ref_id
    WHERE ua.user_id='{owner}' AND ua.deleted_at IS NULL AND ua.role='OWNER' AND ua.status='ACTIVE'
      AND d.device_id='{device}' AND d.revoked_at IS NULL
      AND u.upload_session_id='{upload}' AND u.state IN ('COMMITTED','REUSED')
      AND a.audio_variant_id='{variant}' AND a.recording_id='{recording}'
      AND a.validation_status='VALID' AND a.deleted_at IS NULL
      AND v.commit_status='COMMITTED' AND v.verification_error IS NULL
      AND r.storage_backend='LOCAL_FILESYSTEM' AND r.replica_status='AVAILABLE'
      AND r.verified_at IS NOT NULL AND r.storage_key='{receipt.sha256}'
      AND v.byte_size={receipt.byte_size}
      AND t.user_track_ref_id='{ref}' AND l.library_entry_id='{library}'
      AND l.removed_at IS NULL AND l.availability_status='VAULT'
      AND NOT EXISTS (SELECT FROM identity.recording_redirect rd
                      WHERE rd.source_recording_id=a.recording_id)
      AND NOT EXISTS (SELECT FROM vault.orphan_object_claim c
                      WHERE c.storage_key=r.storage_key AND c.completed_at IS NULL);
    COMMIT;
    """
    result = subprocess.run(
        [
            "/usr/bin/docker",
            "exec",
            "-i",
            "-e",
            "PGOPTIONS=-c default_transaction_read_only=on -c statement_timeout=10000",
            "autplay-production-postgres-1",
            "sh",
            "-c",
            'exec psql -X -qtA -v ON_ERROR_STOP=1 -U "$POSTGRES_USER" -d "$POSTGRES_DB"',
        ],
        input=sql.encode("ascii"),
        capture_output=True,
        timeout=20,
        check=False,
    )
    return result.returncode == 0 and result.stdout.strip() == b"1"


class Deferred(Exception):
    """Retry after the reader has closed a file or publication has settled."""


@dataclass(frozen=True)
class Settings:
    roots: tuple[Path, ...]
    state: Path
    index: Path
    objects: Path
    backup: Path
    owner: UUID
    since_ns: int
    reader_gid: int

    def validate(self) -> None:
        paths = [*self.roots, self.state, self.index, self.objects, self.backup]
        separate_paths(paths)
        for directory in paths:
            check_directory(directory)
        index_owner(self.index, str(self.owner))
        if self.since_ns <= 0 or self.reader_gid < 0:
            raise ValueError("invalid enrollment")
        fingerprint(self.index / "handoff.lock")


@dataclass
class Approval:
    settings: Settings
    authorize: Callable[[UUID, Receipt, dict[str, Any]], bool]
    available: Callable[[Path], bool]
    vault_stamp: tuple[int, ...] | None = None

    def object_path(self, receipt: Receipt) -> Path:
        h = receipt.sha256
        if not KEY.fullmatch(h):
            raise ValueError("invalid hash")
        return self.settings.objects / h[:2] / h[2:4] / h

    def verify(self, receipt: Receipt, checkpoint: dict[str, Any]) -> None:
        obj = self.object_path(receipt)
        check_directory(obj.parent)
        before = fingerprint(obj)
        if before[2] != receipt.byte_size or before[:2] == fingerprint(receipt.audio)[:2]:
            raise ValueError("invalid replica")
        if file_digest(obj) != receipt.sha256 or before != fingerprint(obj):
            raise ValueError("replica changed")
        if not self.authorize(self.settings.owner, receipt, checkpoint):
            raise Deferred
        if not self.available(receipt.audio):
            raise Deferred
        self.vault_stamp = before

    def finalize(self, proof: Path, receipt: Receipt, checkpoint: dict[str, Any]) -> None:
        # This hook runs with both locks held, after the index has been flushed.
        # The host writes as root. The queue reads via a read-only mount as group 1000.
        fingerprint(proof)
        with proof.open("r+b") as handle:
            info = os.fstat(handle.fileno())
            if info.st_uid != os.geteuid() or info.st_nlink != 1:
                raise ValueError("untrusted proof")
            os.fchown(handle.fileno(), -1, self.settings.reader_gid)
            os.fchmod(handle.fileno(), 0o640)
            os.fsync(handle.fileno())
        record = read_json(proof, max_bytes=131072)
        backup = self.settings.backup / proof.name
        saved = {"record": record, "checkpoint": checkpoint}
        if not os.path.lexists(backup):
            write_json(backup, saved)
        if read_json(backup, max_bytes=262144) != saved:
            raise ValueError("backup conflict")
        obj = self.object_path(receipt)
        check_directory(obj.parent)
        if self.vault_stamp != fingerprint(obj) or not self.available(receipt.audio):
            raise Deferred


@dataclass
class Watcher:
    settings: Settings
    authorize: Callable[[UUID, Receipt, dict[str, Any]], bool] = playback
    available: Callable[[Path], bool] = idle
    pending: dict[Path, float] = field(default_factory=dict)
    generations: dict[Path, tuple[int, int, int]] = field(default_factory=dict)
    examined: dict[Path, int] = field(default_factory=dict)
    next_scan: float = 0

    def discover(self, now: float) -> None:
        # Publishing a new track renames its directory into tracks. Rescan on that
        # directory's change and occasionally rebuild after lost events or a restart.
        for root in self.settings.roots:
            tracks = root / "tracks"
            check_directory(tracks)
            info = tracks.stat()
            generation = info.st_dev, info.st_ino, info.st_mtime_ns
            if now < self.next_scan and self.generations.get(root) == generation:
                continue
            with os.scandir(tracks) as children:
                for entry in children:
                    if not KEY.fullmatch(entry.name) or not entry.is_dir(follow_symlinks=False):
                        continue
                    folder = tracks / entry.name
                    stamp = entry.stat(follow_symlinks=False).st_ctime_ns
                    if stamp < self.settings.since_ns or self.examined.get(folder) == stamp:
                        continue
                    path = folder / "receipt.json"
                    if not path.exists():
                        path = folder / "stored.json"
                    if path.exists() and path.lstat().st_mtime_ns >= self.settings.since_ns:
                        self.pending.setdefault(folder, 0)
                    self.examined[folder] = stamp
            self.generations[root] = generation
        if now >= self.next_scan:
            self.next_scan = now + 900

    def retire(self, folder: Path) -> str:
        root = folder.parent.parent
        if root not in self.settings.roots:
            raise ValueError("unexpected root")
        check_directory(folder)
        path = folder / "receipt.json"
        if not path.exists():
            path = folder / "stored.json"
        if not path.exists() or fingerprint(path)[3] < self.settings.since_ns:
            return "excluded"
        approval = Approval(self.settings, self.authorize, self.available)
        return handoff(
            root,
            path,
            state=self.settings.state,
            index=self.settings.index,
            owner=self.settings.owner,
            verify=approval.verify,
            apply=True,
            legacy_checkpoint=legacy_publication,
            before_release=approval.finalize,
            retire_empty_directory=True,
        )

    def tick(self, now: float) -> Counter[str]:
        cfg = self.settings
        cfg.validate()
        counts: Counter[str] = Counter()
        self.discover(now)
        with exclusive_lock(cfg.index / "handoff.lock"):
            for folder in list(self.pending):
                if self.pending[folder] > now:
                    continue
                try:
                    lock = folder.parent.parent / ".acquisition.lock"
                    fingerprint(lock)
                    # Don't hash or open data for a busy queue. handoff reacquires
                    # the same lock for the small commit after all expensive checks.
                    with exclusive_lock(lock):
                        pass
                    result = self.retire(folder)
                except PlaylistDownloadError as exc:
                    result = "busy" if str(exc) == "queue_already_running" else "error"
                except Deferred:
                    result = "deferred"
                except Exception:
                    result = "error"
                counts[result] += 1
                del self.pending[folder]
                if result not in {"released", "stored", "excluded", "unmanaged", "unsupported"}:
                    # Append to the tail so a large pending queue cannot starve newer tracks.
                    delay = 30 if result in {"busy", "waiting", "unconfirmed"} else 300
                    self.pending[folder] = now + delay
                if counts.total() >= 128:
                    break
        counts["pending"] = len(self.pending)
        return counts


def configured() -> tuple[Settings, dict[str, str]]:
    cfg = read_json(CONFIG)
    settings = Settings(
        ROOTS,
        STATE,
        BUNDLE / "published",
        VAULT,
        BUNDLE / "backup/automatic",
        UUID(cfg["owner"]),
        cfg["since_ns"],
        1000,
    )
    settings.validate()
    return settings, cfg["worker_hashes"]


def main() -> None:
    settings, hashes = configured()
    watcher = Watcher(settings)
    totals: Counter[str] = Counter()
    while True:
        try:
            if not hashes or not all(
                Path(name).resolve() == Path(name) and file_digest(Path(name)) == digest
                for name, digest in hashes.items()
            ):
                raise ValueError("queue contract changed")
            counts = watcher.tick(time.monotonic())
        except Exception:
            counts = Counter({"unavailable": 1})
        totals.update(counts)
        report = {"time": int(time.time()), "counts": dict(counts), "released": totals["released"]}
        write_json(STATUS, report)
        if counts.get("unavailable") or counts.get("released") or counts.get("error"):
            print(json.dumps(report), flush=True)
        if "--once" in sys.argv:
            return
        time.sleep(2 if counts.get("released", 0) >= 64 else 30)


if __name__ == "__main__":
    main()

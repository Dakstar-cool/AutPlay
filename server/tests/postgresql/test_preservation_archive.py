"""Exercise real owner jobs, input directories, decoder, CAS and backup restore."""

import hashlib
import io
import json
import wave
from collections.abc import Iterator
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import numpy as np
import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.media.preservation_acoustics import full_chromaprint
from autplay.adapters.postgresql.automatic_download_history import automatic_download_history
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.application.job_worker import JobExecutionContext, JobHandlerRegistry, JobWorker
from autplay.application.music_preservation import (
    PRESERVE,
    PreservationWatcher,
    reports,
    request_run,
)
from autplay.application.preservation_archive import archive_report, review_version
from autplay.application.preservation_backup import restore_backup
from autplay.application.preservation_copies import full_print
from autplay.application.preservation_vault import OriginalStore, verified
from autplay.domain.jobs import JobExecutionError, JobLease
from autplay.domain.recording_upgrade import decode_chromaprint
from autplay.domain.vault import OpaqueStorageKey, VerifiedStagedFile
from psycopg import Connection
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker

from .identity_factory import insert_user


def pcm(value: int) -> bytes:
    buf = io.BytesIO()
    with wave.open(buf, "wb") as stream:
        stream.setparams((1, 2, 8000, 0, "NONE", "NONE"))
        stream.writeframes(bytes([value, 0]) * 16000)
    return buf.getvalue()


def digest(payload: bytes) -> str:
    return hashlib.sha256(payload).hexdigest()


class Stand:
    def __init__(self, url: str, owner: UUID, root: Path) -> None:
        self.engine = create_engine(url)
        self.sessions = sessionmaker(self.engine)
        self.root, self.owner = root, owner
        self.storage = FilesystemVaultStorage(root / "vault")
        self.store = OriginalStore(self.storage)
        self.watcher = PreservationWatcher(
            self.sessions, owner, root, store=self.store, provider_enabled=False
        )
        self.local = root / "owned" / "Artist" / "Master" / "Song.wav"
        self.local.parent.mkdir(parents=True)
        self.file = root / "library" / "track.wav"
        self.file.parent.mkdir()
        (root / "connections.json").write_text(
            json.dumps(dict(owner=str(owner), local_grant="own-1", library=True))
        )
        self.mode = root / "mode.txt"
        self.catalog()

    def catalog(self, *tracks: dict[str, Any]) -> None:
        (self.root / "catalog.json").write_text(
            json.dumps(dict(owner=str(self.owner), complete=True, tracks=tracks))
        )

    def track(self, **fields: Any) -> dict[str, Any]:
        return {
            **dict(
                artist="Artist",
                title="Song",
                object_id="track",
                edition_id="remaster",
                version="Remaster",
                duration_ms=2000,
                sha256=digest(self.file.read_bytes()),
                grant_id="license-1",
                expires_at="2099-01-01T00:00:00Z",
                allow_vault=True,
            ),
            **fields,
        }

    def scan(self) -> None:
        with self.sessions.begin() as s:
            request_run(s, self.owner, uuid4())
        self.watcher.tick([])

    def report(self) -> dict[str, Any]:
        with self.sessions() as s:
            return archive_report(s, self.owner)

    def work(self) -> None:
        errors = []

        def execute(context: JobExecutionContext, lease: JobLease) -> None:
            try:
                self.watcher.acquire(context, lease, None)
            except JobExecutionError:
                raise
            except Exception as exc:
                errors.append(exc)
                raise

        worker = JobWorker(
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(self.sessions, claim_owner=self.owner),
            worker_id="private-archive",
            registry=JobHandlerRegistry({PRESERVE: execute}),
        )
        worker.run_once()
        if errors:
            raise errors[0]

    def jobs(self) -> list[str]:
        with self.sessions() as s:
            return list(
                s.scalars(
                    text(
                        "SELECT state FROM jobs.job WHERE user_id=:owner "
                        "AND job_type=:kind ORDER BY created_at,job_id"
                    ),
                    dict(owner=self.owner, kind=PRESERVE.job_type),
                )
            )

    def objects(self) -> set[str]:
        return {key.value for key in self.storage.inventory().object_keys}


@pytest.fixture
def stand(
    database_url: str, database_connection: Connection[Any], tmp_path: Path
) -> Iterator[Stand]:
    owner = insert_user(database_connection, role="OWNER")
    database_connection.commit()
    instance = Stand(database_url, owner, tmp_path)
    try:
        yield instance
    finally:
        instance.engine.dispose()


def test_authorized_publication_full_print_and_held_file(stand: Stand) -> None:
    # Changing noise bands exercise the real decoder beyond the 120 second preview.
    a = stand
    rng = np.random.default_rng(42)
    with wave.open(str(a.file), "wb") as stream:
        stream.setparams((1, 2, 8000, 0, "NONE", "NONE"))
        for _ in range(135 * 4):
            samples = rng.normal(0, 1200, 2000)
            band = np.convolve(samples, rng.normal(size=7), mode="same")
            stream.writeframes(band.clip(-32000, 32000).astype("<i2").tobytes())
    track = a.track(provider="youtube", provider_object_id="tX_456789-a", duration_ms=135000)
    assert full_chromaprint(a.file, "0" * 64) is None
    payload = full_chromaprint(a.file, track["sha256"])
    assert payload and len(decode_chromaprint(payload)) > 1000
    assert full_print(payload, 135000) == payload and full_print(payload, 180000) is None
    a.catalog(track)
    a.scan()
    assert a.report()["copies"]["total"] == 0 and not a.jobs()
    a.mode.write_text("enabled")
    a.scan()
    a.work()
    assert a.jobs() == ["COMPLETED"]
    assert a.report()["copies"]["ready"] == 1
    a.catalog({**track, "provider": "soundcloud", "provider_object_id": "author/song"})
    a.scan()
    assert a.report()["copies"]["missing_id"] == 1
    a.catalog({**track, "provider": "soundcloud", "provider_object_id": "123456789"})
    a.scan()
    a.scan()
    assert a.jobs() == ["COMPLETED"]
    report = a.report()
    assert report["copies"]["total"] == report["copies"]["ready"] == 2
    assert "fingerprint_payload" not in str(report)
    with a.sessions.begin() as s:
        rows = s.execute(
            text("""
            SELECT publication_id,fingerprint_payload FROM discovery.preservation_copy
            WHERE owner=:owner AND proof='registry'
        """),
            dict(owner=a.owner),
        )
        assert {k: v for k, v in rows} == {"tX_456789-a": payload, "123456789": payload}
        old = report["versions"][0]
        assert review_version(s, a.owner, old["event"], "remove", "owner request", old["revision"])
    assert a.report()["copies"]["total"] == 0


def test_private_originals_and_editions(stand: Stand) -> None:
    a = stand
    payload = pcm(1)
    first = digest(payload)
    a.local.write_bytes(payload)
    a.scan()
    assert a.report()["mode"] == "report"
    assert not (a.root / "registry.json").exists() and not a.objects() and not a.jobs()
    a.mode.write_text("enabled")
    a.watcher.tick([])
    assert (a.root / "registry.json").is_file()
    assert a.jobs() == ["QUEUED"] and a.report()["worker"] == "offline"
    assert a.watcher.heartbeat() and a.report()["worker"] == "online"
    a.work()
    assert a.jobs() == ["COMPLETED"], a.report()
    assert verified(a.storage, first)
    a.scan()
    assert a.objects() == {first} and a.jobs() == ["COMPLETED"]
    with a.sessions() as s:
        assert reports(s, a.owner)[0]["counts"]["new"] == 0
        assert archive_report(s, uuid4())["versions"] == []
        history = automatic_download_history(s, a.owner, now=datetime.now(UTC), page=1)
        assert [row.source for row in history.entries] == ["preservation"]
    a.file.write_bytes(pcm(2))
    a.catalog(a.track())
    a.watcher.tick([])
    a.work()
    assert a.jobs() == ["COMPLETED"] * 2
    second = digest(pcm(2))
    assert a.objects() == {first, second}
    a.file.write_bytes(pcm(3))
    a.catalog(a.track(version="Radio Edit", edition_id="radio"))
    a.watcher.tick([])
    a.work()
    a.scan()
    expected = {first, second, digest(pcm(3))}
    assert a.objects() == expected and all(verified(a.storage, h) for h in expected)
    versions = a.report()["versions"]
    assert {v["sha256"] for v in versions if v["status"] == "verified"} == expected
    old = next(v for v in versions if v["sha256"] == first)
    with a.sessions.begin() as s:
        assert not review_version(s, uuid4(), old["event"], "remove", "test", old["revision"])
        assert review_version(s, a.owner, old["event"], "remove", "owner request", old["revision"])
    a.scan()
    assert next(v for v in a.report()["versions"] if v["sha256"] == first)["status"] == "removed"
    assert a.jobs() == ["COMPLETED"] * 3
    a.mode.write_text("paused")
    a.local.write_bytes(pcm(4))
    a.watcher.tick([])
    assert not a.watcher.heartbeat() and a.jobs() == ["COMPLETED"] * 3
    assert a.objects() == expected


def test_prepublication_guard_and_permissions(
    stand: Stand, monkeypatch: pytest.MonkeyPatch
) -> None:
    a = stand
    a.mode.write_text("enabled")
    a.file.write_bytes(pcm(5))
    a.catalog(a.track(allow_vault=False))
    a.scan()
    assert not a.jobs()
    [unverified] = a.report()["versions"]
    assert unverified["reason"] == "permission_unconfirmed"
    with a.sessions.begin() as s:
        assert review_version(
            s, a.owner, unverified["event"], "confirm", "Edition verified", unverified["revision"]
        )
    a.scan()
    assert a.report()["versions"][0]["needs_review"] and not a.jobs()
    a.catalog(a.track())
    a.watcher.tick([])
    original = a.storage.verify_staging

    def revoke(key: OpaqueStorageKey) -> VerifiedStagedFile:
        proof = original(key)
        a.catalog(a.track(revoked=True))
        return proof

    with monkeypatch.context() as patch:
        patch.setattr(a.storage, "verify_staging", revoke)
        a.work()
    assert a.jobs() == ["FAILED"] and not a.objects()
    assert a.report()["versions"][0]["error_code"] == "preservation.permission_revoked"
    a.scan()
    assert not a.objects() and a.report()["versions"][0]["reason"] == "permission_revoked"
    a.catalog(a.track(grant_id="renewed"))
    a.watcher.tick([])
    a.file.write_bytes(pcm(6))
    a.work()
    assert a.jobs() == ["FAILED", "FAILED"] and not a.objects()
    assert any(v["error_code"] == "preservation.file_changed" for v in a.report()["versions"])


def test_capacity_retry_corruption_and_restore(stand: Stand) -> None:
    a = stand
    a.mode.write_text("enabled")
    data = pcm(7)
    key = digest(data)
    a.local.write_bytes(data)
    a.file.write_bytes(data)
    a.catalog(a.track())
    a.scan()
    assert a.jobs() == ["QUEUED"]
    a.store.minimum_free = 2**60
    a.work()
    assert not a.objects() and a.jobs() == ["RETRY_WAIT"]
    assert a.report()["versions"][0]["error_code"] == "preservation.low_space"
    a.store.minimum_free = 0
    with a.sessions.begin() as s:
        s.execute(text("UPDATE jobs.job SET scheduled_at=now() WHERE user_id=:o"), dict(o=a.owner))
    a.work()
    assert a.jobs() == ["COMPLETED"] and a.objects() == {key}
    assert a.local.read_bytes() == data
    (a.root / "backups").mkdir()
    (a.root / "backups" / key).write_bytes(data)
    a.scan()
    assert all(v["status"] == "restored" for v in a.report()["versions"])
    [obj] = (a.root / "vault").rglob(key)
    obj.chmod(0o600)
    obj.write_bytes(pcm(8))
    a.scan()
    assert all(v["status"] == "corrupt" for v in a.report()["versions"])
    assert a.jobs() == ["COMPLETED"]
    target = a.root.parent / (uuid4().hex + "-isolated")
    assert restore_backup(a.root, key, target)
    assert verified(FilesystemVaultStorage.open_existing(target), key)


def test_invalid_snapshot_preserves_evidence_and_pauses_work(stand: Stand) -> None:
    a = stand
    a.mode.write_text("enabled")
    a.file.write_bytes(pcm(11))
    a.catalog(a.track())
    a.scan()
    registry = (a.root / "registry.json").read_bytes()
    [event] = a.report()["changes"]
    (a.root / "catalog.json").write_text(
        json.dumps(dict(owner=str(a.owner), complete=False, tracks=[]))
    )
    a.watcher.tick([])
    invalid = a.report()
    assert invalid["registry"] == "invalid" and invalid["last_partial"]
    assert invalid["changes"] == [event]
    assert (a.root / "registry.json").read_bytes() == registry
    a.work()
    assert a.jobs() == ["FAILED"] and not a.objects()
    a.catalog(a.track())
    a.watcher.tick([])
    a.work()
    assert a.jobs() == ["FAILED", "COMPLETED"]
    assert a.objects() == {digest(pcm(11))}
    a.catalog(a.track(revoked=True))
    a.watcher.tick([])
    [revoked] = a.report()["versions"]
    assert revoked["needs_review"] and revoked["reason"] == "permission_revoked"
    assert a.jobs() == ["FAILED", "COMPLETED"]
    a.catalog(a.track(grant_id="new-permission"))
    a.watcher.tick([])
    assert a.jobs() == ["FAILED", "COMPLETED"]
    assert a.objects() == {digest(pcm(11))}

"""Real database and filesystem proof for receipt publication and replay."""

from __future__ import annotations

import hashlib
import importlib.util
import json
import os
import sys
from concurrent.futures import Future, ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.models import (
    CatalogBrowsePageRow,
    DeviceRow,
    LibraryEntryRow,
    SyncEventRow,
    UploadChunkRow,
    UploadSessionRow,
    UserAccountRow,
    UserSessionRow,
)
from autplay.adapters.postgresql.models.resource_admission import (
    ResourceAdmissionRow,
    ResourceIoExecutionRow,
    ResourceIoPermitRow,
)
from autplay.adapters.postgresql.models.track_metadata import (
    TrackMetadataRevisionRow,
    TrackMetadataRow,
)
from autplay.adapters.postgresql.vault_uow import (
    SqlAlchemyVaultUnitOfWorkFactory,
    TransactionalIngestRepository,
)
from autplay.application.imports import ImportJobHandler
from autplay.application.job_worker import JobHandlerRegistry, JobWorker
from autplay.application.vault_ingest import VaultIngestHandler
from autplay.domain.jobs import JobKey
from autplay.domain.vault import AudioTechnicalMetadata, ChromaprintEvidence
from sqlalchemy import create_engine, func, select
from sqlalchemy.orm import Session

_PATH = Path(__file__).resolve().parents[3] / "tools/acquisition_vault_bridge.py"
_SPEC = importlib.util.spec_from_file_location("acquisition_vault_bridge", _PATH)
assert _SPEC and _SPEC.loader
bridge = importlib.util.module_from_spec(_SPEC)
sys.modules[_SPEC.name] = bridge
_SPEC.loader.exec_module(bridge)


def _recover_saved_upload(backend: Any, receipt: Any, worker: JobWorker) -> dict[str, Any]:
    """Recreate a playlist publication interrupted after create(), before its first byte."""
    state = backend.advance(receipt, {})
    worker.run_once()
    state = backend.advance(receipt, state)
    state = backend.advance(receipt, state)
    assert state["state"] == "UPLOADING"
    previous = UUID(state["upload_id"])
    with backend.sessions.begin() as session:
        upload = session.get(UploadSessionRow, previous)
        assert upload is not None
        upload.created_at = datetime.now(UTC) - timedelta(days=2)
        upload.expires_at = datetime.now(UTC) - timedelta(days=1)

    for field in ("upload_id", "import_id", "recording_id", "library_id", "ref_id"):
        with pytest.raises(bridge.ReceiptError, match="receipt_upload_mismatch"):
            backend.resume_receipt(receipt, {**state, field: str(uuid4())})
    with pytest.raises(bridge.ReceiptError, match="receipt_checkpoint_invalid"):
        backend.resume_receipt(receipt, {})
    payload = receipt.audio.read_bytes()
    receipt.audio.write_bytes(b"x" * len(payload))
    with pytest.raises(bridge.ReceiptError, match="receipt_integrity_mismatch"):
        backend.resume_receipt(receipt, state)
    receipt.audio.write_bytes(payload)
    receipt = bridge.read_receipt(receipt.path, receipt.audio.parent.parent)
    with backend.sessions() as session:
        assert session.scalar(select(func.count()).select_from(UploadSessionRow)) == 1
    conflict, _ = backend.vault.create(
        backend.principal,
        recording_id=UUID(state["recording_id"]),
        expected_size=receipt.byte_size,
        declared_sha256=receipt.sha256,
        idempotency_key="different-publication",
    )
    with pytest.raises(bridge.ReceiptError, match="receipt_recording_conflict"):
        backend.resume_receipt(receipt, state)
    backend.vault.cancel(backend.principal, conflict.upload_id)

    renewed = backend.resume_receipt(receipt, state)
    assert renewed["upload_id"] != state["upload_id"]
    assert renewed["renewed_from"] == str(previous)
    assert backend.resume_receipt(receipt, state) == renewed
    for key in ("import_id", "recording_id", "library_id", "ref_id"):
        assert renewed[key] == state[key]
    with pytest.raises(bridge.ReceiptError, match="receipt_upload_mismatch"):
        backend.resume_receipt(receipt, {**renewed, "renewed_from": str(uuid4())})
    uploaded = backend.resume_receipt(receipt, renewed)
    assert uploaded["state"] == "INGESTING"
    worker.run_once()
    result: dict[str, Any] = backend.resume_receipt(receipt, uploaded)
    assert result["state"] == "PUBLISHED"
    assert backend.resume_receipt(receipt, result) == result
    # Even losing every checkpoint since expiry must reuse the committed replacement.
    assert backend.resume_receipt(receipt, state) == renewed
    assert backend.resume_receipt(receipt, renewed)["variant_id"] == result["variant_id"]
    with backend.sessions() as session:
        assert session.scalar(select(func.count()).select_from(UploadSessionRow)) == 3
        original = session.get(UploadSessionRow, previous)
        assert original is not None and original.state == "EXPIRED" and not original.received_size
        assert session.scalar(select(func.count()).select_from(UploadChunkRow)) >= 2
    return result


@pytest.mark.parametrize(
    ("metadata_fail_first", "recovery"),
    [(False, None), (True, None), (False, "direct"), (False, "admitted")],
)
def test_receipt_replay_publishes_one_playable_entry(
    database_url: str,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    metadata_fail_first: bool,
    recovery: str | None,
    request: pytest.FixtureRequest,
) -> None:
    if recovery != "direct":
        request.getfixturevalue("internal_io_budget")
    monkeypatch.setenv(
        "AUTPLAY_DIRECT_VAULT_UPLOAD_ENABLED", "true" if recovery == "direct" else "false"
    )
    monkeypatch.setenv("AUTPLAY_DATABASE_URL", database_url)
    monkeypatch.setenv("AUTPLAY_AUTH_SIGNING_SECRET", "test-only-auth-" * 4)
    monkeypatch.setenv("AUTPLAY_PUBLIC_ACCESS_SOURCE_HMAC_SECRET", "test-only-source-" * 4)
    monkeypatch.setenv("AUTPLAY_VAULT_ROOT", str(tmp_path / "vault"))
    monkeypatch.setenv("AUTPLAY_VAULT_LOW_DISK_BYTES", "0")
    owner = uuid4()
    engine = create_engine(database_url)
    with Session(engine) as session:
        session.add(UserAccountRow(user_id=owner, display_name="owner", role="OWNER"))
        session.commit()
    tools = _PATH.parent
    monkeypatch.syspath_prepend(str(tools))
    monkeypatch.syspath_prepend(str(tools / "local_music_acquisition/src"))
    handoff = importlib.import_module("acquisition_vault_handoff")
    owner_key = importlib.import_module("local_music_acquisition.publication")
    item = {"row_number": 1, "title": "Artist_-_Quiet_Song.mp3", "artist": "Artist", "album": None}
    key = owner_key.track_key(owner_key.PlaylistItem(**item))
    audio_dir = tmp_path / "music/tracks" / key / "jamendo"
    audio_dir.mkdir(parents=True)
    payload = b"immutable bridge test bytes"
    if recovery:
        payload += bytes(1024 * 1024)
    (audio_dir / "sample.flac").write_bytes(payload)
    receipt_path = audio_dir.parent / "receipt.json"
    receipt_path.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "key": key,
                "vault_handoff_owner": str(owner),
                "provider": "jamendo",
                "filename": "sample.flac",
                "sha256": hashlib.sha256(payload).hexdigest(),
                "bytes": len(payload),
                "duration_seconds": 2,
                "item": item,
                "source_metadata": {
                    "schema_version": 1,
                    "provider": "JAMENDO",
                    "source_id": "123",
                    "fields": {
                        "title": "Quiet Song",
                        "artist": "Artist",
                        "album": "Source Album",
                        "release_date": "2020",
                        "track_number": 2,
                    },
                    "external_ids": {"native_album_id": "44"},
                    "artwork": [],
                },
            }
        )
    )
    receipt = bridge.read_receipt(receipt_path, tmp_path / "music")
    backend = bridge.Backend(owner, provision=True)
    schedule_metadata = backend.schedule_metadata
    metadata_calls = 0

    def schedule(receipt: Any, checkpoint: dict[str, Any]) -> None:
        nonlocal metadata_calls
        metadata_calls += 1
        if metadata_fail_first and metadata_calls == 1:
            raise RuntimeError("simulated metadata handoff outage")
        schedule_metadata(receipt, checkpoint)

    monkeypatch.setattr(backend, "schedule_metadata", schedule)

    class Media:
        def inspect(self, path: Path) -> AudioTechnicalMetadata:
            assert path.read_bytes() == payload
            return AudioTechnicalMetadata("flac", "flac", 48000, 2, 2000, None, 16)

    class Fingerprints:
        def fingerprint(self, path: Path) -> ChromaprintEvidence:
            assert path.read_bytes() == payload
            return ChromaprintEvidence("chromaprint", "1.6.1", 2000, b"fixture")

    ingest = VaultIngestHandler(
        repository=TransactionalIngestRepository(
            SqlAlchemyVaultUnitOfWorkFactory(backend.sessions)
        ),
        storage=FilesystemVaultStorage(tmp_path / "vault"),
        media=Media(),
        fingerprints=Fingerprints(),
    )
    worker = JobWorker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(backend.sessions),
        worker_id="bridge-test",
        registry=JobHandlerRegistry(
            {
                JobKey("library.import", 1): ImportJobHandler(backend.sessions),
                JobKey("vault.ingest", 1): ingest,
            }
        ),
    )
    checkpoint: dict[str, Any] = {
        "state": "DISCOVERED",
        "sha256": receipt.sha256,
        "signature": list(receipt.signature),
    }
    try:
        if recovery:
            checkpoint.update(_recover_saved_upload(backend, receipt, worker))
            receipt = bridge.read_receipt(receipt_path, tmp_path / "music")
            checkpoint["signature"] = list(receipt.signature)
        for _ in range(20):
            previous = dict(checkpoint)
            checkpoint = bridge.advance_checkpoint(backend, receipt, previous)
            # Simulate process death between the external commit and checkpoint persistence.
            replay = bridge.advance_checkpoint(backend, receipt, previous)
            for key in ("import_id", "recording_id", "ref_id", "upload_id", "variant_id"):
                if key in checkpoint:
                    assert replay[key] == checkpoint[key]
            if checkpoint["state"] == "UPLOADING":
                with backend.sessions() as session:
                    row = session.get(TrackMetadataRow, UUID(checkpoint["ref_id"]))
                    assert row is not None and row.document["fields"]["title"] == "Quiet Song"
            worker.run_once()
            if checkpoint["state"] == "PUBLISHED":
                break
        assert checkpoint["state"] == "PUBLISHED"
        if metadata_fail_first:
            assert checkpoint["metadata_state"] == "PENDING"
            with backend.sessions() as session:
                assert session.scalar(select(LibraryEntryRow.availability_status)) == "VAULT"
            checkpoint["metadata_retry_at"] = 0
            checkpoint = bridge.advance_checkpoint(backend, receipt, checkpoint)
        assert checkpoint["metadata_state"] == "SCHEDULED"
        with backend.sessions() as session:
            assert session.scalar(select(func.count()).select_from(LibraryEntryRow)) == 1
            assert session.scalar(select(func.count()).select_from(UserSessionRow)) == 0
            admissions = session.scalars(select(ResourceAdmissionRow)).all()
            if recovery == "direct":
                assert not admissions and backend.resource is None
            else:
                assert admissions
                assert {row.authority_kind for row in admissions} == {"LOCAL_BRIDGE"}
                assert {row.resource_type for row in admissions} == {"UPLOAD_INTENT"}
                assert {row.state for row in admissions} == {"RELEASED"}
            assert session.scalar(select(func.count()).select_from(ResourceIoPermitRow)) == 0
            assert session.scalar(select(func.count()).select_from(ResourceIoExecutionRow)) == 0
            published = session.scalars(
                select(SyncEventRow).where(SyncEventRow.event_type == "LIBRARY_ENTRY_UPSERTED")
            ).all()
            assert len(published) == 1
            assert published[0].payload["server_user_track_ref_id"] == checkpoint["ref_id"]
            assert published[0].payload["availability_status"] == "VAULT"
            card = session.get(
                CatalogBrowsePageRow, "vault-display-v1:" + checkpoint["recording_id"]
            )
            assert card is not None and card.document["title"] == "Quiet Song"
            assert card.document["source_title"] == "Artist_-_Quiet_Song.mp3"
            metadata = session.get(TrackMetadataRow, UUID(checkpoint["ref_id"]))
            assert metadata is not None
            assert metadata.document["acquisition_evidence"] == receipt.source_metadata
            assert metadata.document["fields"]["title"] == "Quiet Song"
            assert metadata.document["provenance"]["title"]["source"] == "SOURCE_NATIVE"
            metadata_identity = (metadata.revision, metadata.generation, metadata.job_id)
            assert session.scalar(select(func.count()).select_from(TrackMetadataRevisionRow)) == 2
        # Commit succeeded but its local acknowledgment was lost: concurrent replay is one command.
        missing_ack = {
            key: value for key, value in checkpoint.items() if not key.startswith("metadata_")
        }
        with ThreadPoolExecutor(max_workers=2) as pool:
            replays = list(
                pool.map(
                    lambda _: bridge.advance_checkpoint(backend, receipt, missing_ack), range(2)
                )
            )
        assert all(
            result["state"] == "PUBLISHED" and result["metadata_state"] == "SCHEDULED"
            for result in replays
        )
        with backend.sessions() as session:
            metadata = session.get(TrackMetadataRow, UUID(checkpoint["ref_id"]))
            assert metadata is not None
            assert (metadata.revision, metadata.generation, metadata.job_id) == metadata_identity
            assert session.scalar(select(func.count()).select_from(TrackMetadataRevisionRow)) == 2
        # A richer source receipt updates only metadata; audio/import/library identity stays fixed.
        changed_doc = json.loads(receipt_path.read_text())
        changed_doc["source_metadata"]["fields"]["album"] = "Other Edition"
        changed_doc["source_metadata"]["external_ids"]["native_album_id"] = "45"
        receipt_path.write_text(json.dumps(changed_doc))
        changed = bridge.read_receipt(receipt_path, tmp_path / "music")
        assert changed.identity == receipt.identity
        updated = bridge.advance_checkpoint(backend, changed, checkpoint)
        assert updated["metadata_state"] == "SCHEDULED"
        assert updated["upload_id"] == checkpoint["upload_id"]
        assert updated["variant_id"] == checkpoint["variant_id"]
        with backend.sessions() as session:
            metadata = session.get(TrackMetadataRow, UUID(checkpoint["ref_id"]))
            assert metadata is not None
            assert (
                metadata.document["acquisition_evidence"]["external_ids"]["native_album_id"] == "45"
            )
            assert metadata.document["acquisition_refresh_pending"] is True
            assert metadata.generation == metadata_identity[1]
            assert session.scalar(select(func.count()).select_from(LibraryEntryRow)) == 1
            assert session.scalar(select(func.count()).select_from(TrackMetadataRevisionRow)) == 3
        storage = FilesystemVaultStorage.open_existing(tmp_path / "vault")
        handoff.verify_publication(backend.sessions, storage, owner, changed, updated)
        with pytest.raises(ValueError, match="publication mismatch"):
            handoff.verify_publication(backend.sessions, storage, uuid4(), changed, updated)
        state = tmp_path / "published"
        state.mkdir()
        bridge.save(state / f"{changed.identity}.json", updated)
        index = tmp_path / "index"

        def verify(value: Any, evidence: dict[str, Any]) -> None:
            handoff.verify_publication(backend.sessions, storage, owner, value, evidence)

        assert handoff.scan([tmp_path / "music"], state, index, owner, verify, apply=True) == {
            "released": 1
        }
        assert not changed.audio.exists()
        assert receipt_path.with_name("stored.json").exists()
        handoff.verify_publication(backend.sessions, storage, owner, changed, updated)
        # Tampered completed bytes never enter import or upload.
        (audio_dir / "sample.flac").write_bytes(b"x" * len(payload))
        with pytest.raises(bridge.ReceiptError, match="integrity_mismatch"):
            bridge.verify_audio(receipt)
        with backend.sessions.begin() as session:
            device = session.get(DeviceRow, backend.device)
            assert device is not None
            device.revoked_at = session.scalar(select(func.clock_timestamp()))
        with pytest.raises(bridge.ReceiptError, match="bridge_device_not_active"):
            backend.authorize()
        with pytest.raises(ValueError, match="publication mismatch"):
            handoff.verify_publication(backend.sessions, storage, owner, changed, updated)
    finally:
        backend.close()
        engine.dispose()


def test_new_completion_preempts_full_backfill(tmp_path: Path) -> None:
    receipts = {}
    for i in range(4):
        path = tmp_path / str(i)
        path.write_text("receipt")
        os.utime(path, (i + 1, i + 1))
        receipts[str(i)] = bridge.Receipt(path, path, str(i), "", 0, b"", (0, 0))
    checkpoints = {str(i): {"state": "INGESTING"} for i in range(3)}
    assert bridge.select_work(receipts, checkpoints, 3) == ["3", "2", "1"]
    assert checkpoints["0"]["state"] == "INGESTING"


def test_ready_publication_does_not_wait_for_unrelated_upload() -> None:
    slow_upload: Future[dict[str, Any]] = Future()
    ready_publication: Future[dict[str, Any]] = Future()
    ready_publication.set_result({"state": "PUBLISHED"})
    in_flight = {"slow": slow_upload, "ready": ready_publication}
    assert bridge.completed_work(in_flight) == {"ready": {"state": "PUBLISHED"}}
    assert set(in_flight) == {"slow"}
    assert not slow_upload.done()
    assert bridge.completed_work(in_flight) == {}


@pytest.mark.parametrize("document", [[], {"schema_version": 1, "key": "key", "item": None}])
def test_malformed_receipt_is_isolated(tmp_path: Path, document: object) -> None:
    directory = tmp_path / "tracks/key/provider"
    directory.mkdir(parents=True)
    (directory / "audio").write_bytes(b"x")
    if isinstance(document, dict):
        document.update(provider="provider", filename="audio", bytes=1, sha256="0" * 64)
    path = directory.parent / "receipt.json"
    path.write_text(json.dumps(document))
    with pytest.raises(bridge.ReceiptError):
        bridge.read_receipt(path, tmp_path)


@pytest.mark.parametrize(
    ("expected", "title", "reasons"),
    [
        (3876.27, "Internal Flight (Remastered)", ()),
        (None, "Song", ("duration_outside_track_limit",)),
        (3866.0, "Song", ("duration_outside_track_limit",)),
        (3876.27, "Full Album", ("non_track_label",)),
        (3876.27, "Song (1 hour loop)", ("non_track_label",)),
    ],
)
def test_bridge_rechecks_long_track_reference_and_labels(
    tmp_path: Path, expected: float | None, title: str, reasons: tuple[str, ...]
) -> None:
    folder = tmp_path / "tracks" / "test" / "soundcloud"
    folder.mkdir(parents=True)
    (folder / "audio.m4a").write_bytes(b"x")
    receipt = folder.parent / "receipt.json"
    document = {
        "schema_version": 1,
        "key": "test",
        "provider": "soundcloud",
        "filename": "audio.m4a",
        "bytes": 1,
        "sha256": hashlib.sha256(b"x").hexdigest(),
        "duration_seconds": 3876.323,
        "item": {"artist": "Artist", "title": title, "expected_duration_seconds": expected},
    }
    receipt.write_text(json.dumps(document), encoding="utf-8")
    assert bridge.read_receipt(receipt, tmp_path).policy_reasons == reasons


def test_bridge_serializes_two_encodes_but_not_unrelated_tracks(tmp_path: Path) -> None:
    receipts = {}
    for i, title in enumerate(("No Surprises", "Other", "No Surprises")):
        path = tmp_path / str(i)
        data = json.dumps([{"artist": "Radiohead", "title": title}]).encode()
        receipts[str(i)] = bridge.Receipt(path, path, str(i), "", 1, data, (1, 0), i + 1)
    assert bridge.select_work(receipts, {}, 8) == ["2", "1"]
    active = {"0": {"state": "INGESTING"}}
    assert bridge.select_work(receipts, active, 8) == ["0", "1"]


@pytest.mark.usefixtures("internal_io_budget")
@pytest.mark.parametrize("strict", [False, True])
def test_owner_bridge_quality_upgrade_retains_playback_and_catalog_identity(
    database_url: str,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    strict: bool,
) -> None:
    import base64

    from autplay.adapters.postgresql.recording_upgrade import UpgradeReview, route
    from autplay.adapters.postgresql.shared_catalog import PUBLISHED_AUDIO, enable_bridge_catalog
    from sqlalchemy import text

    monkeypatch.setenv("AUTPLAY_DATABASE_URL", database_url)
    monkeypatch.setenv("AUTPLAY_AUTH_SIGNING_SECRET", "test-only-auth-" * 4)
    monkeypatch.setenv("AUTPLAY_PUBLIC_ACCESS_SOURCE_HMAC_SECRET", "test-only-source-" * 4)
    monkeypatch.setenv("AUTPLAY_VAULT_ROOT", str(tmp_path / "vault"))
    monkeypatch.setenv("AUTPLAY_VAULT_LOW_DISK_BYTES", "0")
    monkeypatch.setenv("AUTPLAY_ACOUSTIC_STATE", str(tmp_path))
    (tmp_path / "reviews").mkdir()
    owner = uuid4()
    engine = create_engine(database_url)
    with Session(engine) as session:
        session.add(UserAccountRow(user_id=owner, display_name="owner", role="OWNER"))
        session.commit()
    # Synthetic algorithm-1 print. Incrementing words flip consecutive low bits.
    deltas = []
    for word in range(1, 465):
        deltas.extend([1] * (word ^ (word - 1)).bit_length() + [0])
    bits = sum(value << (i * 3) for i, value in enumerate(deltas))
    encoded = (
        b"\x01" + (464).to_bytes(3, "big") + bits.to_bytes((3 * len(deltas) + 7) // 8, "little")
    )
    fp = base64.urlsafe_b64encode(encoded).rstrip(b"=")
    fields = {"artist": "Artist", "title": "Song"}
    mbid = str(uuid4())

    def sample(name: str) -> Any:
        provider = "yt_dlp" if name == "new" else "soundcloud"
        directory = tmp_path / "music" / "tracks" / name / provider
        directory.mkdir(parents=True)
        payload = b"new" if name == "mirror" else name.encode()
        (directory / "track.mp3").write_bytes(payload)
        digest = hashlib.sha256(payload).hexdigest()
        path = directory.parent / "receipt.json"
        path.write_text(
            json.dumps(
                dict(
                    schema_version=1,
                    key=name,
                    provider=provider,
                    filename="track.mp3",
                    bytes=len(payload),
                    sha256=digest,
                    duration_seconds=60,
                    item=fields,
                    source_metadata=dict(
                        schema_version=1,
                        provider="YOUTUBE" if name == "new" else "SOUNDCLOUD",
                        source_id=(
                            "_abcdefghij"
                            if name == "new"
                            else {"old": "101", "mirror": "102"}.get(name, "103")
                        ),
                        fields=dict(**fields, album="Album") if name == "new" else {},
                    ),
                )
            )
        )
        if name != "old" or strict:
            codes = ["GBAYE9700386"] if strict else ["GBAYE9700386", "GBBKS1700116"]
            (tmp_path / "reviews" / (digest + ".json")).write_text(
                json.dumps(
                    dict(
                        **fields,
                        sha256=digest,
                        audio_bytes=len(payload),
                        seconds=60,
                        bitrate_bps=258081 if name == "old" else 320000,
                        signal={"reasons": []},
                        decision="matched",
                        version_check="checked",
                        status="strong",
                        official=True,
                        artist_title=True,
                        conflicting=False,
                        cover=None,
                        score=0.994,
                        tags=fields,
                        mbid=mbid,
                        work=str(uuid4()),
                        release=str(uuid4()),
                        acoustid=str(uuid4()),
                        isrcs=["GBBKS1700116"] if name == "conflict" else codes,
                        fingerprint=fp.decode(),
                        unique=strict,
                        reference=strict,
                    )
                )
            )
        return bridge.read_receipt(path, tmp_path / "music")

    class Media:
        def inspect(self, path: Path) -> AudioTechnicalMetadata:
            bps = 258081 if path.read_bytes() == b"old" else 320000
            return AudioTechnicalMetadata("mp3", "mp3", 44100, 2, 60000, bps, None)

    class Fingerprints:
        def fingerprint(self, path: Path) -> ChromaprintEvidence:
            payload = b"invalid" if path.read_bytes() == b"wrong" else fp
            return ChromaprintEvidence("chromaprint", "1.6.1", 60000, payload)

    archive = tmp_path / "state" / "preservation"
    archive.mkdir(parents=True)
    (archive / "mode.txt").write_text("enabled")
    backend = bridge.Backend(owner, provision=True, preservation_root=archive)
    ingest = VaultIngestHandler(
        repository=TransactionalIngestRepository(
            SqlAlchemyVaultUnitOfWorkFactory(backend.sessions)
        ),
        storage=FilesystemVaultStorage(tmp_path / "vault"),
        media=Media(),
        fingerprints=Fingerprints(),
    )
    worker = JobWorker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(backend.sessions),
        worker_id="upgrade-test",
        registry=JobHandlerRegistry(
            {
                JobKey("library.import", 1): ImportJobHandler(backend.sessions),
                JobKey("vault.ingest", 1): ingest,
            }
        ),
    )

    def run(receipt: Any) -> dict[str, Any]:
        state: dict[str, Any] = {"state": "DISCOVERED", "signature": list(receipt.signature)}
        for _ in range(15):
            previous = state
            state = bridge.advance_checkpoint(backend, receipt, state)
            if state["state"] in ("PUBLISHED", "NEEDS_REVIEW"):
                if state.get("quality_decision") == "upgraded":
                    replay = bridge.advance_checkpoint(backend, receipt, previous)
                    assert replay["quality_decision"] == "replayed"
                    assert replay["variant_id"] == state["variant_id"]
                return state
            worker.run_once()
        pytest.fail("bridge did not finish")

    try:
        old, new = sample("old"), sample("new")
        first = run(old)
        published = text(f"SELECT external_reference_id FROM ({PUBLISHED_AUDIO}) p")
        with backend.sessions.begin() as s:
            assert enable_bridge_catalog(s) == 1
            initial_version = s.scalar(select(LibraryEntryRow.row_version))
            assert initial_version is not None
            handle = s.scalar(published)
            assert handle is not None
            args = (
                owner,
                backend.device,
                json.loads(new.payload)[0],
                new.sha256,
                new.byte_size,
                tmp_path,
            )
            assert route(s, uuid4(), *args[1:]) is None
            with s.begin_nested() as check:
                s.execute(
                    text("""
                        WITH pin AS (
                            INSERT INTO discovery.preservation_case(owner,event,document)
                            VALUES (:owner,'protected','{}') RETURNING owner,event
                        )
                        INSERT INTO discovery.preservation_version(
                            owner,event,revision,document,object_id,variant_id)
                        SELECT pin.owner,pin.event,'one','{}',v.vault_object_id,v.audio_variant_id
                        FROM pin CROSS JOIN vault.audio_variant v WHERE v.audio_variant_id=:id
                    """),
                    dict(owner=owner, id=UUID(first["variant_id"])),
                )
                with pytest.raises(UpgradeReview, match="protected"):
                    route(s, *args)
                check.rollback()
            s.execute(text("UPDATE vault.recording_canonical_variant SET policy_version='manual'"))
            with pytest.raises(UpgradeReview, match="protected"):
                route(s, *args)
            s.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
        if strict:
            conflict = run(sample("conflict"))
            assert conflict["state"] == "NEEDS_REVIEW"
            assert conflict["error"] == "upgrade_reference_conflict"
        wrong = run(sample("wrong"))
        assert wrong["state"] == "NEEDS_REVIEW"
        assert wrong["error"] == "upgrade_full_fingerprint_mismatch"
        assert (
            str(backend.vault.resolve_playback_variant(backend.principal, UUID(first["ref_id"])))
            == first["variant_id"]
        )
        upgraded = run(new)
        assert upgraded["quality_decision"] == "upgraded"
        assert upgraded["variant_id"] != first["variant_id"]
        for key in ("recording_id", "ref_id", "library_id"):
            assert upgraded[key] == first[key]
        identical = run(new)
        assert identical["quality_decision"] == "identical"
        assert run(sample("mirror"))["quality_decision"] == "identical"
        tools = _PATH.parent
        monkeypatch.syspath_prepend(str(tools))
        monkeypatch.syspath_prepend(str(tools / "local_music_acquisition/src"))
        handoff = importlib.import_module("acquisition_vault_handoff")
        storage = FilesystemVaultStorage.open_existing(tmp_path / "vault")
        for result in (identical, upgraded):
            handoff.verify_publication(backend.sessions, storage, owner, new, result)
        assert run(sample("same-rate"))["quality_decision"] == "kept"
        assert (
            str(backend.vault.resolve_playback_variant(backend.principal, UUID(first["ref_id"])))
            == upgraded["variant_id"]
        )
        with backend.sessions() as s:
            assert s.scalar(published) == handle
            assert s.scalar(select(LibraryEntryRow.row_version)) == initial_version + 1
            assert s.scalar(text("SELECT count(*) FROM catalog.recording")) == 1
            assert s.scalar(text("SELECT count(*) FROM library.library_entry")) == 1
            assert s.scalar(text("SELECT count(*) FROM importing.import_job")) == 1
            assert s.scalar(text("SELECT count(*) FROM vault.audio_variant")) == 3
            copies = s.execute(
                text("""
                SELECT provider, publication_id, digest, fingerprint_payload
                FROM discovery.preservation_copy WHERE owner=:owner AND proof='receipt'
            """),
                {"owner": owner},
            ).all()
            # The replay retains the earlier copy, the upgrade and the second publication
            # of identical bytes. Rejected and lower-quality bytes never inherit playback.
            assert sorted(tuple(row) for row in copies) == [
                ("soundcloud", "101", old.sha256, fp),
                ("soundcloud", "102", new.sha256, fp),
                ("youtube", "_abcdefghij", new.sha256, fp),
            ]
            ref_digest = s.scalar(
                text("""
                SELECT quality_flags->'recording_reference'->>'sha256'
                FROM vault.audio_fingerprint JOIN vault.recording_canonical_variant
                USING(audio_variant_id) WHERE algorithm_version='acoustid-120s-v1'
            """)
            )
            assert ref_digest == (new.sha256 if strict else None)
    finally:
        backend.close()
        engine.dispose()

from __future__ import annotations

import hashlib
import importlib.util
import json
import sys
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, Mock
from uuid import uuid4

import pytest

_PATH = Path(__file__).resolve().parents[2] / "tools/acquisition_vault_bridge.py"
_SPEC = importlib.util.spec_from_file_location("acquisition_bridge_metadata_tests", _PATH)
assert _SPEC and _SPEC.loader
bridge = importlib.util.module_from_spec(_SPEC)
sys.modules[_SPEC.name] = bridge
_SPEC.loader.exec_module(bridge)


def test_bridge_batch_keeps_receipts_and_rejects_partial_acknowledgment():
    from datetime import UTC, datetime

    from autplay.application.vault_uploads import (
        UploadInfo,
        UploadStateError,
        VaultPrincipal,
        VaultUploadService,
    )
    from autplay.domain.vault import ChunkWriteResult, Sha256Digest

    repo, writer = Mock(), Mock()
    service = VaultUploadService(repository=repo, chunk_writer=writer)
    owner = VaultPrincipal(uuid4(), uuid4())
    info = UploadInfo(uuid4(), 14, 4, "OPEN", datetime.now(UTC), 4)
    data = b"abcdefghij"
    writer.append_reconciled_chunk.return_value = ChunkWriteResult(14, False)
    repo.record_chunk.side_effect = [ChunkWriteResult(n, False) for n in (8, 12, 14)]

    def append(block, session=info, offset=4, index=1):
        return service.append_bridge_batch(
            owner,
            session,
            offset=offset,
            chunk_index=index,
            payload=block,
            payload_sha256=Sha256Digest(hashlib.sha256(block).digest()),
        )

    for block, session, offset, index in (
        (data[:4], info, 4, 1),
        (data[:-1], info, 4, 1),
        (data + b"x", info, 4, 1),
        (data, info, 0, 0),
        (data, info, 4, 2),
        (data, replace(info, state="SEALED"), 4, 1),
        (b"x" * 36, replace(info, expected_size=40), 4, 1),
    ):
        with pytest.raises(UploadStateError):
            append(block, session, offset, index)
    writer.append_reconciled_chunk.assert_not_called()
    assert append(data) == ChunkWriteResult(14, False)
    writer.append_reconciled_chunk.assert_called_once()
    assert repo.record_chunk.call_count == 3
    for i, part in enumerate((b"abcd", b"efgh", b"ij"), 1):
        receipt = repo.record_chunk.call_args_list[i - 1]
        assert receipt.args == (owner, info.upload_session_id)
        assert receipt.kwargs == {
            "offset": i * 4,
            "chunk_index": i,
            "byte_size": len(part),
            "sha256": Sha256Digest(hashlib.sha256(part).digest()),
        }
    repo.record_chunk.reset_mock()
    writer.append_reconciled_chunk.return_value = ChunkWriteResult(12, False)
    with pytest.raises(UploadStateError):
        append(data)
    repo.record_chunk.assert_not_called()
    writer.append_reconciled_chunk.return_value = ChunkWriteResult(14, False)
    repo.record_chunk.side_effect = [ChunkWriteResult(8, False), ChunkWriteResult(12, True)]
    with pytest.raises(UploadStateError):
        append(data)
    assert repo.record_chunk.call_count == 2


def test_observation_snapshot_replaces_output_without_fsync(tmp_path, monkeypatch):
    flush = Mock()
    monkeypatch.setattr(bridge.os, "fsync", flush)
    path = tmp_path / "status.json"

    bridge.save(path, {"waiting": 1})
    assert flush.called

    flush.reset_mock()
    bridge.save(path, {"waiting": 0}, durable=False)
    assert json.loads(path.read_text(encoding="utf-8")) == {"waiting": 0}
    assert not path.with_suffix(".tmp").exists()
    flush.assert_not_called()


@pytest.mark.parametrize(
    ("enabled", "import_claimed"), [(False, False), (True, False), (True, True)]
)
def test_popular_releases_use_an_owner_scoped_lane_and_pause_before_claiming(
    tmp_path,
    monkeypatch,
    enabled,
    import_claimed,
):
    from autplay.application.playlist_vault import COLLECTION_TRACK, PLAYLIST_TRACK
    from autplay.application.popular_releases import POPULAR_RELEASE_JOB
    from autplay.entrypoints import worker_cpu

    backend = SimpleNamespace(sessions=MagicMock(), owner=uuid4(), authorize=Mock())
    backend.sessions.return_value.__enter__.return_value.scalar.return_value = True
    config = tmp_path / "releases.toml"
    config.write_text("[popular_releases]\nauto_download=" + str(enabled).lower())
    workers = {}

    def build(**kwargs):
        worker = Mock()
        worker.run_once.return_value.outcome.value = (
            "COMPLETED" if import_claimed and COLLECTION_TRACK in kwargs["handlers"] else "IDLE"
        )
        for key in kwargs["handlers"]:
            workers[key] = (worker, kwargs["uow_factory"])
        return worker

    monkeypatch.setattr(worker_cpu, "build_cpu_worker", build)
    monkeypatch.setattr(bridge, "PlaylistCatalogPublisher", Mock(return_value=Mock()))
    stop = Mock()
    stop.is_set.side_effect = [False, True]
    bridge.playlist_worker(backend, tmp_path, stop, Mock(), config)
    release_worker, release_uow = workers[POPULAR_RELEASE_JOB]
    assert release_uow._claim_owner == backend.owner
    assert release_worker.run_once.call_count == int(enabled and not import_claimed)
    assert workers[COLLECTION_TRACK][0] is workers[PLAYLIST_TRACK][0]
    assert workers[PLAYLIST_TRACK][0] is not release_worker


def test_personal_watch_requires_owner_settings_and_separates_metadata(tmp_path, monkeypatch):
    switch = "AUTPLAY_PERSONAL_RELEASES_LOCAL_VAULT"
    monkeypatch.delenv(switch, raising=False)
    backend = SimpleNamespace(
        sessions=MagicMock(), owner=uuid4(), authorize=Mock(), agent=None,
        personal_releases_enabled=False, release_jamendo_id=None, release_yandex_enabled=False,
    )
    assert bridge.personal_release_watcher(backend, tmp_path, "off") is None
    with pytest.raises(bridge.ReceiptError, match="settings_incomplete"):
        bridge.personal_release_watcher(backend, tmp_path, "metadata")
    backend.personal_releases_enabled = True
    with pytest.raises(bridge.ReceiptError, match="settings_incomplete"):
        bridge.personal_release_watcher(backend, tmp_path, "vault")
    backend.agent = Mock()
    metadata = bridge.personal_release_watcher(backend, tmp_path, "metadata")
    assert metadata.agent is None
    assert not metadata.local_vault
    monkeypatch.setenv(switch, "true")
    local = bridge.personal_release_watcher(backend, tmp_path, "metadata")
    assert local.local_vault and local.agent is None
    with pytest.raises(ValueError, match="requires_no_external_agent"):
        bridge.personal_release_watcher(backend, tmp_path, "vault")
    monkeypatch.delenv(switch)
    watcher = bridge.personal_release_watcher(backend, tmp_path, "vault")
    assert watcher.queue.owner == backend.owner
    assert watcher.agent is backend.agent
    assert watcher.report == tmp_path / "personal-releases" / "report.json"
    backend.sessions.assert_not_called()


@pytest.mark.parametrize("enabled", [False, True])
def test_personal_release_worker_respects_catalogue_switch_under_import_load(
    tmp_path, monkeypatch, enabled
):
    from autplay.application.personal_releases import PERSONAL_RELEASE_JOB
    from autplay.entrypoints import worker_cpu

    backend = SimpleNamespace(sessions=MagicMock(), owner=uuid4(), authorize=Mock())
    backend.sessions.return_value.__enter__.return_value.scalar.return_value = enabled
    personal = Mock()
    workers = {}

    def build(**kwargs):
        worker = Mock()
        worker.run_once.return_value.outcome.value = "COMPLETED"
        for key in kwargs["handlers"]:
            workers[key] = (worker, kwargs["uow_factory"], kwargs["handlers"][key])
        return worker

    monkeypatch.setattr(worker_cpu, "build_cpu_worker", build)
    monkeypatch.setattr(bridge, "PlaylistCatalogPublisher", Mock(return_value=Mock()))
    stop = Mock()
    stop.is_set.side_effect = [False, True]
    bridge.playlist_worker(backend, tmp_path, stop, Mock(), personal=personal)
    worker, uow, handler = workers[PERSONAL_RELEASE_JOB]
    assert uow._claim_owner == backend.owner
    assert handler is personal.acquire
    assert worker.run_once.call_count == int(enabled)


def evidence(album="Native Album"):
    return {
        "schema_version": 1,
        "provider": "JAMENDO",
        "source_id": "123",
        "fields": {
            "title": "Song (Live)",
            "artist": "Artist",
            "album": album,
            "release_date": "2020",
        },
        "external_ids": {"native_album_id": "44"},
        "artwork": [],
    }


def receipt(tmp_path, metadata=None):
    directory = tmp_path / "tracks/key/jamendo"
    directory.mkdir(parents=True, exist_ok=True)
    audio = directory / "audio.flac"
    if not audio.exists():
        audio.write_bytes(b"immutable fixture audio")
    payload = audio.read_bytes()
    doc = {
        "schema_version": 1,
        "key": "key",
        "provider": "jamendo",
        "filename": "audio.flac",
        "bytes": len(payload),
        "sha256": hashlib.sha256(payload).hexdigest(),
        "duration_seconds": 12,
        "item": {"artist": "Artist", "title": "Song (Live)", "album": None},
    }
    if metadata is not None:
        doc["source_metadata"] = metadata
    path = directory.parent / "receipt.json"
    path.write_text(json.dumps(doc), encoding="utf-8")
    return bridge.read_receipt(path, tmp_path)


def published(value):
    return {
        "state": "PUBLISHED",
        "signature": list(value.signature),
        "ref_id": str(uuid4()),
        "upload_id": str(uuid4()),
        "variant_id": str(uuid4()),
        "published_at": 1,
    }


def archive_receipt(root, key, provider, metadata, owner):
    directory = root / "tracks" / key / provider
    directory.mkdir(parents=True, exist_ok=True)
    audio = directory / "track.flac"
    if not audio.exists():
        audio.write_bytes(b"fixture")
    data = audio.read_bytes()
    document = {
        "schema_version": 1,
        "key": key,
        "provider": provider,
        "vault_handoff_owner": str(owner),
        "filename": audio.name,
        "sha256": hashlib.sha256(data).hexdigest(),
        "bytes": len(data),
        "duration_seconds": 60,
        "item": {"artist": "Artist", "title": "Song"},
        "source_metadata": metadata,
    }
    path = directory.parent / "receipt.json"
    path.write_text(json.dumps(document), encoding="utf-8")
    return bridge.read_receipt(path, root)


def test_bridge_rejects_duplicate_publication_id_and_scrubs_foreign_provider(tmp_path):
    raw = dict(evidence(), provider="YOUTUBE", source_id="_abcdefghij")
    value = archive_receipt(tmp_path, "one", "soundcloud", raw, uuid4())
    assert value.provider == "soundcloud" and value.source_metadata is None
    text = value.path.read_text().replace('"source_id":', '"source_id": "123", "source_id":', 1)
    value.path.write_text(text)
    with pytest.raises(bridge.ReceiptError, match="receipt_duplicate_key"):
        bridge.read_receipt(value.path, tmp_path)


def test_bridge_archives_only_verified_receipts_while_enabled(tmp_path, monkeypatch):
    from autplay.application import preservation_copies

    record = Mock(return_value="missing_print")
    monkeypatch.setattr(preservation_copies, "record_receipt", record)
    backend = object.__new__(bridge.Backend)
    backend.owner, backend.preservation_root = uuid4(), tmp_path
    raw = dict(evidence(), provider="SOUNDCLOUD", source_id="3456", fields={})
    value = archive_receipt(tmp_path, "one", "soundcloud", raw, backend.owner)
    assert value.eligible_copy(backend.owner)
    session, variant = Mock(), uuid4()
    for mode in ("report", "paused", "invalid"):
        (tmp_path / "mode.txt").write_text(mode)
        backend.record_copies(session, (value,), {}, variant=variant)
    (tmp_path / "mode.txt").write_text("enabled")
    backend.record_copies(session, (value,), {"quality_decision": "kept"}, variant=variant)
    foreign = replace(value, handoff_owner=str(uuid4()))
    backend.record_copies(session, (foreign,), {}, variant=variant)
    record.assert_not_called()
    state = {}
    backend.record_copies(session, (value,), state, variant=variant)
    record.assert_called_once_with(
        session,
        backend.owner,
        "soundcloud",
        value.source_metadata,
        value.sha256,
        value.byte_size,
        variant=variant,
        audio=value.audio,
        permitted=backend.archive_enabled,
    )
    assert state["copy_sha256"]
    kept = dict(quality_decision="kept", upload_id=str(uuid4()))
    assert bridge.pending_copies(value, kept, backend.owner) == (value,)
    backend.record_copies(session, (value,), kept, variant=variant)
    assert record.call_count == 2 and record.call_args.kwargs["variant"] == variant
    assert not bridge.pending_copies(value, kept, backend.owner)


def test_late_publication_and_alias_recheck_bytes_without_reimport(tmp_path, monkeypatch):
    from autplay.application import preservation_copies

    record = Mock(return_value="ready")
    monkeypatch.setattr(preservation_copies, "record_receipt", record)
    backend = object.__new__(bridge.Backend)
    backend.owner, backend.preservation_root = uuid4(), tmp_path
    backend.sessions = MagicMock()
    backend.advance = Mock(side_effect=AssertionError("must not upload again"))
    backend.schedule_metadata = Mock()
    (tmp_path / "mode.txt").write_text("enabled")
    original = archive_receipt(tmp_path, "sc", "soundcloud", None, backend.owner)
    state = dict(published(original), quality_decision="identical")
    state = bridge.advance_checkpoint(backend, original, state)
    assert record.call_args.args[3] is None
    raw = dict(evidence(), provider="SOUNDCLOUD", source_id="3456", fields={})
    late = archive_receipt(tmp_path, "sc", "soundcloud", raw, backend.owner)
    yt = dict(evidence(), provider="YOUTUBE", source_id="-abcdefghij")
    yt["fields"]["title"] = "Song"
    alias = archive_receipt(tmp_path, "yt", "yt_dlp", yt, backend.owner)
    receipts = {}
    for copy in (late, alias):
        bridge.remember_receipt(receipts, copy)
    assert list(receipts) == [original.identity]
    grouped = receipts[original.identity]
    assert bridge.select_work(receipts, {original.identity: state}, 1) == []
    assert bridge.select_work(receipts, {original.identity: state}, 1, archive_owner=backend.owner)
    alias.audio.write_bytes(b"corrupt")
    failed = bridge.advance_checkpoint(backend, grouped, state)
    assert failed["copy_error"] == "ReceiptError"
    assert failed["state"] == "PUBLISHED" and record.call_count == 2
    assert record.call_args.args[3] == late.source_metadata
    alias.audio.write_bytes(b"fixture")
    refreshed = archive_receipt(tmp_path, "yt", "yt_dlp", yt, backend.owner)
    verified = replace(grouped, aliases=(refreshed,))
    updated = bridge.advance_checkpoint(backend, verified, dict(failed, copy_retry_at=0))
    assert "copy_error" not in updated
    assert [call.args[3] for call in record.call_args_list] == [
        None,
        late.source_metadata,
        late.source_metadata,
        refreshed.source_metadata,
    ]
    assert all(call.kwargs["variant"] is None for call in record.call_args_list)
    assert bridge.advance_checkpoint(backend, verified, updated) == updated
    assert record.call_count == 4
    backend.advance.assert_not_called()
    backend.schedule_metadata.assert_not_called()


def test_bridge_retries_same_offset_with_new_admission_after_release(tmp_path, monkeypatch):
    import threading

    from autplay.domain.resource_admission import AdmissionState, ResourceAdmissionError

    value = receipt(tmp_path)
    backend = object.__new__(bridge.Backend)
    backend._upload_lane = threading.Lock()
    backend.chunk_bytes = 1024 * 1024
    backend.principal = Mock()
    backend.bridge = Mock()
    backend.resource = MagicMock()
    backend.vault = Mock()
    backend.vault.status.return_value = SimpleNamespace(state="OPEN", offset=0)
    upload_id = uuid4()
    cp = dict(state="UPLOADING", recording_id=str(uuid4()), upload_id=str(upload_id))
    monkeypatch.setattr(bridge.time, "sleep", Mock())
    service = backend.resource.service
    states = [
        AdmissionState.ACTIVE,
        AdmissionState.RELEASED,
        AdmissionState.WAITING,
        AdmissionState.ACTIVE,
    ]
    service.acquire_bridge.side_effect = [
        SimpleNamespace(operation=SimpleNamespace(state=s, fence=uuid4())) for s in states
    ]
    io = Mock()
    io.close = AsyncMock()
    io.perform = AsyncMock(
        side_effect=[ResourceAdmissionError("resource_commit_busy"), value.byte_size]
    )
    backend.resource.coordinator.open_bridge = AsyncMock(return_value=io)
    first = backend.advance(value, cp)
    assert first["chunk_attempt"] == 1 and first["retry_offset"] == 0
    # Losing a checkpoint after release must select the same retry, not a second upload.
    replay = backend.advance(value, cp)
    assert replay == first and backend.advance(value, replay) == first
    final = backend.advance(value, first)
    assert final["state"] == "INGESTING" and "chunk_attempt" not in final
    ids = [call.args[1].operation_id for call in service.acquire_bridge.call_args_list]
    assert ids[0] == ids[1] != ids[2] == ids[3]
    assert io.close.await_count == service.release.call_count == 2
    assert backend.vault.status.call_count == 4
    backend.vault.complete.assert_called_once_with(backend.principal, upload_id)


@pytest.mark.parametrize(
    ("changes", "code"),
    [
        ({"received_size": 1}, "upload_not_empty_or_expired"),
        ({"chunk_count": 1}, "upload_not_empty_or_expired"),
        ({"has_chunks": True}, "upload_not_empty_or_expired"),
        ({"job_id": uuid4()}, "upload_not_empty_or_expired"),
        ({"due": False}, "upload_not_empty_or_expired"),
        ({"state": "CANCELLED"}, "upload_cancelled"),
        ({"state": "QUARANTINED"}, "upload_quarantined"),
        ({"state": "FAILED"}, "upload_failed"),
    ],
)
def test_saved_receipt_never_replaces_partial_or_rejected_upload(tmp_path, changes, code):
    value = replace(receipt(tmp_path), policy_reasons=())
    backend = object.__new__(bridge.Backend)
    backend.owner, backend.device = uuid4(), uuid4()
    backend.principal = Mock()
    backend.authorize = Mock()
    backend.vault = Mock()
    backend.sessions = MagicMock()
    row = SimpleNamespace(
        state="EXPIRED",
        due=True,
        received_size=0,
        chunk_count=0,
        has_chunks=False,
        job_id=None,
        sealed_at=None,
    )
    vars(row).update(changes)
    session = backend.sessions.return_value.__enter__.return_value
    session.execute.return_value.one_or_none.return_value = row
    backend.vault.status.return_value = row
    checkpoint = {
        "state": "UPLOADING",
        "import_id": str(uuid4()),
        "recording_id": str(uuid4()),
        "library_id": str(uuid4()),
        "ref_id": str(uuid4()),
        "upload_id": str(uuid4()),
    }
    with pytest.raises(bridge.ReceiptError, match=code):
        backend.resume_receipt(value, checkpoint)
    backend.vault.create.assert_not_called()
    backend.vault.append.assert_not_called()
    backend.vault.complete.assert_not_called()


def test_only_lock_timeout_preserves_progress_without_failing_receipt(tmp_path, monkeypatch):
    value = replace(receipt(tmp_path), policy_reasons=())
    start = dict(state="DISCOVERED", signature=list(value.signature))
    progress = dict(start, state="UPLOADING", upload_id=str(uuid4()))
    backend = Mock()
    monkeypatch.setattr(bridge.time, "time", lambda: 10.0)
    error = RuntimeError()
    error.orig = SimpleNamespace(sqlstate="55P03")
    backend.advance.side_effect = [progress, error, ValueError()]
    saved = bridge.advance_checkpoint(backend, value, start)
    assert saved["upload_id"] == progress["upload_id"]
    assert saved["retry_at"] == 10.25 and "failures" not in saved
    assert bridge.advance_checkpoint(backend, value, saved) == saved
    saved["retry_at"] = 0
    failed = bridge.advance_checkpoint(backend, value, saved)
    assert failed["error"] == "ValueError" and failed["failures"] == 1


def test_unpublished_live_receipt_is_held_before_upload(tmp_path):
    value = receipt(tmp_path)
    state = {"state": "NEW", "signature": list(value.signature)}
    assert bridge.advance_checkpoint(None, value, state) == {
        **state,
        "state": "NEEDS_REVIEW",
        "error": "live_performance_label",
    }


def test_standalone_acquisition_and_server_package_the_same_track_policy():
    root = Path(__file__).resolve().parents[2]
    server = root / "server/src/autplay/domain/acquisition_policy.py"
    portable = (
        root / "tools/local_music_acquisition/src/local_music_acquisition/acquisition_policy.py"
    )
    assert server.read_text(encoding="utf-8") == portable.read_text(encoding="utf-8")


def test_evidence_only_change_preserves_exact_audio_import_identity(tmp_path):
    old = receipt(tmp_path)
    native = receipt(tmp_path, evidence())
    changed = receipt(tmp_path, evidence("Different source edition"))
    assert old.identity == native.identity == changed.identity
    assert old.payload == native.payload == changed.payload
    assert old.signature == native.signature == changed.signature
    assert native.source_metadata == evidence()
    assert native.metadata_sha256 != changed.metadata_sha256


@pytest.mark.parametrize(
    "metadata",
    [
        [],
        {"schema_version": True},
        {"schema_version": 1, "provider": "BANDCAMP", "source_id": "123", "fields": {}},
        {**evidence(), "fields": {"title": "x" * 20000}},
    ],
)
def test_bad_optional_metadata_does_not_reject_verified_audio(tmp_path, metadata):
    old = receipt(tmp_path)
    result = receipt(tmp_path, metadata)
    assert result.identity == old.identity
    assert result.source_metadata is None
    bridge.verify_audio(result)


def test_bad_optional_leaves_keep_native_album_and_strip_secret_urls(tmp_path):
    raw = evidence()
    raw["fields"]["release_date"] = "2020-99-99"
    raw["artwork"] = [
        {"kind": "album", "source_id": "44", "url": "https://user:secret@private.test/cover.jpg"}
    ]
    result = receipt(tmp_path, raw)
    assert result.source_metadata["fields"]["album"] == "Native Album"
    assert "release_date" not in result.source_metadata["fields"]
    assert result.source_metadata["artwork"] == []
    assert "secret" not in json.dumps(result.source_metadata)


def test_published_audio_never_retries_upload_when_metadata_service_fails(tmp_path, monkeypatch):
    value = receipt(tmp_path, evidence())
    previous = published(value)
    calls = []

    def fail(value, state):
        calls.append(value.identity)
        raise RuntimeError("provider token secret must not reach checkpoint")

    backend = SimpleNamespace(schedule_metadata=fail)
    monkeypatch.setattr(bridge.time, "time", lambda: 100)
    state = bridge.advance_checkpoint(backend, value, previous)
    assert state["state"] == "PUBLISHED"
    assert state["metadata_state"] == "PENDING"
    assert state["metadata_error"] == "RuntimeError"
    assert state["upload_id"] == previous["upload_id"]
    assert "secret" not in json.dumps(state)
    assert bridge.advance_checkpoint(backend, value, state) == state
    assert len(calls) == 1
    for _ in range(4):
        state["metadata_retry_at"] = 0
        state = bridge.advance_checkpoint(backend, value, state)
    assert state["metadata_state"] == "FAILED"
    assert state["state"] == "PUBLISHED"
    assert bridge.select_work({value.identity: value}, {value.identity: state}, 16) == []


def test_old_checkpoint_and_changed_evidence_backfill_without_audio_work(tmp_path):
    value = receipt(tmp_path)
    previous = published(value)
    calls = []
    backend = SimpleNamespace(schedule_metadata=lambda r, s: calls.append(r.metadata_sha256))
    state = bridge.advance_checkpoint(backend, value, previous)
    assert state["metadata_state"] == "SCHEDULED"
    assert bridge.advance_checkpoint(backend, value, state) == state
    native = receipt(tmp_path, evidence())
    updated = bridge.advance_checkpoint(backend, native, state)
    assert len(calls) == 2
    assert updated["metadata_sha256"] == native.metadata_sha256
    assert updated["variant_id"] == previous["variant_id"]
    assert updated["upload_id"] == previous["upload_id"]


def test_metadata_backfill_cannot_preempt_new_audio_or_block_other_metadata(tmp_path, monkeypatch):
    old = receipt(tmp_path)
    old_state = published(old)
    new = replace(old, identity="new", completed_at_ns=old.completed_at_ns - 10)
    receipts = {old.identity: old, new.identity: new}
    states = {old.identity: old_state}
    assert bridge.select_work(receipts, states, 1) == ["new"]
    monkeypatch.setattr(bridge.time, "time", lambda: 100)
    old_state.update(
        metadata_sha256=old.metadata_sha256, metadata_state="PENDING", metadata_retry_at=101
    )
    assert bridge.select_work(receipts, states, 10) == ["new"]


def test_deterministic_operation_is_replayed_after_lost_ack_and_concurrent_calls(
    tmp_path, monkeypatch
):
    import autplay.application.track_metadata as service_module

    value = receipt(tmp_path, evidence())
    state = published(value)
    operations = []

    class Service:
        def __init__(self, sessions):
            pass

        def accept_acquisition(self, principal, ref_id, *, operation_id, evidence):
            operations.append((operation_id, evidence))
            return {"state": "QUEUED"}

    monkeypatch.setattr(service_module, "TrackMetadataService", Service)
    backend = object.__new__(bridge.Backend)
    backend.owner = uuid4()
    backend.principal = object()
    backend.sessions = object()
    with ThreadPoolExecutor(max_workers=2) as pool:
        list(pool.map(lambda _: bridge.advance_checkpoint(backend, value, state), range(2)))
    assert len(operations) == 2
    assert operations[0] == operations[1]
    assert operations[0][1] == value.source_metadata

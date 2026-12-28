"""Offline queue -> operator handoff -> queue, with no external providers."""

from __future__ import annotations

import hashlib
import importlib
import io
import os
import subprocess
import wave
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4, uuid5

import pytest
from local_music_acquisition import expansion, queue
from local_music_acquisition.models import AcquiredArtifact
from local_music_acquisition.queue_store import exclusive_lock, read_json, write_json
from local_music_acquisition.source_metadata import native_metadata


@pytest.mark.skipif(os.name == "nt", reason="Linux queue launcher")
def test_launcher_exposes_only_the_owner_index_read_only(tmp_path):
    script = (
        Path(__file__).resolve().parents[2] / "tools/local_music_acquisition/docker/run-queue.sh"
    )
    # No Docker daemon or network. Echo the final command inside an isolated PATH.
    (tmp_path / "docker").symlink_to("/bin/echo")
    playlist = tmp_path / "playlist"
    playlist.touch()
    music = tmp_path / "music"
    index = tmp_path / "index"
    index.mkdir()
    (index / "owner.json").touch()
    env = {
        "PATH": f"{tmp_path}:/usr/bin:/bin",
        "ACQUISITION_IMAGE": "fixture",
        "ACQUISITION_VAULT_INDEX": str(index),
        "ACQUISITION_VAULT_OWNER": str(uuid4()),
    }
    cmd = ["bash", script, playlist, tmp_path / "queue", music]
    output = subprocess.check_output(cmd, env=env, text=True)
    assert f"src={index},dst=/published,readonly" in output
    assert "ACQUISITION_VAULT_INDEX=/published" in output
    assert "--env ACQUISITION_VAULT_OWNER" in output
    (music / "owner.json").touch()
    env["ACQUISITION_VAULT_INDEX"] = str(music)
    assert subprocess.run(cmd, env=env, check=False).returncode != 0


@pytest.fixture
def case(tmp_path, monkeypatch):
    repo = Path(__file__).resolve().parents[2]
    monkeypatch.syspath_prepend(str(repo / "tools"))
    monkeypatch.syspath_prepend(str(repo / "server/src"))
    operator = importlib.import_module("acquisition_vault_handoff")
    owner, recording = uuid4(), uuid4()
    index, state = tmp_path / "published", tmp_path / "state"
    state.mkdir()
    operator.initialize_index(index, owner)
    monkeypatch.setenv("ACQUISITION_VAULT_OWNER", str(owner))
    monkeypatch.setenv("ACQUISITION_VAULT_INDEX", str(index))
    out, root, playlist = tmp_path / "output", tmp_path / "queue", tmp_path / "songs.txt"
    playlist.write_text(
        f"recording_mbid\tartist\ttitle\talbum\tduration_ms\n{recording}\tArtist\tTrack\t\t12000\n",
        encoding="utf-8",
    )
    queue.enqueue(playlist, root, out)
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setparams((1, 2, 8000, 0, "NONE", "not compressed"))
        w.writeframes(b"\0\0" * 96000)
    audio = buf.getvalue()

    def produce(_item, directory):
        (directory / "sample.wav").write_bytes(audio)
        (directory / "license.txt").write_text("keep")
        return AcquiredArtifact(
            "jamendo",
            "sha256:" + hashlib.sha256(audio).hexdigest()[:12],
            source_metadata=native_metadata(
                "jamendo", "123", {"artist": "Artist", "title": "Track"}
            ),
        )

    provider = SimpleNamespace(
        name="jamendo", requires_rights_confirmation=False, acquire=Mock(side_effect=produce)
    )
    assert queue.run_queue(root, providers=(provider,))["downloaded"] == 1
    receipt = next(out.glob("tracks/*/receipt.json"))
    value = operator.read_receipt(receipt, out)
    checkpoint = state / f"{value.identity}.json"
    write_json(
        checkpoint,
        {
            "state": "PUBLISHED",
            "metadata_state": "SCHEDULED",
            "library_id": str(uuid5(owner, value.identity)),
            "sha256": value.sha256,
            "metadata_sha256": value.metadata_sha256,
            "signature": list(value.signature),
        },
    )
    verify = Mock()

    def scan(**kwargs):
        return operator.scan([out], state, index, owner, verify, **kwargs)

    def fresh(new_output=False):
        target = tmp_path / str(uuid4())
        queue.enqueue(playlist, target, tmp_path / str(uuid4()) if new_output else out)
        return queue.run_queue(target, providers=(provider,))

    return SimpleNamespace(
        path=receipt,
        owner=owner,
        index=index,
        root=root,
        output=out,
        source=value.audio,
        checkpoint=checkpoint,
        recording=str(recording),
        verify=verify,
        scan=scan,
        fresh=fresh,
        calls=provider.acquire,
        proof=index / f"{receipt.parent.name}.json",
    )


def test_durable_handoff_survives_restart_and_a_new_output_directory(case):
    original = queue.catalogue_pass_receipts(case.root)[case.recording]
    known = expansion._existing(case.output)
    assert len(known) == 1
    assert case.scan() == {"eligible": 1}
    assert case.source.is_file() and case.path.is_file() and not case.proof.exists()
    assert case.scan(apply=True) == {"released": 1}
    assert not case.source.exists() and not case.path.exists()
    assert case.source.with_name("license.txt").read_text() == "keep"
    assert case.path.with_name("stored.json").exists()
    assert expansion._existing(case.output) == known
    assert case.scan(apply=True) == {"stored": 1}
    assert queue.verify_downloads(case.root)["downloaded"] == 1
    assert queue.catalogue_pass_receipts(case.root)[case.recording] == {
        **original,
        "stored_in_vault": True,
    }
    assert case.fresh()["downloaded"] == 1
    assert case.fresh(new_output=True)["downloaded"] == 1
    assert case.calls.call_count == 1


@pytest.mark.parametrize("problem", ["state", "metadata", "owner", "digest", "changed", "offline"])
def test_failed_checks_preserve_the_only_working_copy(case, problem):
    cp = read_json(case.checkpoint)
    if problem == "state":
        cp["state"] = "NEEDS_REVIEW"
    if problem == "metadata":
        cp["metadata_state"] = "PENDING"
    if problem == "owner":
        cp["library_id"] = str(uuid4())
    if problem == "digest":
        cp["sha256"] = "f" * 64
    if problem == "changed":
        case.verify.side_effect = lambda *_: case.source.write_bytes(b"replaced")
    if problem == "offline":
        case.verify.side_effect = OSError("unavailable")
    write_json(case.checkpoint, cp)
    assert case.scan(apply=True)["released"] == 0
    assert case.source.exists() and case.path.exists() and not case.proof.exists()


def test_never_compact_an_old_receipt_by_default_or_compete_with_active_queue(case):
    doc = read_json(case.path)
    doc.pop("vault_handoff_owner")
    write_json(case.path, doc)
    assert case.scan(apply=True) == {"unmanaged": 1}
    with exclusive_lock(case.output / ".acquisition.lock"):
        assert case.scan(apply=True, include_existing=True) == {"busy": 1}
    assert case.source.exists() and not case.proof.exists()
    assert case.scan(include_existing=True) == {"eligible": 1}
    assert case.scan(index_only=True, include_existing=True) == {"indexed": 1}
    assert case.source.exists() and case.path.exists() and case.proof.is_file()
    assert case.fresh(new_output=True)["downloaded"] == 1
    assert case.calls.call_count == 1
    assert case.scan(apply=True, include_existing=True) == {"released": 1}
    assert not case.source.exists()


def test_missing_bytes_without_operator_confirmation_are_not_a_success(case):
    case.source.unlink()
    assert queue.catalogue_pass_receipts(case.root)[case.recording] == {"needs_review": True}
    assert case.fresh()["needs_review"] == 1
    assert case.calls.call_count == 1 and not case.proof.exists()


def test_interrupted_index_write_leaves_staging_intact(case, monkeypatch):
    with monkeypatch.context() as context:
        operator = importlib.import_module("acquisition_vault_handoff")
        context.setattr(operator, "write_json", Mock(side_effect=OSError("full")))
        assert case.scan(apply=True) == {"error": 1}
    assert case.source.is_file() and case.path.is_file() and not case.proof.exists()
    assert case.scan(apply=True) == {"released": 1}


def test_publication_appearing_while_waiting_does_not_spend_a_provider_attempt(case, monkeypatch):
    original = queue._process

    def finish_first(*args, **kwargs):
        assert case.scan(index_only=True) == {"indexed": 1}
        original(*args, **kwargs)

    monkeypatch.setattr(queue, "_process", finish_first)
    assert case.fresh(new_output=True)["downloaded"] == 1
    assert case.calls.call_count == 1


def test_unrelated_publication_cannot_replace_the_requested_edition(case):
    assert case.scan(index_only=True) == {"indexed": 1}
    proof = read_json(case.proof)
    proof["receipt"]["item"]["album"] = "Live in concert"
    operator = importlib.import_module("acquisition_vault_handoff")
    proof["receipt_sha256"] = operator.receipt_digest(proof["receipt"])
    write_json(case.proof, proof)
    assert case.fresh(new_output=True)["needs_review"] == 1
    assert case.calls.call_count == 1


def test_crash_after_marker_is_recoverable_without_redownloading(case, monkeypatch):
    unlink = Path.unlink

    def interrupt(self, *args, **kwargs):
        if self == case.source:
            raise OSError("simulated interruption")
        return unlink(self, *args, **kwargs)

    with monkeypatch.context() as context:
        context.setattr(Path, "unlink", interrupt)
        assert case.scan(apply=True) == {"error": 1}
    assert case.source.exists() and case.proof.is_file()
    assert case.fresh()["downloaded"] == 1
    assert case.scan(apply=True) == {"released": 1}
    assert not case.source.exists() and case.calls.call_count == 1


@pytest.mark.parametrize("problem", ["other_owner", "offline", "corrupt", "missing", "forged"])
def test_missing_or_changed_trusted_proof_stops_catalogue_fallback(case, monkeypatch, problem):
    assert case.scan(apply=True) == {"released": 1}
    if problem == "other_owner":
        monkeypatch.setenv("ACQUISITION_VAULT_OWNER", str(uuid4()))
    elif problem == "offline":
        monkeypatch.setenv("ACQUISITION_VAULT_INDEX", str(case.index / "missing"))
    elif problem == "corrupt":
        proof = read_json(case.proof)
        proof["receipt"]["sha256"] = "0" * 64
        write_json(case.proof, proof)
    elif problem == "missing":
        case.proof.unlink()
    else:
        write_json(case.path.with_name("stored.json"), {"state": "stored_in_vault"})
    assert queue.verify_downloads(case.root)["needs_review"] == 1
    assert queue.catalogue_pass_receipts(case.root)[case.recording] == {"needs_review": True}
    assert case.fresh()["needs_review"] == 1
    assert case.calls.call_count == 1


@pytest.fixture
def sona_watch(case, monkeypatch, tmp_path):
    module = importlib.import_module("acquisition_vault_sona")
    backup = tmp_path / "backup"
    backup.mkdir()
    objects = tmp_path / "objects"
    doc = read_json(case.path)
    h = doc["sha256"]
    obj = objects / h[:2] / h[2:4] / h
    obj.parent.mkdir(parents=True)
    obj.write_bytes(case.source.read_bytes())
    (case.index / "handoff.lock").touch()
    cfg = module.Settings(
        (case.output,),
        case.checkpoint.parent,
        case.index,
        objects,
        backup,
        case.owner,
        1,
        os.getgid() if os.name == "posix" else 0,
    )
    if os.name == "nt":
        # The production ownership transition is also exercised on Sona as UID 1000.
        monkeypatch.setattr(os, "geteuid", lambda: case.proof.stat().st_uid, raising=False)
        monkeypatch.setattr(os, "fchown", lambda *args: None, raising=False)
        monkeypatch.setattr(os, "fchmod", lambda *args: None, raising=False)
    permission = Mock(return_value=True)
    available = Mock(return_value=True)
    watcher = module.Watcher(cfg, permission, available)
    return SimpleNamespace(
        watcher=watcher, cfg=cfg, obj=obj, module=module, authorize=permission, idle=available
    )


def legacy_checkpoint(case):
    cp = read_json(case.checkpoint)
    return {
        "discovered_at": 1,
        "import_id": str(uuid4()),
        "library_id": cp["library_id"],
        "published_at": 2,
        "recording_id": str(uuid4()),
        "ref_id": str(uuid4()),
        "sha256": cp["sha256"],
        "signature": cp["signature"],
        "state": "PUBLISHED",
        "upload_id": str(uuid4()),
        "variant_id": str(uuid4()),
    }


def test_sona_waits_for_publication_and_reuses_after_restart(case, sona_watch):
    watch = sona_watch.watcher
    cp = legacy_checkpoint(case)
    case.checkpoint.unlink()
    assert watch.tick(0)["waiting"] == 1
    write_json(case.checkpoint, cp)
    assert case.scan() == {"unconfirmed": 1}  # General operator still requires metadata.
    with exclusive_lock(case.output / ".acquisition.lock"):
        assert watch.tick(30)["busy"] == 1
    assert case.source.is_file() and not case.proof.exists()
    assert watch.tick(60)["released"] == 1
    assert read_json(sona_watch.cfg.backup / case.proof.name)["checkpoint"] == cp
    assert case.source.with_name("license.txt").read_text() == "keep"
    assert not case.source.exists() and sona_watch.obj.is_file()
    assert case.fresh()["downloaded"] == 1 and case.calls.call_count == 1
    assert sona_watch.module.Watcher(sona_watch.cfg).tick(90)["stored"] == 1


@pytest.mark.parametrize(
    "problem",
    [
        "vault_corrupt",
        "source_corrupt",
        "changed_vault",
        "owner_mismatch",
        "unmanaged",
        "before_enrollment",
        "modern_incomplete",
        "old_schema_changed",
        "new_metadata",
        "unplayable",
        "open",
        "opened_late",
        "linked",
        "bad_backup",
    ],
)
def test_sona_holds_unconfirmed_or_busy_audio(case, sona_watch, problem):
    from dataclasses import replace

    cp = legacy_checkpoint(case)
    doc = read_json(case.path)
    if problem == "vault_corrupt":
        sona_watch.obj.write_bytes(b"x" * case.source.stat().st_size)
    if problem == "source_corrupt":
        case.source.write_bytes(b"x" * case.source.stat().st_size)
        cp["signature"][1] = case.source.stat().st_mtime_ns
    if problem == "changed_vault":

        def mutate(*args):
            sona_watch.obj.write_bytes(b"changed")
            return True

        sona_watch.authorize.side_effect = mutate
    if problem == "owner_mismatch":
        doc["vault_handoff_owner"] = str(uuid4())
    if problem == "unmanaged":
        doc.pop("vault_handoff_owner")
    if problem == "modern_incomplete":
        cp["metadata_state"] = "PENDING"
    if problem == "old_schema_changed":
        cp["unknown"] = True
    if problem == "new_metadata":
        cp["metadata_sha256"] = "0" * 64
        cp["metadata_state"] = "SCHEDULED"
    if problem == "unplayable":
        sona_watch.authorize.return_value = False
    if problem == "open":
        sona_watch.idle.return_value = False
    if problem == "opened_late":
        sona_watch.idle.side_effect = [True, False]
    if problem == "linked":
        case.source.with_name("link.wav").hardlink_to(case.source)
    if problem == "bad_backup":
        write_json(sona_watch.cfg.backup / case.proof.name, {"other_owner": True})
    write_json(case.path, doc)
    write_json(case.checkpoint, cp)
    if problem == "before_enrollment":
        sona_watch.watcher.settings = replace(
            sona_watch.cfg, since_ns=case.path.stat().st_mtime_ns + 1
        )
    assert not sona_watch.watcher.tick(0)["released"]
    assert (
        case.source.exists()
        and case.path.exists()
        and not case.path.with_name("stored.json").exists()
    )


def test_sona_stored_marker_crash_then_empty_directory_retired(case, sona_watch, monkeypatch):
    case.source.with_name("license.txt").unlink()
    unlink = Path.unlink

    def stop_after_marker(self, *args, **kwargs):
        if self == case.source:
            raise OSError("interrupted")
        return unlink(self, *args, **kwargs)

    with monkeypatch.context() as context:
        context.setattr(Path, "unlink", stop_after_marker)
        assert sona_watch.watcher.tick(0)["error"] == 1
    assert case.source.is_file() and case.path.with_name("stored.json").is_file()
    restarted = sona_watch.module.Watcher(sona_watch.cfg, sona_watch.authorize, sona_watch.idle)
    assert restarted.tick(1)["released"] == 1
    assert not case.source.parent.exists()
    assert case.fresh()["downloaded"] == 1 and case.calls.call_count == 1

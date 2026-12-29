"""Resident QA167 transport, input isolation and recovery without a Docker daemon."""

import hashlib
import json
import os
import select
import subprocess
from pathlib import Path
from typing import Any
from unittest.mock import Mock

import pytest

from scripts import qa167_resident as worker


@pytest.fixture
def model(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> worker.Resident:
    root = tmp_path.resolve()
    for name in ("state", "packages", "bundle", "objects"):
        (root / name).mkdir()
    (root / "inference_batch.py").touch()
    config = dict(
        objects=str(root / "objects"),
        inference=str(root),
        packages=str(root / "packages"),
        image="sha256:" + "d" * 64,
    )
    child = Mock()
    child.poll.return_value = None
    monkeypatch.setattr(subprocess, "Popen", Mock(return_value=child))
    # Windows refuses to unlink read-only files. The deployed watcher runs on Linux.
    if os.name == "nt":
        monkeypatch.setattr(Path, "chmod", lambda *args: None)
    return worker.Resident(config, root / "state")


def job(model: worker.Resident, data: bytes) -> dict[str, Any]:
    digest = hashlib.sha256(data).hexdigest()
    path = Path(model.config["objects"]) / digest[:2] / digest[2:4] / digest
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return dict(input_sha256=digest, byte_size=len(data), variant_id="a", recording_id="b")


def test_corrupt_bytes_never_reach_mount_or_model(
    model: worker.Resident, monkeypatch: pytest.MonkeyPatch
) -> None:
    exchange = Mock(return_value=dict(ready=True, allocated_mib=640))
    monkeypatch.setattr(model, "_exchange", exchange)
    model.ensure_ready()
    task = job(model, b"private")
    digest = task["input_sha256"]
    source = Path(model.config["objects"]) / digest[:2] / digest[2:4] / digest
    source.write_bytes(b"corrupt")
    with pytest.raises(ValueError, match="Wrong Vault object"):
        model.infer(task)
    assert model.ready and model.jobs == 0
    assert not model.staging.exists() and not model.audio.exists()
    exchange.assert_called_once()
    model.close()


def test_single_read_of_source_and_ping_on_slow_copy(
    model: worker.Resident, monkeypatch: pytest.MonkeyPatch
) -> None:
    data = b"x" * (1024 * 1024 + 1)
    task = job(model, data)
    exchange = Mock(side_effect=[dict(ready=True, allocated_mib=640), {"pong": True}, task])
    monkeypatch.setattr(model, "_exchange", exchange)
    model.ensure_ready()
    original = Path.open
    reads = []

    def track(path: Path, mode: str, **kwargs: Any) -> Any:
        if mode == "rb":
            reads.append(path.name)
        return original(path, mode, **kwargs)

    monkeypatch.setattr(Path, "open", track)
    monkeypatch.setattr(worker, "time", Mock(monotonic=Mock(side_effect=[0, 31, 31, 32])))
    assert model.infer(task) == task
    assert reads == [task["input_sha256"]]
    assert exchange.call_args_list[1].args == ({"ping": True}, 5)
    assert model.starts == model.jobs == 1
    model.close()


def test_two_inputs_one_process_and_empty_mount_between_jobs(
    model: worker.Resident, monkeypatch: pytest.MonkeyPatch
) -> None:
    def respond(message: dict[str, Any] | None, timeout: int) -> dict[str, Any]:
        if message is None:
            return dict(ready=True, allocated_mib=1300)
        if "ping" in message:
            assert not list(model.directory.iterdir())
            return dict(pong=True)
        assert list(model.directory.iterdir()) == [model.audio]
        assert hashlib.sha256(model.audio.read_bytes()).hexdigest() == message["input_sha256"]
        assert timeout == 900
        return message

    monkeypatch.setattr(model, "_exchange", respond)
    for data in (b"audio one", b"audio two"):
        model.ensure_ready()
        task = job(model, data)
        assert model.infer(task) == task
        assert not model.audio.exists() and not model.staging.exists()
    assert model.jobs == 2 and model.starts == 1
    assert model.ready and model.allocated_mib == 1300
    launch = subprocess.Popen
    assert isinstance(launch, Mock)
    launch.assert_called_once()
    cmd = launch.call_args.args[0]
    assert "--network=none" in cmd and "--init" in cmd and cmd[-1] == "--resident"
    assert not any(model.config["objects"] in part for part in cmd)
    assert f"type=bind,src={model.directory},dst=/objects,readonly" in cmd
    model.close()
    assert not model.ready and not model.directory.exists()


@pytest.mark.parametrize("failure", [TimeoutError(), BrokenPipeError(), {"refused": "silent"}])
def test_bad_stream_discards_model_and_releases_input(
    model: worker.Resident, monkeypatch: pytest.MonkeyPatch, failure: object
) -> None:
    ready = dict(ready=True, allocated_mib=640)
    monkeypatch.setattr(model, "_exchange", Mock(side_effect=[ready, failure, ready]))
    model.ensure_ready()
    with pytest.raises((ValueError, OSError)):
        model.infer(job(model, b"private"))
    assert not model.ready and not model.directory.exists() and not model.staging.exists()
    model.ensure_ready()
    assert model.starts == 2 and model.jobs == 0
    model.close()


def test_startup_error_and_timeout_only_stop_own_worker(
    model: worker.Resident, monkeypatch: pytest.MonkeyPatch
) -> None:
    launch = subprocess.Popen
    assert isinstance(launch, Mock)
    child = launch.return_value
    child.wait.side_effect = [subprocess.TimeoutExpired("docker", 6), 0]
    stop = Mock()
    monkeypatch.setattr(subprocess, "run", stop)
    monkeypatch.setattr(model, "_exchange", Mock(return_value={"ready": True, "allocated_mib": -1}))
    with pytest.raises(ValueError):
        model.ensure_ready()
    assert stop.call_args.args[0] == ["docker", "stop", "-t", "5", model.name]
    assert not model.ready and not model.directory.exists()


def test_protocol_framing_and_timeout(monkeypatch: pytest.MonkeyPatch) -> None:
    poll = Mock(return_value=([7], [], []))
    monkeypatch.setattr(select, "select", poll)
    read = Mock(side_effect=[b'{"ok":', b"true}\n", b"{}\n{}\n", b""])
    monkeypatch.setattr(os, "read", read)
    assert worker.read_reply(7, 5) == {"ok": True}
    with pytest.raises(ValueError):
        worker.read_reply(7, 5)
    with pytest.raises(BrokenPipeError):
        worker.read_reply(7, 5)
    poll.return_value = ([], [], [])
    with pytest.raises(TimeoutError):
        worker.read_reply(7, 5)


def test_large_vector_frame_is_bounded_and_only_allowed_when_enabled(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    doc = {"qa167_embedding": {"values": [0.012345678901234567] * 9347}, "scores": "x" * 80000}
    frame = json.dumps(doc).encode() + b"\n"
    assert worker.MAX_REPLY < len(frame) < worker.MAX_VECTOR_REPLY
    monkeypatch.setattr(select, "select", Mock(return_value=([7], [], [])))
    for data, limit in (
        (frame, worker.MAX_VECTOR_REPLY),
        (frame, worker.MAX_REPLY),
        (b"x" * (worker.MAX_VECTOR_REPLY + 1), worker.MAX_VECTOR_REPLY),
    ):
        blocks = [data[i : i + 8192] for i in range(0, len(data), 8192)]
        monkeypatch.setattr(os, "read", Mock(side_effect=blocks))
        if len(data) > limit:
            with pytest.raises(ValueError, match="Oversized"):
                worker.read_reply(7, 5, limit)
        else:
            assert worker.read_reply(7, 5, limit) == doc

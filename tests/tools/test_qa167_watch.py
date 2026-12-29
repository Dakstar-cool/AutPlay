"""Exercise the watcher with synthetic bytes and no GPU, Docker daemon or Vault."""

import hashlib
import json
import subprocess
import time
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock, Mock, call

import pytest

from scripts import qa167_io as io
from scripts import qa167_watch as watch
from scripts.qa167_gpu import GpuSample
from scripts.qa167_resident import container_command

AUDIO = b"synthetic object"
DIGEST = hashlib.sha256(AUDIO).hexdigest()
TASK = {
    "input_sha256": DIGEST,
    "recording_id": "22222222-2222-4222-8222-222222222222",
    "variant_id": "33333333-3333-4333-8333-333333333333",
    "byte_size": len(AUDIO),
    "duration_ms": 180_000,
}
READY = GpuSample(4096, 696, 3400, 25, None)


def reply(**fields: Any) -> subprocess.CompletedProcess[bytes]:
    return subprocess.CompletedProcess(["docker"], 0, json.dumps(fields).encode())


def audio_path(config: dict[str, Any]) -> Path:
    return Path(config["objects"]) / DIGEST[:2] / DIGEST[2:4] / DIGEST


@pytest.fixture
def config(tmp_path: Path) -> dict[str, Any]:
    root = tmp_path.resolve()
    data = {
        "owner": "11111111-1111-4111-8111-111111111111",
        "api": "private-api",
        "image": "sha256:" + "a" * 64,
        "objects": str(root / "objects"),
        "inference": str(root / "inference"),
        "packages": str(root / "packages"),
        "gpu": 2,
    }
    (root / "packages").mkdir()
    (root / "inference" / "bundle").mkdir(parents=True)
    (root / "inference" / "inference_batch.py").touch()
    audio = audio_path(data)
    audio.parent.mkdir(parents=True)
    audio.write_bytes(AUDIO)
    return data


@pytest.fixture(autouse=True)
def process(monkeypatch: pytest.MonkeyPatch) -> Mock:
    run = Mock(side_effect=AssertionError("Unexpected subprocess"))
    monkeypatch.setattr(subprocess, "run", run)
    monkeypatch.setattr(watch, "read_gpu", Mock(return_value=READY))
    monitor = MagicMock()
    monitor.return_value.summary.return_value = {"peak_used_mib": 3012}
    monkeypatch.setattr(watch, "GpuMonitor", monitor)
    return run


def request(process: Mock, index: int) -> dict[str, Any]:
    return dict(json.loads(process.call_args_list[index].kwargs["input"]))


@pytest.mark.parametrize(
    ("tasks", "apply", "status"), [([], True, "idle"), ([TASK], False, "pending")]
)
def test_idle_and_preview_only_query_pending(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    monkeypatch: pytest.MonkeyPatch,
    tasks: list[dict[str, Any]],
    apply: bool,
    status: str,
) -> None:
    monkeypatch.setattr(watch, "read_gpu", Mock(side_effect=AssertionError("Unexpected GPU")))
    process.side_effect = [reply(tasks=tasks)]
    assert watch.step(config, tmp_path, apply) == {"status": status, "deferred": 0}
    assert request(process, 0) == {"owner": config["owner"], "action": "pending", "skip": []}
    assert process.call_count == 1
    assert not (tmp_path / "deferred.json").exists()


@pytest.mark.parametrize(
    ("sample", "status"),
    [
        (None, "gpu_unavailable"),
        (GpuSample(4096, None, None, 0, None), "gpu_unavailable"),
        (GpuSample(4096, 0, 4096, None, None), "gpu_unavailable"),
        (GpuSample(4096, 697, 3399, 0, None), "gpu_busy"),
        (GpuSample(4096, 696, 3400, 26, None), "gpu_busy"),
    ],
)
def test_gpu_preflight_defers_without_running_or_recording_a_failure(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    monkeypatch: pytest.MonkeyPatch,
    sample: GpuSample | None,
    status: str,
) -> None:
    probe = Mock(return_value=sample)
    monkeypatch.setattr(watch, "read_gpu", probe)
    process.side_effect = [reply(tasks=[TASK])]
    assert watch.step(config, tmp_path, True)["status"] == status
    probe.assert_called_once_with(2)
    assert process.call_count == 1
    assert not (tmp_path / "deferred.json").exists()


def test_empty_queue_starts_then_pings_resident_before_each_poll(
    tmp_path: Path, config: dict[str, Any], process: Mock, monkeypatch: pytest.MonkeyPatch
) -> None:
    resident = Mock()
    warm = GpuSample(4096, 2232, 1864, 25, None)
    probe = Mock(side_effect=[READY, warm, warm])
    resident.ensure_ready.side_effect = lambda: setattr(resident, "allocated_mib", 1536)
    monkeypatch.setattr(watch, "read_gpu", probe)

    process.side_effect = [reply(tasks=[]), reply(tasks=[])]
    calls = Mock()
    calls.attach_mock(resident.ensure_ready, "ensure_ready")
    calls.attach_mock(process, "poll")
    for index, allocated in enumerate((0, 1536)):
        resident.ready = bool(allocated)
        resident.allocated_mib = allocated
        status = watch.step(config, tmp_path, True, resident=resident)
        assert (status["status"], status["deferred"]) == ("idle", 0)
        assert request(process, index)["action"] == "pending"
        assert status["device"]["used_mib"] == 2232
    assert [entry[0] for entry in calls.mock_calls] == ["ensure_ready", "poll"] * 2
    assert probe.call_args_list == [call(2)] * 3
    resident.infer.assert_not_called()


@pytest.mark.parametrize("warm", [False, True])
def test_disk_pressure_does_not_start_or_poll_but_keeps_heartbeat(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    monkeypatch: pytest.MonkeyPatch,
    warm: bool,
) -> None:
    config["io_guard"] = {}
    pressure = tmp_path / "pressure"
    monkeypatch.setattr(io, "PRESSURE", pressure)
    pressure.write_text("some avg10=9 avg60=60.05\nfull avg10=5 avg60=49.53\n")
    resident = Mock(ready=warm, allocated_mib=0)
    result = watch.step(config, tmp_path, True, resident)
    assert result["status"] == "io_busy"
    assert result["io"]["full60"] == 49.53
    assert resident.ensure_ready.call_count == int(warm)
    assert watch.step(config, tmp_path, True)["status"] == "io_busy"
    process.assert_not_called()
    resident.infer.assert_not_called()
    pressure.write_text("some avg10=0 avg60=3.7\nfull avg10=0 avg60=3.27\n")
    process.side_effect = [reply(tasks=[])]
    status = watch.step(config, tmp_path, True, resident)
    assert status["status"] == "idle" and status["io"]["some60"] == 3.7
    assert request(process, 0)["action"] == "pending"


@pytest.mark.parametrize("stage", ["loaded", "polled"])
def test_pressure_rising_between_phases_keeps_task_and_advances_once_on_recovery(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    monkeypatch: pytest.MonkeyPatch,
    stage: str,
) -> None:
    config["io_guard"] = {}
    path = tmp_path / "deferred.json"
    previous = b'{"x":{"until":null}}'
    path.write_bytes(previous)
    resident = Mock(ready=False, allocated_mib=0)
    resident.infer.return_value = TASK
    low = dict(some10=1, some60=1, full10=0, full60=0)
    high = dict(low, full10=11)
    probe = Mock(side_effect=[low, *([low] if stage == "polled" else []), high])
    monkeypatch.setattr(io, "_pressure", probe)
    process.side_effect = [reply(tasks=[TASK])]
    assert watch.step(config, tmp_path, True, resident)["status"] == "io_busy"
    resident.infer.assert_not_called()
    assert process.call_count == int(stage == "polled")
    assert path.read_bytes() == previous
    resident.ready = True
    probe.side_effect = None
    probe.return_value = low
    process.reset_mock()
    process.side_effect = [reply(tasks=[TASK]), reply(counts={"applied": 1})]
    saved = Mock()
    monkeypatch.setattr(watch, "save_state", saved)
    assert watch.step(config, tmp_path, True, resident)["status"] == "published"
    assert request(process, 0)["skip"] == ["x"]
    assert request(process, 1)["action"] == "publish"
    assert process.call_count == 2
    resident.infer.assert_called_once_with(TASK)
    saved.assert_not_called()


@pytest.mark.parametrize("allocated", [0, 1536])
@pytest.mark.parametrize(("available", "busy"), [(3399, 25), (3400, 26)])
def test_resident_checks_gpu_limits_before_start_or_reuse(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    monkeypatch: pytest.MonkeyPatch,
    allocated: int,
    available: int,
    busy: int,
) -> None:
    resident = Mock(ready=bool(allocated), allocated_mib=allocated)
    free = available - allocated
    probe = Mock(return_value=GpuSample(4096, 4096 - free, free, busy, None))
    monkeypatch.setattr(watch, "read_gpu", probe)
    assert watch.step(config, tmp_path, True, resident=resident)["status"] == "gpu_busy"
    probe.assert_called_once_with(2)
    assert resident.ensure_ready.call_count == int(resident.ready)
    resident.infer.assert_not_called()
    process.assert_not_called()
    assert not (tmp_path / "deferred.json").exists()


@pytest.mark.parametrize("outcome", ["published", "refused", "retry"])
def test_resident_publishes_or_skips_failed_task_on_next_poll(
    tmp_path: Path, config: dict[str, Any], process: Mock, outcome: str
) -> None:
    resident = Mock(ready=True, allocated_mib=512)
    score = {**TASK, "gpu_v1": {"peak_allocated_mib": 1441}}
    responses = [reply(tasks=[TASK])]
    if outcome == "published":
        resident.infer.return_value = score
        responses.append(reply(counts={"applied": 1}))
    elif outcome == "refused":
        resident.infer.return_value = {**TASK, "refused": "silent"}
    else:
        resident.infer.side_effect = OSError("worker stopped")
    process.side_effect = [*responses, reply(tasks=[])]
    assert watch.step(config, tmp_path, True, resident=resident)["status"] == outcome
    if outcome == "published":
        publish = {"action": "publish", "owner": config["owner"], "score": score}
        assert request(process, 1) == publish
    skip = [] if outcome == "published" else [DIGEST]
    status = watch.step(config, tmp_path, True, resident=resident)
    assert (status["status"], status["deferred"]) == ("idle", len(skip))
    assert request(process, -1) == {"action": "pending", "owner": config["owner"], "skip": skip}
    resident.infer.assert_called_once_with(TASK)


@pytest.mark.parametrize("outcome", ["applied", "unchanged", "stale"])
def test_publish_one_at_the_exact_gpu_limits_and_recheck_stale_results(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    outcome: str,
) -> None:
    path = tmp_path / "deferred.json"
    watch.save_state(path, {DIGEST: {"reason": "retry", "until": 1, "attempts": 2}})
    score = {**TASK, "gpu_v1": {"peak_allocated_mib": 1441, "peak_reserved_mib": 1590}}
    process.side_effect = [
        reply(tasks=[TASK, {"unused": True}]),
        reply(**score),
        reply(counts={outcome: 1}),
    ]
    now = time.time()
    status = watch.step(config, tmp_path, True)
    assert request(process, 0)["skip"] == []
    assert request(process, 1) == TASK
    assert request(process, 2) == {"action": "publish", "owner": config["owner"], "score": score}
    assert process.call_count == 3
    assert status["gpu"] == {"peak_used_mib": 3012}
    assert status["peak_allocated_mib"] == 1441
    assert status["peak_reserved_mib"] == 1590
    assert status["audio_ms"] == TASK["duration_ms"]
    for value in (config["owner"], TASK["recording_id"], TASK["variant_id"], DIGEST):
        assert str(value) not in json.dumps(status)
    state = json.loads(path.read_bytes())
    if outcome == "stale":
        assert status["status"] == "deferred"
        assert state[DIGEST]["reason"] == "recheck"
        assert now + 3600 <= state[DIGEST]["until"] <= time.time() + 3600
    else:
        assert status["status"] == "published"
        assert state == {}


@pytest.mark.parametrize("reason", ["silent", "invalid_audio", "too_short"])
def test_permanent_refusal_skips_digest_on_next_poll(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    reason: str,
) -> None:
    process.side_effect = [reply(tasks=[TASK]), reply(**TASK, refused=reason), reply(tasks=[])]
    status = watch.step(config, tmp_path, True)
    assert (status["status"], status["reason"]) == ("refused", reason)
    assert watch.step(config, tmp_path, True) == {"status": "idle", "deferred": 1}
    assert request(process, 2) == {"action": "pending", "owner": config["owner"], "skip": [DIGEST]}
    assert process.call_count == 3


@pytest.mark.parametrize("field", ["recording_id", "variant_id", "input_sha256"])
@pytest.mark.parametrize("refusal", [False, True])
def test_wrong_identity_cannot_publish_or_permanently_skip(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    field: str,
    refusal: bool,
) -> None:
    result = {**TASK, field: "foreign"}
    if refusal:
        result["refused"] = "silent"
    process.side_effect = [reply(tasks=[TASK]), reply(**result)]
    status = watch.step(config, tmp_path, True)
    assert status["status"] == "retry"
    assert status["retry_in_s"] == 60
    assert process.call_count == 2


def test_unexpected_json_list_defers_only_this_task(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
) -> None:
    process.side_effect = [
        reply(tasks=[TASK]),
        subprocess.CompletedProcess(["docker"], 0, b"[]"),
        reply(tasks=[]),
    ]
    status = watch.step(config, tmp_path, True)
    assert status["status"] == "retry"
    assert watch.step(config, tmp_path, True)["status"] == "idle"
    assert request(process, 2)["skip"] == [DIGEST]


def test_publish_failure_backs_off_without_exposing_command_or_repeating_early(
    tmp_path: Path,
    config: dict[str, Any],
    process: Mock,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    clock = Mock()
    clock.time.return_value = 1000
    clock.monotonic.return_value = 0
    monkeypatch.setattr(watch, "time", clock)
    for delay in [60, 120, 240, 480, 960, 1920, 3600, 3600]:
        process.reset_mock()
        process.side_effect = [
            reply(tasks=[TASK]),
            reply(**TASK),
            subprocess.CalledProcessError(1, ["private-command"]),
            reply(tasks=[]),
        ]
        status = watch.step(config, tmp_path, True)
        assert request(process, 0)["skip"] == []
        assert (status["status"], status["retry_in_s"]) == ("retry", delay)
        assert "private-command" not in json.dumps(status)
        clock.time.return_value += delay - 1
        assert watch.step(config, tmp_path, True)["deferred"] == 1
        assert request(process, 3)["skip"] == [DIGEST]
        clock.time.return_value += 1


def test_docker_job_only_mounts_the_verified_file_and_read_only_runtime(
    config: dict[str, Any],
) -> None:
    command = watch.docker_job(config, TASK, "one")
    assert command[:2] == ["docker", "run"]
    assert command[-3:] == [config["image"], "-B", "/task/qa167_infer.py"]
    assert command[command.index("--gpus") + 1] == "device=2"
    assert {
        "--pull=never",
        "--rm",
        "--network=none",
        "--read-only",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--user=999:999",
        "--memory=6g",
        "--memory-swap=6g",
        "--cpus=1.65",
        "--pids-limit=120",
        "--tmpfs=/tmp:rw,noexec,nosuid,size=288m",
        "HF_HUB_OFFLINE=1",
    }.issubset(command)
    assert not {"--privileged", "-v", "--volume", "--env-file"}.intersection(command)
    assert config["owner"] not in " ".join(command)
    assert config["api"] not in " ".join(command)
    mounts = [command[i + 1] for i, flag in enumerate(command) if flag == "--mount"]
    assert len(mounts) == 5
    assert f"type=bind,src={audio_path(config)},dst=/objects/input,readonly" in mounts
    assert all(mount.endswith(",readonly") for mount in mounts)
    assert sum(config["objects"] in mount for mount in mounts) == 1


@pytest.mark.parametrize("resident", [True, False])
def test_enabled_vector_is_read_only_and_private(
    tmp_path: Path, config: dict[str, Any], process: Mock, resident: bool
) -> None:
    path = tmp_path.resolve() / "profile.npz"
    path.write_bytes(b"operator profile")
    profile = hashlib.sha256(path.read_bytes()).hexdigest()
    config["vector_profile"] = str(path)
    source = tmp_path.resolve() if resident else audio_path(config)
    command = container_command(config, "one", source, resident=resident)
    assert f"type=bind,src={path},dst=/task/qa167_profile.npz,readonly" in command
    assert any(arg.endswith(",dst=/task/qa167_vector.py,readonly") for arg in command)
    assert command[command.index("--vector-profile-sha256") + 1] == profile
    assert ("--resident" in command) == resident
    values = [0.012345678901234567] * 9347
    score = dict(TASK, qa167_embedding=dict(profile_sha256=profile, values=values))
    worker = Mock(ready=True, allocated_mib=1) if resident else None
    responses = [reply(tasks=[TASK])]
    if worker:
        worker.infer.return_value = score
    else:
        responses.append(reply(**score))
    responses.append(reply(counts={"applied": 1, "vector_applied": 1}))
    process.side_effect = responses
    status = watch.step(config, tmp_path, True, worker)
    assert status["status"] == "published" and status["counts"]["vector_applied"] == 1
    assert request(process, -1)["score"] == score
    assert "qa167_embedding" not in json.dumps(status)
    for private in (profile, DIGEST, config["owner"], str(values[0])):
        assert private not in json.dumps(status)
        assert private not in " ".join(process.call_args.args[0])


@pytest.mark.parametrize("fault", ["wrong_profile", "missing", "disabled"])
def test_vector_mismatch_never_commits_tags_alone(
    tmp_path: Path, config: dict[str, Any], process: Mock, fault: str
) -> None:
    path = tmp_path.resolve() / "profile.npz"
    path.write_bytes(b"new")
    if fault != "disabled":
        config["vector_profile"] = str(path)
    score = dict(TASK)
    if fault != "missing":
        score["qa167_embedding"] = {"profile_sha256": "e" * 64, "values": [1.0]}
    worker = Mock(ready=True, allocated_mib=1)
    worker.infer.return_value = score
    process.side_effect = [reply(tasks=[TASK])]
    status = watch.step(config, tmp_path, True, worker)
    assert status["status"] == "retry"
    process.assert_called_once()
    assert "qa167_embedding" not in (tmp_path / "deferred.json").read_text()


def test_profile_path_is_one_absolute_file(tmp_path: Path, config: dict[str, Any]) -> None:
    root = tmp_path.resolve()
    folder = root / "directory.npz"
    folder.mkdir()
    for invalid in ("relative.npz", folder, root / "bad,name.npz", root / "model.py"):
        if isinstance(invalid, Path) and invalid != folder:
            invalid.touch()
        config["vector_profile"] = str(invalid)
        with pytest.raises(ValueError):
            watch.docker_job(config, TASK, "one")


def test_content_address_size_and_same_size_substitution_are_checked(
    config: dict[str, Any],
    process: Mock,
) -> None:
    for override in ({"input_sha256": "../escape"}, {"byte_size": len(AUDIO) + 1}):
        with pytest.raises(ValueError):
            watch.infer(config, {**TASK, **override})
    with pytest.raises(ValueError):
        watch.infer({**config, "image": "mutable:latest"}, TASK)
    audio_path(config).write_bytes(AUDIO[::-1])
    with pytest.raises(ValueError):
        watch.infer(config, TASK)
    process.assert_not_called()


def test_timeout_stops_only_this_container(config: dict[str, Any], process: Mock) -> None:
    process.side_effect = [subprocess.TimeoutExpired("docker", 900), reply()]
    with pytest.raises(subprocess.TimeoutExpired):
        watch.infer(config, TASK)
    command = process.call_args_list[0].args[0]
    name = command[command.index("--name") + 1]
    assert name.startswith("autplay-qa167-")
    assert process.call_args_list[0].kwargs["timeout"] == 900
    assert process.call_args_list[1:] == [
        call(["docker", "stop", "-t", "5", name], capture_output=True, timeout=15)
    ]

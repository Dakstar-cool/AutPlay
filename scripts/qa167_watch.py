"""Process verified Vault audio once or watch PostgreSQL for new work."""

from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import time
from contextlib import closing, nullcontext
from pathlib import Path
from typing import TYPE_CHECKING, Any
from uuid import UUID, uuid4

if TYPE_CHECKING or __package__:
    from .qa167_gpu import GpuMonitor, read_gpu
    from .qa167_io import IoPause, check_io
    from .qa167_pipe import ControlPipe
    from .qa167_resident import (
        MAX_REPLY,
        MAX_VECTOR_REPLY,
        Resident,
        audio_path,
        container_command,
        profile_sha256,
        validate_score,
    )
else:
    from qa167_gpu import GpuMonitor, read_gpu
    from qa167_io import IoPause, check_io
    from qa167_pipe import ControlPipe
    from qa167_resident import (
        MAX_REPLY,
        MAX_VECTOR_REPLY,
        Resident,
        audio_path,
        container_command,
        profile_sha256,
        validate_score,
    )

HERE = Path(__file__).resolve().parent
PERMANENT = frozenset({"silent", "too_short", "invalid_audio"})
ERRORS = (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError)


def control(
    config: dict[str, Any], action: str, *, pipe: ControlPipe | None = None, **fields: Any
) -> dict[str, Any]:
    """The GPU process has no access to the API, owner identifier or credentials."""
    if action in ("preview", "publish"):
        score = fields["score"]
        if "vector_profile" in config:
            # Also catch an operator replacing the profile while a resident is still warm.
            expected = profile_sha256(Path(config["vector_profile"]))
            embedding = score["qa167_embedding"]
            if not isinstance(embedding, dict) or embedding.get("profile_sha256") != expected:
                raise ValueError("Mismatched QA167 vector profile")
        elif "qa167_embedding" in score:
            raise ValueError("Unexpected QA167 vector")
    payload = {"action": action, "owner": str(UUID(config["owner"])), **fields}
    if pipe is not None:
        return pipe.request(payload)
    if action == "wait":
        raise ValueError("Waiting requires a persistent session")
    bridge = (HERE / "qa167_control.py").read_text(encoding="utf-8")
    result = subprocess.run(
        ["docker", "exec", "-i", config["api"], "python", "-B", "-c", bridge],
        input=json.dumps(payload, allow_nan=False, separators=(",", ":")).encode(),
        capture_output=True,
        check=True,
        timeout=35,
    )
    response: dict[str, Any] = json.loads(result.stdout)
    if not isinstance(response, dict):
        raise ValueError("Invalid control response")
    return response


def docker_job(config: dict[str, Any], task: dict[str, Any], name: str) -> list[str]:
    return container_command(config, name, audio_path(config, task))


def infer(config: dict[str, Any], task: dict[str, Any]) -> dict[str, Any]:
    name = "autplay-qa167-" + uuid4().hex
    command = docker_job(config, task, name)
    try:
        job = subprocess.run(
            command, input=json.dumps(task).encode(), capture_output=True, check=True, timeout=900
        )
    except subprocess.TimeoutExpired:
        # Only this invocation's randomly named, auto-removed container.
        subprocess.run(["docker", "stop", "-t", "5", name], capture_output=True, timeout=15)
        raise
    if len(job.stdout) > (MAX_VECTOR_REPLY if "vector_profile" in config else MAX_REPLY):
        raise ValueError("Oversized QA167 response")
    return validate_score(json.loads(job.stdout), task)


def save_state(path: Path, data: dict[str, Any]) -> None:
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(data, allow_nan=False), encoding="utf-8")
    temp.replace(path)


def admission(
    config: dict[str, Any], credit_mib: int = 0, snapshot: dict[str, Any] | None = None
) -> dict[str, Any] | None:
    sample = read_gpu(int(config.get("gpu", 0)))
    if sample is None or sample.free_mib is None or sample.utilization_pct is None:
        return {"status": "gpu_unavailable"}
    if snapshot is not None:
        snapshot.update(
            used_mib=sample.used_mib,
            free_mib=sample.free_mib,
            busy_pct=sample.utilization_pct,
            power_w=sample.power_w,
        )
    if sample.free_mib + credit_mib < config.get("min_free_mib", 3400) or (
        sample.utilization_pct > config.get("max_busy_pct", 25)
    ):
        return {
            "status": "gpu_busy",
            "free_mib": sample.free_mib,
            "busy_pct": sample.utilization_pct,
        }
    return None


def step(
    config: dict[str, Any],
    state: Path,
    apply: bool,
    resident: Resident | None = None,
    pipe: ControlPipe | None = None,
) -> dict[str, Any]:
    try:
        return _step(config, state, apply, resident, pipe)
    except IoPause as pause:
        return pause.details


def _step(
    config: dict[str, Any],
    state: Path,
    apply: bool,
    resident: Resident | None,
    pipe: ControlPipe | None,
) -> dict[str, Any]:
    snapshot: dict[str, Any] = {}
    warm = apply and resident is not None and resident.ready
    if warm and resident is not None:
        # Ping even on a saturated disk. Don't let an idle timeout force a cold reload.
        resident.ensure_ready()
    io = check_io(config)
    if apply and resident is not None:
        blocked = admission(config, resident.allocated_mib if warm else 0, snapshot)
        if blocked:
            return blocked
        if not warm:
            resident.ensure_ready()
            # Loading and CUDA initialisation take time. Sample again before accepting work.
            if blocked := admission(config, resident.allocated_mib, snapshot):
                return blocked
            io = check_io(config)

    path = state / "deferred.json"
    now = time.time()
    deferred = json.loads(path.read_bytes()) if path.exists() else {}
    skip = [
        key for key, entry in deferred.items() if entry["until"] is None or entry["until"] > now
    ]
    poll = time.monotonic()
    answer = control(config, "pending", pipe=pipe, skip=skip)
    poll_ms = round((time.monotonic() - poll) * 1000, 2)
    tasks = answer["tasks"]
    if not tasks:
        idle: dict[str, Any] = {"status": "idle", "deferred": len(skip)}
        if pipe is not None:
            idle.update(listening=answer["listening"], poll_ms=poll_ms)
        if io:
            idle["io"] = io
        if snapshot:
            idle["device"] = snapshot
        return idle
    if not apply:
        return {"status": "pending", "deferred": len(skip)}
    index = int(config.get("gpu", 0))
    if resident is None and (blocked := admission(config)):
        return blocked
    task = tasks[0]
    key = task["input_sha256"]
    record: dict[str, Any] = {"audio_ms": task["duration_ms"]}
    if pipe is not None:
        record.update(listening=answer["listening"], poll_ms=poll_ms)
    if io:
        record["io"] = check_io(config)
    previous = deferred.get(key)
    monitor = GpuMonitor(index, deadline=time.monotonic() + 930)
    try:
        with monitor:
            score = infer(config, task) if resident is None else resident.infer(task)
        if score.get("refused") in PERMANENT:
            reason = score["refused"]
            deferred[key] = {"reason": reason, "until": None}
            record.update(status="refused", reason=reason)
        else:
            publish = time.monotonic()
            counts = control(config, "publish", pipe=pipe, score=score)["counts"]
            if pipe is not None:
                record["publish_ms"] = round((time.monotonic() - publish) * 1000, 2)
            record["counts"] = counts
            if counts.get("applied") or counts.get("unchanged"):
                deferred.pop(key, None)
                record["status"] = "published"
            else:
                record["status"] = "deferred"
                deferred[key] = {"reason": "recheck", "until": time.time() + 3600}
        metrics = score.get("gpu_v1") or {}
        if not isinstance(metrics, dict):
            metrics = {}
        for field in ("peak_allocated_mib", "peak_reserved_mib"):
            if type(metrics.get(field)) in (int, float):
                record[field] = metrics[field]
    except ERRORS as error:
        # A broken file or temporary backend outage must not starve the next track.
        attempts = 1 + deferred.get(key, {}).get("attempts", 0)
        delay = min(3600, 60 * 2 ** min(6, attempts - 1))
        deferred[key] = {"attempts": attempts, "until": time.time() + delay, "reason": "retry"}
        record.update(status="retry", error=type(error).__name__, retry_in_s=delay)
    record["gpu"] = monitor.summary()
    if previous != deferred.get(key):
        save_state(path, deferred)
    return record


def wait_for_work(config: dict[str, Any], status: dict[str, Any], pipe: ControlPipe | None) -> str:
    """Events are hints. On startup, timeout or lost connections always rescan the Vault."""
    if status["status"] == "idle" and pipe is not None and status.get("listening"):
        try:
            reply = control(config, "wait", pipe=pipe)
            if reply["rescan"]:
                return "reconnect"
            return "event" if reply["event"] else "timeout"
        except ERRORS:
            pipe.close()
            time.sleep(1)
            return "reconnect"
    # Keep the existing throttle for work, GPU limitations and infrastructure faults.
    time.sleep(2 if status["status"] in {"published", "refused"} else 30)
    return "timer"


def stop(signum: int, frame: object) -> None:
    # Let the context manager close the input stream and reap our own container.
    raise SystemExit(0)


def main() -> None:
    import fcntl

    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--apply", action="store_true")
    parser.add_argument("--watch", action="store_true")
    parser.add_argument("--one-shot-model", action="store_true", help="Reload for each file")
    args = parser.parse_args()
    os.umask(0o077)
    config = json.loads(args.config.read_bytes())
    state = Path(config["state"])
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    if state.is_symlink() or state.stat().st_mode & 0o077 or state.stat().st_uid != os.getuid():
        raise ValueError("Private state directory required")
    with (state / "lock").open("a") as guard:
        fcntl.flock(guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
        use_resident = args.apply and args.watch and not args.one_shot_model
        persistent = args.apply and args.watch and config.get("persistent_control", True)
        if use_resident or persistent:
            signal.signal(signal.SIGTERM, stop)
        with (
            closing(Resident(config, state)) if use_resident else nullcontext() as resident,
            closing(
                ControlPipe(config["api"], (HERE / "qa167_control.py").read_text(encoding="utf-8"))
            )
            if persistent
            else nullcontext() as pipe,
        ):
            paused_at = None
            wake = "startup"
            events = 0
            while not (state / "PAUSE").exists():
                try:
                    status = step(config, state, args.apply, resident, pipe)
                except ERRORS as error:
                    status = {"status": "unavailable", "error": type(error).__name__}
                if status["status"].startswith("io_"):
                    if paused_at is None:
                        paused_at = time.monotonic()
                    status["waiting_s"] = int(time.monotonic() - paused_at)
                else:
                    paused_at = None
                if resident is not None:
                    status["model"] = resident.summary()
                if pipe is not None:
                    status["control"] = dict(
                        ready=pipe.ready, starts=pipe.starts, wake=wake, events=events
                    )
                status["at"] = int(time.time())
                save_state(state / "latest.json", status)
                line = json.dumps(status, allow_nan=False)
                if "gpu" in status:
                    log = state / "gpu.jsonl"
                    if log.exists() and log.stat().st_size >= 2_000_000:
                        log.replace(state / "gpu.previous.jsonl")
                    with log.open("a", encoding="utf-8") as output:
                        print(line, file=output)
                print(line, flush=True)
                if not args.watch:
                    if status["status"] in {"retry", "unavailable"} or status["status"].startswith(
                        "io_"
                    ):
                        raise SystemExit(1)
                    return
                wake = wait_for_work(config, status, pipe)
                if wake == "event":
                    events += 1


if __name__ == "__main__":
    main()

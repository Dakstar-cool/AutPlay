"""Isolate a single QA167 model from the Vault and reuse it across verified inputs."""

import hashlib
import json
import os
import re
import select
import subprocess
import time
from contextlib import suppress
from pathlib import Path
from typing import TYPE_CHECKING, Any
from uuid import uuid4

if TYPE_CHECKING or __package__:
    from .qa167_io import check_io, container_limits
else:
    from qa167_io import check_io, container_limits

HERE = Path(__file__).resolve().parent
HEX = re.compile(r"[a-f0-9]{64}")
MAX_REPLY = 256 * 1024
# Reserve one more bounded frame's worth of space for up to 9,347 JSON floats.
MAX_VECTOR_REPLY = 2 * MAX_REPLY


def _source(config: dict[str, Any], task: dict[str, Any]) -> Path:
    digest = task["input_sha256"]
    if not isinstance(digest, str) or not HEX.fullmatch(digest):
        raise ValueError("Invalid content address")
    audio = Path(config["objects"]) / digest[:2] / digest[2:4] / digest
    if audio.resolve(strict=True) != audio or audio.stat().st_size != task["byte_size"]:
        raise ValueError("Missing or unexpected audio object")
    if not audio.is_file():
        raise ValueError("Unexpected Vault object")
    return audio


def audio_path(config: dict[str, Any], task: dict[str, Any]) -> Path:
    check_io(config)
    audio = _source(config, task)
    with audio.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != task["input_sha256"]:
            raise ValueError("Wrong Vault object")
    return audio


def profile_sha256(path: Path) -> str:
    if (
        not path.is_absolute()
        or path.suffix != ".npz"
        or "," in str(path)
        or path.resolve(strict=True) != path
        or not path.is_file()
        or path.stat().st_size > 256 * 1024
    ):
        raise ValueError("Invalid QA167 vector profile path")
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def container_command(
    config: dict[str, Any], name: str, source: Path, *, resident: bool = False
) -> list[str]:
    if not re.fullmatch("sha256:[0-9a-f]{64}", config["image"]):
        raise ValueError("Invalid image")
    gpu = int(config.get("gpu", 0))
    command = [
        "docker",
        "run",
        "-i",
        "--name",
        name,
        "--pull=never",
        "--rm",
        *container_limits(config),
        "--gpus",
        f"device={gpu}",
        "--network=none",
        "--read-only",
        "--cap-drop=ALL",
        "--security-opt=no-new-privileges",
        "--user=999:999",
        "--memory=6g",
        "--memory-swap=6g",
        "--cpus=1.65",
        "--cpu-shares=64",
        "--pids-limit=120",
        "--tmpfs=/tmp:rw,noexec,nosuid,size=288m",
        "-e",
        "HOME=/tmp",
        "-e",
        "HF_HUB_OFFLINE=1",
        "-e",
        "PYTHONPATH=/in:/w",
        "--workdir=/task",
        "--entrypoint=python",
    ]
    root = Path(config["inference"])
    if resident:
        command.append("--init")
    mounts = [
        (source, "/objects" if resident else "/objects/input"),
        (HERE / "qa167_infer.py", "/task/qa167_infer.py"),
        (root / "bundle", "/in/bundle"),
        (root / "inference_batch.py", "/in/inference_batch.py"),
        (Path(config["packages"]), "/w"),
    ]
    if "vector_profile" in config:
        profile = Path(config["vector_profile"])
        profile_sha = profile_sha256(profile)
        mounts.extend(
            [
                (HERE / "qa167_vector.py", "/task/qa167_vector.py"),
                (profile, "/task/qa167_profile.npz"),
            ]
        )
    for src, dst in mounts:
        if src.resolve(strict=True) != src or "," in str(src):
            raise ValueError("Invalid bind source")
        command.extend(["--mount", f"type=bind,src={src},dst={dst},readonly"])
    command.extend([config["image"], "-B", "/task/qa167_infer.py"])
    if "vector_profile" in config:
        command.extend(["--vector-profile-sha256", profile_sha])
    if resident:
        command.append("--resident")
    return command


def validate_score(score: Any, task: dict[str, Any]) -> dict[str, Any]:
    if not isinstance(score, dict):
        raise ValueError("Invalid inference response")
    if any(score.get(key) != task[key] for key in ("recording_id", "variant_id", "input_sha256")):
        raise ValueError("Inference returned the wrong identity")
    return score


def read_reply(fd: int, timeout: int, limit: int = MAX_REPLY) -> dict[str, Any]:
    """Linux pipe. A partial response must not extend the job deadline indefinitely."""
    deadline = time.monotonic() + timeout
    data = bytearray()
    while True:
        left = deadline - time.monotonic()
        if left <= 0 or not select.select([fd], [], [], left)[0]:
            raise TimeoutError("QA167 worker timeout")
        block = os.read(fd, 8192)
        if not block:
            raise BrokenPipeError("QA167 worker exited")
        data.extend(block)
        if len(data) > limit:
            raise ValueError("Oversized QA167 response")
        if b"\n" in block:
            if not data.endswith(b"\n") or data.count(b"\n") != 1:
                raise ValueError("Unexpected QA167 response framing")
            reply = json.loads(data)
            if not isinstance(reply, dict):
                raise ValueError("Expected QA167 object")
            return reply


class Resident:
    """One attached, offline GPU container per locked watcher. No access to Vault paths."""

    def __init__(self, config: dict[str, Any], state: Path) -> None:
        self.config = config
        self.directory = state / "resident-input"
        self.audio = self.directory / "input"
        self.staging = state / "resident-copy.tmp"
        self.process: subprocess.Popen[bytes] | None = None
        self.allocated_mib = 0
        self.starts = 0
        self.jobs = 0
        self.load_s = 0.0
        # Recreate the directory to detach any stale read-only mount after a hard crash.
        self._clean()

    def _clean(self) -> None:
        self.staging.unlink(missing_ok=True)
        if self.directory.is_symlink():
            raise ValueError("Unexpected QA167 input directory")
        if self.directory.exists():
            self.audio.unlink(missing_ok=True)
            self.directory.rmdir()

    @property
    def ready(self) -> bool:
        return self.process is not None and self.process.poll() is None and self.allocated_mib > 0

    def summary(self) -> dict[str, Any]:
        return dict(
            ready=self.ready,
            starts=self.starts,
            jobs=self.jobs,
            load_s=self.load_s,
            allocated_mib=self.allocated_mib,
        )

    def _exchange(self, message: dict[str, Any] | None, timeout: int) -> dict[str, Any]:
        process = self.process
        if process is None or process.stdin is None or process.stdout is None:
            raise BrokenPipeError("Missing model process")
        if message is not None:
            data = json.dumps(message, allow_nan=False).encode() + b"\n"
            # One request at a time, no pipelining. Keep writes within Linux PIPE_BUF.
            if len(data) > 4096 or os.write(process.stdin.fileno(), data) != len(data):
                raise ValueError("Invalid QA167 request size")
        limit = MAX_VECTOR_REPLY if "vector_profile" in self.config else MAX_REPLY
        return read_reply(process.stdout.fileno(), timeout, limit)

    def ensure_ready(self) -> None:
        try:
            if self.ready:
                if self._exchange({"ping": True}, 5) != {"pong": True}:
                    raise ValueError("Invalid QA167 heartbeat")
                return
            self.close()
            self.name = "autplay-qa167-" + uuid4().hex
            self.directory.mkdir(mode=0o700)
            # Search only, below the watcher's private 0700 state directory.
            self.directory.chmod(0o711)
            command = container_command(self.config, self.name, self.directory, resident=True)
            start = time.monotonic()
            self.process = subprocess.Popen(
                command,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                bufsize=0,
            )
            # A capped cold read of the runtime and weights can exceed three minutes.
            reply = self._exchange(None, 600 if self.config.get("io_guard") else 180)
            used = reply.get("allocated_mib")
            if reply.get("ready") is not True or type(used) is not int or used <= 0:
                raise ValueError("Invalid QA167 startup")
            self.allocated_mib = used
            self.load_s = round(time.monotonic() - start, 3)
            self.starts += 1
            self.jobs = 0
        except Exception:
            self.close()
            raise

    def infer(self, task: dict[str, Any]) -> dict[str, Any]:
        if not self.ready:
            raise BrokenPipeError("Model is not ready")
        check_io(self.config)
        source = _source(self.config, task)
        try:
            # Hash in the same pass, outside the mount. Never expose an unverified copy.
            digest = hashlib.sha256()
            remaining = task["byte_size"]
            heartbeat = time.monotonic() + 30
            with source.open("rb") as src, self.staging.open("xb") as dst:
                while chunk := src.read(1024 * 1024):
                    remaining -= len(chunk)
                    if remaining < 0:
                        raise ValueError("Vault object grew during copy")
                    digest.update(chunk)
                    dst.write(chunk)
                    if time.monotonic() >= heartbeat:
                        if not self.ready:
                            raise BrokenPipeError("Model stopped during copy")
                        self.ensure_ready()
                        heartbeat = time.monotonic() + 30
            if remaining or digest.hexdigest() != task["input_sha256"]:
                raise ValueError("Wrong Vault object")
            self.staging.chmod(0o444)
            self.staging.replace(self.audio)
            try:
                score = validate_score(self._exchange(task, 900), task)
            except Exception:
                # Never reuse a possibly desynchronised stream or broken CUDA context.
                self.close()
                raise
            self.jobs += 1
            return score
        finally:
            self.staging.unlink(missing_ok=True)
            self.audio.unlink(missing_ok=True)

    def close(self) -> None:
        process, self.process = self.process, None
        self.allocated_mib = 0
        try:
            if process is not None:
                if process.stdin is not None:
                    process.stdin.close()
                if process.stdout is not None:
                    process.stdout.close()
                try:
                    process.wait(timeout=6)
                except subprocess.TimeoutExpired:
                    with suppress(OSError, subprocess.SubprocessError):
                        subprocess.run(
                            ["docker", "stop", "-t", "5", self.name],
                            timeout=15,
                            capture_output=True,
                        )
                    process.kill()
                    process.wait(timeout=5)
        finally:
            self._clean()

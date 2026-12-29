"""Run QA167 once or keep the model resident in an offline, read-only container."""

import argparse
import hashlib
import importlib
import json
import math
import os
import re
import signal
import subprocess
import sys
import tempfile
from collections.abc import Callable, Generator
from contextlib import closing
from pathlib import Path
from types import SimpleNamespace
from typing import Any, BinaryIO, TextIO
from uuid import UUID

AUDIO = Path("/objects/input")
HOME = Path("/in/bundle")
INFERENCE = Path("/in/inference_batch.py")
VECTOR_PROFILE = Path("/task/qa167_profile.npz")
FFMPEG = Path("/usr/local/bin/ffmpeg")
RUNNER_SHA = "310ff7e4858d010cfcf3e4296dfe7f623be8c45896e2e23f757935eeaaa84493"
DECODER_SHA = "7b3fb9508c20166ab3ba236a9585c3e22e903880723c1a6448e69ae6e4cd88d2"
RATE = 48000
SECOND = RATE * 4
MAX_REQUEST = 4096
IDLE_SECONDS = 180
JOB_SECONDS = 930


def digest(path: Path) -> str:
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def request(raw: bytes, *, allow_ping: bool = False) -> dict[str, Any]:
    if len(raw) > MAX_REQUEST:
        raise ValueError("Oversized input")
    doc = json.loads(raw)
    if allow_ping and isinstance(doc, dict) and len(doc) == 1 and doc.get("ping") is True:
        return doc
    keys = {"recording_id", "variant_id", "input_sha256", "duration_ms", "byte_size"}
    if not isinstance(doc, dict) or set(doc) != keys:
        raise ValueError("Invalid job")
    for key in ("recording_id", "variant_id"):
        if not isinstance(doc[key], str) or str(UUID(doc[key])) != doc[key]:
            raise ValueError("Invalid identity")
    if not re.fullmatch("[a-f0-9]{64}", doc["input_sha256"]):
        raise ValueError("Invalid digest")
    if any(type(doc[k]) is not int for k in ("duration_ms", "byte_size")):
        raise ValueError("Invalid size")
    if doc["duration_ms"] < 0 or doc["byte_size"] <= 0:
        raise ValueError("Invalid size")
    return doc


def verify_input(job: dict[str, Any]) -> None:
    if AUDIO.stat().st_size != job["byte_size"] or digest(AUDIO) != job["input_sha256"]:
        raise ValueError("Stale audio binding")


def single_window(net: Any) -> None:
    """Preserve the model's window order while limiting each GPU call to one example."""
    np = importlib.import_module("numpy")
    encode, clap = net.encode, net.cl

    def encode_one(x: Any, layers: Any) -> Any:
        return np.concatenate([encode(x[i : i + 1], layers) for i in range(len(x))])

    def clap_one(**kwargs: Any) -> SimpleNamespace:
        count = len(kwargs["input_features"])
        values = [
            clap(**{k: v[i : i + 1] for k, v in kwargs.items()}).audio_embeds for i in range(count)
        ]
        return SimpleNamespace(audio_embeds=net.torch.cat(values))

    net.encode = encode_one
    net.cl = clap_one


def decode(duration_ms: int) -> Generator[bytes]:
    """Decode continuously, coalescing any tail shorter than the minimum ten seconds."""
    # A missing catalogue duration is encoded as zero. Never truncate the stream to it.
    seconds = 900
    if duration_ms:
        seconds = min(900, max(20, round(duration_ms / 1000 / math.ceil(duration_ms / 900000))))
    length = seconds * SECOND
    command = [
        str(FFMPEG),
        "-nostdin",
        "-v",
        "error",
        "-xerror",
        "-err_detect",
        "explode",
        "-threads",
        "1",
        "-filter_threads",
        "1",
        "-protocol_whitelist",
        "file,pipe",
        "-i",
        str(AUDIO),
        "-map",
        "0:a:0",
        "-vn",
        "-ar",
        str(RATE),
        "-ac",
        "1",
        "-f",
        "f32le",
        "pipe:1",
    ]
    with subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL) as process:
        if process.stdout is None:
            raise RuntimeError("Missing decoder pipe")
        try:
            carry = b""
            while True:
                block = carry + process.stdout.read(length + 10 * SECOND - len(carry))
                if len(block) < length + 10 * SECOND:
                    if process.wait(timeout=25):
                        raise RuntimeError("Decoder failure")
                    if block:
                        yield block
                    break
                carry = block[length:]
                yield block[:length]
        finally:
            if process.poll() is None:
                process.kill()


def combine(engine: Any, parts: list[tuple[int, dict[str, Any]]], sha: str) -> dict[str, Any]:
    """Duration-weighted probabilities, unchanged cutoffs and majority confirmation."""
    model, _, gate, _ = engine
    total = sum(n for n, _ in parts)
    first = parts[0][1]
    result: dict[str, Any] = dict(
        model=first["model"],
        manifest_sha256=first["manifest_sha256"],
        input_sha256=sha,
        profiles={},
        analysis_mode="segmented",
        segment_count=len(parts),
        sample_rate=RATE,
        total_samples=total,
        aggregation="duration_weighted_scores_v1",
    )
    for name in ("priority", "guard4"):
        thresholds = first["profiles"][name]["thresholds"]
        if any(p["profiles"][name]["thresholds"] != thresholds for _, p in parts):
            raise ValueError("Mixed cutoffs")
        scores = {
            a: math.fsum(n * p["profiles"][name]["scores"][a] for n, p in parts) / total
            for a in model.axes
        }
        tags = [a for a in model.axes if scores[a] >= thresholds[a]]
        waves = [
            w
            for w, terms in zip(model.names, model.terms, strict=True)
            if all(model.axes[i] in tags for i in terms)
        ]
        result["profiles"][name] = dict(
            thresholds=thresholds, scores=scores, tags=tags, waves=waves
        )
    np = importlib.import_module("numpy")
    keep = np.array(
        [
            w in result["profiles"]["priority"]["waves"]
            and 2 * sum(n for n, p in parts if w in p["confirmed"]["waves"]) > total
            for w in gate.TARGET
        ],
        dtype=bool,
    )
    result["confirmed"] = gate.apply_result(result, keep)
    return result


def vector_module() -> Any:
    # The optional module and its NumPy dependency are confined to the GPU worker.
    return importlib.import_module(".qa167_vector" if __package__ else "qa167_vector", __package__)


def classify(
    qa: Any,
    engine: Any,
    path: Path,
    sha: str,
    features: list[tuple[int, dict[str, Any]]] | None,
    samples: int = 1,
) -> dict[str, Any]:
    """Pool the pinned runner's existing feature pass. Never keep raw windows between jobs."""
    result: dict[str, Any]
    if features is None:
        result = qa.classify(engine, path, sha)
        return result
    net = engine[1]
    extract = net.features
    blocks = None

    def capture(source: Path) -> Any:
        nonlocal blocks
        if source != path or blocks is not None:
            raise ValueError("Unexpected QA167 feature pass")
        x, times = extract(source)
        blocks = vector_module().pool_features(x)
        return x, times

    net.features = capture
    try:
        result = qa.classify(engine, path, sha)
    finally:
        net.features = extract
    # A rejected full-track attempt must not contribute to a segmented fallback.
    if blocks is None or result.get("input_sha256") != sha:
        raise ValueError("Missing or mismatched QA167 features")
    features.append((samples, blocks))
    return result


def analyze(
    qa: Any,
    engine: Any,
    sha: str,
    duration: int,
    features: list[tuple[int, dict[str, Any]]] | None = None,
) -> dict[str, Any]:
    if duration <= 1203000:
        try:
            result = classify(qa, engine, AUDIO, sha, features)
        except ValueError as exc:
            if "unsupported audio" not in str(exc):
                raise
        else:
            result["analysis_mode"] = "full"
            return result
    # Long input or inconsistent catalogue duration. Check actual samples, never pad silence.
    np = importlib.import_module("numpy")
    wavfile = importlib.import_module("scipy.io.wavfile")
    parts = []
    cursor = 0
    silent = False
    with tempfile.TemporaryDirectory(dir="/tmp") as tmp, closing(decode(duration)) as blocks:
        path = Path(tmp) / "part.wav"
        for data in blocks:
            samples = np.frombuffer(data, "<f4")
            if len(samples) < 10 * RATE:
                return {"refused": "too_short"}
            if not np.isfinite(samples).all():
                return {"refused": "invalid_audio"}
            peak = np.max(np.abs(samples))
            cursor += len(samples)
            if (duration and cursor > (duration / 1000 + 60) * RATE) or len(samples) > 1203 * RATE:
                raise ValueError("Inconsistent duration")
            if peak == 0:
                silent = True
                continue
            if peak < 0.001:
                return {"refused": "invalid_audio"}
            wavfile.write(path, RATE, samples)
            part = classify(qa, engine, path, digest(path), features, len(samples))
            parts.append((len(samples), part))
    if silent:
        return {"refused": "invalid_audio" if parts else "silent"}
    if not parts:
        return {"refused": "too_short"}
    return combine(engine, parts, sha)


def setup() -> tuple[Any, Any]:
    if digest(INFERENCE) != RUNNER_SHA or digest(FFMPEG) != DECODER_SHA:
        raise ValueError("Unknown QA167 runtime")
    sys.path.insert(0, str(INFERENCE.parent))
    qa = importlib.import_module("inference_batch")
    engine = qa.setup(HOME, HOME / "confirm", "cuda", 2)
    net = engine[1]
    net.ff = FFMPEG
    single_window(net)
    print(json.dumps({"architectures": net.torch.cuda.get_arch_list()}), file=sys.stderr)
    return qa, engine


def run(
    job: dict[str, Any], runtime: tuple[Any, Any] | None = None, profile: Any = None
) -> dict[str, Any]:
    verify_input(job)
    qa, engine = runtime if runtime is not None else setup()
    cuda = engine[1].torch.cuda
    if runtime is not None:
        cuda.reset_peak_memory_stats()
    features: list[tuple[int, dict[str, Any]]] | None = [] if profile is not None else None
    result = analyze(qa, engine, job["input_sha256"], job["duration_ms"], features)
    verify_input(job)
    if "refused" in result:
        if result["refused"] not in ("silent", "invalid_audio", "too_short") or len(result) != 1:
            raise ValueError("Invalid inference refusal")
        result["input_sha256"] = job["input_sha256"]
    elif result["input_sha256"] != job["input_sha256"]:
        raise ValueError("Mismatched inference input")
    elif result.get("analysis_mode") not in ("full", "segmented") or not {
        "model",
        "manifest_sha256",
        "profiles",
        "confirmed",
    }.issubset(result):
        raise ValueError("Incomplete inference result")
    elif features is not None:
        result["qa167_embedding"] = {
            "profile_sha256": profile.sha256,
            "values": vector_module().vectorize(profile, features),
        }
    result.update(recording_id=job["recording_id"], variant_id=job["variant_id"])
    result["gpu_v1"] = dict(
        peak_allocated_mib=math.ceil(cuda.max_memory_allocated() / 2**20),
        peak_reserved_mib=math.ceil(cuda.max_memory_reserved() / 2**20),
    )
    return result


def reply(output: TextIO, result: dict[str, Any]) -> None:
    print(json.dumps(result, separators=(",", ":"), allow_nan=False), file=output, flush=True)


def resident(
    source: BinaryIO, output: TextIO, alarm: Callable[[int], int], profile: Any = None
) -> None:
    """Keep only the verified runtime between jobs. Protocol failures terminate the worker."""
    alarm(JOB_SECONDS)
    try:
        runtime = setup()
        cuda = runtime[1][1].torch.cuda
        reply(output, {"ready": True, "allocated_mib": cuda.memory_allocated() // 2**20})
        while True:
            alarm(IDLE_SECONDS)
            # Allow the LF delimiter plus one overflow byte without buffering an unbounded line.
            raw = source.readline(MAX_REQUEST + 2)
            if not raw:
                return
            job = request(raw.removesuffix(b"\n"), allow_ping=True)
            if "ping" in job:
                reply(output, {"pong": True})
                continue
            alarm(JOB_SECONDS)
            reply(output, run(job, runtime, profile))
    finally:
        alarm(0)


def main() -> None:
    # Preserve the JSON protocol even if a third-party library prints to file descriptor 1.
    with os.fdopen(os.dup(1), "w", encoding="utf-8") as output:
        os.dup2(2, 1)
        parser = argparse.ArgumentParser(allow_abbrev=False)
        parser.add_argument("--resident", action="store_true")
        parser.add_argument("--vector-profile-sha256")
        args = parser.parse_args(sys.argv[1:])
        profile = None
        if args.vector_profile_sha256 is not None:
            profile = vector_module().load_profile(VECTOR_PROFILE)
            if profile.sha256 != args.vector_profile_sha256:
                raise ValueError("Unexpected QA167 vector profile")
        if args.resident:
            if sys.platform != "linux":
                raise RuntimeError("Resident inference requires Linux")
            # Use the kernel default even when native inference code blocks Python callbacks.
            signal.signal(signal.SIGALRM, signal.SIG_DFL)
            resident(sys.stdin.buffer, output, signal.alarm, profile)
        else:
            reply(output, run(request(sys.stdin.buffer.read(MAX_REQUEST + 1)), profile=profile))


if __name__ == "__main__":
    main()

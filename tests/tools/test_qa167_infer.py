"""Offline QA167 protocol and segmentation checks without model or accelerator dependencies."""

import hashlib
import io
import json
from contextlib import nullcontext
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, call
from uuid import UUID

import pytest

from scripts import qa167_infer as runner


def job() -> dict[str, Any]:
    return {
        "recording_id": str(UUID(int=1)),
        "variant_id": str(UUID(int=2)),
        "byte_size": 3,
        "duration_ms": 0,
        "input_sha256": hashlib.sha256(b"abc").hexdigest(),
    }


@pytest.mark.parametrize(
    ("key", "value"),
    [
        ("extra", "file"),
        ("byte_size", True),
        ("byte_size", 0),
        ("duration_ms", -1),
        ("duration_ms", 1.1),
        ("recording_id", "bad"),
        ("variant_id", None),
        ("input_sha256", "G" * 64),
    ],
)
def test_request_validation(key: str, value: object) -> None:
    assert runner.request(json.dumps(job()).encode()) == job()
    with pytest.raises(ValueError):
        runner.request(json.dumps({**job(), key: value}).encode())
    with pytest.raises(ValueError, match="Oversized"):
        runner.request(b" " * 4097)


@pytest.fixture
def cuda() -> MagicMock:
    gpu = MagicMock()
    gpu.get_arch_list.return_value = []
    gpu.memory_allocated.return_value = 5 * 2**20 - 1
    gpu.max_memory_allocated.return_value = 2**20 + 1
    gpu.max_memory_reserved.return_value = 3 * 2**20
    return gpu


@pytest.fixture
def qa(cuda: MagicMock) -> MagicMock:
    net = SimpleNamespace(torch=SimpleNamespace(cuda=cuda))
    module = MagicMock()
    module.setup.return_value = (None, net, None, None)
    return module


@pytest.fixture
def analyze(monkeypatch: pytest.MonkeyPatch, tmp_path: Path, qa: MagicMock) -> MagicMock:
    audio = tmp_path / "input"
    audio.write_bytes(b"abc")
    for name in ("AUDIO", "FFMPEG", "INFERENCE"):
        monkeypatch.setattr(runner, name, audio)
    for name in ("RUNNER_SHA", "DECODER_SHA"):
        monkeypatch.setattr(runner, name, job()["input_sha256"])
    monkeypatch.setattr(runner, "sys", SimpleNamespace(path=[], stderr=io.StringIO()))
    monkeypatch.setattr(runner, "importlib", SimpleNamespace(import_module=lambda _: qa))
    monkeypatch.setattr(runner, "single_window", MagicMock())
    fake = MagicMock()
    monkeypatch.setattr(runner, "analyze", fake)
    return fake


@pytest.mark.parametrize("reason", ["silent", "invalid_audio", "too_short"])
def test_refusal_is_bound_to_the_same_audio(analyze: MagicMock, reason: str) -> None:
    analyze.return_value = {"refused": reason}
    result = runner.run(job())
    assert result == {
        **{k: job()[k] for k in ("input_sha256", "variant_id", "recording_id")},
        "refused": reason,
        "gpu_v1": {"peak_allocated_mib": 2, "peak_reserved_mib": 3},
    }


def test_changed_source_before_and_after_inference(analyze: MagicMock) -> None:
    def change_file(*_: object) -> dict[str, str]:
        runner.AUDIO.write_bytes(b"abd")
        return {"refused": "silent"}

    analyze.side_effect = change_file
    with pytest.raises(ValueError, match="Stale audio binding"):
        runner.run(job())
    with pytest.raises(ValueError, match="Stale audio binding"):
        runner.run(job())
    analyze.assert_called_once()


def test_mismatched_output_fails(analyze: MagicMock) -> None:
    analyze.return_value = {"input_sha256": "0" * 64}
    with pytest.raises(ValueError, match="Mismatched"):
        runner.run(job())


def part(score: float, confirmed: bool) -> dict[str, Any]:
    profile = {"thresholds": {"a": 0.5}, "scores": {"a": score}}
    return {
        "model": "test",
        "manifest_sha256": "0" * 64,
        "profiles": {"priority": profile, "guard4": profile},
        "confirmed": {"waves": ["w"] if confirmed else []},
    }


def line(doc: dict[str, Any]) -> bytes:
    return json.dumps(doc).encode() + b"\n"


@pytest.mark.parametrize("resident", [False, True])
def test_cli_protocol(
    monkeypatch: pytest.MonkeyPatch, analyze: MagicMock, cuda: MagicMock, resident: bool
) -> None:
    # Keep real process descriptors and timers untouched, including on Linux.
    output = io.StringIO()
    files = MagicMock()
    files.fdopen.return_value.__enter__.return_value = output
    signals = MagicMock()
    cli = SimpleNamespace(
        argv=["qa167_infer.py", "--resident"] if resident else ["qa167_infer.py"],
        platform="linux",
        path=[],
        stderr=io.StringIO(),
        stdin=SimpleNamespace(buffer=io.BytesIO(line({"ping": True}) if resident else line(job()))),
    )
    monkeypatch.setattr(runner, "os", files)
    monkeypatch.setattr(runner, "signal", signals)
    monkeypatch.setattr(runner, "sys", cli)
    analyze.return_value = {"refused": "too_short"}
    runner.main()
    files.dup.assert_called_once_with(1)
    files.dup2.assert_called_once_with(2, 1)
    assert json.loads(cli.stderr.getvalue()) == {"architectures": []}
    if resident:
        signals.signal.assert_called_once_with(signals.SIGALRM, signals.SIG_DFL)
        signals.alarm.assert_called_with(0)
        assert output.getvalue() == '{"ready":true,"allocated_mib":4}\n{"pong":true}\n'
        analyze.assert_not_called()
    else:
        signals.signal.assert_not_called()
        signals.alarm.assert_not_called()
        assert json.loads(output.getvalue())["refused"] == "too_short"
        analyze.assert_called_once()
    cuda.reset_peak_memory_stats.assert_not_called()


def test_resident_reuses_model_but_reopens_input(
    analyze: MagicMock, cuda: MagicMock, qa: MagicMock
) -> None:
    second = {
        **job(),
        "recording_id": str(UUID(int=3)),
        "variant_id": str(UUID(int=4)),
        "byte_size": 4,
        "input_sha256": hashlib.sha256(b"next").hexdigest(),
    }
    score = {**part(0.75, True), "analysis_mode": "full", "input_sha256": job()["input_sha256"]}
    analyze.side_effect = [score.copy(), {"refused": "silent"}]
    stream = io.StringIO()
    output = MagicMock(wraps=stream)
    source = MagicMock()
    alarm = MagicMock()

    def host(limit: int) -> bytes:
        assert limit == 4098
        assert output.flush.call_count == source.readline.call_count
        match source.readline.call_count:
            case 1:
                assert json.loads(stream.getvalue()) == {"ready": True, "allocated_mib": 4}
                return line(job())
            case 2:
                runner.AUDIO.unlink()
                return line({"ping": True})
            case 3:
                runner.AUDIO.write_bytes(b"next")
                return line(second)
            case _:
                return b""

    source.readline.side_effect = host
    runner.resident(source, output, alarm)
    qa.setup.assert_called_once_with(runner.HOME, runner.HOME / "confirm", "cuda", 2)
    engine = qa.setup.return_value
    assert isinstance(runner.single_window, MagicMock)
    runner.single_window.assert_called_once_with(engine[1])
    assert analyze.call_args_list == [
        call(qa, engine, task["input_sha256"], 0, None) for task in (job(), second)
    ]
    assert cuda.reset_peak_memory_stats.call_count == 2
    assert cuda.memory_allocated.call_count == 1
    _, first, pong, last = map(json.loads, stream.getvalue().splitlines())
    assert first == {
        **score,
        "recording_id": job()["recording_id"],
        "variant_id": job()["variant_id"],
        "gpu_v1": {"peak_allocated_mib": 2, "peak_reserved_mib": 3},
    }
    assert pong == {"pong": True}
    assert last == {
        **{k: second[k] for k in ("input_sha256", "variant_id", "recording_id")},
        "refused": "silent",
        "gpu_v1": first["gpu_v1"],
    }
    assert alarm.call_args_list == [call(t) for t in (930, 180, 930, 180, 180, 930, 180, 0)]


@pytest.mark.parametrize("mode", ["full", "segmented", "fallback"])
def test_vectors_share_the_verified_pass_and_use_actual_samples(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, qa: MagicMock, mode: str
) -> None:
    audio = tmp_path / "input"
    audio.write_bytes(b"abc")
    monkeypatch.setattr(runner, "AUDIO", audio)
    monkeypatch.setattr(runner, "RATE", 1)
    blocks = [b"a" * 11, b"b" * 19]
    monkeypatch.setattr(runner, "decode", lambda _: (data for data in blocks))
    temporary = SimpleNamespace(TemporaryDirectory=lambda **_: nullcontext(tmp_path))
    monkeypatch.setattr(runner, "tempfile", temporary)
    np = MagicMock()
    np.frombuffer.side_effect = lambda data, _: data
    np.max.return_value = 1.0
    np.array.side_effect = lambda values, dtype: values
    wav = SimpleNamespace(write=lambda path, rate, samples: path.write_bytes(samples))
    modules = {"numpy": np, "scipy.io.wavfile": wav}
    monkeypatch.setattr(runner, "importlib", SimpleNamespace(import_module=modules.__getitem__))
    vector = MagicMock()
    vector.pool_features.side_effect = lambda x: {"block": len(x["private"])}
    vector.vectorize.return_value = [0.6, 0.8]
    monkeypatch.setattr(runner, "vector_module", lambda: vector)
    profile = SimpleNamespace(sha256="f" * 64)
    net = qa.setup.return_value[1]
    extract = MagicMock(side_effect=lambda path: ({"private": path.read_bytes()}, 1))
    net.features = extract
    model = SimpleNamespace(axes=["a"], names=["w"], terms=[[0]])
    gate = SimpleNamespace(TARGET=["w"], apply_result=lambda _doc, keep: keep)
    engine = (model, net, gate, None)

    def classify(worker: Any, source: Path, digest: str) -> dict[str, Any]:
        x, t = worker[1].features(source)
        assert x["private"] == source.read_bytes() and t == 1
        if source == audio and mode == "fallback":
            raise ValueError("unsupported audio")
        return {**part(0.7, True), "input_sha256": digest}

    qa.classify.side_effect = classify
    task = dict(job(), duration_ms=1_300_000 if mode == "segmented" else 0)
    result = runner.run(task, (qa, engine), profile)
    assert result["analysis_mode"] == ("full" if mode == "full" else "segmented")
    assert result["qa167_embedding"] == {"profile_sha256": "f" * 64, "values": [0.6, 0.8]}
    assert "private" not in json.dumps(result)
    expected = [(1, {"block": 3})] if mode == "full" else [(n, {"block": n}) for n in (11, 19)]
    vector.vectorize.assert_called_once_with(profile, expected)
    assert extract.call_count == qa.classify.call_count == len(expected) + (mode == "fallback")
    assert net.features is extract
    # No stale features even if the next invocation skips extraction.
    qa.classify.side_effect = lambda *_: result
    with pytest.raises(ValueError, match="Missing or mismatched"):
        runner.run(job(), (qa, engine), profile)
    assert net.features is extract


def test_vector_profile_mismatch_stops_before_ready(
    monkeypatch: pytest.MonkeyPatch, analyze: MagicMock, qa: MagicMock
) -> None:
    files = MagicMock()
    monkeypatch.setattr(runner, "os", files)
    argv = ["worker", "--resident", "--vector-profile-sha256", "d" * 64]
    monkeypatch.setattr(runner, "sys", SimpleNamespace(argv=argv))
    module = MagicMock()
    module.load_profile.return_value.sha256 = "a" * 64
    monkeypatch.setattr(runner, "vector_module", lambda: module)
    with pytest.raises(ValueError, match="vector profile"):
        runner.main()
    module.load_profile.assert_called_once_with(runner.VECTOR_PROFILE)
    qa.setup.assert_not_called()
    analyze.assert_not_called()


def test_real_profile_reuses_windows_and_matches_offline(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, qa: MagicMock
) -> None:
    np = pytest.importorskip("numpy")
    module = runner.vector_module()
    audio = tmp_path / "input"
    audio.write_bytes(b"abc")
    monkeypatch.setattr(runner, "AUDIO", audio)
    path = tmp_path / "profile.npz"
    dim = sum(module.SIZES.values())
    weights = np.ones(len(module.SIZES), dtype=np.float32)
    np.savez(
        path,
        model=module.MODEL,
        format=module.FORMAT,
        center=np.zeros(dim, dtype=np.float32),
        scale=np.ones(dim, dtype=np.float32),
        weights=weights / weights.sum(),
    )
    profile = module.load_profile(path)
    shapes = {"mu": (5, 4, 2048), "cl": (2, 512), "T": (146,), "R": (177,), "full": (320,)}
    rng = np.random.default_rng(42)
    raw = {name: rng.standard_normal(shape, dtype=np.float32) for name, shape in shapes.items()}
    cached = tmp_path / "cached.npz"
    np.savez(cached, **raw)
    offline = module.source_parts(cached, {"features_sha256": runner.digest(cached)})
    engine = qa.setup.return_value
    extract = MagicMock(return_value=(raw, 1))
    engine[1].features = extract

    def classify(worker: Any, source: Path, digest: str) -> dict[str, Any]:
        worker[1].features(source)
        return {**part(0.7, True), "input_sha256": digest}

    qa.classify.side_effect = classify
    result = runner.run(job(), (qa, engine), profile)
    extract.assert_called_once_with(audio)
    assert profile.dimension == 9347
    assert result.pop("qa167_embedding") == {
        "profile_sha256": runner.digest(path),
        "values": module.vectorize(profile, offline),
    }
    assert result == runner.run(job(), (qa, engine))
    assert extract.call_count == 2


@pytest.mark.parametrize(
    "raw",
    [b"\n", b" " * 4097, line({"ping": 1}), line({"ping": True, "extra": 0}), b"{}\n"],
)
def test_resident_invalid_request_is_fatal(analyze: MagicMock, raw: bytes) -> None:
    with pytest.raises(ValueError):
        runner.request(line({"ping": True}))
    output = io.StringIO()
    alarm = MagicMock()
    with pytest.raises(ValueError):
        runner.resident(io.BytesIO(raw + line(job())), output, alarm)
    analyze.assert_not_called()
    assert json.loads(output.getvalue())["ready"]
    alarm.assert_called_with(0)


def test_resident_rejects_runtime_before_ready(
    analyze: MagicMock, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(runner, "DECODER_SHA", "0" * 64)
    output = io.StringIO()
    alarm = MagicMock()
    with pytest.raises(ValueError, match="Unknown QA167 runtime"):
        runner.resident(io.BytesIO(), output, alarm)
    assert output.getvalue() == ""
    alarm.assert_called_with(0)
    analyze.assert_not_called()


@pytest.mark.parametrize(
    "bad",
    [
        {"input_sha256": "0" * 64},
        {"input_sha256": job()["input_sha256"]},
        {"refused": "unknown"},
        {
            **part(float("nan"), True),
            "analysis_mode": "full",
            "input_sha256": job()["input_sha256"],
        },
    ],
)
def test_resident_invalid_result_is_fatal(analyze: MagicMock, bad: dict[str, Any]) -> None:
    output = io.StringIO()
    analyze.return_value = bad
    with pytest.raises(ValueError):
        runner.resident(io.BytesIO(line(job()) * 2), output, MagicMock())
    analyze.assert_called_once()
    assert json.loads(output.getvalue())["ready"]


@pytest.mark.parametrize(
    ("duration_ms", "size", "lengths"),
    [
        (0, 909, [909]),
        (0, 910, [900, 10]),
        (0, 1809, [900, 909]),
        (1204000, 1204, [602, 602]),
        (2700000, 2700, [900, 900, 900]),
        (3600000, 3601, [900, 900, 900, 901]),
    ],
)
def test_continuous_decode(
    monkeypatch: pytest.MonkeyPatch, duration_ms: int, size: int, lengths: list[int]
) -> None:
    # Scale the decoder to one byte per second so boundary errors are visible without large buffers.
    monkeypatch.setattr(runner, "SECOND", 1)
    stream = bytes(i % 251 for i in range(size))
    process = MagicMock()
    process.__enter__.return_value = process
    process.stdout = io.BytesIO(stream)
    process.wait.return_value = 0
    decoder = SimpleNamespace(PIPE=-1, DEVNULL=-3, Popen=lambda *args, **kwargs: process)
    monkeypatch.setattr(runner, "subprocess", decoder)
    chunks = list(runner.decode(duration_ms))
    assert list(map(len, chunks)) == lengths
    assert b"".join(chunks) == stream
    # A non-zero exit at EOF must invalidate even an otherwise complete stream.
    process.stdout.seek(0)
    process.wait.return_value = 1
    with pytest.raises(RuntimeError, match="Decoder failure"):
        list(runner.decode(duration_ms))


@pytest.mark.parametrize(
    ("weight", "mean", "eligible", "confirmed"),
    [(1, 0.25, False, False), (2, 0.5, True, False), (3, 0.75, True, True)],
)
def test_weighted_threshold_and_strict_confirmation(
    monkeypatch: pytest.MonkeyPatch, weight: int, mean: float, eligible: bool, confirmed: bool
) -> None:
    np = SimpleNamespace(array=lambda values, dtype: values)
    monkeypatch.setattr(runner, "importlib", SimpleNamespace(import_module=lambda _: np))
    model = SimpleNamespace(axes=["a"], names=["w"], terms=[[0]])
    gate = SimpleNamespace(TARGET=["w"], apply_result=lambda _doc, keep: keep)
    parts = [(weight, part(1.0, True)), (4 - weight, part(0.0, False))]
    doc = runner.combine((model, None, gate, None), parts, job()["input_sha256"])
    for profile in doc["profiles"].values():
        assert profile["scores"] == {"a": mean}
        assert profile["tags"] == (["a"] if eligible else [])
        assert profile["waves"] == (["w"] if eligible else [])
    assert doc["confirmed"] == [confirmed]
    assert doc["analysis_mode"] == "segmented" and doc["total_samples"] == 4
    parts[1][1]["profiles"]["priority"]["thresholds"] = {"a": 0.25}
    with pytest.raises(ValueError, match="Mixed cutoffs"):
        runner.combine((model, None, gate, None), parts, job()["input_sha256"])

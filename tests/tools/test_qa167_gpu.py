"""GPU checks use synthetic command output only, including on hosts with an NVIDIA card."""

import json
import subprocess
import threading
from unittest.mock import patch

import pytest

from scripts.qa167_gpu import GpuMonitor, GpuSample, read_gpu

_ROW = b"2, 4096, 641, 3435, 0, [N/A]\r\n"
_RUN = "scripts.qa167_gpu.subprocess.run"


def _result(row: bytes, code: int = 0) -> subprocess.CompletedProcess[bytes]:
    return subprocess.CompletedProcess(["nvidia-smi"], code, row)


def test_one_physical_card_and_remaining_time() -> None:
    with (
        patch(_RUN, return_value=_result(_ROW)) as run,
        patch("scripts.qa167_gpu.time.monotonic", return_value=123.25),
    ):
        assert read_gpu(2, deadline=123.5) == GpuSample(4096, 641, 3435, 0, None)
        assert read_gpu(2, deadline=123.25) is None
        with pytest.raises(ValueError):
            read_gpu(-1)
    run.assert_called_once()
    assert run.call_args.args[0] == [
        "nvidia-smi",
        "--id=2",
        "--query-gpu=index,memory.total,memory.used,memory.free,utilization.gpu,power.draw",
        "--format=csv,noheader,nounits",
    ]
    assert run.call_args.kwargs["timeout"] == 0.25
    assert run.call_args.kwargs["stderr"] == subprocess.DEVNULL


@pytest.mark.parametrize(
    "row",
    [
        b"",
        b"warning",
        _ROW + _ROW,
        _ROW.replace(b"2,", b"1,"),
        b"2, N/A, -1, N/A, 101, nan",
        b"2, 0, 0, 0, 0, 5" + b" " * 512,
    ],
)
def test_bad_rows_do_not_supply_preflight_memory(row: bytes) -> None:
    with patch(_RUN, return_value=_result(row)):
        assert read_gpu(2) is None


def test_partial_memory_must_not_be_reconstructed_from_other_counters() -> None:
    with patch(_RUN, return_value=_result(b"2, 4096, 257, N/A, 45, 37.25")):
        assert read_gpu(2) == GpuSample(4096, 257, None, 45, 37.25)


def test_missing_tool_and_timeouts_are_quiet_and_do_not_poll_forever() -> None:
    errors = [
        FileNotFoundError("sensitive"),
        subprocess.TimeoutExpired("sensitive", 1),
        _result(b"sensitive", code=9),
    ]
    with patch(_RUN, side_effect=errors) as run:
        for _ in range(3):
            with GpuMonitor(2) as monitor:
                pass
            summary = monitor.summary()
            assert summary["samples"] == 0
            assert summary["failed_reads"] == 1
            assert summary["peak_used_mib"] is None
            assert summary["peak_power_w"] is None
            assert "sensitive" not in json.dumps(summary, allow_nan=False)
    assert run.call_count == 3


def test_track_peaks_survive_a_gap_and_worker_error_without_leaking_a_thread() -> None:
    done = threading.Event()
    sampler: list[threading.Thread] = []
    sequence = iter(
        [
            _result(_ROW),
            _result(b"timeout", 1),
            _result(b"2,4096,2048,2000,97,51.25"),
            _result(b"2,4096,500,3500,20,20"),
        ]
    )

    def sample(*args: object, **kwargs: object) -> subprocess.CompletedProcess[bytes]:
        response = next(sequence, None)
        if response is None:
            sampler.append(threading.current_thread())
            done.set()
            return _result(_ROW)
        return response

    with (
        patch(_RUN, side_effect=sample),
        pytest.raises(RuntimeError, match="track error"),
        GpuMonitor(2, interval=0.1) as monitor,
    ):
        assert done.wait(timeout=5)
        raise RuntimeError("track error")
    assert not sampler[0].is_alive()
    summary = monitor.summary()
    assert summary["failed_reads"] == 1
    assert summary["total_mib"] == 4096
    assert summary["baseline_used_mib"] == 641
    assert summary["baseline_free_mib"] == 3435
    assert summary["min_free_mib"] == 2000
    assert summary["peak_free_mib"] == 3500
    assert summary["peak_used_mib"] == 2048
    assert summary["peak_utilization_pct"] == 97
    assert summary["peak_power_w"] == 51.25
    elapsed = summary["duration_s"]
    assert elapsed is not None and elapsed > 0
    assert "index" not in json.dumps(summary, allow_nan=False)


def test_expired_deadline_never_spawns_a_process() -> None:
    with patch(_RUN) as run, GpuMonitor(deadline=0) as monitor:
        pass
    run.assert_not_called()
    assert monitor.summary()["baseline_free_mib"] is None
    with pytest.raises(ValueError):
        GpuMonitor(interval=0)

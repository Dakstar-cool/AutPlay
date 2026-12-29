"""Bounded, device-wide QA167 telemetry. Deadlines are absolute monotonic seconds."""

import math
import subprocess
import threading
import time
from dataclasses import dataclass
from types import TracebackType
from typing import Self

_QUERY = "index,memory.total,memory.used,memory.free,utilization.gpu,power.draw"
_TIMEOUT = 1.0


@dataclass(frozen=True, slots=True)
class GpuSample:
    total_mib: int | None
    used_mib: int | None
    free_mib: int | None
    utilization_pct: int | None
    power_w: float | None


def _integer(raw: bytes) -> int | None:
    return int(raw) if raw.isdigit() and len(raw) <= 9 else None


def read_gpu(index: int = 0, *, deadline: float | None = None) -> GpuSample | None:
    """Read one physical nvidia-smi index. Missing metrics stay unknown, including free VRAM."""
    if not isinstance(index, int) or isinstance(index, bool) or index < 0:
        raise ValueError("Invalid GPU index")
    timeout = _TIMEOUT if deadline is None else min(deadline - time.monotonic(), _TIMEOUT)
    if not timeout > 0:
        return None
    try:
        result = subprocess.run(
            [
                "nvidia-smi",
                f"--id={index}",
                f"--query-gpu={_QUERY}",
                "--format=csv,noheader,nounits",
            ],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=timeout,
            check=False,
        )
    except OSError, subprocess.SubprocessError:
        return None
    if result.returncode or len(result.stdout) > 512:
        return None
    rows = result.stdout.splitlines()
    if len(rows) != 1:
        return None
    values = [part.strip() for part in rows[0].split(b",")]
    if len(values) != 6 or _integer(values[0]) != index:
        return None
    total, used, free, utilization = map(_integer, values[1:5])
    if utilization is not None and utilization > 100:
        utilization = None
    try:
        watts = float(values[5])
        power = watts if math.isfinite(watts) and watts >= 0 else None
    except ValueError:
        power = None
    if all(value is None for value in (total, used, free, utilization, power)):
        return None
    return GpuSample(total, used, free, utilization, power)


class GpuMonitor:
    """One track, one sampler, constant space. Log summary() after leaving the context."""

    def __init__(
        self, index: int = 0, *, deadline: float | None = None, interval: float = 0.5
    ) -> None:
        if not math.isfinite(interval) or interval < 0.1:
            raise ValueError("Invalid GPU sampling interval")
        self._index = index
        self._deadline = deadline
        self._interval = interval
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None
        self._started: float | None = None
        self._duration: float | None = None
        self._samples = 0
        self._failed = 0
        self._metrics: dict[str, int | float | None] = dict.fromkeys(
            (
                "total_mib",
                "baseline_used_mib",
                "baseline_free_mib",
                "peak_used_mib",
                "min_free_mib",
                "peak_free_mib",
                "peak_utilization_pct",
                "peak_power_w",
            )
        )

    def _sample(self) -> bool:
        sample = read_gpu(self._index, deadline=self._deadline)
        if self._stop.is_set():
            return False
        if sample is None:
            self._failed += 1
            return False
        if not self._samples:
            self._metrics.update(
                total_mib=sample.total_mib,
                baseline_used_mib=sample.used_mib,
                baseline_free_mib=sample.free_mib,
            )
        self._samples += 1
        for key, value in (
            ("peak_used_mib", sample.used_mib),
            ("min_free_mib", sample.free_mib),
            ("peak_free_mib", sample.free_mib),
            ("peak_utilization_pct", sample.utilization_pct),
            ("peak_power_w", sample.power_w),
        ):
            previous = self._metrics.get(key)
            if value is not None:
                compare = min if key == "min_free_mib" else max
                self._metrics[key] = value if previous is None else compare(previous, value)
        return True

    def _poll(self) -> None:
        delay = self._interval
        while not self._stop.wait(delay):
            now = time.monotonic()
            if self._deadline is not None and now >= self._deadline:
                break
            self._sample()
            delay = max(0.0, self._interval - (time.monotonic() - now))

    def __enter__(self) -> Self:
        if self._started is not None:
            raise RuntimeError("Use a new GPU monitor for each track")
        if self._sample():
            thread = threading.Thread(target=self._poll, name="qa167-gpu", daemon=True)
            try:
                thread.start()
            except RuntimeError:
                self._failed += 1
            else:
                self._thread = thread
        self._started = time.monotonic()
        return self

    def __exit__(
        self,
        exc_type: type[BaseException] | None,
        exc: BaseException | None,
        tb: TracebackType | None,
    ) -> None:
        assert self._started is not None
        self._duration = time.monotonic() - self._started
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=_TIMEOUT + 0.1)

    def summary(self) -> dict[str, int | float | None]:
        """Only aggregate numeric fields, never command output, device IDs or track IDs."""
        return {
            "duration_s": self._duration,
            "samples": self._samples,
            "failed_reads": self._failed,
            **self._metrics,
        }

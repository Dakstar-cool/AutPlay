"""Measure playback boundaries on accepted audio without rewriting it."""

from pathlib import Path
from statistics import median

from autplay.domain.vault import MediaValidationError
from autplay.ports.track_metadata import PlaybackWindow
from autplay.ports.vault import ExecutableRunner

MIN_QUIET_SECONDS = 2.0
QUIET_DB = -54
EDGE_PAD = 0.12


def _cut_length(quiet: float, peaks: list[tuple[float, float]]) -> float:
    """Measure from the outside in, treating a sustained rise above the edge floor as music."""
    if quiet < MIN_QUIET_SECONDS:
        return 0.0
    floor = [db for t, db in peaks if t < 0.25]
    if not floor:
        return 0.0
    baseline = median(floor)
    rise_db = min(5.0, max(1.5, (QUIET_DB - baseline) / 2))
    rising_level = max(-90.0, baseline + rise_db)
    rise = None
    for t, db in peaks:
        if t >= quiet:
            break
        if db < rising_level:
            rise = None
        elif rise is None:
            rise = t
        elif t - rise >= 0.10:
            quiet = rise
            break
    return quiet - EDGE_PAD if quiet >= MIN_QUIET_SECONDS else 0.0


def _edges(
    runner: ExecutableRunner, path: Path, sample_rate: int, offset_ms: int, span_ms: int
) -> tuple[float, float]:
    # Use short decoded windows even on hour-long files. A fully silent window
    # supplies no safe transition point. Only a window touching EOF can set the tail.
    frame_samples = max(1, round(sample_rate * 0.02))
    args = [
        "ffmpeg",
        "-nostdin",
        "-hide_banner",
        "-loglevel",
        "error",
        "-protocol_whitelist",
        "file,pipe",
        "-threads",
        "1",
        *(["-ss", str(offset_ms / 1000)] if offset_ms else []),
        "-i",
        str(path),
        "-map",
        "0:a:0",
        "-filter_threads",
        "1",
        "-af",
        f"atrim=duration={span_ms / 1000},asetpts=N/SR/TB,asetnsamples=n={frame_samples}:p=0,"
        f"silencedetect=n={QUIET_DB}dB:d={MIN_QUIET_SECONDS},"
        "astats=metadata=1:reset=1:measure_perchannel=none:measure_overall=Peak_level,"
        "ametadata=mode=print:file=-",
        "-progress",
        "pipe:2",
        "-f",
        "null",
        "-",
    ]
    scan = runner.run(args, timeout_seconds=15, max_output_bytes=768 * 1024)
    if scan.returncode:
        return 0.0, 0.0
    start, head = None, 0.0
    peaks: list[tuple[float, float]] = []
    frame_time = 0.0
    for line in scan.stdout.decode("ascii").splitlines():
        if line.startswith("frame:"):
            frame_time = float(line.split("pts_time:", 1)[1])
            continue
        key, _, value = line.partition("=")
        if key == "lavfi.astats.Overall.Peak_level":
            peaks.append((frame_time, float(value)))
        if key == "lavfi.silence_start":
            start = float(value)
        if key == "lavfi.silence_end":
            # A decoder's first shortened packet can place the start one sample before zero.
            if start is not None and start <= 0:
                head = float(value)
            start = None
    # The EOF notification goes to the filter log, never to an audio frame's metadata.
    times = [
        int(line[12:])
        for line in scan.stderr.decode("ascii", "replace").splitlines()
        if line.startswith("out_time_us=") and line[12:].isdigit()
    ]
    if not times:
        return 0.0, 0.0
    duration = times[-1] / 1_000_000
    if abs(duration * 1000 - span_ms) > 150:
        return 0.0, 0.0
    if start is not None and start <= 0:
        return 0.0, 0.0  # An entirely quiet file has no boundary with audible content.
    head = _cut_length(head, peaks)
    tail_cut = 0.0
    if start is not None and duration - start >= MIN_QUIET_SECONDS:
        end = duration
        reverse_peaks = []
        for t, db in reversed(peaks):
            if t < start:
                break
            reverse_peaks.append((duration - end, db))
            end = t
        tail_cut = _cut_length(duration - start, reverse_peaks)
    return head, tail_cut


def playback_window(
    runner: ExecutableRunner, path: Path, duration_ms: int, sample_rate: object
) -> PlaybackWindow | None:
    """Fail open to full playback if either boundary cannot be verified."""
    if not 2000 < duration_ms <= 3_600_000 or not isinstance(sample_rate, str | int):
        return None
    try:
        rate = int(sample_rate)
        if not 8000 <= rate <= 384000:
            return None
        if duration_ms <= 60_000:
            head, tail = _edges(runner, path, rate, 0, duration_ms)
        else:
            head, _ = _edges(runner, path, rate, 0, 30_000)
            _, tail = _edges(runner, path, rate, duration_ms - 30_000, 30_000)
        if not head and not tail:
            return None
        return PlaybackWindow(round(head * 1000), duration_ms - round(tail * 1000), duration_ms)
    except MediaValidationError, OSError, ValueError, IndexError, OverflowError:
        return None

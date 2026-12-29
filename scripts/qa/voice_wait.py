"""Summarize anonymous negative-control waits and paired charge counters offline."""

import argparse
import json
from collections import Counter, defaultdict
from pathlib import Path
from statistics import median

SCENES = ("quiet", "instrumental", "vocals")
STOPS = (
    "timeout",
    "button",
    "player",
    "background",
    "screen",
    "route",
    "permission",
    "voice_off",
    "profile",
    "call",
    "error",
    "wake",
)


def _fields(row, names):
    if not isinstance(row, dict) or set(row) != set(names.split()):
        raise ValueError("unexpected or missing fields")


def _number(value, minimum=0):
    if type(value) is not int or not minimum <= value <= 2**31 - 1:
        raise ValueError("invalid counter or timestamp")
    return value


def _group(row):
    if row["scene"] not in SCENES:
        raise ValueError("invalid scene")
    return _number(row["limit_ms"], 1), row["scene"]


def _wait(row, counts, delays, stops):
    reason = row["reason"]
    if reason not in STOPS:
        raise ValueError("unknown stop reason")
    limit = row["limit_ms"]
    end = _number(row["stop_ms"], 1)
    if reason == "timeout" and end != limit:
        raise ValueError("timeout needs the planned deadline")
    stops[reason] += 1
    counts["waits"] += 1
    stopped = min(limit, end)
    counts["exposure_ms"] += stopped
    # No person addresses the player during these trials, even with vocals.
    counts["false_wakes"] += int(reason == "wake" and end < limit)
    counts["late_wakes"] += int(reason == "wake" and end >= limit)
    counts["late_wakes"] += _number(row["wakes_after_stop"])
    counts["unexpected_restarts"] += _number(row["unexpected_restarts"])
    if row["released_ms"] is None:
        counts["release_unverified"] += 1
    else:
        # A late decoder result may arrive after the deadline already released the mic.
        released = _number(row["released_ms"], stopped)
        delays.append(released - stopped)


def _discharge(period):
    _fields(period, "start_uah end_uah charging")
    if type(period["charging"]) is not bool:
        raise ValueError("charging must be boolean")
    if period["charging"] or None in (period["start_uah"], period["end_uah"]):
        return None
    used = _number(period["start_uah"], 1) - _number(period["end_uah"], 1)
    return used if used > 0 else None


def summarize(data):
    _fields(data, "source waits battery_pairs")
    if data["source"] not in ("fixture", "observations"):
        raise ValueError("unknown source")
    if not isinstance(data["waits"], list) or not isinstance(data["battery_pairs"], list):
        raise ValueError("expected lists")
    if data["source"] == "fixture" and data["battery_pairs"]:
        raise ValueError("fixtures cannot report battery measurements")
    counts = defaultdict(Counter)
    delays = defaultdict(list)
    stops = defaultdict(Counter)
    differences = defaultdict(list)
    for row in data["waits"]:
        _fields(
            row, "limit_ms scene reason stop_ms released_ms wakes_after_stop unexpected_restarts"
        )
        key = _group(row)
        _wait(row, counts[key], delays[key], stops[key])
    for row in data["battery_pairs"]:
        _fields(row, "limit_ms scene duration_ms baseline voice")
        key = _group(row)
        duration = _number(row["duration_ms"], 1)
        baseline = _discharge(row["baseline"])
        voice = _discharge(row["voice"])
        if baseline is None or voice is None:
            counts[key]["excluded_pairs"] += 1
        else:
            # µAh / 1000 divided by elapsed hours. Keep the sign, including negative deltas.
            counts[key]["usable_pairs"] += 1
            differences[key].append((voice - baseline) * 3600 / duration)
    groups = []
    for key, group in sorted(counts.items()):
        exposure = group["exposure_ms"]
        groups.append(
            {
                "limit_ms": key[0],
                "scene": key[1],
                "waits": group["waits"],
                "stops": dict(stops[key]),
                "exposure_ms": exposure,
                "false_wakes": group["false_wakes"],
                "false_wakes_per_hour": group["false_wakes"] * 3_600_000 / exposure
                if exposure
                else None,
                "late_wakes": group["late_wakes"],
                "unexpected_restarts": group["unexpected_restarts"],
                "release_unverified": group["release_unverified"],
                "max_release_delay_ms": max(delays[key], default=None),
                "usable_pairs": group["usable_pairs"],
                "excluded_pairs": group["excluded_pairs"],
                "median_extra_mah_per_hour": median(differences[key]) if differences[key] else None,
            }
        )
    return {"source": data["source"], "groups": groups}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("input", type=Path)
    args = parser.parse_args()
    try:
        report = summarize(json.loads(args.input.read_text(encoding="utf-8-sig")))
    except OSError:
        parser.error("cannot read Voice QA file")
    except ValueError:
        parser.error("invalid Voice QA data, see docs/development/AUTPLAY_VOICE.md")
    print(json.dumps(report, indent=2, allow_nan=False))


if __name__ == "__main__":
    main()

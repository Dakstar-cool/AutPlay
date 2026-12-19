"""Validate and summarize precomputed mood scores. No model or library writes."""

import argparse
import json
import math
from collections import Counter
from itertools import batched, pairwise
from pathlib import Path

WIDTH_MS = 10_000
BATCH = 32


def windows(duration_ms, hop_ms):
    """Cover [0, duration) exactly up to the final, possibly short, excerpt."""
    if type(duration_ms) is not int or duration_ms <= 0:
        raise ValueError("invalid duration")
    if type(hop_ms) is not int or hop_ms not in (5000, 10000):
        raise ValueError("invalid hop")
    for start in range(0, duration_ms, hop_ms):
        stop = min(start + WIDTH_MS, duration_ms)
        yield start, stop
        if stop == duration_ms:
            break


def batches(duration_ms, hop_ms):
    yield from batched(windows(duration_ms, hop_ms), BATCH, strict=False)


def _identifier(value):
    return isinstance(value, str) and value.isprintable() and value.strip() == value and bool(value)


def _scores(values, labels):
    if not isinstance(values, dict) or values.keys() != labels:
        raise ValueError("incomplete scores")
    if any(type(x) not in (float, int) or not 0 <= x <= 1 for x in values.values()):
        raise ValueError("expected finite scores from zero to one")
    return values


def _segments(rows, duration):
    """Split only at real boundaries. Each millisecond gets one vote."""
    ends = {}
    starts = {}
    for i, row in enumerate(rows):
        starts[row["start_ms"]] = i
        ends.setdefault(row["end_ms"], []).append(i)
    active = set()
    for start, end in pairwise(sorted({*starts, *ends})):
        active.difference_update(ends.get(start, ()))
        if start in starts:
            active.add(starts[start])
        if not active or end > duration:
            raise ValueError("gap")
        yield end - start, tuple(sorted(active))


def _summary(rows, pieces, label, threshold, duration):
    scores = [row["scores"][label] for row in rows]
    peak = max(range(len(rows)), key=scores.__getitem__)
    # Average overlapping scores before computing weighted distribution statistics.
    # A threshold hit is the union of the positive excerpts.
    distribution = []
    positive = 0
    for length, indexes in pieces:
        support = [scores[i] for i in indexes]
        distribution.append((math.fsum(support) / len(support), length))
        if max(support) >= threshold:
            positive += length
    elapsed = 0
    for score, length in sorted(distribution):
        elapsed += length
        if elapsed * 100 >= 95 * duration:
            p95 = score
            break
    return {
        "mean": math.fsum(score * length for score, length in distribution) / duration,
        "max": scores[peak],
        "max_start_ms": rows[peak]["start_ms"],
        "max_end_ms": rows[peak]["end_ms"],
        "p95": p95,
        "above_ms": positive,
        "fraction": positive / duration,
    }


def _track(track, hop, limits, groups):
    fields = {"track_id", "variant_id", "duration_ms", "explicit_genres", "baseline", "windows"}
    if not isinstance(track, dict) or track.keys() != fields:
        raise ValueError("invalid track")
    if not all(_identifier(track[k]) for k in ("track_id", "variant_id")):
        raise ValueError("missing track or audio variant identity")
    genres = track["explicit_genres"]
    if not isinstance(genres, list) or not all(map(_identifier, genres)):
        raise ValueError("invalid genres")
    duration, rows = track["duration_ms"], track["windows"]
    if not isinstance(rows, list) or not rows:
        raise ValueError("missing windows")
    for row, bounds in zip(rows, windows(duration, hop), strict=True):
        if (
            not isinstance(row, dict)
            or row.keys() != {"start_ms", "end_ms", "scores"}
            or any(type(row[key]) is not int for key in ("start_ms", "end_ms"))
            or bounds != (row["start_ms"], row["end_ms"])
        ):
            raise ValueError("unexpected window")
        _scores(row["scores"], limits.keys())
    pieces = list(_segments(rows, duration))
    if sum(length for length, _ in pieces) != duration:
        raise ValueError("incomplete coverage")
    baseline = _scores(track["baseline"], limits.keys())
    classes = {
        label: _summary(rows, pieces, label, threshold, duration)
        for label, threshold in limits.items()
    }
    matches = []
    for group in groups:
        weakest = [min(row["scores"][key] for key in group) for row in rows]
        peak = max(range(len(rows)), key=weakest.__getitem__)
        hit = next(
            (
                row["start_ms"]
                for row in rows
                if all(row["scores"][key] >= limits[key] for key in group)
            ),
            None,
        )
        matches.append(
            {
                "labels": group,
                "max_min": weakest[peak],
                "peak_start_ms": rows[peak]["start_ms"],
                "first_joint_ms": hit,
                "baseline_hit": all(baseline[key] >= limits[key] for key in group),
            }
        )
    return {
        **{key: track[key] for key in ("track_id", "variant_id", "duration_ms", "baseline")},
        "explicit_genres": sorted(set(genres)),
        "window_count": len(rows),
        "classes": classes,
        "combinations": matches,
    }


def evaluate(data):
    keys = {"version", "hop_ms", "thresholds", "combinations", "tracks"}
    if not isinstance(data, dict) or data.keys() != keys or not _identifier(data["version"]):
        raise ValueError("missing model version or invalid input")
    limits, groups = data["thresholds"], data["combinations"]
    if not limits or not isinstance(limits, dict) or not all(map(_identifier, limits)):
        raise ValueError("missing thresholds")
    _scores(limits, limits.keys())
    if not isinstance(groups, list):
        raise ValueError("invalid combinations")
    seen = set()
    for group in groups:
        if (
            not isinstance(group, list)
            or len(group) not in (2, 3)
            or not all(map(_identifier, group))
            or not set(group) <= limits.keys()
            or len(set(group)) != len(group)
            or frozenset(group) in seen
        ):
            raise ValueError("invalid or duplicate combination")
        seen.add(frozenset(group))
    if not isinstance(data["tracks"], list) or not data["tracks"]:
        raise ValueError("empty sample")
    tracks = {}
    variants = set()
    counts = Counter()
    for track in data["tracks"]:
        result = _track(track, data["hop_ms"], limits, groups)
        if result["track_id"] in tracks or result["variant_id"] in variants:
            raise ValueError("duplicate track or audio variant")
        tracks[result["track_id"]] = result
        variants.add(result["variant_id"])
        for index, match in enumerate(result["combinations"]):
            counts[index, "joint"] += int(match["first_joint_ms"] is not None)
            counts[index, "baseline"] += int(match["baseline_hit"])
    return {
        "version": data["version"],
        "hop_ms": data["hop_ms"],
        "width_ms": WIDTH_MS,
        "thresholds": limits,
        "tracks": list(tracks.values()),
        "votes": [
            {"labels": group, "joint": counts[i, "joint"], "baseline": counts[i, "baseline"]}
            for i, group in enumerate(groups)
        ],
    }


def _unique(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("duplicate JSON key")
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scores", type=Path)
    args = parser.parse_args()
    try:
        data = json.loads(args.scores.read_text(encoding="utf-8-sig"), object_pairs_hook=_unique)
        report = evaluate(data)
    except (OSError, ValueError) as error:
        parser.exit(2, f"Invalid timeline. {error}\n")
    print(json.dumps(report, allow_nan=False))


if __name__ == "__main__":
    main()

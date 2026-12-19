"""Build a short-lived display-only QA snapshot from paired, precomputed CLAP scores."""

import argparse
import json
import math
import re
from pathlib import Path

from scripts.mood_timeline import windows

MOODS = [
    "fun",
    "sad",
    "happy",
    "calm",
    "energy",
    "aggressive",
    "melancholy",
    "romance",
    "sultry",
    "dreamy",
    "dark",
    "hope",
    "inspiration",
    "uplift",
    "positive",
    "humor",
    "emotional",
    "motivation",
    "mellow",
]
ACTIVITIES = [
    "dance",
    "party",
    "running",
    "focus",
    "workout",
    "sport",
    "meditation",
    "sleep",
    "wake_up",
]
GENRES = [
    "genre:electronic",
    "genre:rock",
    "genre:hip_hop",
    "genre:pop",
    "genre:classical",
    "genre:jazz",
    "other:metal",
    "other:folk",
    "other:country",
    "other:reggae",
    "other:rnb",
    "other:blues",
    "other:latin",
    "other:ambient",
]
AXES = (MOODS, ACTIVITIES, GENRES)
KEYS = MOODS + ACTIVITIES + GENRES
WIDTH = 2 * len(KEYS)
MAX_BYTES = 8 * 1024 * 1024


def _unique(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("duplicate key")
    return result


def _row(line):
    row = json.loads(line, object_pairs_hook=_unique)
    if not isinstance(row, dict):
        raise ValueError("object expected")
    return row


def _numbers(row, width):
    return (
        isinstance(row, list)
        and len(row) == width
        and all(type(x) in (float, int) and math.isfinite(x) for x in row)
    )


def _winner(values, labels):
    scores = [(a + b) / 2 for a, b in values]
    strength = max(scores)
    if scores.count(strength) != 1:
        return None, strength, False
    top = scores.index(strength)
    agreed = all(
        v > 0 and sum(pair[i] > v for pair in values) < 3 for i, v in enumerate(values[top])
    )
    return labels[top], strength, agreed


def _classify(raw, centers, scales):
    if not _numbers(raw, WIDTH) or any(type(x) is not int or abs(x) > 1_000_000 for x in raw):
        raise ValueError("expected paired cosines, scaled by 1e6")
    winners = []
    pos = 0
    for axis, labels in enumerate(AXES):
        end = pos + 2 * len(labels)
        scores = [x / 1_000_000 for x in raw[pos:end]]
        if axis != 2:
            offsets = [math.fsum(scores[j::2]) / len(labels) for j in (0, 1)]
            scores = [
                (x - offsets[i % 2] - centers[pos + i]) / scales[pos + i]
                for i, x in enumerate(scores)
            ]
            if not all(map(math.isfinite, scores)):
                raise ValueError("invalid calibration")
        key, value, agreed = _winner(list(zip(scores[::2], scores[1::2], strict=True)), labels)
        winners.append(key)
        if axis == 0:
            strength, confirmed = value, agreed
        pos = end
    return winners, strength, confirmed


def _support(rows, target):
    # A missing winner never counts, even when both inputs have a tie.
    matches = [sum(1 << i for i in range(3) if target[i] and row[i] == target[i]) for row in rows]
    return [sum(match & mask == mask for match in matches) for mask in range(1, 8)]


def classify(track, centers, scales):
    """Follow the score at the mood peak. Also retain joint support for the pooled prediction."""
    name = track.get("track")
    if not isinstance(name, str) or not name or not name.isprintable() or len(name) > 160:
        raise ValueError("invalid local track reference")
    for field in ("revision", "updated_ms"):
        if type(track.get(field)) is not int or not 0 <= track[field] < 2**63:
            raise ValueError("invalid metadata revision or time")
    rows = track.get("scores")
    if not isinstance(rows, list) or not rows:
        raise ValueError("missing windows")
    winners = []
    maximum = -math.inf
    for raw, _bounds in zip(rows, windows(track.get("duration_ms"), 5000), strict=True):
        labels, strength, agreed = _classify(raw, centers, scales)
        winners.append(labels)
        if strength > maximum:
            maximum = strength
            peak = labels
            confirmed = agreed
        elif strength == maximum and (peak != labels or not agreed):
            # Two different combinations at the same peak have no unique leader.
            confirmed = False
    baseline, _, _ = _classify(track["mean"], centers, scales)
    return {
        "track": name,
        "revision": track["revision"],
        "updated_ms": track["updated_ms"],
        "peak": [k or "" for k in peak],
        "mean": [k or "" for k in baseline],
        "agreed": confirmed,
        "windows": len(winners),
        "hits": _support(winners, peak),
        "mean_hits": _support(winners, baseline),
    }


def export(lines):
    first = next(lines, None)
    if first is None:
        raise ValueError("empty input")
    header = _row(first)
    if header.get("version") != 1 or header.get("granted") is not True:
        raise ValueError("QA authorization required")
    if not re.fullmatch("[0-9a-f]{64}", str(header.get("owner_sha256", ""))):
        raise ValueError("invalid scope")
    if not isinstance(header.get("model"), str) or not header["model"].strip():
        raise ValueError("missing model identity")
    for key in ("issued_ms", "expires_ms"):
        if type(header.get(key)) is not int or not 0 <= header[key] < 2**63:
            raise ValueError("invalid time")
    if header["issued_ms"] >= header["expires_ms"] or header.get("labels") != KEYS:
        raise ValueError("invalid interval or axis order")
    centers, scales = header["centers"], header["scales"]
    size = 2 * (len(MOODS) + len(ACTIVITIES))
    if not _numbers(centers, size) or not _numbers(scales, size) or min(scales) <= 0:
        raise ValueError("invalid paired calibration")
    rows = []
    names = set()
    for line in lines:
        result = classify(_row(line), centers, scales)
        if result["track"] in names:
            raise ValueError("duplicate track")
        names.add(result["track"])
        rows.append(result)
    if not rows:
        raise ValueError("no tracks")
    fields = ("version", "owner_sha256", "model", "issued_ms", "expires_ms", "granted")
    meta = {key: header[key] for key in fields} | {"count": len(rows)}
    text = "".join(
        json.dumps(r, separators=(",", ":"), ensure_ascii=False) + "\n" for r in [meta, *rows]
    )
    data = text.encode("utf-8")
    if len(data) > MAX_BYTES:
        raise ValueError("QA snapshot exceeds 8 MiB")
    return data


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("scores", type=Path)
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    try:
        with args.scores.open(encoding="utf-8-sig") as src:
            snapshot = export(src)
        with args.destination.open("xb") as dest:
            dest.write(snapshot)
    except (OSError, ValueError, KeyError, OverflowError) as error:
        parser.exit(2, f"Pulse snapshot failed: {error}\n")


if __name__ == "__main__":
    main()

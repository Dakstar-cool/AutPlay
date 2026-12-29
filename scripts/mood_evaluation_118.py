"""Compare two QA167 predictions on the same blind, random recording-level control."""

import argparse
import hashlib
import json
import random
import re
import sys
import unicodedata
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Never, TypedDict

ROOT = Path(__file__).resolve().parents[1]
LABELS = ROOT / "server/src/autplay/domain/labels/autplay-qa167-waves.tsv"
ANDROID = ROOT / "apps/android/src/main/resources/autplay-qa167-waves.tsv"
SPLITS = ("train", "validation", "control")
METRICS = ("tp", "fp", "fn", "precision", "recall", "f1")
type Document = dict[str, object]
type Catalog = dict[str, tuple[str, ...]]
type Assignments = dict[str, frozenset[str]]
type Reviews = dict[str, dict[str, bool | None]]
type Values = tuple[int | float | None, ...]


def _require(ok: bool, message: str) -> None:
    if not ok:
        raise ValueError(message)


def _unique(items: list[tuple[str, object]]) -> Document:
    result = dict(items)
    _require(len(result) == len(items), "duplicate JSON key")
    return result


def _invalid_constant(_: str) -> Never:
    raise ValueError("invalid JSON number")


def _object(raw: object, *fields: str) -> Document:
    if not isinstance(raw, dict) or (fields and set(raw) != set(fields)):
        raise ValueError("invalid object fields")
    return raw


def _load(data: bytes) -> Document:
    try:
        return _object(
            json.loads(
                data.decode("utf-8-sig"),
                object_pairs_hook=_unique,
                parse_constant=_invalid_constant,
            )
        )
    except (ValueError, RecursionError) as exc:
        raise ValueError("invalid JSON or duplicate keys") from exc


def _sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _id(raw: object) -> str:
    if (
        not isinstance(raw, str)
        or not raw
        or not raw.isprintable()
        or raw.strip() != raw
        or unicodedata.normalize("NFKC", raw) != raw
    ):
        raise ValueError("invalid identifier")
    return raw


def _ids(raw: object) -> frozenset[str]:
    if not isinstance(raw, list):
        raise ValueError("expected list")
    ids = frozenset(_id(s) for s in raw)
    _require(len(ids) == len(raw), "duplicate identifier")
    return ids


def _positive(value: object) -> int:
    if type(value) is not int or value < 1:
        raise ValueError("expected positive integer")
    return value


def _catalog() -> tuple[Catalog, str]:
    source = LABELS.read_bytes()
    _require(source == ANDROID.read_bytes(), "Android and server catalogs differ")
    header, *rows = source.decode("utf-8").splitlines()
    marker, *tags = header.split("\t")
    _require(marker == "#axes" and len(_ids(tags)) == 34, "unexpected QA167 axes")
    waves = []
    counts: Counter[int] = Counter()
    for row in rows:
        name, *terms = row.split("\t")
        _require(_ids(terms).issubset(tags), "unknown wave member")
        counts[len(terms)] += 1
        waves.append(name)
    _require(counts == {1: 12, 2: 40, 3: 47} and len(_ids(waves)) == 99, "unexpected QA167 waves")
    return {"tags": tuple(tags), "waves": tuple(waves)}, _sha(source)


@dataclass(frozen=True)
class Control:
    listeners: dict[str, frozenset[str]]
    artists: dict[str, frozenset[str]]
    sizes: dict[str, int]
    minimum: int


def _split(data: Document, catalog_hash: str) -> Control:
    _object(data, *SPLITS, "sampling", "min_support", "catalog_sha256")
    _require(data["catalog_sha256"] == catalog_hash, "catalog mismatch")
    _require(data["sampling"] == "random", "expected random control")
    minimum = _positive(data["min_support"])
    _require(minimum >= 2, "need at least two observations for inference")
    sizes: dict[str, int] = {}
    seen: dict[tuple[str, str], str] = {}
    listeners = {}
    artists = {}
    for group in SPLITS:
        rows = data[group]
        if not isinstance(rows, list) or not rows:
            raise ValueError("empty split")
        sizes[group] = len(rows)
        for raw in rows:
            row = _object(
                raw,
                "track_id",
                "recording_id",
                "variant_id",
                "sha256",
                "pcm_sha256",
                "service_ids",
                "isrc",
                "artist_ids",
                "listener_ids",
                "rights_verified",
            )
            _require(row["rights_verified"] is True, "unverified rights")
            keys = {
                field: frozenset({_id(row[field])})
                for field in ("track_id", "recording_id", "variant_id", "sha256", "pcm_sha256")
            }
            for field in ("sha256", "pcm_sha256"):
                _require(
                    re.fullmatch("[a-f0-9]{64}", _id(row[field])) is not None, "invalid SHA-256"
                )
            for field in ("artist_ids", "listener_ids", "service_ids"):
                keys[field] = _ids(row[field])
            _require(bool(keys["artist_ids"]), "missing artist credits")
            _require(
                all(re.fullmatch(r"[a-z0-9_]+:[^\s]+", s) for s in keys["service_ids"]),
                "expected provider:id",
            )
            if row["isrc"] is not None:
                isrc = _id(row["isrc"])
                _require(
                    re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", isrc) is not None,
                    "expected canonical ISRC",
                )
                keys["isrc"] = frozenset({isrc})
            for field, items in keys.items():
                for item in items:
                    prior = seen.get((field, item))
                    if prior is not None and (
                        prior != group or field not in ("artist_ids", "listener_ids")
                    ):
                        raise ValueError("overlap or duplicate: " + field)
                    seen[field, item] = group
            if group == "control":
                listeners[_id(row["track_id"])] = keys["listener_ids"]
                artists[_id(row["track_id"])] = keys["artist_ids"]
    return Control(listeners, artists, sizes, minimum)


def _predictions(
    doc: Document, split: str, pool: Control, catalog: Catalog
) -> dict[str, Assignments]:
    _object(doc, "version", "mode", "split_sha256", "predictions")
    _positive(doc["version"])
    _require(doc["split_sha256"] == split, "model split mismatch")
    _require(doc["mode"] in ("audio", "audio_catalog"), "invalid analysis mode")
    result: dict[str, Assignments] = {key: {} for key in catalog}
    for track, item in _object(doc["predictions"]).items():
        _require(track in pool.listeners, "non-control prediction")
        for kind, raw in _object(item, *catalog).items():
            if raw is not None:
                labels = _ids(raw)
                _require(labels.issubset(catalog[kind]), "unknown predicted label")
                result[kind][track] = labels
    return result


def _ratings(doc: Document, split: str, pool: Control, catalog: Catalog) -> dict[str, Reviews]:
    _object(doc, "split_sha256", "blind", "ratings")
    _require(doc["split_sha256"] == split and doc["blind"] is True, "unverified blind control")
    result: dict[str, Reviews] = {key: {} for key in catalog}
    for track, item in _object(doc["ratings"]).items():
        row = _object(item, "listener_ids", *catalog)
        listeners = _ids(row["listener_ids"])
        _require(bool(listeners) and listeners == pool.listeners.get(track), "reviewer mismatch")
        for kind, allowed in catalog.items():
            votes: dict[str, bool | None] = {}
            for label, vote in _object(row[kind]).items():
                if label not in allowed or (vote is not None and not isinstance(vote, bool)):
                    raise ValueError("invalid label or rating")
                votes[label] = vote
            result[kind][track] = votes
    return result


def _score(histogram: tuple[int, ...], current: bool) -> Values:
    # Eight outcomes indexed by the bits (truth, baseline, current).
    tp, fp, fn = (
        (histogram[5] + histogram[7], histogram[1] + histogram[3], histogram[4] + histogram[6])
        if current
        else (histogram[6] + histogram[7], histogram[2] + histogram[3], histogram[4] + histogram[5])
    )
    return (
        tp,
        fp,
        fn,
        tp / (tp + fp) if tp + fp else None,
        tp / (tp + fn) if tp + fn else None,
        2 * tp / (2 * tp + fp + fn) if 2 * tp + fp + fn else None,
    )


def _difference(old: Values, new: Values) -> Values:
    return tuple(None if a is None or b is None else b - a for a, b in zip(old, new, strict=True))


def _resample(histogram: tuple[int, ...], rng: random.Random) -> tuple[int, ...]:
    # Multinomial counts give the same distribution as sampling recordings with replacement.
    remaining = draws = sum(histogram)
    sample = []
    for count in histogram:
        n = rng.binomialvariate(draws, count / remaining) if count and draws else 0
        sample.append(n)
        remaining -= count
        draws -= n
    return tuple(sample)


class PairedSummary(TypedDict):
    positive: int
    negative: int
    insufficient: list[str]
    difference: Document


def _summaries(
    histogram: tuple[int, ...], minimum: int, seed: int, repeats: int, *, single: bool = False
) -> tuple[Document, Document, PairedSummary]:
    size = sum(histogram)
    positive = sum(histogram[4:])
    old, new = _score(histogram, False), _score(histogram, True)
    support = {"positive": positive, "negative": size - positive}
    support["assignments" if single else "baseline_assignments"] = sum(
        histogram[i] for i in (2, 3, 6, 7)
    )
    if not single:
        support["current_assignments"] = sum(histogram[i] for i in (1, 3, 5, 7))
    reasons = ["too_few_" + label for label, count in support.items() if count < minimum]
    tables: list[list[Values]] = [[], [], []]
    if not reasons:
        rng = random.Random(seed)
        for _ in range(repeats):
            sample = _resample(histogram, rng)
            a, b = _score(sample, False), _score(sample, True)
            tables[0].append(a)
            if not single:
                tables[1].append(b)
                tables[2].append(_difference(a, b))

    def report(values: Values, replicates: list[Values]) -> Document:
        intervals: Document = {}
        undefined = {}
        for i, key in enumerate(METRICS):
            valid = sorted(x for r in replicates if (x := r[i]) is not None)
            undefined[key] = len(replicates) - len(valid)
            # Missing denominators must not be silently scored as zero.
            if values[i] is None or len(valid) * 100 < repeats * 95:
                intervals[key] = None
                if replicates and "unstable_denominator" not in reasons:
                    reasons.append("unstable_denominator")
            else:
                last = len(valid) - 1
                intervals[key] = [valid[last // 40], valid[last - last // 40]]
        return {
            **dict(zip(METRICS, values, strict=True)),
            "ci95": intervals,
            "resampled": len(replicates),
            "undefined_resamples": undefined,
        }

    left = report(old, tables[0])
    right = {} if single else report(new, tables[1])
    delta = {} if single else report(_difference(old, new), tables[2])
    return (
        left,
        right,
        PairedSummary(
            positive=positive, negative=size - positive, insufficient=reasons, difference=delta
        ),
    )


def _histogram(ids: set[str], positive: set[str], old: set[str], new: set[str]) -> tuple[int, ...]:
    result = [0] * 8
    for track in ids:
        result[4 * int(track in positive) + 2 * int(track in old) + int(track in new)] += 1
    return tuple(result)


def _label(
    label: str,
    pool: Control,
    votes: Reviews,
    old: Assignments,
    new: Assignments,
    seed: int,
    repeats: int,
) -> Document:
    reviewed = {k for k, v in votes.items() if v.get(label) is not None}
    positive = {k for k in reviewed if votes[k][label]}
    known = sum(label in v for v in votes.values())
    base = {k for k, v in old.items() if label in v}
    current = {k for k, v in new.items() if label in v}
    shared = reviewed.intersection(old, new)
    total = len(pool.listeners)

    def full(data: Assignments, assigned: set[str]) -> Document:
        comparable = reviewed.intersection(data)
        values, _, detail = _summaries(
            _histogram(comparable, positive, assigned, assigned),
            pool.minimum,
            seed,
            repeats,
            single=True,
        )
        return {
            **values,
            "assigned": len(assigned),
            "coverage": len(assigned) / total,
            "comparable": len(comparable),
            "assigned_without_review": len(assigned - reviewed),
            "positive_without_analysis": len(positive - comparable),
            "insufficient": detail["insufficient"],
        }

    a, b, pair = _summaries(
        _histogram(shared, positive, base, current), pool.minimum, seed, repeats
    )
    for stats, assigned in ((a, base), (b, current)):
        count = len(shared & assigned)
        stats.update(assigned=count, coverage=count / len(shared) if shared else None)
    wrong = shared - positive
    paired = {
        **pair,
        "tracks": len(shared),
        "baseline": a,
        "current": b,
        "fixed_fp": len((base - current) & wrong),
        "new_fp": len((current - base) & wrong),
        "fixed_fn": len((current - base) & positive & shared),
        "new_fn": len((base - current) & positive & shared),
    }
    return {
        "reviewed": len(reviewed),
        "uncertain": known - len(reviewed),
        "unrated": total - known,
        "baseline": full(old, base),
        "current": full(new, current),
        "paired": paired,
        "status": "INSUFFICIENT_DATA" if pair["insufficient"] else "ESTIMATED",
    }


def compare(
    split: bytes,
    model: bytes,
    ratings: bytes,
    baseline: bytes,
    *,
    seed: int = 118,
    resamples: int = 1000,
) -> Document:
    """Validate all inputs before measuring either version. No inference or publication."""
    _require(
        type(seed) is int and type(resamples) is int and resamples >= 100,
        "expected integer seed and at least 100 resamples",
    )
    catalog, catalog_hash = _catalog()
    pool = _split(_load(split), catalog_hash)
    expected = _sha(split)
    prior, candidate = _load(baseline), _load(model)
    old = _predictions(prior, expected, pool, catalog)
    new = _predictions(candidate, expected, pool, catalog)
    votes = _ratings(_load(ratings), expected, pool, catalog)
    _require(prior["version"] != candidate["version"], "expected different versions")
    _require(prior["mode"] == candidate["mode"], "different analysis modes")

    def coverage(data: Assignments) -> Document:
        total = len(pool.listeners)
        assigned = sum(bool(v) for v in data.values())
        return dict(
            analyzed=len(data),
            missing_analysis=total - len(data),
            empty_predictions=len(data) - assigned,
            analysis_coverage=len(data) / total,
            any_label_coverage=assigned / total,
        )

    result: Document = dict(
        schema_version=1,
        split_sizes=pool.sizes,
        min_support=pool.minimum,
        baseline_version=prior["version"],
        current_version=candidate["version"],
        mode=prior["mode"],
        seed=seed,
        resamples=resamples,
        unit="recording",
        release_approval=False,
        sha256=dict(
            catalog=catalog_hash,
            split=expected,
            ratings=_sha(ratings),
            baseline=_sha(baseline),
            current=_sha(model),
        ),
    )
    for kind, labels in catalog.items():
        a, b = old[kind], new[kind]
        rows = {name: _label(name, pool, votes[kind], a, b, seed, resamples) for name in labels}
        result[kind] = dict(
            baseline=coverage(a),
            current=coverage(b),
            common_analysis=len(a.keys() & b.keys()),
            lost_analysis=len(a.keys() - b.keys()),
            gained_analysis=len(b.keys() - a.keys()),
            insufficient_labels=sum(r["status"] == "INSUFFICIENT_DATA" for r in rows.values()),
            categories=rows,
        )
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("split", type=Path)
    parser.add_argument("model", type=Path)
    parser.add_argument("ratings", type=Path)
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--seed", type=int, default=118)
    parser.add_argument("--resamples", type=int, default=1000)
    args = parser.parse_args()
    try:
        result = compare(
            args.split.read_bytes(),
            args.model.read_bytes(),
            args.ratings.read_bytes(),
            args.baseline.read_bytes(),
            seed=args.seed,
            resamples=args.resamples,
        )
    except ValueError as exc:
        parser.exit(2, f"Invalid evaluation: {exc}\n")
    except OSError:
        parser.exit(2, "Could not read the evaluation inputs or the catalog.\n")
    json.dump(result, sys.stdout, ensure_ascii=True, allow_nan=False, sort_keys=True, indent=2)
    print()


if __name__ == "__main__":
    main()

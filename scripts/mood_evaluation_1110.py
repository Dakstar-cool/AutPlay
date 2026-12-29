"""Audit sad and happy tags against three blind votes on an artist-disjoint QA control."""

import argparse
import json
import sys
from collections import Counter
from pathlib import Path

from scripts import mood_evaluation_118 as qa

MOODS = ("sad", "happy")


def _votes(doc: qa.Document, split: str, pool: qa.Control) -> dict[str, dict[str, int]]:
    qa._object(doc, "split_sha256", "blind", "ratings")
    qa._require(doc["split_sha256"] == split and doc["blind"] is True, "unverified blind control")
    qa._require(all(len(ids) <= 3 for ids in pool.listeners.values()), "more than three reviewers")
    counts: dict[str, dict[str, int]] = {label: {} for label in MOODS}
    for track, item in qa._object(doc["ratings"]).items():
        qa._require(track in pool.listeners, "non-control review")
        for label, raw in qa._object(item, *MOODS).items():
            votes = qa._object(raw)
            qa._require(votes.keys() <= pool.listeners[track], "reviewer mismatch")
            for value in votes.values():
                qa._require(value is None or type(value) is bool, "invalid direct vote")
            if len(votes) == 3 and None not in votes.values():
                counts[label][track] = sum(v is True for v in votes.values())
    return counts


def _artist_groups(pool: qa.Control) -> dict[str, str]:
    # A guest can connect two otherwise disjoint groups, even via an unrated recording.
    parents = {track: track for track in pool.artists}

    def root(track: str) -> str:
        while track != parents[track]:
            parents[track] = parents[parents[track]]
            track = parents[track]
        return track

    first: dict[str, str] = {}
    for track, credits in pool.artists.items():
        for artist in credits:
            parents[root(first.setdefault(artist, track))] = root(track)
    return {track: root(track) for track in pool.artists}


def _metrics(
    truth: dict[str, bool],
    analyzed: set[str],
    assigned: set[str],
    groups: dict[str, str],
    minimum: int,
) -> qa.Document:
    comparable = analyzed.intersection(truth)
    positive = {track for track, vote in truth.items() if vote}
    selected = assigned & comparable
    tp = len(selected & positive)
    fp = len(selected - positive)
    fn = len((positive & comparable) - selected)
    support = {
        "positive": positive & comparable,
        "negative": comparable - positive,
        "assignments": selected,
    }
    group_counts = {k: len({groups[t] for t in ids}) for k, ids in support.items()}
    return {
        "reviewed": len(truth),
        "comparable": len(comparable),
        "assigned_without_review": len(assigned - selected),
        "positive_without_analysis": len(positive - comparable),
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "precision": tp / len(selected) if selected else None,
        "recall": tp / (tp + fn) if tp + fn else None,
        "artist_groups": group_counts,
        "insufficient": [k for k, n in group_counts.items() if n < minimum],
    }


def evaluate(split: bytes, model: bytes, ratings: bytes) -> qa.Document:
    """Keep control membership fixed even when predictions or direct votes are missing."""
    catalog, catalog_hash = qa._catalog()
    pool = qa._split(qa._load(split), catalog_hash)
    expected = qa._sha(split)
    candidate = qa._load(model)
    tags = qa._predictions(candidate, expected, pool, catalog)["tags"]
    analyzed = set(tags)
    votes = _votes(qa._load(ratings), expected, pool)
    groups = _artist_groups(pool)
    sizes = Counter(groups.values())
    total = len(groups)
    categories = {}
    for label, counts in votes.items():
        assigned = {track for track, labels in tags.items() if label in labels}
        majority = {track: n >= 2 for track, n in counts.items()}
        unanimous = {track: n == 3 for track, n in counts.items() if n in (0, 3)}
        categories[label] = {
            "assigned": len(assigned),
            "coverage": len(assigned) / total,
            "incomplete_reviews": total - len(counts),
            "disputed": len(majority) - len(unanimous),
            "majority": _metrics(majority, analyzed, assigned, groups, pool.minimum),
            "unanimous": _metrics(unanimous, analyzed, assigned, groups, pool.minimum),
        }
    return {
        "version": candidate["version"],
        "mode": candidate["mode"],
        "split_sizes": pool.sizes,
        "min_support": pool.minimum,
        "control_artists": len({artist for ids in pool.artists.values() for artist in ids}),
        "artist_groups": len(sizes),
        "largest_group_tracks": max(sizes.values()),
        "missing_analysis": total - len(tags),
        "empty_predictions": sum(not labels for labels in tags.values()),
        "categories": categories,
        "release_approval": False,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("split", type=Path)
    parser.add_argument("model", type=Path)
    parser.add_argument("ratings", type=Path)
    args = parser.parse_args()
    try:
        result = evaluate(
            args.split.read_bytes(), args.model.read_bytes(), args.ratings.read_bytes()
        )
    except ValueError as exc:
        parser.exit(2, f"Invalid evaluation: {exc}\n")
    except OSError:
        parser.exit(2, "Could not read the evaluation inputs or the catalog.\n")
    json.dump(result, sys.stdout, allow_nan=False, sort_keys=True, indent=2)
    print()


if __name__ == "__main__":
    main()

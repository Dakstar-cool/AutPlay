"""Offline QA for the pinned E5 worker. Never load a server configuration or a user's lists."""

import argparse
import json
import math
from pathlib import Path

from autplay.domain.playlist_themes import EXAMPLES, MODEL_VERSION, Evidence, classify

# Public synthetic probes. The same ambiguous title must follow the roster or abstain.
_CASES = (
    (Evidence("Качалочка 💪", 3, {}), "workout"),
    (Evidence("Погрустить под дождём", 3, {}), "sad"),
    (Evidence("Убиться", 3, {}), None),
    (Evidence("Убиться", 3, {"sad": 3}), "sad"),
    (Evidence("Убиться", 3, {"aggressive": 3}), "aggressive"),
    (Evidence("Не для бега", 3, {"running": 3}), None),  # noqa: RUF001
    (Evidence("Without jazz", 3, {"jazz": 3}), None),
    (Evidence("Качалочка 💪", 0, {}), None),
)
TITLES = tuple(dict.fromkeys(data.title for data, _ in _CASES))


def report(scores: list[list[float]]) -> dict[str, object]:
    """Measure exact sets, abstention and vote precision separately from GPU availability."""
    rows = dict(zip(TITLES, scores, strict=True))
    for row in rows.values():
        if len(row) != len(EXAMPLES) or not all(
            math.isfinite(x) and abs(x) <= 1.00001 for x in row
        ):
            raise ValueError("invalid_cosines")
    assigned = exact = tp = fp = fn = false_assignments = 0
    for data, expected in _CASES:
        topics = classify(data, rows[data.title])
        target = {expected} if expected else set()
        assigned += bool(topics)
        tp += len(topics.keys() & target)
        fp += len(topics.keys() - target)
        fn += len(target - topics.keys())
        false_assignments += not expected and bool(topics)
        matched = topics.keys() == target
        if expected and data.counts:
            matched = matched and topics[expected] == 0.8
        exact += matched
    return {
        "version": MODEL_VERSION,
        "titles": len(TITLES),
        "cases": len(_CASES),
        "matched": exact,
        "false_assignments_on_negatives": false_assignments,
        "coverage": assigned / len(_CASES),
        "precision": tp / (tp + fp) if tp + fp else None,
        "recall": tp / (tp + fn),
        "release_approval": False,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("model_dir", type=Path)
    parser.add_argument("--device", type=int, required=True)
    args = parser.parse_args()
    if args.device < 0:
        parser.error("invalid CUDA device")
    from .playlist_themes import score_titles

    try:
        result = report(score_titles(args.model_dir, args.device, list(TITLES)))
    except Exception:
        parser.exit(2, "playlist_check_unavailable\n")
    print(json.dumps(result, allow_nan=False, sort_keys=True))
    if result["matched"] != result["cases"]:
        raise SystemExit(1)


if __name__ == "__main__":
    main()

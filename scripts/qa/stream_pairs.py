"""Plan T01 acoustic trials and summarize paired observations. No device or network access."""

import argparse
import csv
import json
from collections import Counter
from pathlib import Path
from statistics import median

MODES = {
    "cold": ("standard", "cold"),
    "range": ("fixed48", "48to192"),
    "range_base": ("standard", "48to192"),
    "preparation": ("standard", "overlap"),
    "vault": ("standard", "vault"),
}
ORDER = "ABBAAB" + "BAABBA"
PLAN = ("experiment", "pair", "arm", "planned")
SETUP = ("phone", "android_rev", "sona_rev", "network", "load", "detector")
TARGET = ("track", "switch_to", "seek_to_ms")
CHECKS = ("fresh", "direct_https", "voice_off", "outside_buffer")
TIMES = ("first_ms", "repeat_ms", "seek_ms", "switch_ms", "cancel_ms")
TRAFFIC = ("requests", "bytes")
INCIDENTS = ("http406", "other_errors", "underruns", "leaks", "late_audio")
FIELDS = (*PLAN, "observed", "source", *SETUP, *TARGET, *CHECKS, *TIMES, *TRAFFIC, *INCIDENTS)


def plan(experiment: str, confirm: bool) -> list[dict[str, str]]:
    rows = []
    for index, arm in enumerate(ORDER[: 12 if confirm else 6]):
        mode = MODES[experiment]["AB".index(arm)]
        values = (experiment, str(index // 2 + 1), arm, mode)
        rows.append(dict.fromkeys(FIELDS, "") | dict(zip(PLAN, values, strict=True)))
    return rows


def validate(rows: list[dict[str, str]]) -> None:
    if len(rows) not in (6, 12) or rows[0].get("experiment") not in MODES:
        raise ValueError("Expected 3 or 6 ordered pairs for a single experiment")
    expected = plan(rows[0]["experiment"], len(rows) == 12)
    for line, (row, template) in enumerate(zip(rows, expected, strict=True), 2):
        if tuple(row) != FIELDS or not all(value and value.strip() for value in row.values()):
            raise ValueError(f"Line {line}: missing or unexpected fields")
        for key in PLAN:
            if row[key] != template[key]:
                raise ValueError(f"Line {line}: unexpected {key} or trial order")
        if row["source"] != "acoustic":
            raise ValueError(f"Line {line}: acoustic observations required")
        if row["track"] == row["switch_to"]:
            raise ValueError(f"Line {line}: switch requires two different recordings")
        for key in CHECKS:
            if row[key] not in ("yes", "no"):
                raise ValueError(f"Line {line}: {key} must be yes or no")
        for key in TIMES + TRAFFIC + INCIDENTS + ("seek_to_ms",):
            value = row[key]
            if key in TIMES and value in ("error", "timeout", "skipped"):
                continue
            if key in TIMES[:-1] and value == "silent":
                continue
            if not value.isascii() or not value.isdecimal():
                raise ValueError(f"Line {line}: invalid {key}")
            if key in (*TIMES[:-1], "seek_to_ms") and not int(value):
                raise ValueError(f"Line {line}: {key} must be positive")


def paired(values: list[tuple[int, int]]) -> dict[str, int | float]:
    if not values:
        return {"pairs": 0}
    return {
        "pairs": len(values),
        "median_A": median(a for a, _ in values),
        "median_B": median(b for _, b in values),
        "median_B_minus_A": median(b - a for a, b in values),
        "B_lower": sum(b < a for a, b in values),
        "B_higher": sum(b > a for a, b in values),
    }


def totals_by_arm(rows: list[dict[str, str]]) -> dict:
    totals = {}
    for arm in "AB":
        trials = [r for r in rows if r["arm"] == arm]
        totals[arm] = {
            "attempts": len(trials),
            **{key: sum(int(r[key]) for r in trials) for key in TRAFFIC + INCIDENTS},
            "first_over_target": sum(
                r["first_ms"].isdecimal() and int(r["first_ms"]) > 1500 for r in trials
            ),
            "failures": Counter(
                f"{key}.{r[key]}" for r in trials for key in TIMES if not r[key].isdecimal()
            ),
        }
    return totals


def report(rows: list[dict[str, str]]) -> dict:
    validate(rows)
    # Keep incident totals even when a pair cannot contribute to latency medians.
    blocks = [{key: [] for key in TIMES + TRAFFIC} for _ in rows[::6]]
    excluded = {}
    for index in range(0, len(rows), 2):
        metrics = blocks[index // 6]
        a, b = sorted(rows[index : index + 2], key=lambda r: r["arm"])
        reasons = [key for key in SETUP if a[key] != b[key] or a[key] != rows[0][key]]
        reasons.extend(key for key in TARGET if a[key] != b[key])
        reasons.extend(key for key in CHECKS[:-1] if a[key] != "yes" or b[key] != "yes")
        if any(r["observed"] != r["planned"] for r in (a, b)):
            reasons.append("observed")
        if reasons:
            excluded[a["pair"]] = reasons
            continue
        missing = []
        for key in TIMES:
            if not all(r[key].isdecimal() for r in (a, b)) or (
                key == "seek_ms" and any(r["outside_buffer"] != "yes" for r in (a, b))
            ):
                missing.append(key)
            else:
                metrics[key].append((int(a[key]), int(b[key])))
        if missing:
            excluded[a["pair"]] = missing
        else:
            # A timeout can make a shorter transfer look cheaper.
            for key in TRAFFIC:
                metrics[key].append((int(a[key]), int(b[key])))
    experiment = rows[0]["experiment"]
    result = {
        "experiment": experiment,
        "modes": dict(zip("AB", MODES[experiment], strict=True)),
        "all_attempts": totals_by_arm(rows),
        "excluded": excluded,
        "paired": {
            key: paired([pair for block in blocks for pair in block[key]])
            for key in TIMES + TRAFFIC
        },
    }
    if len(blocks) > 1:
        result["by_block"] = [
            {
                "all_attempts": totals_by_arm(rows[start : start + 6]),
                "paired": {key: paired(values) for key, values in block.items()},
            }
            for start, block in zip((0, 6), blocks, strict=True)
        ]
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    create = commands.add_parser("plan")
    create.add_argument("experiment", choices=MODES)
    create.add_argument("csv", type=Path)
    create.add_argument("--confirm", action="store_true", help="Include the reverse block")
    commands.add_parser("report").add_argument("csv", type=Path)
    args = parser.parse_args()
    try:
        if args.command == "plan":
            with args.csv.open("x", encoding="utf-8", newline="") as output:
                writer = csv.DictWriter(output, fieldnames=FIELDS)
                writer.writeheader()
                writer.writerows(plan(args.experiment, args.confirm))
        else:
            with args.csv.open(encoding="utf-8-sig", newline="") as source:
                reader = csv.DictReader(source, strict=True)
                if reader.fieldnames != list(FIELDS):
                    raise ValueError("Expected the original plan header")
                print(json.dumps(report(list(reader)), indent=2))
    except (OSError, ValueError, csv.Error) as error:
        parser.error(str(error))


if __name__ == "__main__":
    main()

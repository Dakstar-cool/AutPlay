"""Cross-check a joint v3 report against a frozen recipe and operation intervals offline."""

import argparse
import hashlib
import json
import math
import sys
from collections import Counter, defaultdict
from collections.abc import Hashable, Sequence
from pathlib import Path
from typing import Any

from autplay.adapters.postgresql.readiness import EXPECTED_MIGRATION_HEAD
from autplay.domain.internal_io import TRAINING_IO_PATHS, InternalIoMeasurement
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.resource_measurements import MEASUREMENT_PATHS, ResourceMeasurement

_PLAYBACK = {"PLAYBACK_CURRENT_NEXT", "RANGE_SEEK"}
# Only these paths can share a PLAY_INSTANCE or a retained training execution.
_SHARED_HOLDER = {
    "RANGE_SEEK": "PLAYBACK_CURRENT_NEXT",
    "TRAINING_ROOT_CLEANUP": "TRAINING_DATASET_CHECKPOINT",
}
_PROVIDER_MAINTENANCE = {
    "PROVIDER_STAGING_CLEANUP",
    "PROVIDER_SCRATCH_RETIREMENT",
    "ORPHAN_RETIREMENT",
    "ORPHAN_MISSING_CHECK",
    "VAULT_INVENTORY",
    "DEVICE_UPLOAD_CLEANUP",
}
_ALL = MEASUREMENT_PATHS | TRAINING_IO_PATHS
_GROUPS = ("playback", "transfer", "internal")
_OUTCOMES = ("successful", "failed", "timed_out")


def _unique(items: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("duplicate key")
    return result


def _load(raw: bytes) -> dict[str, Any]:
    doc = json.loads(raw.decode("utf-8"), object_pairs_hook=_unique)
    if not isinstance(doc, dict):
        raise ValueError("object expected")
    return doc


def _check(test: bool, code: str) -> None:
    if not test:
        raise ValueError(code)


def _same(a: object, b: object) -> bool:
    # Python otherwise treats true and 1 as equal for explicitly frozen criteria.
    return json.dumps(a, sort_keys=True, allow_nan=False) == json.dumps(
        b, sort_keys=True, allow_nan=False
    )


def _identity(value: object) -> bool:
    return (
        isinstance(value, str)
        and 1 <= len(value) <= 128
        and value.isprintable()
        and bool(value.strip())
    )


def _concurrency_range[T: Hashable](
    intervals: list[tuple[int, int, T]], duration: int
) -> tuple[int, int]:
    """Count distinct active rights on each positive-length span of the window."""
    changes: dict[int, Counter[T]] = defaultdict(Counter)
    changes[0] = Counter()
    changes[duration] = Counter()
    for start, stop, slot in intervals:
        start, stop = max(0, start), min(duration, stop)
        if start >= stop:
            raise ValueError("operation outside measured interval")
        changes[start][slot] += 1
        changes[stop][slot] -= 1
    active: Counter[T] = Counter()
    floor = len(intervals)
    peak = 0
    for at in sorted(changes):
        if at == duration:
            break
        for slot, delta in changes[at].items():
            active[slot] += delta
            if not active[slot]:
                del active[slot]
        # A right may be handed over at exactly the same instant, in either input order.
        floor = min(floor, len(active))
        peak = max(peak, len(active))
    return floor, peak


def sustained(intervals: list[tuple[int, int, str]], duration: int) -> int:
    """Minimum number of distinct active rights, including variable-load traces."""
    return _concurrency_range(intervals, duration)[0]


def _operations(
    rows: object,
    duration: int,
    metrics: dict[str, float],
    joint: dict[str, Any],
    *,
    constant_step: bool,
) -> dict[str, int]:
    _check(isinstance(rows, list) and bool(rows), "operations required")
    assert isinstance(rows, list)
    intervals: dict[str, list[tuple[int, int, tuple[str, str]]]] = defaultdict(list)
    counts: Counter[str] = Counter()
    useful: Counter[str] = Counter()
    seen: set[str] = set()
    paths: set[str] = set()
    for row in rows:
        _check(
            isinstance(row, dict)
            and row.keys()
            == {"id", "slot", "path", "start_ms", "end_ms", "result", "useful_bytes"},
            "operation fields",
        )
        key, slot, path = row["id"], row["slot"], row["path"]
        start, stop, result, size = (
            row["start_ms"],
            row["end_ms"],
            row["result"],
            row["useful_bytes"],
        )
        _check(
            _identity(key) and _identity(slot) and key not in seen,
            "duplicate operation or invalid slot",
        )
        seen.add(key)
        _check(
            type(start) is int
            and type(stop) is int
            and max(start, 0) < min(stop, duration)
            and path in _ALL
            and result in _OUTCOMES
            and type(size) is int
            and size >= 0,
            "invalid operation",
        )
        counts[result] += 1
        if result != "successful":
            _check(size == 0, "bytes from failed operation")
            continue
        paths.add(path)
        group = (
            "playback"
            if path in _PLAYBACK
            else "transfer"
            if path in MEASUREMENT_PATHS
            else "internal"
        )
        right = (_SHARED_HOLDER.get(path, path), slot)
        intervals[group].append((start, stop, right))
        useful[group] += size
    _check(paths == _ALL, "missing successful workload path")
    for result in _OUTCOMES:
        _check(metrics[result + "_operations"] == counts[result], "operation count")
    _check(len(intervals["internal"]) == joint["successful_internal_operations"], "internal count")
    counts_by_group = {}
    report = joint["resource_measurement"]
    claimed = [
        report["simultaneous_playbacks"],
        report["simultaneous_transfers"],
        joint["simultaneous_internal_io"],
    ]
    for group, target in zip(_GROUPS, claimed, strict=True):
        observed, peak = _concurrency_range(intervals[group], duration)
        _check(observed == target, f"unverified {group} concurrency")
        if constant_step:
            _check(peak == target, f"variable {group} concurrency during fixed load")
        rate = useful[group] * 1000 / (duration * 1048576)
        asserted = (joint if group == "internal" else metrics)[group + "_mib_per_second"]
        _check(math.isclose(rate, asserted, rel_tol=1e-9, abs_tol=1e-12), f"incorrect {group} rate")
        counts_by_group[group] = observed
    if constant_step:
        # uq_provider_maintenance_active allows only one open ticket across all six actions.
        maintenance = [r for r in intervals["internal"] if r[2][0] in _PROVIDER_MAINTENANCE]
        _, peak = _concurrency_range(maintenance, duration)
        _check(peak <= 1, "overlapping maintenance rights")
    return counts_by_group


def verify(
    environment: bytes,
    workload: bytes,
    resource: bytes,
    internal: bytes,
    trace: bytes,
    *,
    fixed_load: bool = False,
) -> dict[str, object]:
    env, recipe, base, joint, records = map(
        _load, (environment, workload, resource, internal, trace)
    )
    parsed = ResourceMeasurement.parse(resource)
    combined = InternalIoMeasurement.parse(internal)
    _check(combined.version == 3 and joint["resource_measurement"] == base, "report pair mismatch")
    _check(
        parsed.environment_sha256 == hashlib.sha256(environment).hexdigest()
        and parsed.workload_sha256 == hashlib.sha256(workload).hexdigest(),
        "recipe digest mismatch",
    )
    _check(
        env["migration"] == EXPECTED_MIGRATION_HEAD
        and env["direct_upload"] is False
        and env["direct_ingest"] is False
        and env["isolated"] is True
        and env["server_instance_id"] == str(parsed.server_instance_id)
        and type(env["identity_epoch"]) is int
        and env["identity_epoch"] == parsed.identity_epoch,
        "topology mismatch",
    )
    _check(
        all(_same(recipe[key], base[key]) for key in ("acceptance_maxima", "acceptance_minima"))
        and all(
            _same(recipe[key], joint[key])
            for key in ("minimum_successful_internal_operations", "minimum_internal_mib_per_second")
        )
        and recipe["workload_paths"] == sorted(_ALL),
        "criteria changed",
    )
    _check(
        records["measurement_id"] == str(parsed.measurement_id)
        and records["measured_at"] == base["measured_at"]
        and type(records["sample_count"]) is int
        and type(records["duration_seconds"]) is int
        and records["duration_seconds"] == parsed.duration_seconds
        and records["sample_count"] == parsed.sample_count,
        "window mismatch",
    )
    # A consistent report and trace can still describe a different load step.
    # Never infer the predeclared targets from the observed result.
    has_targets = "active_targets" in recipe
    _check(has_targets or not fixed_load, "missing active targets")
    measured = _operations(
        records["operations"],
        parsed.duration_seconds * 1000,
        dict(parsed.metrics),
        joint,
        constant_step=has_targets,
    )
    if has_targets:
        targets = recipe["active_targets"]
        _check(
            isinstance(targets, dict)
            and targets.keys() == measured.keys()
            and all(type(targets[k]) is int and targets[k] == measured[k] for k in _GROUPS),
            "active targets mismatch",
        )
    return {
        "sustained": measured,
        "active_targets_verified": has_targets,
        "resource_sha256": parsed.report_sha256,
        "internal_sha256": combined.report_sha256,
        "trace_sha256": hashlib.sha256(trace).hexdigest(),
        "environment_sha256": parsed.environment_sha256,
        "workload_sha256": parsed.workload_sha256,
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--fixed-load", action="store_true", help="Require a predeclared joint load step."
    )
    for name in ("environment", "workload", "resource", "internal", "trace"):
        parser.add_argument(name, type=Path)
    args = parser.parse_args(argv)
    try:
        result = verify(
            args.environment.read_bytes(),
            args.workload.read_bytes(),
            args.resource.read_bytes(),
            args.internal.read_bytes(),
            args.trace.read_bytes(),
            fixed_load=args.fixed_load,
        )
    except OSError, KeyError, TypeError, ArithmeticError, RecursionError, ResourceAdmissionError:
        print("Invalid or unavailable measurement input.", file=sys.stderr)
        return 2
    except ValueError as exc:
        print(f"Evidence rejected. {exc}", file=sys.stderr)
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

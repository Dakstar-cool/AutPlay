"""Read the trusted host observer's counters, independently of the API cgroup."""

import json
from math import isfinite
from pathlib import Path

from autplay.domain.dispatch import STALE_SECONDS

_GAUGES = ("memory_free_bytes", "cpu_stall_percent", "memory_stall_percent", "io_stall_percent")
_IO = ("host_network", "vault", "nas")
_FIELDS = frozenset({"sampled_at", "generation", *_GAUGES, *_IO})

type Values = dict[tuple[str, str], float | None]


def pressure_file(path: Path) -> float | None:
    try:
        with path.open(encoding="ascii") as stream:
            raw = stream.read(513)
        # A truncated prefix or a last-wins duplicate can hide pressure during recovery.
        if len(raw) > 512:
            return None
        rows = [line.split() for line in raw.splitlines()]
        if not rows or rows[0][:1] != ["some"] or any(row[:1] == ["some"] for row in rows[1:]):
            return None
        fields = rows[0][1:]
        counters = dict(item.split("=", 1) for item in fields)
        if len(counters) != len(fields):
            return None
        value = float(counters["avg10"])
        if 0 <= value <= 100:
            return value
    except OSError, ValueError, KeyError:
        pass
    return None


def _unique(items: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("duplicate host field")
    return result


def _counter(value: object) -> bool:
    return type(value) is int and 0 <= value < 2**64


def _load(path: Path, now: float) -> dict[str, object]:
    if path.is_symlink() or not path.is_file():
        raise ValueError("missing host sample")
    with path.open("rb") as stream:
        raw = stream.read(4097)
    if len(raw) > 4096:
        raise ValueError("oversized host sample")
    doc = json.loads(raw, object_pairs_hook=_unique)
    if not isinstance(doc, dict) or doc.keys() != _FIELDS or not _counter(doc["generation"]):
        raise ValueError("unexpected host fields")
    at = doc["sampled_at"]
    if type(at) not in (int, float) or not 0 <= now - at < STALE_SECONDS:
        raise ValueError("stale host sample")
    for key in _GAUGES:
        value = doc[key]
        if value is None:
            continue
        if key == "memory_free_bytes":
            if not _counter(value):
                raise ValueError("invalid available memory")
        elif type(value) not in (int, float) or not 0 <= value <= 100:
            raise ValueError("invalid pressure")
    for scope in _IO:
        pair = doc[scope]
        if pair is not None and (
            not isinstance(pair, list) or len(pair) != 2 or not all(map(_counter, pair))
        ):
            raise ValueError("invalid host counters")
    return doc


class HostObservations:
    """Only for reporting. No control input, no arbitrary labels from a file."""

    def __init__(self) -> None:
        self.previous: dict[str, object] = {}
        self.last_rates: Values = {}

    def read(self, path: Path, now: float) -> Values:
        result: Values = {(key, "host"): None for key in (*_GAUGES, "age_seconds")}
        for scope in _IO:
            for direction in ("read", "write"):
                result[(f"{direction}_bytes_per_second", scope)] = None
        try:
            doc = _load(path, now)
            at = doc["sampled_at"]
            assert isinstance(at, (int, float))
            old = self.previous
            last = old.get("sampled_at", at)
            assert isinstance(last, (int, float))
            if old and (at < last or (at == last and old != doc)):
                raise ValueError("host sample out of order")
        except OSError, ValueError, OverflowError, RecursionError:
            self.previous = {}
            self.last_rates = {}
            return result
        result["age_seconds", "host"] = now - at
        for key in _GAUGES:
            value = doc[key]
            if isinstance(value, (int, float)):
                result[key, "host"] = value
        if old == doc:
            return {**result, **self.last_rates}
        self.last_rates = {}
        self.previous = doc
        elapsed = at - last
        if old.get("generation") == doc["generation"] and 0 < elapsed < STALE_SECONDS:
            for scope in _IO:
                pair, before = doc[scope], old.get(scope)
                if not isinstance(pair, list) or not isinstance(before, list):
                    continue
                if any(a < b for a, b in zip(pair, before, strict=True)):
                    continue
                for index, direction in enumerate(("read", "write")):
                    rate = (pair[index] - before[index]) / elapsed
                    if isfinite(rate):
                        self.last_rates[f"{direction}_bytes_per_second", scope] = rate
        return {**result, **self.last_rates}

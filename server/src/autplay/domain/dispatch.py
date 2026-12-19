"""Sona dispatch v1. Quotas, identity and execution fences remain authoritative."""

from dataclasses import dataclass
from math import isfinite


@dataclass(frozen=True, slots=True)
class StaticProfile:
    version: str = "sona-static-v1"
    catalog_steps: int = 1
    internet_workers: int = 1
    bulk_internet: int = 1


STATIC_PROFILE = StaticProfile()
POLICY_VERSION = "sona-shadow-v2"
INTERVAL_SECONDS = 30
STALE_SECONDS = 60
RECOVERY_INTERVALS = 3
COOLDOWN_SECONDS = 60
FIRST_AUDIO_TARGET_MS = 1500
WARM_START_OVERLOAD_MS = 1500
COLD_START_OVERLOAD_MS = 2000
FIRST_AUDIO_RECOVERY_MS = 800
type Limits = tuple[int, int, int, int, int]


def ingest_priority(source_priority: int | None) -> int:
    """Map the original server-owned selection weights, never a client priority."""
    return {2: 1, 3: 2}.get(source_priority, 3) if source_priority is not None else 3


@dataclass(frozen=True, slots=True)
class Capacity:
    """Independent class caps within one separately enforced measured resource ceiling."""

    ceiling: int
    maximum: Limits
    static: Limits
    busy: Limits
    waiting: Limits

    def __post_init__(self) -> None:
        if type(self.ceiling) is not int or self.ceiling < 1:
            raise ValueError("invalid ceiling")
        for values in (self.maximum, self.static, self.busy, self.waiting):
            if len(values) != 5 or any(type(value) is not int or value < 0 for value in values):
                raise ValueError("invalid class counts")
        if any(s > m or m > self.ceiling for s, m in zip(self.static, self.maximum, strict=True)):
            raise ValueError("unverified capacity")


@dataclass(frozen=True, slots=True)
class Pressure:
    sampled_at: float
    cpu_percent: float | None
    memory_percent: float | None
    io_stall_percent: float | None
    db_ms: float | None
    connections_free: int | None
    first_audio_ms: float | None
    seek_ms: float | None
    underruns: int | None
    cold_start: bool = False

    def band(self, now: float) -> str:
        if not isfinite(self.sampled_at) or not 0 <= now - self.sampled_at < STALE_SECONDS:
            return "expired"
        readings = (
            self.cpu_percent,
            self.memory_percent,
            self.io_stall_percent,
            self.db_ms,
            self.first_audio_ms,
            self.seek_ms,
        )
        if any(x is None or not isfinite(x) or x < 0 for x in readings):
            return "missing"
        if (
            type(self.connections_free) is not int
            or self.connections_free < 0
            or type(self.underruns) is not int
            or self.underruns < 0
            or type(self.cold_start) is not bool
        ):
            return "missing"
        if self.underruns or self.connections_free < 2:
            return "overload"
        # Only an explicitly cold window gets the extra startup allowance.
        audio_high = COLD_START_OVERLOAD_MS if self.cold_start else WARM_START_OVERLOAD_MS
        if any(
            x is not None and x >= high
            for x, high in zip(readings, (85, 85, 10, 150, audio_high, 800), strict=True)
        ):
            return "overload"
        if self.connections_free >= 4 and all(
            x is not None and x <= low
            for x, low in zip(readings, (65, 70, 3, 60, FIRST_AUDIO_RECOVERY_MS, 400), strict=True)
        ):
            return "headroom"
        return "hold"


@dataclass(frozen=True, slots=True)
class Decision:
    limits: Limits
    reason: str
    valid_until: float
    sample_at: float | None
    changed_at: float
    stable_intervals: int
    evaluated_at: float
    policy: str = POLICY_VERSION


def observe(
    capacity: Capacity,
    sample: Pressure,
    now: float,
    previous: Decision | None = None,
    *,
    static_only: bool = False,
    resume_after: float | None = None,
) -> Decision:
    """Compute one advisory decision. A replayed observation cannot extend its validity."""
    if not isfinite(now):
        raise ValueError("invalid clock")
    band = sample.band(now)

    def fallback(reason: str, *, sample_at: float | None = None) -> Decision:
        return Decision(capacity.static, reason, now, sample_at, now, 0, now)

    if static_only:
        return fallback("operator_static")
    if previous and (
        previous.policy != POLICY_VERSION
        or previous.sample_at is None
        or not all(
            isfinite(x)
            for x in (
                previous.sample_at,
                previous.valid_until,
                previous.changed_at,
                previous.evaluated_at,
            )
        )
        or not previous.sample_at <= previous.evaluated_at <= now
        or previous.valid_until > previous.sample_at + STALE_SECONDS
        or previous.changed_at > previous.evaluated_at
    ):
        previous = None
    # Invalid metrics cancel the advice, but cannot make an earlier accepted
    # window new again. Before the first valid sample there is no such boundary.
    last = previous.sample_at if previous else None
    if previous is None and resume_after is not None and 0 <= now - resume_after < STALE_SECONDS:
        # A disconnected monitor forgets its advice and recovery streak. The same
        # window may still report overload, but cannot count towards recovery.
        last = resume_after
        if band not in {"missing", "expired"} and (
            sample.sampled_at < last or (sample.sampled_at == last and band != "overload")
        ):
            return fallback("out_of_order", sample_at=last)
    if band in {"expired", "missing"}:
        return fallback(
            band, sample_at=last if last is not None and now - last < STALE_SECONDS else None
        )
    if previous and previous.reason in {"out_of_order", "expired", "missing", "ceiling_changed"}:
        if last is not None and sample.sampled_at <= last:
            return fallback("out_of_order", sample_at=last)
        previous = None
    if previous and now >= previous.valid_until:
        previous = None
    if previous and any(x > m for x, m in zip(previous.limits, capacity.maximum, strict=True)):
        return fallback("ceiling_changed", sample_at=last)
    if previous and last is not None:
        # Audio timestamps can jitter around the API timer. Count recovery only on
        # distinct windows and spaced evaluations. Fresh pressure can still interrupt
        # a streak even if the latest audio window has not rolled over yet.
        if sample.sampled_at < last:
            return fallback("out_of_order", sample_at=last)
        if band == "headroom" and (
            sample.sampled_at == last or now - previous.evaluated_at < INTERVAL_SECONDS
        ):
            return previous
    limits = previous.limits if previous else capacity.static
    changed = previous.changed_at if previous else now - COOLDOWN_SECONDS
    stable = (previous.stable_intervals if previous else 0) + 1 if band == "headroom" else 0
    reason = band
    if now - changed >= COOLDOWN_SECONDS:
        updated = list(limits)
        if band == "overload":
            for index in (4, 3, 2):
                if updated[index]:
                    updated[index] = max(0, updated[index] - 1) if index == 2 else 0
                    reason = f"reduce_p{index}"
                    break
        elif stable >= RECOVERY_INTERVALS and sum(capacity.busy) < capacity.ceiling:
            for index in (1, 2, 3, 4):
                if capacity.waiting[index] and updated[index] < capacity.maximum[index]:
                    updated[index] += 1
                    reason = f"restore_p{index}"
                    break
        if tuple(updated) != limits:
            limits = (updated[0], updated[1], updated[2], updated[3], updated[4])
            changed, stable = now, 0
    else:
        reason = "cooldown"
    return Decision(
        limits, reason, sample.sampled_at + STALE_SECONDS, sample.sampled_at, changed, stable, now
    )

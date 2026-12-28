"""Bounded Sona control loop. Never grants authority or changes measured ceilings."""

from dataclasses import dataclass, replace
from math import isfinite

from autplay.domain.dispatch import (
    COOLDOWN_SECONDS,
    INTERVAL_SECONDS,
    RECOVERY_INTERVALS,
    STALE_SECONDS,
    Pressure,
)


@dataclass(frozen=True)
class Group:
    quota: str
    memory_mib: int
    pids: int = 128


PROFILE = {
    "stream": Group("100000", 512),
    "api": Group("100000", 512),
    "mobile-api": Group("150000", 768),
    "worker-cpu": Group("150000", 1024),
    "metadata-worker": Group("50000", 768),
    "music-worker": Group("150000", 768),
    "collection-worker": Group("150000", 768),
}
REQUIRED = frozenset(PROFILE) - {"metadata-worker"}


VERSION = "sona-control-v1"
RETURN_MARGIN = 10
HOST_TTL = 15
# Recovery first restores the protected transfer, then each background class.
# Level 0 is an overloaded C with no new bulk jobs. B is a separate profile.
MAX_LEVEL = 4


@dataclass(frozen=True, slots=True)
class Envelope:
    transfer: int
    internal: int
    jobs: tuple[int, int, int, int]
    mode: str
    reason: str


@dataclass(frozen=True, slots=True)
class Control:
    version: str = VERSION
    reason: str = "operator_static"
    changed: float = 0
    sample: float = 0
    evaluated: float = 0
    deadline: float = 0
    stable: int = 0
    level: int = 0
    adjusted: float = 0
    requested: str = "B"
    applied: str = "unknown"
    checked: float = 0
    budget: str = ""
    services: dict[str, str] | None = None
    last_failure: str = ""
    writer_pid: int = 0
    writer_channel: int = 0
    assignments: bool = True
    enrichment: bool = True
    extra_internet: bool = False

    def fresh(self, now: float) -> bool:
        return (
            self.version == VERSION
            and 0 < self.sample <= self.evaluated <= now
            and now < self.deadline - RETURN_MARGIN
            and self.deadline <= self.sample + STALE_SECONDS
        )

    def confirmed(self, now: float) -> bool:
        return self.applied in ("B", "C") and 0 < self.checked <= now < self.checked + HOST_TTL

    def stop(self, now: float, reason: str) -> Control:
        return replace(
            self,
            version=VERSION,
            requested="B",
            writer_pid=0,
            writer_channel=0,
            extra_internet=False,
            level=0,
            stable=0,
            deadline=0,
            reason=reason,
            changed=now if self.requested != "B" or reason != self.reason else self.changed,
        )

    def target(self, selected: str, now: float, budget: str) -> Control:
        if selected != "C":
            return self.stop(
                now, "quota_failed" if self.applied == "partial" else "operator_static"
            )
        if not budget or budget != self.budget:
            return replace(self.stop(now, "budget_changed"), budget=budget)
        if self.version != VERSION:
            return self.stop(now, "policy_changed")
        if self.applied == "partial":
            return self.stop(now, "quota_failed")
        if not self.confirmed(now):
            return self.stop(now, "host_unconfirmed")
        if (self.requested == "C" or self.deadline) and not self.fresh(now):
            return self.stop(now, "expired")
        return self

    def envelope(self, selected: str, now: float, budget: str) -> Envelope:
        current = self.target(selected, now, budget)
        if not current.confirmed(now) or current.requested != current.applied:
            return Envelope(1, 1, (1, 0, 0, 0), "partial", current.reason)
        if current.applied == "B":
            return Envelope(1, 1, (1, 1, 1, 1), "B", current.reason)
        level = current.level
        return Envelope(
            1 + int(level >= 1),
            1 + int(level >= 4),
            (1, int(level >= 2), int(level >= 3), int(level >= 4)),
            "C",
            current.reason,
        )

    def evaluate(
        self, sample: Pressure, now: float, *, reconciled: bool, draining: bool = False
    ) -> Control:
        """Caller rechecks selection, budget epoch, host and live charges under lock."""
        band = sample.band(now)
        if band in ("missing", "expired") or not isfinite(now):
            return self.stop(now, band)
        if (
            sample.sampled_at <= self.sample
            or now < self.evaluated
            or sample.sampled_at < self.changed
        ):
            return self.stop(now, "out_of_order")
        if now >= sample.sampled_at + STALE_SECONDS - RETURN_MARGIN:
            return self.stop(now, "expired")
        if not reconciled or not self.confirmed(now) or self.applied != self.requested:
            return replace(self.stop(now, "unreconciled"), sample=sample.sampled_at, evaluated=now)
        # A pre-existing grant above the new limit can finish. Do not earn
        # recovery windows until it drains, or reopen background classes via B.
        if draining and band == "headroom":
            band = "draining"
        if band == "headroom" and self.deadline and now - self.evaluated < INTERVAL_SECONDS:
            return self
        count = self.stable + 1 if band == "headroom" else 0
        result = replace(
            self,
            reason=band,
            stable=min(count, RECOVERY_INTERVALS),
            sample=sample.sampled_at,
            evaluated=now,
            deadline=sample.sampled_at + STALE_SECONDS,
        )
        if self.requested == "B":
            if count < RECOVERY_INTERVALS:
                return result
            return replace(
                result,
                requested="C",
                reason="stable",
                stable=0,
                level=MAX_LEVEL,
                changed=now,
                adjusted=now,
            )
        if now - self.adjusted < COOLDOWN_SECONDS:
            return result
        if band == "overload" and self.level:
            return replace(result, level=self.level - 1, reason="pressure", adjusted=now)
        if count >= RECOVERY_INTERVALS and self.level < MAX_LEVEL:
            return replace(result, level=self.level + 1, reason="recovery", adjusted=now, stable=0)
        return result

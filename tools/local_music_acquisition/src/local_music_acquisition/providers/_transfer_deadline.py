"""Separate deliberate pacing from the HTTP provider's own elapsed-time limit."""

from __future__ import annotations

from time import perf_counter

from .. import network_budget

_MAX_PACING_SECONDS = 120.0


class PacingLimitExceeded(Exception):
    """The transfer cannot finish at the current rate without further local waiting."""


class TransferDeadline:
    def __init__(self, deadline: float) -> None:
        self.deadline = deadline
        self._limit = deadline + _MAX_PACING_SECONDS

    def charge(self, size: int) -> None:
        if not size or not network_budget.enabled():
            return
        start = perf_counter()
        network_budget.charge(size)
        self.deadline += perf_counter() - start
        if self.deadline > self._limit:
            # Retrying the same file at the same rate would discard and reread it forever.
            raise PacingLimitExceeded()

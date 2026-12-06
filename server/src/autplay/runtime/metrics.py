"""Low-cardinality Prometheus hooks for the API and CPU worker."""

from __future__ import annotations

from bisect import bisect_left
from collections.abc import Iterable
from dataclasses import dataclass, field
from datetime import UTC, datetime
from math import ceil, isfinite
from threading import Lock
from time import time

from prometheus_client import CONTENT_TYPE_LATEST, CollectorRegistry, Counter, Gauge, Histogram
from prometheus_client.exposition import generate_latest

_API_WINDOW_MINUTES = 30
_BUCKETS = Histogram.DEFAULT_BUCKETS


@dataclass(frozen=True, slots=True)
class ApiMetricPoint:
    started_at: datetime
    requests: int
    server_errors: int
    p95_ms: float | None


@dataclass(frozen=True, slots=True)
class ApiWindowBucket:
    minute: int
    errors: int
    counts: tuple[int, ...]
    maximum_seconds: float


@dataclass(slots=True)
class _ApiMinute:
    minute: int
    requests: int = 0
    server_errors: int = 0
    buckets: list[int] = field(default_factory=lambda: [0] * len(_BUCKETS))
    maximum_seconds: float = 0.0

    def observe(self, status_code: int, duration_seconds: float) -> None:
        self.requests += 1
        self.server_errors += int(500 <= status_code < 600)
        self.buckets[bisect_left(_BUCKETS, duration_seconds)] += 1
        self.maximum_seconds = max(self.maximum_seconds, duration_seconds)

    def p95_ms(self) -> float | None:
        rank = ceil(self.requests * 0.95)
        lower = 0.0
        cumulative = 0
        for upper, count in zip(_BUCKETS, self.buckets, strict=True):
            if count and cumulative + count >= rank:
                ceiling = min(upper, self.maximum_seconds)
                return 1000 * (lower + (ceiling - lower) * (rank - cumulative) / count)
            cumulative += count
            lower = upper
        return None


@dataclass(slots=True)
class RuntimeMetrics:
    """Own an isolated registry so application factories and tests never collide."""

    registry: CollectorRegistry = field(default_factory=CollectorRegistry)
    _http_requests: Counter = field(init=False, repr=False)
    _http_duration: Histogram = field(init=False, repr=False)
    _readiness: Gauge = field(init=False, repr=False)
    _wave_timing: Histogram = field(init=False, repr=False)
    _wave_failures: Counter = field(init=False, repr=False)
    _api_minutes: list[_ApiMinute | None] = field(
        default_factory=lambda: [None] * _API_WINDOW_MINUTES, init=False, repr=False
    )
    _api_history_lock: Lock = field(default_factory=Lock, init=False, repr=False)

    def __post_init__(self) -> None:
        self._http_requests = Counter(
            "autplay_http_requests_total",
            "Completed HTTP requests.",
            ("method", "route", "status_code"),
            registry=self.registry,
        )
        self._http_duration = Histogram(
            "autplay_http_request_duration_seconds",
            "HTTP request duration by route template.",
            ("method", "route"),
            registry=self.registry,
        )
        self._readiness = Gauge(
            "autplay_readiness",
            "Whether a required process component is ready.",
            ("component",),
            registry=self.registry,
        )
        self._wave_timing = Histogram(
            "autplay_wave_timing_milliseconds",
            "Wave timing observations without room, device, token, or URL labels.",
            ("measurement",),
            registry=self.registry,
        )
        self._wave_failures = Counter(
            "autplay_wave_failures_total",
            "Bounded Wave buffer and rejoin failures.",
            ("kind",),
            registry=self.registry,
        )

    def observe_http(
        self,
        *,
        method: str,
        route: str,
        status_code: int,
        duration_seconds: float,
        api_request: bool | None = None,
    ) -> None:
        """Record one request using only bounded, low-cardinality labels."""

        self._http_requests.labels(method, route, str(status_code)).inc()
        self._http_duration.labels(method, route).observe(duration_seconds)
        in_api_window = route.startswith("/api/v1/") if api_request is None else api_request
        if in_api_window and isfinite(duration_seconds) and duration_seconds >= 0:
            minute = int(time()) // 60
            slot = minute % _API_WINDOW_MINUTES
            with self._api_history_lock:
                sample = self._api_minutes[slot]
                if sample is None or sample.minute != minute:
                    sample = _ApiMinute(minute)
                    self._api_minutes[slot] = sample
                sample.observe(status_code, duration_seconds)

    def api_history(self) -> tuple[ApiMetricPoint, ...]:
        """Return 30 minute buckets from the same API observations as Prometheus."""
        return api_window_points(self.api_window_buckets())

    def api_window_buckets(self) -> tuple[ApiWindowBucket, ...]:
        current = int(time()) // 60
        with self._api_history_lock:
            return tuple(
                ApiWindowBucket(
                    sample.minute,
                    sample.server_errors,
                    tuple(sample.buckets),
                    sample.maximum_seconds,
                )
                for sample in self._api_minutes
                if sample is not None and current - _API_WINDOW_MINUTES < sample.minute <= current
            )

    def set_readiness(self, component: str, *, ready: bool) -> None:
        """Publish the last readiness state of one required component."""

        self._readiness.labels(component).set(1 if ready else 0)

    def observe_wave_timing(self, measurement: str, milliseconds: float) -> None:
        """Record only declared timing shapes: command_lag, start_skew, or drift."""
        if measurement not in {"command_lag", "start_skew", "drift"}:
            raise ValueError("unknown Wave timing measurement")
        self._wave_timing.labels(measurement).observe(max(0.0, milliseconds))

    def increment_wave_failure(self, kind: str) -> None:
        """Record a bounded failure category without personal identifiers."""
        if kind not in {"buffer", "rejoin"}:
            raise ValueError("unknown Wave failure kind")
        self._wave_failures.labels(kind).inc()

    def render(self) -> tuple[bytes, str]:
        """Return the registry in Prometheus' negotiated text format."""

        return generate_latest(self.registry), CONTENT_TYPE_LATEST


def api_window_points(buckets: Iterable[ApiWindowBucket]) -> tuple[ApiMetricPoint, ...]:
    """Merge aligned histograms before estimating percentiles across API processes."""
    current = int(time()) // 60
    samples: dict[int, _ApiMinute] = {}
    for bucket in buckets:
        sample = samples.setdefault(bucket.minute, _ApiMinute(bucket.minute))
        sample.buckets = [a + b for a, b in zip(sample.buckets, bucket.counts, strict=True)]
        sample.requests += sum(bucket.counts)
        sample.server_errors += bucket.errors
        sample.maximum_seconds = max(sample.maximum_seconds, bucket.maximum_seconds)
    points = []
    for minute in range(current - _API_WINDOW_MINUTES + 1, current + 1):
        started = datetime.fromtimestamp(minute * 60, UTC)
        sample_at_minute = samples.get(minute)
        points.append(
            ApiMetricPoint(
                started,
                sample_at_minute.requests,
                sample_at_minute.server_errors,
                sample_at_minute.p95_ms(),
            )
            if sample_at_minute is not None
            else ApiMetricPoint(started, 0, 0, None)
        )
    return tuple(points)


__all__ = ("ApiMetricPoint", "ApiWindowBucket", "RuntimeMetrics", "api_window_points")

"""Bounded provider orchestration for local TXT playlists."""

from __future__ import annotations

import re
import threading
import time
from collections.abc import Mapping
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, dataclass, field
from pathlib import Path

from .acquisition_policy import track_review_reasons
from .models import (
    PROVIDER_MISS_CODES,
    AcquiredArtifact,
    PlaylistItem,
    ProviderFailure,
    ProviderMiss,
)
from .network_budget import BudgetUnavailable
from .normalization import normalize_items
from .playlist import PlaylistParseError, normalize_numbered_collection, parse_playlist
from .providers._transfer_deadline import PacingLimitExceeded
from .providers.base import AcquisitionProvider, queue_source_order

MAX_PLAYLIST_TRACKS = 500
MAX_WORKERS = 4


class PlaylistDownloadError(RuntimeError):
    """Stable top-level pipeline error."""


@dataclass(frozen=True, slots=True)
class TrackOutcome:
    row_number: int
    status: str
    provider: str | None
    fallback_used: bool
    error_code: str | None = None
    artifact_ref: str | None = None
    identity_version: str | None = None
    deferred: bool = False


@dataclass(frozen=True, slots=True)
class _Attempt:
    status: str
    provider: str
    error_code: str | None = None
    artifact: AcquiredArtifact | None = None


@dataclass(slots=True)
class _ProviderLane:
    """Bound provider I/O separately from synchronized circuit and metrics state."""

    provider: AcquisitionProvider
    failure_threshold: int | None
    parallelism: int = 1
    budget_blocked: threading.Event = field(default_factory=threading.Event)
    lock: threading.Lock = field(default_factory=threading.Lock)
    slots: threading.BoundedSemaphore = field(init=False)
    probe_active: bool = False
    epoch: int = 0
    consecutive_failures: int = 0
    terminal_failures: int = 0
    circuit_open: bool = False
    cooldown_seconds: float | None = None
    opened_at: float = 0.0
    requests: int = 0
    first_requests: int = 0
    first_downloaded: int = 0
    misses: int = 0
    downloaded: int = 0
    deferred: int = 0
    request_seconds: float = 0.0
    wait_seconds: float = 0.0
    cached_misses: int = 0

    def __post_init__(self) -> None:
        self.slots = threading.BoundedSemaphore(self.parallelism)

    def invoke(self, item: PlaylistItem, output_directory: Path, *, first: bool) -> _Attempt:
        cached = getattr(self.provider, "cached_miss", None)
        if callable(cached) and cached(item):
            with self.lock:
                self.cached_misses += 1
            return _Attempt(
                "miss", self.provider.name, f"{self.provider.name}.exact_match_not_found"
            )
        waiting = time.monotonic()
        with self.slots:
            with self.lock:
                self.wait_seconds += time.monotonic() - waiting
                if self.budget_blocked.is_set():
                    self.deferred += 1
                    return _Attempt("deferred", self.provider.name, "network_budget_unavailable")
                probe = self.circuit_open
                if probe:
                    if (
                        self.probe_active
                        or self.cooldown_seconds is None
                        or time.monotonic() < (self.opened_at + self.cooldown_seconds)
                    ):
                        self.deferred += 1
                        return _Attempt(
                            "deferred", self.provider.name, f"{self.provider.name}.circuit_open"
                        )
                    self.probe_active = True
                epoch = self.epoch
                self.requests += 1
                self.first_requests += int(first)
            started = time.monotonic()
            try:
                attempt = self._acquire(item, output_directory)
                with self.lock:
                    self._record(attempt, probe=probe, epoch=epoch)
                    self.first_downloaded += int(first and attempt.status == "downloaded")
                return attempt
            except BudgetUnavailable:
                # Local backpressure is neither a provider error nor a successful probe.
                self.budget_blocked.set()
                with self.lock:
                    self.deferred += 1
                return _Attempt("deferred", self.provider.name, "network_budget_unavailable")
            finally:
                with self.lock:
                    self.request_seconds += time.monotonic() - started
                    if probe:
                        self.probe_active = False

    def _acquire(self, item: PlaylistItem, output_directory: Path) -> _Attempt:
        try:
            artifact = self.provider.acquire(item, output_directory)
        except ProviderMiss as error:
            if error.provider != self.provider.name or error.code not in PROVIDER_MISS_CODES:
                return _Attempt(
                    "failure", self.provider.name, f"{self.provider.name}.result_invalid"
                )
            return _Attempt("miss", self.provider.name, str(error))
        except ProviderFailure as error:
            code = error.code if error.provider == self.provider.name else "result_invalid"
            return _Attempt("failure", self.provider.name, f"{self.provider.name}.{code}")
        except OSError:
            return _Attempt(
                "failure", self.provider.name, f"{self.provider.name}.operational_failure"
            )
        if (
            artifact.provider != self.provider.name
            or re.fullmatch(r"sha256:[0-9a-f]{12}", artifact.artifact_ref) is None
        ):
            return _Attempt("failure", self.provider.name, f"{self.provider.name}.result_invalid")
        return _Attempt("downloaded", self.provider.name, artifact=artifact)

    def _record(self, attempt: _Attempt, *, probe: bool, epoch: int) -> None:
        if attempt.status != "failure":
            if self.epoch == epoch and (not self.circuit_open or probe):
                self.consecutive_failures = 0
                self.circuit_open = False
            if attempt.status == "miss":
                self.misses += 1
            else:
                self.downloaded += 1
            return
        self.consecutive_failures += 1
        self.terminal_failures += 1
        if probe or (
            self.failure_threshold is not None
            and self.consecutive_failures >= self.failure_threshold
        ):
            self.circuit_open = True
            self.opened_at = time.monotonic()
            self.epoch += 1


class DownloadSession:
    """Reusable ordered lanes for a durable queue; no persistence or network on construction."""

    def __init__(
        self,
        providers: tuple[AcquisitionProvider, ...],
        rights_confirmed: frozenset[str],
        *,
        failure_threshold: int = 2,
        cooldown_seconds: float = 60,
        provider_concurrency: Mapping[str, int] | None = None,
        source_order: str = "ordered",
    ) -> None:
        if not providers:
            raise PlaylistDownloadError("providers_empty")
        names = [provider.name for provider in providers]
        if len(names) != len(set(names)) or any(
            re.fullmatch(r"[a-z][a-z0-9_]{0,31}", name) is None for name in names
        ):
            raise PlaylistDownloadError("provider_names_invalid")
        if not 1 <= failure_threshold <= 100 or not 1 <= cooldown_seconds <= 3600:
            raise PlaylistDownloadError("provider_retry_policy_invalid")
        for provider in providers:
            if provider.requires_rights_confirmation and provider.name not in rights_confirmed:
                raise PlaylistDownloadError(f"{provider.name}_rights_confirmation_required")
        concurrency = dict(provider_concurrency or {})
        if set(concurrency) - set(names) or any(
            type(concurrency.get(provider.name, 1)) is not int
            or not 1
            <= concurrency.get(provider.name, 1)
            <= min(2, getattr(provider, "max_parallelism", 1))
            for provider in providers
        ):
            raise PlaylistDownloadError("provider_concurrency_invalid")
        self.rotation_size = 1
        if source_order != "ordered":
            order = queue_source_order(names, source_order)
            providers = tuple(sorted(providers, key=lambda p: order.index(p.name)))
            self.rotation_size = len(names)
        self.budget_blocked = threading.Event()
        self.lanes = tuple(
            _ProviderLane(
                provider,
                failure_threshold,
                budget_blocked=self.budget_blocked,
                parallelism=concurrency.get(provider.name, 1),
                cooldown_seconds=cooldown_seconds,
            )
            for provider in providers
        )

    @property
    def available(self) -> bool:
        return not self.budget_blocked.is_set() and any(
            not lane.circuit_open
            or time.monotonic() >= lane.opened_at + (lane.cooldown_seconds or 0)
            for lane in self.lanes
        )

    def download(
        self, item: PlaylistItem, output_directory: Path, *, turn: int = 0
    ) -> TrackOutcome:
        # Rotate references, keeping the same semaphores, circuit breakers and counters.
        start = turn % self.rotation_size
        lanes = self.lanes
        if start:
            lanes = lanes[start:] + lanes[:start]
        return _download_item(item, output_directory, lanes, continue_on_provider_failure=True)

    def metrics(self) -> dict[str, dict[str, int | float | bool]]:
        """Aggregate only: no track metadata, URLs, credentials or exception text."""
        return {
            lane.provider.name: {
                "requests": lane.requests,
                "first_requests": lane.first_requests,
                "first_downloaded": lane.first_downloaded,
                "misses": lane.misses,
                "downloaded": lane.downloaded,
                "failures": lane.terminal_failures,
                "deferred": lane.deferred,
                "circuit_open": lane.circuit_open,
                "request_seconds": round(lane.request_seconds, 3),
                "wait_seconds": round(lane.wait_seconds, 3),
                "cached_misses": lane.cached_misses,
                "parallelism": lane.parallelism,
            }
            for lane in self.lanes
        }


def _read_items(
    input_file: Path, *, normalize_numbered: bool, normalization_catalog: Path | None = None
) -> tuple[list[PlaylistItem], int]:
    try:
        payload = input_file.read_bytes()
        if normalize_numbered:
            payload, _stats = normalize_numbered_collection(payload)
        parsed = parse_playlist(payload)
    except OSError as error:
        raise PlaylistDownloadError("playlist_file_unavailable") from error
    except PlaylistParseError as error:
        raise PlaylistDownloadError(str(error)) from error
    rows, _changes = normalize_items(parsed.rows, catalog_path=normalization_catalog)
    return list(rows), sum(row.error_code is not None for row in rows)


def _download_item(
    item: PlaylistItem,
    output_directory: Path,
    lanes: tuple[_ProviderLane, ...],
    *,
    continue_on_provider_failure: bool,
    stop: threading.Event | None = None,
) -> TrackOutcome:
    if item.error_code is not None:
        return TrackOutcome(item.row_number, "invalid_input", None, False, item.error_code)
    reasons = track_review_reasons(
        item.expected_duration_seconds if item.expected_duration_seconds is not None else 1,
        item.title,
        item.album,
        reference=item.expected_duration_seconds,
    )
    if reasons:
        return TrackOutcome(item.row_number, "invalid_input", None, False, reasons[0])

    last_miss: _Attempt | None = None
    last_failure: _Attempt | None = None
    last_deferred: _Attempt | None = None
    for index, lane in enumerate(lanes):
        if stop is not None and stop.is_set():
            return TrackOutcome(item.row_number, "failed", None, False, "download_interrupted")
        try:
            attempt = lane.invoke(item, output_directory, first=index == 0)
        except PacingLimitExceeded:
            # This file needs a different local policy. Leave other rows and sources available.
            return TrackOutcome(
                item.row_number,
                "needs_review",
                lane.provider.name,
                index > 0,
                "network_budget_wait_exceeded",
            )
        if attempt.status == "deferred":
            last_deferred = attempt
            if attempt.error_code == "network_budget_unavailable":
                break
            continue
        if attempt.status == "miss":
            last_miss = attempt
            continue
        if attempt.status == "failure":
            last_failure = attempt
            if continue_on_provider_failure:
                continue
            return TrackOutcome(
                item.row_number,
                "failed",
                attempt.provider,
                index > 0,
                attempt.error_code,
            )
        assert attempt.artifact is not None
        return TrackOutcome(
            item.row_number,
            "downloaded",
            attempt.provider,
            index > 0,
            artifact_ref=attempt.artifact.artifact_ref,
            identity_version=attempt.artifact.identity_version,
        )

    if last_failure is not None:
        return TrackOutcome(
            item.row_number,
            "failed",
            last_failure.provider,
            len(lanes) > 1,
            last_failure.error_code,
        )
    if last_deferred is not None:
        return TrackOutcome(
            item.row_number,
            "failed",
            last_deferred.provider,
            len(lanes) > 1,
            last_deferred.error_code,
            deferred=True,
        )
    assert last_miss is not None
    return TrackOutcome(
        item.row_number,
        "not_found",
        last_miss.provider,
        len(lanes) > 1,
        last_miss.error_code,
    )


def download_playlist(
    input_file: Path,
    output_directory: Path,
    *,
    providers: tuple[AcquisitionProvider, ...],
    rights_confirmed: frozenset[str] = frozenset(),
    normalize_numbered: bool = False,
    normalization_catalog: Path | None = None,
    max_workers: int = 1,
    continue_on_provider_failure: bool = False,
    provider_failure_threshold: int = 3,
    stop: threading.Event | None = None,
) -> dict[str, object]:
    """Acquire rows with ordered fallback and optional provider-lane parallelism."""

    if not providers:
        raise PlaylistDownloadError("providers_empty")
    if not 1 <= max_workers <= MAX_WORKERS:
        raise PlaylistDownloadError("max_workers_invalid")
    if not 1 <= provider_failure_threshold <= 100:
        raise PlaylistDownloadError("provider_failure_threshold_invalid")
    names = [provider.name for provider in providers]
    if len(names) != len(set(names)):
        raise PlaylistDownloadError("provider_names_duplicate")
    for provider in providers:
        if provider.requires_rights_confirmation and provider.name not in rights_confirmed:
            raise PlaylistDownloadError(f"{provider.name}_rights_confirmation_required")

    items, malformed_count = _read_items(
        input_file,
        normalize_numbered=normalize_numbered,
        normalization_catalog=normalization_catalog,
    )
    if sum(item.error_code is None for item in items) > MAX_PLAYLIST_TRACKS:
        raise PlaylistDownloadError("playlist_track_limit_exceeded")

    threshold = provider_failure_threshold if continue_on_provider_failure else None
    lanes = tuple(_ProviderLane(provider, threshold) for provider in providers)
    if max_workers == 1:
        outcomes = [
            _download_item(
                item,
                output_directory,
                lanes,
                continue_on_provider_failure=continue_on_provider_failure,
                stop=stop,
            )
            for item in items
        ]
    else:
        with ThreadPoolExecutor(max_workers=max_workers, thread_name_prefix="acquisition") as pool:
            outcomes = list(
                pool.map(
                    lambda item: _download_item(
                        item,
                        output_directory,
                        lanes,
                        continue_on_provider_failure=continue_on_provider_failure,
                        stop=stop,
                    ),
                    items,
                )
            )

    provider_counts = {
        name: sum(
            outcome.status == "downloaded" and outcome.provider == name for outcome in outcomes
        )
        for name in names
    }
    downloaded = sum(outcome.status == "downloaded" for outcome in outcomes)
    summary: dict[str, object] = {
        "requested": len(outcomes),
        "downloaded": downloaded,
        "failed": len(outcomes) - downloaded,
        "malformed": malformed_count,
        "provider_downloaded": provider_counts,
        "provider_terminal_failures": {
            lane.provider.name: lane.terminal_failures for lane in lanes
        },
        "provider_circuit_open": {lane.provider.name: lane.circuit_open for lane in lanes},
        "max_workers": max_workers,
        "continue_on_provider_failure": continue_on_provider_failure,
        "outcomes": [asdict(outcome) for outcome in outcomes],
    }
    summary.update({f"{name}_downloaded": count for name, count in provider_counts.items()})
    return summary

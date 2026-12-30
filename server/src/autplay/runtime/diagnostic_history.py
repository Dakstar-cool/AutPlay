"""Safe, low-cardinality events shared by the API, Android reports and Web Admin."""

from __future__ import annotations

import asyncio
import logging
import re
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager, suppress
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from threading import Lock
from typing import Final, Protocol
from uuid import UUID, uuid4

from .api_diagnostics import REASONS, STAGES, ApiDiagnostic

NETWORK_REASONS: Final = frozenset(
    {"dns", "tls", "offline", "timeout", "disconnect", "unreachable"}
)
HISTORY_REASONS: Final = NETWORK_REASONS | REASONS
NON_ERRORS: Final = frozenset({"ok", "login_probe"})
VERSION_HEADER: Final = "x-autplay-android-version"
_VERSION: Final = re.compile(r"(?:0|[1-9][0-9]{0,2})(?:\.(?:0|[1-9][0-9]{0,2})){2}")


def valid_version(value: object) -> bool:
    return isinstance(value, str) and _VERSION.fullmatch(value) is not None


@dataclass(frozen=True, slots=True)
class DiagnosticSample:
    minute: int
    source: str
    stage: str
    reason: str
    status: int
    version: str
    count: int
    last_second: int
    max_ms: int

    @property
    def last_at(self) -> datetime:
        return datetime.fromtimestamp(self.minute * 60 + self.last_second, UTC)


@dataclass(frozen=True, slots=True)
class DiagnosticFilter:
    days: int = 7
    source: str = ""
    stage: str = ""
    reason: str = ""
    version: str = ""

    def __post_init__(self) -> None:
        if (
            self.days not in (7, 30)
            or self.source not in ("", "api", "android")
            or (self.stage and self.stage not in STAGES)
            or (self.reason not in ("", "errors") and self.reason not in HISTORY_REASONS)
            or (self.version not in ("", "unknown") and not valid_version(self.version))
        ):
            raise ValueError("invalid diagnostic filter")


@dataclass(frozen=True, slots=True)
class DiagnosticReport:
    rows: tuple[DiagnosticSample, ...]
    versions: tuple[str, ...]
    total: int
    errors: int
    groups: int
    daily: tuple[tuple[str, int, int], ...]


class DiagnosticStore(Protocol):
    def append(
        self,
        samples: tuple[DiagnosticSample, ...],
        *,
        batch_id: UUID | None = None,
        flush_id: UUID | None = None,
    ) -> bool: ...

    def report(self, filters: DiagnosticFilter) -> DiagnosticReport: ...

    def recent(self) -> tuple[DiagnosticSample, ...]: ...

    def purge(self) -> None: ...


_LOG = logging.getLogger("autplay.diagnostics")
_MAX_PENDING: Final = 128
_FLUSH_SECONDS: Final = 15
_MAX_ATTEMPTS: Final = 4
ALERT_THRESHOLD: Final = 5


def active_alerts(store: DiagnosticStore) -> tuple[DiagnosticSample, ...]:
    """Same failure on the same stage, even across versions and HTTP codes."""
    groups: dict[tuple[str, str, str], DiagnosticSample] = {}
    for row in store.recent():
        if row.reason in NON_ERRORS:
            continue
        key = (row.source, row.stage, row.reason)
        previous = groups.get(key)
        if previous is not None:
            row = replace(
                max((previous, row), key=lambda r: (r.minute, r.last_second)),
                count=previous.count + row.count,
                version=row.version if row.version == previous.version else "mixed",
                status=row.status if row.status == previous.status else 0,
                max_ms=max(row.max_ms, previous.max_ms),
            )
        groups[key] = row
    return tuple(
        sorted(
            (row for row in groups.values() if row.count >= ALERT_THRESHOLD),
            key=lambda r: (r.count, r.minute, r.last_second),
            reverse=True,
        )[:5]
    )


class DiagnosticRecorder:
    """One bounded writer per process. No database or network work on the request path."""

    def __init__(self, store: DiagnosticStore) -> None:
        self._store = store
        self._lock = Lock()
        self._rows: dict[tuple[int, str, str, int, str], DiagnosticSample] = {}
        self._overflow = False
        self._batch: tuple[DiagnosticSample, ...] = ()
        self._flush_id = uuid4()
        self._attempts = 0

    def observe(self, minute: int, item: ApiDiagnostic, version: str) -> None:
        if not valid_version(version):
            version = "unknown"
        key = (minute, item.stage, item.reason, item.status, version)
        with self._lock:
            previous = self._rows.get(key)
            if previous is None and len(self._rows) >= _MAX_PENDING:
                self._overflow = True
                return
            self._rows[key] = DiagnosticSample(
                minute,
                "api",
                item.stage,
                item.reason,
                item.status,
                version,
                item.requests + (previous.count if previous else 0),
                max(item.last_second, previous.last_second if previous else 0),
                max(item.max_ms, previous.max_ms if previous else 0),
            )

    def flush(self) -> None:
        """Only the background task calls this. Keep ambiguous writes idempotent."""
        if not self._batch:
            with self._lock:
                self._batch = tuple(self._rows.values())
                self._rows.clear()
                overflow, self._overflow = self._overflow, False
            if overflow:
                _LOG.warning("diagnostics_buffer_full")
            if not self._batch:
                return
            self._flush_id = uuid4()
            self._attempts = 0
        try:
            if not self._store.append(self._batch, flush_id=self._flush_id):
                _LOG.warning("diagnostics_storage_limit")
        except Exception:
            # Never include SQL, parameters or exception text in operational logs.
            self._attempts += 1
            _LOG.warning("diagnostics_write_unavailable")
            if self._attempts < _MAX_ATTEMPTS:
                return
        self._batch = ()

    async def _run(self, stopped: asyncio.Event) -> None:
        loop = asyncio.get_running_loop()
        purge_after = loop.time() + _FLUSH_SECONDS
        while not stopped.is_set():
            with suppress(TimeoutError):
                await asyncio.wait_for(stopped.wait(), timeout=_FLUSH_SECONDS)
            if stopped.is_set():
                break
            await asyncio.to_thread(self.flush)
            if loop.time() >= purge_after:
                try:
                    await asyncio.to_thread(self._store.purge)
                except Exception:
                    _LOG.warning("diagnostics_purge_unavailable")
                purge_after = loop.time() + 3600
        # A previous ambiguous write and newer observations can coexist.
        await asyncio.to_thread(self.flush)
        if not self._batch and self._rows:
            await asyncio.to_thread(self.flush)


@asynccontextmanager
async def recording(recorder: DiagnosticRecorder | None) -> AsyncIterator[None]:
    if recorder is None:
        yield
        return
    stopped = asyncio.Event()
    task = asyncio.create_task(recorder._run(stopped))
    try:
        yield
    finally:
        stopped.set()
        await task

"""Opt-in, read-only Sona pressure samples. Never issues grants or changes quotas."""

import asyncio
import json
from datetime import datetime
from math import isfinite, nan
from pathlib import Path
from time import monotonic, time
from typing import NamedTuple

from prometheus_client import CollectorRegistry, Gauge
from sqlalchemy import Engine, func, select, text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session, load_only

from autplay.adapters.postgresql.dispatch_limits import JOB_CLASS_SQL, admission_tier
from autplay.adapters.postgresql.internal_io import internal_io_policy, internal_io_usage
from autplay.adapters.postgresql.models import JobRow
from autplay.adapters.postgresql.models.resource_admission import (
    ResourceAdmissionRow,
    ResourceQuotaPolicyRow,
)
from autplay.adapters.postgresql.resource_admission import SqlAlchemyResourceAdmissionRepository
from autplay.application.acquisition_progress import receipt
from autplay.domain.dispatch import (
    FIRST_AUDIO_TARGET_MS,
    INTERVAL_SECONDS,
    POLICY_VERSION,
    STALE_SECONDS,
    STATIC_PROFILE,
    Capacity,
    Decision,
    Pressure,
    observe,
)
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.runtime.host_observations import HostObservations, pressure_file
from autplay.runtime.worker_health import CgroupWorkerSampler

_QUEUE = text(f"""
SELECT {JOB_CLASS_SQL} AS class_id, count(*) AS ready,
       max(extract(epoch FROM now()-j.scheduled_at)) AS oldest
FROM jobs.job j
WHERE j.state IN ('QUEUED','RETRY_WAIT') AND j.scheduled_at<=now()
  AND j.cancel_requested_at IS NULL
  AND (NOT j.resource_waiting OR j.resource_wake_until>now())
  AND NOT EXISTS (
      SELECT 1 FROM jobs.job_dependency d JOIN jobs.job p ON p.job_id=d.depends_on_job_id
      WHERE d.job_id=j.job_id AND (p.state NOT IN ('COMPLETED','FAILED','CANCELLED')
        OR (d.dependency_policy='REQUIRE_SUCCESS' AND p.state<>'COMPLETED')))
GROUP BY 1
""")


class AudioWindow(NamedTuple):
    sampled_at: float
    first_audio_ms: float
    seek_ms: float
    underruns: int
    cold_start: bool


def _unique_fields(pairs: list[tuple[str, object]]) -> dict[str, object]:
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("duplicate audio field")
    return fields


def audio_window(path: Path | None, now: float) -> AudioWindow | None:
    """Only operator-provided, aggregate windows, never song or listener identifiers."""
    if path is None:
        return None
    try:
        if path.is_symlink() or not path.is_file():
            return None
        with path.open("rb") as stream:
            raw = stream.read(4097)
        if len(raw) > 4096:
            return None
        data = json.loads(raw, object_pairs_hook=_unique_fields)
        if not isinstance(data, dict):
            return None
        cold_start = data.pop("cold_start", False)
        if type(cold_start) is not bool:
            return None
        if set(data) != {"sampled_at", "first_audio_ms", "seek_ms", "underruns"}:
            return None
        if any(
            type(value) not in (int, float) or not isfinite(value) or value < 0
            for value in data.values()
        ):
            return None
        if type(data["underruns"]) is not int or not 0 <= now - data["sampled_at"] < STALE_SECONDS:
            return None
        return AudioWindow(**data, cold_start=cold_start)
    except OSError, ValueError, OverflowError, RecursionError:
        return None


def stall(root: Path, resource: str) -> float | None:
    return pressure_file(root / f"{resource}.pressure")


type DeviceCounters = dict[str, tuple[int, int]]


def _counter(field: str) -> int:
    if not field.isdecimal() or (value := int(field)) >= 2**64:
        raise ValueError("invalid unsigned counter")
    return value


def _device_counters(kind: str, raw: str) -> DeviceCounters:
    devices: DeviceCounters = {}
    for line in raw.splitlines():
        if kind == "network":
            name, sep, tail = line.partition(":")
            device = name.strip()
            if not sep and device.startswith(("Inter-|", "face |")):
                continue
            if not sep or not device or "/" in device or any(c.isspace() for c in device):
                raise ValueError("invalid network device")
            if device == "lo":
                continue
            fields = tail.split()
            read, write = fields[0], fields[8]
        else:
            name, *entries = line.split()
            major, minor = name.split(":")
            device = f"{_counter(major)}:{_counter(minor)}"
            stats = dict(pair.split("=", 1) for pair in entries)
            if len(stats) != len(entries):
                raise ValueError("duplicate block counter")
            read, write = stats["rbytes"], stats["wbytes"]
        if device in devices:
            raise ValueError("duplicate device")
        devices[device] = _counter(read), _counter(write)
    if not devices:
        raise ValueError("counter unavailable")
    return devices


class ByteRates:
    """Deltas for the local network namespace and cgroup. Counter resets break continuity."""

    def __init__(self) -> None:
        self.last: dict[str, tuple[float, DeviceCounters]] = {}

    def read(self, kind: str, path: Path, at: float) -> tuple[float | None, float | None]:
        try:
            with path.open(encoding="ascii") as stream:
                raw = stream.read(65537)
            if len(raw) > 65536:
                raise ValueError("truncated sample")
            values = _device_counters(kind, raw)
        except OSError, ValueError, KeyError, IndexError:
            self.last.pop(kind, None)
            return None, None
        before = self.last.get(kind)
        self.last[kind] = (at, values)
        if before is None:
            return None, None
        then, previous = before
        elapsed = at - then
        if not 0 < elapsed < STALE_SECONDS or previous.keys() != values.keys():
            return None, None
        # A rise on one device can hide a reset on another in the aggregate.
        reads = writes = 0
        for device, (read, write) in values.items():
            old_read, old_write = previous[device]
            if read < old_read or write < old_write:
                return None, None
            reads += read - old_read
            writes += write - old_write
        return reads / elapsed, writes / elapsed


type Readings = dict[tuple[str, str], float | None]
type Snapshot = tuple[Readings, Capacity | None, Pressure]


class DispatchMonitor:
    def __init__(
        self,
        engine: Engine,
        registry: CollectorRegistry,
        *,
        shadow: bool,
        audio_sample: Path | None = None,
        host_sample: Path | None = None,
        root: Path = Path("/sys/fs/cgroup"),
    ) -> None:
        self.engine, self.shadow, self.path, self.root = engine, shadow, audio_sample, root
        self.sampler = CgroupWorkerSampler(root=root)
        self.rates = ByteRates()
        self.host_sample = host_sample
        self.host = HostObservations()
        self.previous: Decision | None = None
        self._last_sample_at: float | None = None
        self.gauge = Gauge(
            "autplay_dispatch_sample",
            "Static profile and latest advisory samples",
            ("signal", "scope"),
            registry=registry,
        )
        self.reasons = Gauge(
            "autplay_dispatch_shadow",
            "Advisory transfer policy only",
            ("version", "reason"),
            registry=registry,
        )
        self.last_reason: str | None = None

    def _set(self, signal: str, value: float | None, scope: str = "api") -> None:
        self.gauge.labels(signal, scope).set(value if value is not None else nan)

    def _collect(self) -> Snapshot:
        # The worker thread never writes to the registry. A cancelled or timed-out
        # read cannot overwrite a failure signal or a newer decision.
        readings: Readings = {}

        def record(signal: str, value: float | None, scope: str = "api") -> None:
            readings[(signal, scope)] = value

        local = self.sampler.sample()
        instant = monotonic()
        rx, tx = self.rates.read("network", Path("/proc/net/dev"), instant)
        reads, writes = self.rates.read("block", self.root / "io.stat", instant)
        record("read_bytes_per_second", rx, "api_network")
        record("write_bytes_per_second", tx, "api_network")
        record("read_bytes_per_second", reads, "api_cgroup")
        record("write_bytes_per_second", writes, "api_cgroup")
        memory = None
        if local.memory_limit_bytes and local.memory_bytes is not None:
            memory = 100 * local.memory_bytes / local.memory_limit_bytes
            record("memory_free_bytes", max(0, local.memory_limit_bytes - local.memory_bytes))
        else:
            record("memory_free_bytes", None)
        record("cpu_percent", local.cpu_percent)
        record("memory_percent", memory)
        disk = stall(self.root, "io")
        record("io_stall_percent", disk)
        record("cpu_stall_percent", stall(self.root, "cpu"))
        record("memory_stall_percent", stall(self.root, "memory"))
        record("catalog_steps", STATIC_PROFILE.catalog_steps, STATIC_PROFILE.version)
        start = monotonic()
        with Session(self.engine) as session:
            session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
            session.execute(text("SET LOCAL statement_timeout = '2s'"))
            now = session.scalar(select(func.clock_timestamp()))
            if not isinstance(now, datetime):
                raise ValueError("clock unavailable")
            db_ms = (monotonic() - start) * 1000
            free = int(
                session.execute(
                    text("""
                SELECT greatest(0,current_setting('max_connections')::int
                    -current_setting('superuser_reserved_connections')::int
                    -current_setting('reserved_connections')::int-count(*))
                FROM pg_stat_activity WHERE backend_type='client backend'
            """)
                ).scalar_one()
            )
            ready = {
                int(r.class_id): (int(r.ready), float(r.oldest)) for r in session.execute(_QUEUE)
            }
            running = session.scalars(
                select(JobRow)
                .options(
                    load_only(
                        JobRow.state,
                        JobRow.checkpoint,
                        JobRow.heartbeat_at,
                        JobRow.lease_deadline,
                        JobRow.attempt_count,
                        JobRow.cancel_requested_at,
                    )
                )
                .where(JobRow.state == "RUNNING", JobRow.job_type == "music.internet.acquire")
            )
            progress = [receipt(job, now) for job in running]
            record(
                "recovery_pending",
                sum(p["state"] == "RECOVERY_PENDING" for p in progress),
                "internet",
            )
            record(
                "overdue", sum(p.get("review") == "progress_overdue" for p in progress), "internet"
            )
            quota = session.get(ResourceQuotaPolicyRow, 1)
            maximum = quota.global_transfers if quota else None
            record("limit", maximum, "transfer")
            record("limit", quota.global_playbacks if quota else None, "playback")
            record("charged", internal_io_usage(session), "internal_io")
            try:
                policy = internal_io_policy(session)
                record("limit", policy.active_limit, "internal_io")
            except ResourceAdmissionError:
                record("limit", None, "internal_io")
            charged = SqlAlchemyResourceAdmissionRepository.charged(now)
            row = ResourceAdmissionRow
            tier = admission_tier()
            totals = session.execute(
                select(
                    row.kind,
                    tier,
                    func.count().filter(charged),
                    func.count().filter(
                        row.state == "WAITING",
                        (row.waiting_until > now)
                        | ((row.waiting_until.is_(None)) & row.job_id.is_not(None)),
                    ),
                )
                .select_from(row)
                .outerjoin(JobRow, JobRow.job_id == row.job_id)
                .group_by(row.kind, tier)
            ).all()
        occupancy: dict[str, tuple[int, int]] = {}
        busy = [0] * 5
        pending_by_class = [0] * 5
        for kind, index, used, waiting in totals:
            old = occupancy.get(kind.lower(), (0, 0))
            occupancy[kind.lower()] = (old[0] + used, old[1] + waiting)
            busy[index] = used
            pending_by_class[index] = waiting
        for index in range(5):
            record("charged", busy[index], f"p{index}")
            record("waiting", pending_by_class[index], f"p{index}")
        for scope in ("transfer", "playback"):
            count, pending = occupancy.get(scope, (0, 0))
            record("charged", count, scope)
            record("waiting", pending, scope)
        for index in range(1, 5):
            count, oldest = ready.get(index, (0, None))
            record("ready", count, f"p{index}")
            record("oldest_seconds", oldest, f"p{index}")
        wall = time()
        if self.host_sample is not None:
            readings.update(self.host.read(self.host_sample, wall))
        audio = audio_window(self.path, wall)
        record("db_ms", db_ms)
        record("connections_free", free)
        record("first_audio_ms", audio.first_audio_ms if audio else None)
        record("cold_start", int(audio.cold_start) if audio else None)
        record(
            "first_audio_over_target",
            int(audio.first_audio_ms > FIRST_AUDIO_TARGET_MS) if audio else None,
        )
        record("seek_ms", audio.seek_ms if audio else None)
        record("underruns", audio.underruns if audio else None)
        record("audio_age_seconds", wall - audio.sampled_at if audio else None)
        record("sampled_at", wall)
        pressure = Pressure(
            audio.sampled_at if audio else wall,
            local.cpu_percent,
            memory,
            disk,
            db_ms,
            free,
            audio.first_audio_ms if audio else None,
            audio.seek_ms if audio else None,
            audio.underruns if audio else None,
            cold_start=audio.cold_start if audio else False,
        )
        workload = None
        if maximum is not None and self.shadow:
            limits = (0, maximum, min(1, maximum), min(1, maximum), 0)
            workload = Capacity(
                maximum,
                limits,
                limits,
                (0, busy[1], busy[2], busy[3], 0),
                (0, pending_by_class[1], pending_by_class[2], pending_by_class[3], 0),
            )
        return readings, workload, pressure

    def _publish(self, snapshot: Snapshot) -> None:
        readings, workload, pressure = snapshot
        for (signal, scope), value in readings.items():
            self._set(signal, value, scope)
        if self.shadow:
            now = time()
            if workload is None:
                self.previous = None
                self._reason("unconfigured")
                self._clear_suggestions()
            elif self._last_sample_at is not None and now < self._last_sample_at:
                # Wall time moved behind a window we already accepted. Discard
                # advice, but keep the timestamp across gaps and clock changes.
                self.previous = None
                self._reason("out_of_order")
                self._clear_suggestions()
            else:
                self.previous = observe(
                    workload, pressure, now, self.previous, resume_after=self._last_sample_at
                )
                if self.previous.sample_at is not None:
                    self._last_sample_at = self.previous.sample_at
                self._reason(self.previous.reason)
                for index, value in enumerate(self.previous.limits):
                    self._set("suggested_transfer_limit", value, f"p{index}")
                self._set("valid_until", self.previous.valid_until)
        self._set("available", 1)

    def pressure(self) -> Pressure:
        """Share measurement only. The shadow policy has no write or grant path."""
        return self._collect()[2]

    def sample(self) -> None:
        self._publish(self._collect())

    def _invalidate(self, reason: str) -> None:
        self.previous = None
        self.gauge.clear()
        self._set("available", 0)
        if self.shadow:
            self._reason(reason)
            self._clear_suggestions()

    def _clear_suggestions(self) -> None:
        for index in range(5):
            self._set("suggested_transfer_limit", None, f"p{index}")
        self._set("valid_until", None)

    def _reason(self, reason: str) -> None:
        if self.last_reason and self.last_reason != reason:
            self.reasons.remove(POLICY_VERSION, self.last_reason)
        self.last_reason = reason
        self.reasons.labels(POLICY_VERSION, reason).set(1)

    async def _tick(self) -> None:
        pending = asyncio.create_task(asyncio.to_thread(self._collect))
        try:
            done, _ = await asyncio.wait({pending}, timeout=INTERVAL_SECONDS)
            if not done:
                # Do not keep allocating database connections behind a hung read.
                self._invalidate("unavailable")
                await pending
                return
            self._publish(pending.result())
        except SQLAlchemyError, ValueError, ArithmeticError, OSError, ResourceAdmissionError:
            self._invalidate("unavailable")
        finally:
            pending.cancel()

    async def run(self) -> None:
        try:
            while True:
                await self._tick()
                await asyncio.sleep(INTERVAL_SECONDS)
        finally:
            self._invalidate("stopped")

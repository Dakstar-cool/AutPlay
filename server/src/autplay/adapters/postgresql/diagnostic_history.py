"""Shared, bounded history of anonymous API and Android observations."""

from __future__ import annotations

from collections import defaultdict
from dataclasses import asdict, replace
from uuid import UUID

from sqlalchemy import Connection, Engine, text

from autplay.runtime.diagnostic_history import DiagnosticFilter, DiagnosticReport, DiagnosticSample

_DAY = 1440
_BATCH_TTL = {"api": 3600, "android": 7 * 86400}
_GROUPS_PER_MINUTE = 128
_VERSIONS_PER_MINUTE = 16
_PURGE_LIMIT = 2048


def _now(connection: Connection) -> int:
    return int(
        connection.execute(text("SELECT floor(extract(epoch FROM clock_timestamp()))")).scalar_one()
    )


def _bounded(
    connection: Connection, source: str, samples: tuple[DiagnosticSample, ...]
) -> list[DiagnosticSample] | None:
    """Constrain both label fan-out and total groups, even with fabricated app versions."""
    groups: dict[int, set[tuple[str, str, int, str]]] = defaultdict(set)
    versions: dict[int, set[str]] = defaultdict(set)
    rows = connection.execute(
        text(
            "SELECT minute, stage, reason, status, version FROM audit.diagnostic_minute "
            "WHERE source = :source AND minute = ANY(:minutes)"
        ),
        {"source": source, "minutes": sorted({sample.minute for sample in samples})},
    )
    for row in rows:
        groups[row.minute].add((row.stage, row.reason, row.status, row.version))
        if row.version != "unknown":
            versions[row.minute].add(row.version)
    admitted = []
    for sample in samples:
        known = versions[sample.minute]
        if sample.version != "unknown" and sample.version not in known:
            if len(known) < _VERSIONS_PER_MINUTE:
                known.add(sample.version)
            else:
                sample = replace(sample, version="unknown")
        keys = groups[sample.minute]
        keys.add((sample.stage, sample.reason, sample.status, sample.version))
        if len(keys) > _GROUPS_PER_MINUTE:
            return None
        admitted.append(sample)
    return admitted


_UPSERT = text("""
    INSERT INTO audit.diagnostic_minute AS d
        (minute, source, stage, reason, status, version, count, last_second, max_ms)
    VALUES (:minute, :source, :stage, :reason, :status, :version, :count, :last_second, :max_ms)
    ON CONFLICT (minute, source, stage, reason, status, version) DO UPDATE SET
        count = d.count + excluded.count,
        last_second = greatest(d.last_second, excluded.last_second),
        max_ms = greatest(d.max_ms, excluded.max_ms)
""")
_FILTER = """
    WHERE minute BETWEEN :start AND :end
      AND (:source = '' OR source = :source) AND (:stage = '' OR stage = :stage)
      AND (:reason = '' OR reason = :reason) AND (:version = '' OR version = :version)
"""
_GROUPS = text(
    """
    SELECT source, stage, reason, status, version, sum(count) AS events,
           max(minute * 60 + last_second) AS seen, max(max_ms) AS peak,
           count(*) OVER () AS group_count
      FROM audit.diagnostic_minute
    """
    + _FILTER
    + """
       AND (NOT :errors_only OR reason NOT IN ('ok','login_probe'))
     GROUP BY source, stage, reason, status, version
     ORDER BY (reason IN ('ok','login_probe')), events DESC, seen DESC,
              source, stage, reason, status, version
     LIMIT :limit
    """
)
_DAILY = text(
    """
    SELECT DATE '1970-01-01' + CAST(minute / 1440 AS integer) AS day,
           sum(count) AS events,
           sum(count) FILTER (WHERE reason NOT IN ('ok','login_probe')) AS errors
      FROM audit.diagnostic_minute
    """
    + _FILTER
    + " GROUP BY day ORDER BY day"
)


def _groups(
    connection: Connection, params: dict[str, object], *, errors_only: bool
) -> tuple[tuple[DiagnosticSample, ...], int]:
    rows = connection.execute(
        _GROUPS, {**params, "errors_only": errors_only, "limit": 256 if errors_only else 100}
    )
    samples = []
    groups = 0
    for row in rows:
        groups = row.group_count
        samples.append(
            DiagnosticSample(
                row.seen // 60,
                row.source,
                row.stage,
                row.reason,
                row.status,
                row.version,
                int(row.events),
                row.seen % 60,
                row.peak,
            )
        )
    return tuple(samples), groups


class PostgresDiagnosticStore:
    def __init__(self, engine: Engine) -> None:
        self._engine = engine

    def append(
        self,
        samples: tuple[DiagnosticSample, ...],
        *,
        batch_id: UUID | None = None,
        flush_id: UUID | None = None,
    ) -> bool:
        if not samples:
            return True
        source = "android" if batch_id is not None else "api"
        receipt = batch_id or flush_id
        if (
            (batch_id is not None and flush_id is not None)
            or len(samples) > (32 if source == "android" else 128)
            or any(sample.source != source for sample in samples)
        ):
            raise ValueError("invalid diagnostic batch")
        with self._engine.begin() as connection:
            # Serialize only short diagnostic writes for this source across API replicas.
            connection.execute(text("SET LOCAL lock_timeout = '1s'"))
            connection.execute(text("SET LOCAL statement_timeout = '3s'"))
            connection.execute(
                text("SELECT pg_advisory_xact_lock(1095783495, :slot)"),
                {"slot": 1 if source == "android" else 2},
            )
            now = _now(connection)
            minute = now // 60
            if receipt is not None:
                existing = connection.scalar(
                    text(
                        "SELECT received_second FROM audit.diagnostic_batch "
                        "WHERE source = :source AND batch_id = :receipt"
                    ),
                    {"source": source, "receipt": receipt},
                )
                if existing is not None and existing >= now - _BATCH_TTL[source]:
                    return True
            if source == "android":
                used = connection.execute(
                    text(
                        "SELECT count(*) FROM audit.diagnostic_batch WHERE source = 'android' "
                        "AND received_second >= :start"
                    ),
                    {"start": minute * 60},
                ).scalar_one()
                if used >= 120:
                    return False
            if any(not minute - 30 * _DAY < s.minute <= minute + 5 for s in samples):
                raise ValueError("diagnostic minute outside retention window")
            admitted = _bounded(
                connection,
                source,
                tuple(replace(s, minute=minute) if s.minute > minute else s for s in samples),
            )
            if admitted is None:
                return False
            connection.execute(_UPSERT, [asdict(s) for s in admitted])
            if receipt is not None:
                connection.execute(
                    text(
                        "INSERT INTO audit.diagnostic_batch (source, batch_id, received_second) "
                        "VALUES (:source, :receipt, :now) ON CONFLICT (source, batch_id) "
                        "DO UPDATE SET received_second = excluded.received_second"
                    ),
                    {"source": source, "receipt": receipt, "now": now},
                )
            return True

    def report(self, filters: DiagnosticFilter) -> DiagnosticReport:
        with self._engine.begin() as connection:
            connection.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
            end = _now(connection) // 60
            params = {**asdict(filters), "start": end - filters.days * _DAY + 1, "end": end}
            versions = tuple(
                connection.scalars(
                    text(
                        "SELECT version FROM audit.diagnostic_minute "
                        "WHERE minute BETWEEN :start AND :end GROUP BY version "
                        "ORDER BY sum(count) DESC, version LIMIT 40"
                    ),
                    params,
                )
            )
            daily = tuple(
                (r.day.isoformat(), int(r.events), int(r.errors or 0))
                for r in connection.execute(_DAILY, params)
            )
            rows, groups = _groups(connection, params, errors_only=False)
            return DiagnosticReport(
                rows, versions, sum(d[1] for d in daily), sum(d[2] for d in daily), groups, daily
            )

    def recent(self) -> tuple[DiagnosticSample, ...]:
        with self._engine.connect() as connection:
            end = _now(connection) // 60
            params = {**asdict(DiagnosticFilter()), "start": end - 4, "end": end}
            return _groups(connection, params, errors_only=True)[0]

    def purge(self) -> None:
        # A long outage must not turn catch-up into an unbounded transaction. Concurrent
        # purgers can advance independently without blocking a retried receipt.
        with self._engine.connect() as connection:
            now = _now(connection)
        self._purge_chunks(
            "DELETE FROM audit.diagnostic_minute WHERE ctid IN ("
            "SELECT ctid FROM audit.diagnostic_minute WHERE minute <= :cutoff "
            "ORDER BY minute LIMIT :limit FOR UPDATE SKIP LOCKED)",
            cutoff=now // 60 - 30 * _DAY,
        )
        for source, ttl in _BATCH_TTL.items():
            self._purge_chunks(
                "DELETE FROM audit.diagnostic_batch WHERE ctid IN ("
                "SELECT ctid FROM audit.diagnostic_batch "
                "WHERE source = :source AND received_second < :cutoff "
                "ORDER BY received_second LIMIT :limit FOR UPDATE SKIP LOCKED)",
                source=source,
                cutoff=now - ttl,
            )

    def _purge_chunks(self, sql: str, **params: object) -> None:
        for _ in range(16):
            with self._engine.begin() as connection:
                removed = connection.execute(text(sql), {**params, "limit": _PURGE_LIMIT}).rowcount
            if removed < _PURGE_LIMIT:
                break

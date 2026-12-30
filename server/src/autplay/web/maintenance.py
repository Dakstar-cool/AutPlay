"""One bounded, explicitly selected data set for the owner view and its JSON download."""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Literal

from autplay.domain.admin_views import AdminDashboard, AdminVaultStatus
from autplay.runtime.api_diagnostics import STAGES
from autplay.runtime.diagnostic_history import (
    HISTORY_REASONS,
    NON_ERRORS,
    DiagnosticFilter,
    DiagnosticStore,
    valid_version,
)

from .renderer import format_bytes, format_count, format_datetime


def connection_errors(store: DiagnosticStore, days: int) -> dict[str, object]:
    """Keep exact period totals separate from the bounded list of most frequent groups."""
    report = store.report(DiagnosticFilter(days=days, reason="errors"))
    groups = [
        {
            "source": row.source,
            "stage": row.stage,
            "reason": row.reason,
            "status": row.status,
            "version": row.version if valid_version(row.version) else "unknown",
            "events": row.count,
        }
        for row in report.rows
        if row.source in ("api", "android")
        and row.stage in STAGES
        and row.reason in HISTORY_REASONS
        and row.reason not in NON_ERRORS
    ]
    return {
        "days": days,
        "errors": report.errors,
        "daily": [{"date": date, "errors": count} for date, _, count in report.daily],
        "groups": report.groups,
        "top": groups[:10],
        "truncated": report.groups > len(groups[:10]),
    }


@dataclass(frozen=True, slots=True)
class Check:
    status: Literal["ok", "warning", "error", "unknown"]
    code: str
    counts: dict[str, int] = field(default_factory=dict)
    observed_at: datetime | None = None


@dataclass(frozen=True, slots=True)
class MaintenanceReport:
    checked_at: datetime
    checks: dict[str, Check]

    def download(self) -> dict[str, object]:
        # Never serialize the dashboard. It also contains account, track and job details.
        return {
            "schema_version": 1,
            "checked_at": self.checked_at.isoformat(),
            "scope": {"job_queue": "server", "replicas": "server", "uploads": "owner"},
            "checks": {
                name: {
                    "status": check.status,
                    "code": check.code,
                    "counts": check.counts,
                    "observed_at": check.observed_at.astimezone(UTC).isoformat()
                    if check.observed_at is not None
                    else None,
                }
                for name, check in self.checks.items()
            },
        }


def _vault_check(vault: AdminVaultStatus | None) -> Check:
    if vault is None:
        return Check("unknown", "vault_unknown")
    counts = {
        "unhealthy_replicas": vault.unhealthy_replicas,
        "missing_replicas": vault.missing_replicas,
        "reindex_required": vault.reindex_required,
        "corrupt_replicas": vault.corrupt_replicas,
        "quarantined_replicas": vault.quarantined_replicas,
        "quarantined_objects": vault.quarantined_objects,
        "uploads_failed": vault.uploads_failed,
        "uploads_quarantined": vault.uploads_quarantined,
    }
    if any(counts.values()):
        return Check("warning", "vault_attention", counts)
    return Check("ok", "vault_clear", counts)


def maintenance_report(
    dashboard: AdminDashboard | None,
    *,
    ready: bool | None,
    component: str | None,
    vault_low_disk_bytes: int,
) -> MaintenanceReport:
    # Readiness is evaluated in dependency order. A later failure means PostgreSQL passed.
    api = Check("unknown", "api_unknown")
    database = Check("unknown", "database_unknown")
    if ready:
        api = Check("ok", "api_ready")
        database = Check("ok", "database_ready")
    elif ready is False:
        api = Check("error", "api_unavailable")
        if component == "postgresql_schema":
            database = Check("error", "database_mismatch")
        elif component == "postgresql":
            database = Check("error", "database_unavailable")
        elif component in {"privacy_deletion", "music_catalog"}:
            database = Check("ok", "database_ready")
            api = Check(
                "error",
                "ledger_unavailable" if component == "privacy_deletion" else "catalog_unavailable",
            )

    worker = dashboard.worker if dashboard else None
    signal = Check("unknown", "worker_unknown")
    if worker is not None:
        if worker.fresh:
            signal = Check(
                "ok",
                "worker_busy" if worker.busy else "worker_idle",
                observed_at=worker.observed_at,
            )
        else:
            signal = Check("warning", "worker_stale", observed_at=worker.observed_at)

    queue = dashboard.queue if dashboard else None
    waiting = Check("unknown", "queue_unknown")
    if queue is not None:
        waiting = Check(
            "ok",
            "queue_waiting"
            if queue.queued or queue.retry_wait or queue.resource_wait
            else "queue_empty",
            {
                "queued": queue.queued,
                "retry_wait": queue.retry_wait,
                "resource_wait": queue.resource_wait,
            },
        )

    vault = dashboard.vault if dashboard else None
    disk = vault.disk if vault else None
    space = Check("unknown", "disk_unknown")
    if disk is not None and disk.total_bytes > 0:
        low = disk.free_bytes < vault_low_disk_bytes or disk.free_bytes == 0
        space = Check(
            "warning" if low else "ok",
            "disk_low" if low else "disk_clear",
            {"free_bytes": disk.free_bytes, "reserve_bytes": vault_low_disk_bytes},
            disk.observed_at,
        )
    return MaintenanceReport(
        datetime.now(UTC),
        {
            "api": api,
            "postgresql": database,
            "worker": signal,
            "job_queue": waiting,
            "vault": _vault_check(vault),
            "disk": space,
        },
    )


_METRICS = {
    "queued": "job_state_queued",
    "retry_wait": "dashboard_queue_retries",
    "resource_wait": "dashboard_queue_resources",
    "unhealthy_replicas": "vault_unhealthy",
    "reindex_required": "vault_fix_needs_reindex",
    "missing_replicas": "vault_missing_replicas",
    "corrupt_replicas": "vault_corrupt_replicas",
    "quarantined_replicas": "vault_quarantined_replicas",
    "quarantined_objects": "vault_quarantined",
    "uploads_failed": "vault_uploads_failed",
    "uploads_quarantined": "uploads_quarantined",
    "free_bytes": "vault_disk_free",
    "reserve_bytes": "maintenance_reserve",
}


def maintenance_context(
    report: MaintenanceReport, *, locale: str, history_enabled: bool
) -> dict[str, object]:
    links = {
        "worker": ("jobs", "nav_jobs"),
        "job_queue": ("job-queue", "queue_open"),
        "vault": ("vault", "vault_details"),
        "disk": ("vault", "vault_details"),
    }
    if history_enabled:
        links["api"] = ("connection-history", "diag_history_title")
    tones = {"error": "bad", "warning": "warn", "unknown": "neutral", "ok": "good"}
    cards = []
    priority = tuple(tones)
    ordered = sorted(report.checks.items(), key=lambda item: priority.index(item[1].status))
    for name, check in ordered:
        metrics = [
            (
                _METRICS[key],
                format_bytes(count, locale)
                if key.endswith("_bytes")
                else format_count(count, locale),
            )
            for key, count in check.counts.items()
            if count or name != "vault"
        ]
        cards.append(
            {
                "name": name,
                "tone": tones[check.status],
                "status": check.status,
                "detail": "maintenance_" + check.code,
                "metrics": metrics,
                "observed": format_datetime(check.observed_at, locale, seconds=True)
                if check.observed_at
                else None,
                "link": links.get(name),
            }
        )
    return {
        "checked_at": format_datetime(report.checked_at, locale, seconds=True),
        "summary": ordered[0][1].status,
        "cards": cards,
    }

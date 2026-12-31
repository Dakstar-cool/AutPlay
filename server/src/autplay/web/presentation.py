"""Pure M6 view-model mapping for strict server-rendered templates."""

from __future__ import annotations

from collections import Counter
from collections.abc import Sequence
from dataclasses import dataclass
from datetime import datetime, timedelta
from typing import Final
from urllib.parse import urlencode

from autplay.domain.admin_views import (
    AdminAuditItem,
    AdminDashboard,
    AdminDeviceItem,
    AdminImportItem,
    AdminInvitationItem,
    AdminJobItem,
    AdminJobOperation,
    AdminPage,
    AdminReviewItem,
    AdminSessionFilters,
    AdminSessionItem,
    AdminUnavailable,
    AdminVaultStatus,
    AdminWaitingJob,
)
from autplay.domain.web_admin import WebActor
from autplay.runtime.api_diagnostics import REASONS, STAGES
from autplay.runtime.metrics import ApiMetricPoint

from .renderer import format_bytes, format_count, format_datetime
from .vault import disk_context


@dataclass(frozen=True, slots=True)
class NavigationItem:
    href: str
    label: str
    current: bool
    children: tuple[NavigationItem, ...] = ()

    @property
    def aria_current(self) -> str:
        return "location" if any(child.current for child in self.children) else "page"


_NAVIGATION: Final = (
    ("/admin/maintenance", "nav_maintenance", "maintenance"),
    ("/admin/connection-history", "diag_history_title", "connection-history"),
    ("/admin/devices", "nav_devices", "devices"),
    ("/admin/sessions", "nav_sessions", "sessions"),
    ("/admin/invitations", "nav_invitations", "invitations"),
    ("/admin/connection-requests", "nav_connection_requests", "connection-requests"),
    ("/admin/trusted-devices", "nav_trusted_devices", "trusted-devices"),
    ("/admin/passkeys", "nav_passkeys", "passkeys"),
    ("/admin/quotas", "nav_quotas", "quotas"),
    ("/admin/sona-collection", "nav_sona_collection", "sona-collection"),
    ("/admin/vault", "nav_vault", "vault"),
    ("/admin/jobs", "nav_jobs", "jobs"),
    ("/admin/imports", "imports_title", "imports"),
    ("/admin/review", "nav_review", "review"),
    ("/admin/audit", "nav_audit", "audit"),
    ("/admin/discovery", "nav_discovery", "discovery"),
    ("/admin/acquisition", "nav_acquisition", "acquisition"),
    ("/admin/artist-releases", "nav_artist_releases", "artist-releases"),
    (
        "/admin/discovery/automation",
        "nav_discovery_automation",
        "discovery-automation",
    ),
)

_SECTIONS: Final = (
    ("dashboard", "nav_dashboard", ()),
    ("users", "nav_users", ()),
    (
        "accounts",
        "nav_accounts",
        (
            "devices",
            "connection-requests",
            "trusted-devices",
            "sessions",
            "invitations",
            "passkeys",
        ),
    ),
    (
        "music",
        "nav_music",
        (
            "jobs",
            "imports",
            "review",
            "discovery",
            "discovery-automation",
            "acquisition",
            "artist-releases",
        ),
    ),
    (
        "server",
        "nav_server",
        ("maintenance", "audit", "connection-history", "vault", "quotas", "sona-collection"),
    ),
)


def navigation(
    surface: str,
    *,
    discovery_enabled: bool = False,
    acquisition_enabled: bool = False,
    artist_releases_enabled: bool = False,
    discovery_automation_enabled: bool = False,
    passkeys_enabled: bool = False,
    quotas_enabled: bool = False,
    users_enabled: bool = False,
    history_enabled: bool = False,
    maintenance_enabled: bool = False,
    collection_enabled: bool = True,
    admission_enabled: bool = True,
) -> tuple[NavigationItem, ...]:
    """Group existing, permission-checked surfaces without introducing new authority."""
    links = {
        candidate: NavigationItem(href, label, current=surface == candidate)
        for href, label, candidate in _NAVIGATION
        if (discovery_enabled or candidate != "discovery")
        and (acquisition_enabled or candidate != "acquisition")
        and (artist_releases_enabled or candidate != "artist-releases")
        and (discovery_automation_enabled or candidate != "discovery-automation")
        and (passkeys_enabled or candidate != "passkeys")
        and (quotas_enabled or candidate != "quotas")
        and (history_enabled or candidate != "connection-history")
        and (maintenance_enabled or candidate != "maintenance")
        and (collection_enabled or candidate != "sona-collection")
        and (admission_enabled or candidate not in {"connection-requests", "trusted-devices"})
    }
    return tuple(
        NavigationItem(
            "/admin/" if section == "dashboard" else f"/admin/{section}",
            label,
            current=surface == section or surface in surfaces,
            children=tuple(links[child] for child in surfaces if child in links),
        )
        for section, label, surfaces in _SECTIONS
        if users_enabled or section != "users"
    )


def section_context(surface: str, items: tuple[NavigationItem, ...]) -> dict[str, object]:
    """Build a hub from enabled links, never from unscoped account or device queries."""
    section = next((item for item in items if item.href == f"/admin/{surface}"), None)
    if section is None:
        raise ValueError("unknown admin section")
    return {
        "section_title_key": section.label,
        "section_intro_key": f"{surface}_section_intro",
        "section_links": section.children,
    }


def dashboard_context(
    dashboard: AdminDashboard,
    actor: WebActor,
    *,
    locale: str,
    vault_low_disk_bytes: int = 0,
) -> dict[str, object]:
    def health(label: str, status: str, detail: str) -> dict[str, object]:
        normalized = status.upper()
        return {
            "label": label,
            "status": {
                "HEALTHY": "status_healthy",
                "DEGRADED": "status_degraded",
                "UNAVAILABLE": "status_unavailable",
            }.get(normalized, "status_unknown"),
            "tone": {
                "HEALTHY": "good",
                "DEGRADED": "warn",
                "UNAVAILABLE": "bad",
            }.get(normalized, "warn"),
            "detail": detail,
            "metrics": (),
            "queue_details": (),
            "observed_at": None,
            "link": None,
            "valid_for": None,
            "disk": None,
            "warning": None,
            "link_label": None,
        }

    worker = health("component_worker", dashboard.worker_status, "component_worker_detail")
    if dashboard.worker is not None:
        value = dashboard.worker
        worker["observed_at"] = format_datetime(value.observed_at, locale)
        if value.fresh:
            worker["valid_for"] = value.fresh_for_seconds
            worker["status"] = "worker_busy" if value.busy else "worker_idle"
            worker["detail"] = "worker_load_detail"
            cpu = "—" if value.cpu_percent is None else f"{value.cpu_percent:.1f}%"
            if locale == "ru":
                cpu = cpu.replace(".", ",")
            memory = format_bytes(value.memory_bytes, locale)
            if value.memory_limit_bytes is not None:
                memory += " / " + format_bytes(value.memory_limit_bytes, locale)
            worker["metrics"] = (
                {"label": "worker_cpu", "value": cpu},
                {"label": "worker_memory", "value": memory},
                {"label": "worker_active_jobs", "value": format_count(value.active_jobs, locale)},
                {"label": "worker_queued_jobs", "value": format_count(value.queued_jobs, locale)},
            )
        else:
            worker["status"] = "worker_no_signal"
            worker["detail"] = "worker_stale_detail"
    vault = health("component_vault", dashboard.vault_status, "component_vault_detail")
    vault["link"] = f"/admin/vault?lang={locale}"
    vault["link_label"] = "vault_details"
    disk = dashboard.vault.disk if dashboard.vault else None
    vault["disk"] = disk_context(disk, locale=locale)
    if dashboard.vault is not None:
        storage = dashboard.vault
        problems = (
            ("vault_missing_replicas", storage.missing_replicas),
            ("vault_fix_needs_reindex", storage.reindex_required),
            ("vault_corrupt_replicas", storage.corrupt_replicas),
            ("vault_quarantined_replicas", storage.quarantined_replicas),
            ("vault_quarantined", storage.quarantined_objects),
            ("uploads_quarantined", storage.uploads_quarantined),
            ("vault_uploads_failed", storage.uploads_failed),
        )
        details = tuple(
            {"label": label, "value": format_count(count, locale)}
            for label, count in problems
            if count
        )
        if storage.unhealthy_replicas and not any(count for _, count in problems[:4]):
            details = (
                {
                    "label": "vault_unhealthy",
                    "value": format_count(storage.unhealthy_replicas, locale),
                },
                *details,
            )
        vault["metrics"] = details
        integrity_issue = storage.unhealthy_replicas or storage.quarantined_objects
        vault["detail"] = (
            "vault_attention_detail"
            if integrity_issue
            else "vault_upload_attention_detail"
            if details
            else "vault_healthy_detail"
        )
    if disk is not None and disk.free_bytes < vault_low_disk_bytes:
        if vault["tone"] != "bad":
            vault.update(status="status_degraded", tone="warn")
        vault["warning"] = ("vault_disk_below_reserve", format_bytes(vault_low_disk_bytes, locale))

    queue = health("component_job_queue", "UNKNOWN", "dashboard_queue_unavailable")
    queue.update(link=f"/admin/job-queue?lang={locale}", link_label="queue_open")
    if dashboard.queue is not None:
        waiting = dashboard.queue
        if not waiting.oldest_jobs:
            queue.update(status="dashboard_queue_empty", tone="neutral", detail=None)
        else:
            queue.update(
                status="dashboard_queue_waiting",
                tone="neutral",
                detail=None,
                metrics=tuple(
                    {"label": label, "value": format_count(count, locale)}
                    for label, count in (
                        ("job_state_queued", waiting.queued),
                        ("dashboard_queue_retries", waiting.retry_wait),
                        ("dashboard_queue_resources", waiting.resource_wait),
                    )
                ),
                queue_details=tuple(
                    _waiting_job_context(item, locale) for item in waiting.oldest_jobs
                ),
            )

    return {
        "server_label": dashboard.label,
        "role": actor.role.value,
        "health": (
            health(
                "component_api",
                "HEALTHY" if dashboard.api_ready else "UNAVAILABLE",
                "component_api_detail",
            ),
            health(
                "component_postgresql",
                "HEALTHY" if dashboard.postgresql_ready else "UNAVAILABLE",
                "component_postgresql_detail",
            ),
            worker,
            vault,
            queue,
        ),
        "facts": (
            {"label": "version", "value": dashboard.build_version},
            {"label": "capability_revision", "value": dashboard.capability_revision},
        ),
        "logout_current_url": f"/admin/confirm/logout-current/{actor.web_session_id}",
        "logout_all_url": f"/admin/confirm/logout-all/{actor.user_id}",
    }


def job_title_key(kind: str) -> str:
    return {
        "music.metadata.enrich": "queue_kind_metadata",
        "music.collection.track": "queue_kind_collection_track",
        "music.playlist.track": "queue_kind_playlist_track",
        "music.playlist.artist": "queue_kind_playlist_artist",
        "music.playlist.plan": "queue_kind_playlist_plan",
        "vault.ingest": "queue_kind_vault_ingest",
        "vault.integrity": "vault_fix_title",
        "library.import": "queue_kind_library_import",
        "audio.standard_analysis": "queue_kind_audio_analysis",
        "discovery.acquire": "queue_kind_music_download",
        "music.internet.acquire": "queue_kind_music_download",
        "music.popular-release.track": "acquisition_history_source_release_watcher",
        "music.personal-release.track": "acquisition_history_source_release_watcher",
        "music.preservation.original": "acquisition_history_source_preservation",
        "playback": "job_group_playback",
    }.get(kind, "queue_kind_background")


def _waiting_job_context(job: AdminWaitingJob, locale: str) -> dict[str, object]:
    return {
        "id": job.job_id,
        "kind": job.kind,
        "title": job_title_key(job.kind),
        "track": job.track,
        "status": (
            "dashboard_queue_resource_wait" if job.resource_waiting else _job_state_key(job.state)
        ),
        "created_at": format_datetime(job.created_at, locale),
        "scheduled_at": format_datetime(job.scheduled_at, locale),
        "attempts": format_count(job.attempt_count, locale),
        "can_cancel": job.can_cancel,
    }


def job_queue_context(page: AdminPage, *, locale: str) -> dict[str, object]:
    jobs = []
    for item in page.items:
        if not isinstance(item, AdminWaitingJob):
            raise ValueError("unsupported item for the waiting queue")
        jobs.append(_waiting_job_context(item, locale))
    return {
        "jobs": jobs,
        "next_url": (
            "/admin/job-queue?" + urlencode({"lang": locale, "after": page.next_after})
            if page.next_after is not None
            else None
        ),
    }


@dataclass(slots=True)
class _DiagnosticGroup:
    stage: str
    reason: str
    status: int
    last_at: datetime
    count: int = 0
    max_ms: int = 0


_DIAGNOSTIC_ROW_LIMIT: Final = 32


def _api_diagnostics_context(points: tuple[ApiMetricPoint, ...]) -> dict[str, object]:
    groups: dict[tuple[str, str, int], _DiagnosticGroup] = {}
    successes: Counter[str] = Counter()
    probes = 0
    omitted = sum(point.omitted for point in points)
    for point in points:
        for item in point.diagnostics:
            if item.stage not in STAGES or item.reason not in REASONS:
                omitted += item.requests
                continue
            key = (item.stage, item.reason, item.status)
            last_at = point.started_at + timedelta(seconds=item.last_second)
            group = groups.get(key)
            if group is None:
                group = groups[key] = _DiagnosticGroup(*key, last_at)
            group.count += item.requests
            group.last_at = max(group.last_at, last_at)
            group.max_ms = max(group.max_ms, item.max_ms)
            # A stream may disconnect after a 200 response has already started.
            if item.reason == "ok":
                successes[item.stage] += item.requests
            elif item.reason == "login_probe":
                probes += item.requests

    def is_failure(group: _DiagnosticGroup) -> bool:
        return group.reason not in {"ok", "login_probe"}

    # Keep recent failures visible even when high-volume successes fill the window.
    rows = sorted(
        groups.values(),
        key=lambda row: (is_failure(row), row.last_at, row.count),
        reverse=True,
    )
    failures = [row for row in rows if is_failure(row)]
    recent = failures[0] if failures else None
    frequent = max(failures, key=lambda row: row.count, default=None)
    return {
        "recent": recent,
        "frequent": frequent if frequent is not recent else None,
        "successes": successes.most_common(),
        "probes": probes,
        "partial": any(not point.diagnostics_available for point in points),
        "omitted": omitted,
        "rows": rows[:_DIAGNOSTIC_ROW_LIMIT],
        "hidden": max(0, len(rows) - _DIAGNOSTIC_ROW_LIMIT),
    }


def api_traffic_context(
    points: tuple[ApiMetricPoint, ...], *, locale: str
) -> dict[str, object] | None:
    if not points:
        return None

    def milliseconds(value: float) -> str:
        number = f"{value:.1f}"
        return number.replace(".", ",") + " мс" if locale == "ru" else number + " ms"

    def columns(series: Sequence[int | float | None]) -> tuple[dict[str, int | float], ...]:
        peak = max((value for value in series if value is not None), default=0) or 1
        return tuple(
            {"x": index * 12 + 1, "height": max(1.2, round(value / peak * 80, 2))}
            for index, value in enumerate(series)
            if value is not None
        )

    latency = [point.p95_ms for point in points]
    errors = [point.server_errors if point.requests else None for point in points]
    latest = next((point for point in reversed(points) if point.requests), None)
    return {
        "diagnostics": _api_diagnostics_context(points),
        "requests": sum(point.requests for point in points),
        "latest_at": latest.started_at if latest else None,
        "latest_p95": milliseconds(latest.p95_ms) if latest and latest.p95_ms is not None else "—",
        "errors": format_count(sum(point.server_errors for point in points), locale),
        "latency_columns": columns(latency),
        "error_columns": columns(errors),
        "latency_peak": milliseconds(
            max((value for value in latency if value is not None), default=0)
        ),
        "error_peak": format_count(
            max((value for value in errors if value is not None), default=0), locale
        ),
        "rows": tuple(
            {
                "started_at": point.started_at,
                "requests": format_count(point.requests, locale),
                "p95": milliseconds(point.p95_ms) if point.p95_ms is not None else "—",
                "errors": format_count(point.server_errors, locale),
            }
            for point in reversed(points)
            if point.requests
        ),
    }


def page_context(
    page: AdminPage,
    surface: str,
    *,
    locale: str,
    session_filters: AdminSessionFilters | None = None,
    audit_search: str = "",
    after: str | None = None,
) -> dict[str, object]:
    session_filters = session_filters or AdminSessionFilters()
    columns = _columns(surface)
    rows = tuple(_row(item, surface, locale=locale) for item in page.items)
    query = {"after": page.next_after, "lang": locale}
    if surface == "sessions":
        query.update(
            state=session_filters.state,
            expires=session_filters.expires,
            current=session_filters.current,
            action=session_filters.action,
        )
    options: dict[str, object] = {}
    if surface == "audit":
        if audit_search:
            query["q"] = audit_search
        other = {"lang": "ru" if locale == "en" else "en"}
        if audit_search:
            other["q"] = audit_search
        if after:
            other["after"] = after
        options.update(
            audit_search=audit_search,
            audit_older=bool(after),
            language_url=f"/admin/audit?{urlencode(other)}",
        )
    return {
        **options,
        "page_title_key": f"{surface}_title",
        "page_intro_key": f"{surface}_intro",
        "notice_key": "no_secret_notice" if surface == "invitations" else None,
        "columns": columns,
        "rows": rows,
        "actions": surface == "sessions" or any(row["actions"] for row in rows),
        "session_filters": _session_filter_controls(session_filters)
        if surface == "sessions"
        else (),
        "reset_filters_url": f"/admin/sessions?lang={locale}",
        "previous_url": None,
        "next_url": (
            f"/admin/{surface}?{urlencode(query)}" if page.next_after is not None else None
        ),
    }


def _session_filter_controls(filters: AdminSessionFilters) -> tuple[dict[str, object], ...]:
    return (
        {
            "name": "state",
            "label": "status",
            "value": filters.state,
            "options": (
                ("all", "filter_all"),
                ("ACTIVE", "session_active"),
                ("EXPIRED", "session_expired"),
                ("REVOKED", "session_revoked"),
            ),
        },
        {
            "name": "expires",
            "label": "expires",
            "value": filters.expires,
            "options": (
                ("all", "filter_all"),
                ("expired", "session_expired"),
                ("24h", "expires_24h"),
                ("7d", "expires_7d"),
                ("later", "expires_later"),
            ),
        },
        {
            "name": "current",
            "label": "current",
            "value": filters.current,
            "options": (("all", "filter_all"), ("yes", "filter_yes"), ("no", "filter_no")),
        },
        {
            "name": "action",
            "label": "action",
            "value": filters.action,
            "options": (("all", "filter_all"), ("revoke", "revoke"), ("none", "action_none")),
        },
    )


def job_operation_context(operation: AdminJobOperation | None, *, locale: str) -> dict[str, object]:
    if operation is None:
        return {"message": "jobs_fix_unknown"}
    expected = "COMPLETED" if operation.mode == "retry" else "CANCELLED"
    if len(operation.jobs) != operation.applied:
        message = "jobs_fix_incomplete"
    elif all(job.state == expected for job in operation.jobs):
        message = f"jobs_fix_{operation.mode}_done"
    elif any(
        job.state in ("FAILED", "PAUSED")
        or (job.state in ("COMPLETED", "CANCELLED") and job.state != expected)
        or job.reason in ("lease", "stalled")
        for job in operation.jobs
    ):
        message = "jobs_fix_attention"
    else:
        message = "jobs_fix_pending"
    return {
        "message": message,
        "title": f"jobs_fix_command_{operation.mode}",
        "accepted": format_datetime(operation.accepted_at, locale, seconds=True),
        "checked": format_datetime(operation.checked_at, locale, seconds=True),
        "selected": format_count(operation.selected, locale),
        "applied": format_count(operation.applied, locale),
    }


def jobs_context(
    page: AdminPage, *, locale: str, live: bool = False, hide_completed: bool = False
) -> dict[str, object]:
    """Build a bounded, owner-scoped job dashboard from the current page."""

    items: list[AdminJobItem] = []
    for item in page.items:
        if not isinstance(item, AdminJobItem):
            raise ValueError("unsupported item for jobs")
        items.append(item)
    rows = tuple(_job_row(item, locale=locale) for item in items)
    states = [item.state.upper() for item in items]
    summary = (
        {
            "label": "jobs_active",
            "value": format_count(sum(row["status"] == "active" for row in rows), locale),
            "tone": "active",
        },
        {
            "label": "music_downloads",
            "value": format_count(
                sum(item.kind in ("discovery.acquire", "music.internet.acquire") for item in items),
                locale,
            ),
            "tone": "download",
        },
        {
            "label": "jobs_completed",
            "value": format_count(states.count("COMPLETED"), locale),
            "tone": "good",
        },
        {
            "label": "jobs_attention",
            "value": format_count(
                sum(
                    item.group == "attention"
                    or (item.status is None and item.state in {"FAILED", "RETRY_WAIT", "PAUSED"})
                    for item in items
                ),
                locale,
            ),
            "tone": "warn",
        },
    )
    suffix = "&hide=1" if hide_completed else ""
    groups = ("playback", "manual", "automatic", "maintenance", "attention")
    statuses = (
        "active",
        "ready",
        "deferred",
        "paused",
        "failed",
        "completed",
        "cancelling",
        "cancelled",
    )
    return {
        "page_title_key": "jobs_title",
        "page_intro_key": "jobs_intro",
        "rows": rows,
        "summary": summary,
        "groups": [(key, [r for r in rows if r["group"] == key]) for key in groups],
        "counts": [(key, sum(r["status"] == key for r in rows)) for key in statuses],
        "can_select": any(item.command in ("retry", "cancel") for item in items) and not live,
        "has_attention": any(item.group == "attention" for item in items),
        "hide_completed": hide_completed,
        "hide_url": f"/admin/jobs?lang={locale}"
        + ("" if hide_completed else "&hide=1")
        + ("&live=1" if live else ""),
        "live": live,
        "live_refresh_seconds": 10 if live else None,
        "refresh_url": f"/admin/jobs?lang={locale}" + ("&live=1" if live else "") + suffix,
        "live_toggle_url": f"/admin/jobs?lang={locale}&live={'0' if live else '1'}" + suffix,
        "next_url": (
            f"/admin/jobs?after={page.next_after}&lang={locale}" + suffix
            if page.next_after is not None
            else None
        ),
    }


def status_context(value: object, surface: str, *, locale: str) -> dict[str, object]:
    if isinstance(value, AdminUnavailable):
        return {
            "page_title_key": f"{surface}_title",
            "page_intro_key": f"{surface}_intro",
            "tone": "unavailable",
            "status_key": "status_unavailable",
            "unavailable": True,
            "facts": (),
        }
    if isinstance(value, AdminVaultStatus):
        degraded = bool(
            value.unhealthy_replicas
            or value.quarantined_objects
            or value.uploads_quarantined
            or value.uploads_failed
        )
        return {
            "page_title_key": "vault_title",
            "page_intro_key": "vault_intro",
            "tone": "degraded" if degraded else "healthy",
            "status_key": ("status_degraded" if degraded else "status_healthy"),
            "unavailable": False,
            "facts": (
                {"label": "vault_objects", "value": value.object_count},
                {"label": "vault_bytes", "value": format_bytes(value.committed_bytes, locale)},
                {"label": "vault_quarantined", "value": value.quarantined_objects},
                {"label": "vault_replicas", "value": value.available_replicas},
                {"label": "vault_unhealthy", "value": value.unhealthy_replicas},
                {"label": "vault_missing_replicas", "value": value.missing_replicas},
                {"label": "vault_fix_needs_reindex", "value": value.reindex_required},
                {"label": "vault_corrupt_replicas", "value": value.corrupt_replicas},
                {"label": "vault_quarantined_replicas", "value": value.quarantined_replicas},
                {"label": "uploads_open", "value": value.uploads_open},
                {"label": "uploads_quarantined", "value": value.uploads_quarantined},
            ),
        }
    raise ValueError("unsupported admin status view")


def _columns(surface: str) -> tuple[dict[str, str], ...]:
    mapping: dict[str, tuple[tuple[str, str], ...]] = {
        "devices": (("name", "name"), ("platform", "type"), ("created", "created")),
        "invitations": (("created", "created"), ("expires", "expires"), ("state", "status")),
        "sessions": (
            ("kind", "type"),
            ("state", "status"),
            ("expires", "expires"),
            ("current", "current"),
        ),
        "jobs": (
            ("kind", "type"),
            ("state", "status"),
            ("created", "created"),
            ("progress", "details"),
        ),
        "imports": (("adapter", "type"), ("mode", "details"), ("created", "created")),
        "review": (("state", "status"),),
        "audit": (
            ("time", "time"),
            ("action", "action"),
            ("target", "target"),
            ("reason", "reason"),
        ),
    }
    try:
        return tuple({"key": key, "label": label} for key, label in mapping[surface])
    except KeyError as error:
        raise ValueError("unsupported admin page") from error


def _row(item: object, surface: str, *, locale: str) -> dict[str, object]:
    actions: tuple[dict[str, str], ...] = ()
    if isinstance(item, AdminDeviceItem):
        actions = ({"href": f"/admin/confirm/device/{item.device_id}", "label": "revoke"},)
        values: dict[str, object] = {
            "name": item.label,
            "platform": item.platform,
            "created": format_datetime(item.created_at, locale),
        }
    elif isinstance(item, AdminInvitationItem):
        actions = ({"href": f"/admin/confirm/invitation/{item.invitation_id}", "label": "cancel"},)
        values = {
            "created": format_datetime(item.issued_at, locale),
            "expires": format_datetime(item.expires_at, locale),
            "state": "TERMINAL" if item.terminal else "ACTIVE",
        }
    elif isinstance(item, AdminSessionItem):
        if item.state == "ACTIVE" and item.kind.startswith("ANDROID"):
            actions = ({"href": f"/admin/confirm/session/{item.session_id}", "label": "revoke"},)
        elif item.state == "ACTIVE" and item.kind == "BROWSER" and not item.current:
            actions = (
                {"href": f"/admin/confirm/browser-session/{item.session_id}", "label": "revoke"},
            )
        values = {
            "kind": item.kind,
            "state": item.state,
            "state_key": {
                "ACTIVE": "session_active",
                "EXPIRED": "session_expired",
                "REVOKED": "session_revoked",
            }.get(item.state),
            "expires": format_datetime(item.expires_at, locale),
            "current": "✓" if item.current else "—",
        }
    elif isinstance(item, AdminJobItem):
        progress = "—"
        if item.progress_current is not None:
            progress = str(item.progress_current)
            if item.progress_total is not None:
                progress = f"{progress}/{item.progress_total}"
        values = {
            "kind": item.kind,
            "state": item.state,
            "created": format_datetime(item.created_at, locale),
            "progress": progress,
        }
    elif isinstance(item, AdminImportItem):
        values = {
            "adapter": item.adapter_id,
            "mode": item.mode,
            "created": format_datetime(item.created_at, locale),
        }
    elif isinstance(item, AdminReviewItem):
        values = {"state": item.status}
    elif isinstance(item, AdminAuditItem):
        values = {
            "time": format_datetime(item.occurred_at, locale, seconds=True),
            "action": item.action,
            "target": item.target_type,
            "reason": item.reason_code or "—",
        }
    else:
        raise ValueError(f"unsupported item for {surface}")
    return values | {"actions": actions}


def _job_state_key(state: str) -> str:
    return {
        "QUEUED": "job_state_queued",
        "RUNNING": "job_state_running",
        "RETRY_WAIT": "job_state_retry_wait",
        "PAUSED": "job_state_paused",
        "COMPLETED": "job_state_completed",
        "FAILED": "job_state_failed",
        "CANCELLED": "job_state_cancelled",
    }.get(state, "status_unknown")


def _duration(seconds: int | None) -> str:
    if seconds is None:
        return "\u2014"
    minutes, seconds = divmod(seconds, 60)
    hours, minutes = divmod(minutes, 60)
    return f"{hours:02}:{minutes:02}:{seconds:02}"


def _job_row(item: AdminJobItem, *, locale: str) -> dict[str, object]:
    state = item.state.upper()
    guidance = None
    if item.command == "blocked":
        guidance = "jobs_fix_blocked"
    elif state == "RUNNING" and item.reason in ("lease", "stalled"):
        guidance = f"jobs_fix_{item.reason}"
    elif item.command == "retry":
        guidance = (
            "jobs_fix_timeout" if item.reason in ("timeout", "provider") else "jobs_fix_retry"
        )
    elif state == "RETRY_WAIT" and item.reason == "resource":
        guidance = "jobs_fix_resource"
    tone = {
        "RUNNING": "active",
        "COMPLETED": "good",
        "FAILED": "bad",
        "CANCELLED": "bad",
        "RETRY_WAIT": "warn",
        "PAUSED": "warn",
    }.get(state, "neutral")
    progress_value: int | None = None
    progress_max: int | None = None
    progress_percent: int | None = None
    progress_text = "—"
    if item.progress_current is not None:
        progress_text = format_count(item.progress_current, locale)
        if item.progress_total is not None:
            progress_text = f"{progress_text} / {format_count(item.progress_total, locale)}"
            if item.progress_total > 0:
                progress_value = min(item.progress_current, item.progress_total)
                progress_max = item.progress_total
                progress_percent = min(
                    100, round((item.progress_current / item.progress_total) * 100)
                )
                progress_text = f"{progress_text} · {progress_percent}%"
    return {
        "title": job_title_key(item.kind),
        "group": item.group,
        "status": item.status
        or {"RUNNING": "active", "QUEUED": "ready", "RETRY_WAIT": "deferred"}.get(
            state,
            state.lower() if state in ("FAILED", "PAUSED", "COMPLETED", "CANCELLED") else "unknown",
        ),
        "tier": item.tier,
        "source": item.source,
        "stage": item.stage,
        "idle": _duration(item.idle_seconds),
        "eta": _duration(item.eta_seconds) if item.eta_seconds is not None else None,
        "check_at": format_datetime(item.check_at, locale),
        "attempts": item.attempts,
        "reason": item.reason,
        "guidance": guidance,
        "worker_signal": item.worker_signal,
        "short_id": str(item.job_id)[-8:],
        "command": item.command,
        "id": str(item.job_id) if item.command else None,
        "state_key": _job_state_key(state),
        "tone": tone,
        "created": format_datetime(item.created_at, locale),
        "is_music_download": item.kind == "discovery.acquire",
        "progress_value": progress_value,
        "progress_max": progress_max,
        "progress_percent": progress_percent,
        "progress_text": progress_text,
    }


__all__ = (
    "dashboard_context",
    "jobs_context",
    "navigation",
    "page_context",
    "status_context",
)

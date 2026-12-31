from __future__ import annotations

from datetime import UTC, datetime, timedelta
from uuid import uuid4

from autplay.domain.admin_views import (
    AdminDashboard,
    AdminDeviceItem,
    AdminJobItem,
    AdminPage,
    AdminReviewItem,
    AdminSessionFilters,
    AdminSessionItem,
    AdminUnavailable,
    AdminVaultStatus,
    AdminWorkerHealth,
)
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor
from autplay.web.presentation import (
    dashboard_context,
    jobs_context,
    navigation,
    page_context,
    status_context,
)
from autplay.web.renderer import AdminTemplateRenderer


def _base(surface: str, locale: str) -> dict[str, object]:
    return {
        "authenticated": True,
        "development_mode": False,
        "flash": None,
        "language_url": f"/admin/{surface}?lang={'ru' if locale == 'en' else 'en'}",
        "navigation": navigation(surface),
        "page_title": "Admin",
    }


def test_device_page_is_bounded_autoescaped_and_action_is_fixed() -> None:
    now = datetime.now(UTC)
    device_id = uuid4()
    context = page_context(
        AdminPage(
            (AdminDeviceItem(device_id, '<script>alert("x")</script>', "ANDROID", now),),
            str(uuid4()),
        ),
        "devices",
        locale="en",
    )
    html = AdminTemplateRenderer().render(
        "table.html", locale="en", context=_base("devices", "en") | context
    )

    assert "<script>" not in html
    assert "&lt;script&gt;" in html
    assert f"/admin/confirm/device/{device_id}?lang=en" in html
    assert "/admin/devices?after=" in html


def test_review_page_excludes_personal_import_and_media_payload() -> None:
    item = AdminReviewItem(uuid4(), uuid4(), "REVIEW_REQUIRED")
    context = page_context(AdminPage((item,), None), "review", locale="ru")
    html = AdminTemplateRenderer().render(
        "table.html", locale="ru", context=_base("review", "ru") | context
    )

    assert "REVIEW_REQUIRED" in html
    assert "Track" not in html and "Artist" not in html and "Album" not in html
    assert str(item.import_entry_id) not in html
    assert str(item.import_job_id) not in html


def test_vault_and_recovery_status_never_render_paths() -> None:
    vault = status_context(
        AdminVaultStatus(3, 2048, 0, 2, 0, 1, 0, datetime.now(UTC), False),
        "vault",
        locale="ru",
    )
    recovery = status_context(AdminUnavailable("unavailable"), "recovery", locale="en")

    vault_html = AdminTemplateRenderer().render(
        "status.html", locale="ru", context=_base("vault", "ru") | vault
    )
    recovery_html = AdminTemplateRenderer().render(
        "status.html", locale="en", context=_base("recovery", "en") | recovery
    )

    assert "2,0 KiB" in vault_html
    assert "C:\\" not in vault_html and "/var/" not in vault_html
    assert "local administrative CLI" in recovery_html


def test_session_expiry_format_is_locale_stable() -> None:
    now = datetime.now(UTC)
    item = AdminDeviceItem(uuid4(), "Phone", "ANDROID", now - timedelta(minutes=1))
    context = page_context(AdminPage((item,), None), "devices", locale="en")
    assert "UTC" in str(context["rows"])


def test_session_filters_survive_pagination_and_terminal_sessions_have_no_actions() -> None:
    now = datetime.now(UTC)
    active, expired, revoked, current = (uuid4() for _ in range(4))
    filters = AdminSessionFilters("ACTIVE", "24h", "no", "revoke")
    context = page_context(
        AdminPage(
            (
                AdminSessionItem(active, "ANDROID_LEGACY", "ACTIVE", now, now, False),
                AdminSessionItem(expired, "ANDROID_LEGACY", "EXPIRED", now, now, False),
                AdminSessionItem(revoked, "BROWSER", "REVOKED", now, now, False),
                AdminSessionItem(current, "BROWSER", "ACTIVE", now, now, True),
            ),
            str(active),
        ),
        "sessions",
        locale="ru",
        session_filters=filters,
    )
    html = AdminTemplateRenderer().render(
        "table.html", locale="ru", context=_base("sessions", "ru") | context
    )
    assert f"/admin/confirm/session/{active}?lang=ru" in html
    assert all(str(identifier) not in html for identifier in (expired, revoked, current))
    assert "Истекла" in html and "Отозвана" in html
    assert 'name="state"' in html and 'value="ACTIVE" selected' in html
    assert 'value="24h" selected' in html and 'value="no" selected' in html
    assert 'value="revoke" selected' in html
    assert "state=ACTIVE&amp;expires=24h&amp;current=no&amp;action=revoke" in html
    assert f"after={active}" in html
    assert "за последние 7 дней" in html
    assert "Музыка при этом может не играть" in html


def test_session_filters_remain_available_for_empty_results() -> None:
    context = page_context(AdminPage((), None), "sessions", locale="en")
    html = AdminTemplateRenderer().render(
        "table.html", locale="en", context=_base("sessions", "en") | context
    )
    assert html.count("<select ") == 4
    assert "Nothing to show" in html
    assert "/admin/sessions?lang=en" in html
    assert "even when no music is playing" in html


def test_jobs_page_renders_download_progress_statistics_and_live_refresh() -> None:
    now = datetime.now(UTC)
    items = (
        AdminJobItem(uuid4(), "discovery.acquire", "RUNNING", now, 1, 3),
        AdminJobItem(uuid4(), "library.import", "QUEUED", now, None, None),
        AdminJobItem(uuid4(), "audio.standard_analysis", "COMPLETED", now, 2, 2),
        AdminJobItem(uuid4(), "discovery.acquire", "FAILED", now, 0, 3),
    )

    context = jobs_context(AdminPage(items, str(uuid4())), locale="ru", live=True)
    html = AdminTemplateRenderer().render(
        "jobs.html", locale="ru", context=_base("jobs", "ru") | context
    )

    assert context["summary"] == (
        {"label": "jobs_active", "value": "1", "tone": "active"},
        {"label": "music_downloads", "value": "2", "tone": "download"},
        {"label": "jobs_completed", "value": "1", "tone": "good"},
        {"label": "jobs_attention", "value": "1", "tone": "warn"},
    )
    assert '<meta http-equiv="refresh" content="10;url=/admin/jobs?lang=ru&amp;live=1">' in html
    assert '<progress value="1" max="3"' in html
    assert "1 / 3 · 33%" in html
    assert "Загрузка музыки" in html
    assert 'class="mobile-navigation"' in html
    assert '<p class="eyebrow">AutPlay Admin' not in html
    assert all(str(item.job_id) not in html for item in items)


def test_jobs_only_offer_applicable_commands_and_preserve_queue_link() -> None:
    now = datetime.now(UTC)
    retry = AdminJobItem(uuid4(), "library.import", "FAILED", now, 0, 1, command="retry")
    cancel = AdminJobItem(uuid4(), "library.import", "QUEUED", now, 0, 1, command="cancel")
    blocked = AdminJobItem(uuid4(), "library.import", "QUEUED", now, 0, 1, command="dependency")
    renderer = AdminTemplateRenderer()

    def render(*jobs: AdminJobItem, live: bool = False) -> str:
        context = jobs_context(AdminPage(jobs, None), locale="en", live=live)
        context.update(csrf_token="test", operation_id=uuid4())
        return renderer.render("jobs.html", locale="en", context=_base("jobs", "en") | context)

    html = render(retry, blocked)
    assert 'href="/admin/job-queue?lang=en"' in html
    assert f'name="pick_{retry.job_id}"' in html and f'name="pick_{blocked.job_id}"' not in html
    assert 'value="retry"' in html and 'value="cancel"' not in html
    html = render(cancel)
    assert 'value="cancel"' in html and 'value="retry"' not in html
    html = render(cancel, retry)
    assert 'value="cancel"' in html and 'value="retry"' in html
    for html in (render(blocked), render(cancel, retry, live=True)):
        assert "/admin/jobs/selection" not in html and 'name="pick_' not in html


def test_dashboard_names_all_bounded_health_components() -> None:
    actor = WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0)
    context = dashboard_context(
        AdminDashboard(
            "Private",
            True,
            7,
            False,
            postgresql_ready=True,
            worker_status="UNKNOWN",
            vault_status="DEGRADED",
        ),
        actor,
        locale="en",
    )
    health = context["health"]
    assert isinstance(health, tuple)
    assert [item["label"] for item in health] == [
        "component_api",
        "component_postgresql",
        "component_worker",
        "component_vault",
        "component_job_queue",
    ]
    html = AdminTemplateRenderer().render(
        "dashboard.html", locale="en", context=_base("dashboard", "en") | context
    )
    assert "PostgreSQL" in html and "CPU worker" in html and "Vault" in html


def test_discovery_navigation_exposes_only_enabled_surfaces() -> None:
    default_hrefs = {
        child.href for section in navigation("dashboard") for child in section.children
    }
    manual_hrefs = {
        child.href
        for section in navigation("discovery", discovery_enabled=True)
        for child in section.children
    }
    enabled = navigation(
        "discovery-automation",
        discovery_enabled=True,
        discovery_automation_enabled=True,
    )

    assert "/admin/discovery" not in default_hrefs
    assert "/admin/discovery/automation" not in default_hrefs
    assert "/admin/discovery" in manual_hrefs
    assert "/admin/discovery/automation" not in manual_hrefs
    assert [item.href for item in enabled if item.current] == ["/admin/music"]
    assert [child.href for item in enabled for child in item.children if child.current] == [
        "/admin/discovery/automation"
    ]


def test_server_navigation_has_one_event_log() -> None:
    items = navigation("audit", quotas_enabled=True)
    server = next(item for item in items if item.href == "/admin/server")
    assert server.current
    assert [child.href for child in server.children].count("/admin/audit") == 1
    assert "/admin/diagnostics" not in [child.href for child in server.children]
    assert [child.href for child in server.children if child.current] == ["/admin/audit"]


def test_dashboard_uses_real_load_and_hides_expired_readings() -> None:
    actor = WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0)
    now = datetime.now(UTC)
    for fresh in (True, False):
        dashboard = AdminDashboard(
            "Private",
            True,
            1,
            False,
            worker_status="HEALTHY" if fresh else "UNAVAILABLE",
            vault_status="DEGRADED",
            worker=AdminWorkerHealth(now, fresh, True, 75.5, 1048576, 8388608, 2, 4),
            vault=AdminVaultStatus(2, 2048, 1, 0, 3, 0, 2, None, False, 1, 1, 1),
        )
        context = dashboard_context(dashboard, actor, locale="ru")
        html = AdminTemplateRenderer().render(
            "dashboard.html", locale="ru", context=_base("dashboard", "ru") | context
        )
        assert ("75,5%" in html) is fresh
        assert ("Обрабатывает" in html) is fresh
        assert (">Нет связи</span>" in html) is not fresh
        assert "Отсутствующие копии" in html and "Повреждённые копии" in html
        assert "Копии в карантине" in html
        assert "/admin/vault?lang=ru" in html
        assert "data-health-refresh=" in html
        assert "dashboard-health-v1.js" in html


def test_vault_detail_and_dashboard_agree_on_quarantine_only_warning() -> None:
    actor = WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0)
    value = AdminVaultStatus(1, 0, 1, 0, 0, 0, 0, None, False)
    assert status_context(value, "vault", locale="en")["status_key"] == "status_degraded"
    dashboard = AdminDashboard("Private", True, 1, False, vault_status="DEGRADED", vault=value)
    context = dashboard_context(dashboard, actor, locale="en")
    html = AdminTemplateRenderer().render(
        "dashboard.html", locale="en", context=_base("dashboard", "en") | context
    )
    assert "Quarantined objects" in html

from __future__ import annotations

import os
from dataclasses import replace
from datetime import UTC, datetime
from html import unescape
from pathlib import Path
from urllib.parse import parse_qs, urlsplit

import pytest
from autplay.runtime.api_diagnostics import STAGES
from autplay.runtime.diagnostic_history import (
    HISTORY_REASONS,
    DiagnosticFilter,
    DiagnosticReport,
    DiagnosticSample,
)
from autplay.runtime.metrics import ApiMetricPoint
from autplay.web.presentation import api_traffic_context, navigation
from autplay.web.renderer import AdminTemplateRenderer, read_static_asset
from playwright.sync_api import Route, expect, sync_playwright

_NOW = datetime(2026, 12, 29, 9, 21, tzinfo=UTC)
_MINUTE = int(_NOW.timestamp()) // 60
_ALERT = DiagnosticSample(_MINUTE, "android", "discovery", "tls", 0, "1.1.10", 9, 34, 0)
_REPORT = DiagnosticReport(
    rows=(
        replace(_ALERT, count=17),
        DiagnosticSample(_MINUTE - 42, "api", "complete", "device_limit", 409, "1.1.9", 8, 1, 142),
        DiagnosticSample(_MINUTE - 74, "api", "refresh", "revoked", 401, "unknown", 4, 17, 58),
        DiagnosticSample(_MINUTE - 93, "api", "devices", "disconnect", 200, "1.1.10", 2, 6, 984),
        DiagnosticSample(_MINUTE - 8, "api", "discovery", "ok", 200, "1.1.10", 487, 31, 138),
        DiagnosticSample(_MINUTE - 8, "api", "login", "ok", 200, "1.1.10", 376, 32, 211),
        DiagnosticSample(_MINUTE - 8, "api", "complete", "ok", 200, "1.1.10", 331, 32, 302),
        DiagnosticSample(_MINUTE - 20, "api", "refresh", "ok", 200, "unknown", 212, 10, 87),
    ),
    versions=("1.1.10", "1.1.9", "unknown"),
    total=1437,
    errors=31,
    groups=8,
    daily=tuple(
        (f"2026-12-{day}", total, errors)
        for day, (total, errors) in enumerate(
            ((200, 1), (171, 2), (182, 4), (193, 0), (240, 9), (201, 3), (250, 12)), 23
        )
    ),
)


def _page(locale: str, **updates: object) -> str:
    context: dict[str, object] = {
        "page_title": "Sona",
        "authenticated": True,
        "development_mode": False,
        "navigation": navigation("connection-history", users_enabled=True, history_enabled=True),
        "flash": None,
        "language_url": f"/admin/connection-history?lang={'en' if locale == 'ru' else 'ru'}",
        "filters": DiagnosticFilter(),
        "report": _REPORT,
        "diagnostic_alerts": (_ALERT,),
        "stages": tuple(sorted(STAGES)),
        "reasons": tuple(sorted(HISTORY_REASONS)),
    }
    return AdminTemplateRenderer().render(
        "diagnostics.html", locale=locale, context=context | updates
    )


def test_unavailable_and_empty_history_keep_filter_choices_and_distinct_messages() -> None:
    filters = DiagnosticFilter(30, "android", "discovery", "tls", "1.1.8")
    unavailable = _page("en", report=None, diagnostic_alerts=None, filters=filters)
    assert "History is temporarily unavailable" in unavailable
    assert "Could not check for repeated errors" in unavailable
    assert "diagnostic-overview" not in unavailable
    empty = _page("en", report=DiagnosticReport((), (), 0, 0, 0, ()), filters=filters)
    assert "No data matches" in empty and "temporarily unavailable" not in empty
    for value in ("30", "android", "discovery", "tls", "1.1.8"):
        assert f'value="{value}" selected' in empty and f'value="{value}" selected' in unavailable


def test_mixed_alert_omits_version_filter_and_does_not_invent_http_or_duration() -> None:
    mixed = replace(_ALERT, version="mixed")
    html = _page("ru", diagnostic_alerts=(mixed,), report=replace(_REPORT, groups=132))
    assert "Разные версии" in html and "version=mixed" not in html and "HTTP 0" not in html
    assert "Показано 8 / 132" in html
    row = html.split('<tr data-source="android"', 1)[1].split("</tr>", 1)[0]
    assert row.count(">—</td>") == 2 and "09:21:34 UTC" in row
    assert "2026-12-23" in html and "2026-12-29" in html


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_error_filter_and_group_links_keep_period_and_language(locale: str) -> None:
    sample = replace(_ALERT, last_second=0, version="unknown")
    report = replace(_REPORT, rows=(sample,), groups=1)
    html = _page(
        locale,
        filters=DiagnosticFilter(days=30, reason="errors"),
        diagnostic_alerts=(sample,),
        report=report,
    )
    assert '<option value="errors" selected>' in html
    expected = (
        f"/admin/connection-history?lang={locale}&days=30&source=android&stage=discovery"
        "&reason=tls&version=unknown#diag-filters"
    )
    assert unescape(html).count(expected) == 2
    assert "09:21 UTC" in html and "09:21:00 UTC" not in html
    narrowed = DiagnosticFilter(30, "android", "discovery", "tls", "unknown")
    result = _page(locale, filters=narrowed, report=report, diagnostic_alerts=())
    assert expected not in unescape(result)


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_history_layout_daily_totals_and_filter_submission(locale: str) -> None:
    markup = _page(locale)

    def serve(route: Route) -> None:
        path = urlsplit(route.request.url).path
        if path.startswith("/admin/static/"):
            content, _ = read_static_asset(path.rsplit("/", 1)[1])
            mime = "text/css" if path.endswith(".css") else "application/javascript"
            route.fulfill(content_type=mime, body=content)
        else:
            route.fulfill(content_type="text/html; charset=utf-8", body=markup)

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(timezone_id="Europe/Moscow")
        page.route("**/*", serve)
        page.goto(f"https://sona.test/admin/connection-history?lang={locale}")
        expect(page.locator(".diagnostic-events time").first).to_contain_text("12:21:34")
        for width in (1440, 1024, 768, 390, 320):
            page.set_viewport_size({"width": width, "height": 1050})
            assert page.evaluate(
                "document.documentElement.scrollWidth === document.documentElement.clientWidth"
            )
            target = os.environ.get("AUTPLAY_DIAGNOSTICS_EVIDENCE_DIR")
            if target and locale == "ru" and width == 1440:
                page.screenshot(path=Path(target) / "sona-history-1110.png", full_page=True)
        page.locator("[data-theme-toggle]").click()
        page.locator(".diagnostic-daily summary").focus()
        page.keyboard.press("Enter")
        expect(page.locator(".diagnostic-daily tbody tr")).to_have_count(7)
        expect(page.locator(".diagnostic-daily tbody tr").first).to_contain_text("2026-12-29")
        selected = {
            "days": "30",
            "stage": "discovery",
            "source": "android",
            "version": "1.1.10",
            "reason": "tls",
        }
        for field, value in selected.items():
            page.locator("#diag-" + field).select_option(value)
        page.locator(".diagnostic-filters button").click()
        page.wait_for_url("**/connection-history?*days=30*")
        assert parse_qs(urlsplit(page.url).query) == {
            key: [value] for key, value in (selected | {"lang": locale}).items()
        }
        browser.close()


def test_dashboard_alert_refresh_preserves_expanded_traffic_and_keyboard_focus() -> None:
    renderer = AdminTemplateRenderer()

    def traffic(samples: tuple[DiagnosticSample, ...]) -> str:
        return renderer.render(
            "dashboard_api.html",
            locale="ru",
            context={
                "api_traffic": api_traffic_context(
                    (ApiMetricPoint(_NOW, 1, 0, 10.0),), locale="ru"
                ),
                "diagnostic_alerts": samples,
            },
        )

    page_html = (
        '<div data-health-stale hidden></div><div data-health-refresh="/health"></div>'
        + traffic(())
    )
    script, _ = read_static_asset("dashboard-health-v1.js")
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page()
        page.clock.install()
        page.route("**/*", lambda route: route.fulfill(body=page_html, content_type="text/html"))
        page.route("**/health", lambda route: route.fulfill(body=traffic((_ALERT,))))
        page.goto("https://sona.test/admin/")
        page.add_script_tag(content=script.decode())
        expect(
            page.locator('[href="/admin/connection-history?lang=ru&reason=errors"]')
        ).to_be_visible()
        summary = page.locator(".api-chart-details summary")
        summary.focus()
        page.keyboard.press("Enter")
        page.clock.run_for(10000)
        expect(page.locator("[data-diagnostic-alerts] a")).to_contain_text("TLS")
        expect(page.locator(".api-chart-details")).to_have_attribute("open", "")
        expect(summary).to_be_focused()
        browser.close()


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_actionable_diagnostics_offer_only_enabled_tools(locale: str) -> None:
    for reason in sorted(HISTORY_REASONS):
        result = _page(locale, filters=DiagnosticFilter(reason=reason))
        assert ("data-diagnostic-help" in result) == (reason not in {"ok", "login_probe"})
    for owner in (False, True):
        html = _page(
            locale,
            filters=DiagnosticFilter(reason="device_limit"),
            navigation=navigation(
                "connection-history",
                history_enabled=True,
                users_enabled=owner,
                quotas_enabled=owner,
            ),
        )
        help_panel = html.split("data-diagnostic-help>", 1)[1].split("</section>", 1)[0]
        for tool in ("users", "quotas"):
            assert (f"/admin/{tool}?lang={locale}" in help_panel) is owner
        assert "<form" not in help_panel

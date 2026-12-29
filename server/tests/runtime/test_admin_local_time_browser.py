from __future__ import annotations

import threading
from datetime import UTC, datetime
from importlib.resources import files

import pytest
import uvicorn
from autplay.adapters.postgresql.automatic_download_history import (
    AutomaticDownload,
    AutomaticDownloadHistory,
)
from autplay.domain.admin_views import AdminDashboard, AdminWorkerHealth
from autplay.runtime.api_diagnostics import ApiDiagnostic
from autplay.runtime.metrics import ApiMetricPoint
from autplay.web.presentation import api_traffic_context
from autplay.web.renderer import AdminTemplateRenderer, read_static_asset
from playwright.sync_api import expect, sync_playwright

from .test_admin_vault import _vault
from .test_admin_web_http import _client, _Views
from .test_backup_control_browser import _free_loopback_port, _wait_until_started


@pytest.mark.parametrize("timezone,hour", (("Europe/Moscow", "14"), ("America/New_York", "07")))
def test_admin_uses_browser_timezone_after_fragment_refresh(
    monkeypatch: pytest.MonkeyPatch, timezone: str, hour: str
) -> None:
    minute = [15]

    def dashboard(self: _Views, actor: object) -> AdminDashboard:
        return AdminDashboard(
            "Test server",
            True,
            3,
            False,
            worker_status="HEALTHY",
            vault_status="DEGRADED",
            worker=AdminWorkerHealth(
                datetime(2026, 10, 6, 11, minute[0], tzinfo=UTC), True, False, 1.0, 1024, 2048, 0, 0
            ),
            vault=_vault(),
        )

    monkeypatch.setattr(_Views, "dashboard", dashboard)
    port = _free_loopback_port()
    origin = f"http://127.0.0.1:{port}"
    client, _ = _client(AdminTemplateRenderer(), origin=origin)
    server = uvicorn.Server(
        uvicorn.Config(client.app, host="127.0.0.1", port=port, log_level="error", access_log=False)
    )
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    _wait_until_started(server)
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            page = browser.new_page(timezone_id=timezone, viewport={"width": 390, "height": 1000})
            page.context.add_cookies(
                [{"name": "autplay_admin_dev", "value": "session", "url": origin}]
            )
            page.clock.install()
            page.goto(origin + "/admin/?lang=ru")
            signal = page.locator(".health-updated time[data-local-time]")
            expect(signal).to_contain_text(hour + ":15")
            expect(page.locator("[data-vault-disk]")).to_contain_text("60,0%")
            assert page.evaluate(
                "document.documentElement.scrollWidth === document.documentElement.clientWidth"
            )
            minute[0] = 16
            with page.expect_response(lambda response: "fragment=health" in response.url):
                page.clock.run_for(10000)
            expect(signal).to_contain_text(hour + ":16")
            browser.close()
    finally:
        server.should_exit = True
        thread.join(5)
        assert not thread.is_alive()


@pytest.mark.parametrize(
    "locale,timezone,hour", (("ru", "Europe/Moscow", "14"), ("en", "America/New_York", "07"))
)
def test_diagnostics_show_local_seconds_while_charts_keep_minutes(
    locale: str, timezone: str, hour: str
) -> None:
    point = ApiMetricPoint(
        datetime(2026, 10, 6, 11, 15, tzinfo=UTC),
        1,
        0,
        20.0,
        (ApiDiagnostic("complete", "device_limit", 409, 1, 3, 20),),
    )
    markup = AdminTemplateRenderer().render(
        "dashboard_api.html",
        locale=locale,
        context={"api_traffic": api_traffic_context((point,), locale=locale)},
    )
    script, _ = read_static_asset("admin-local-time-v1.js")
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(timezone_id=timezone)
        page.set_content(f'<html lang="{locale}"><body>{markup}</body></html>')
        page.add_script_tag(content=script.decode())
        diagnostics = page.locator("[data-api-diagnostics] time")
        expect(diagnostics).to_contain_text([hour + ":15:03", hour + ":15:03"])
        chart = page.locator(".api-chart-time time")
        expect(chart).to_contain_text(hour + ":15")
        expect(chart).not_to_contain_text(hour + ":15:")
        diagnostics.first.evaluate("(node) => node.dateTime = '2026-10-06T11:15:54Z'")
        expect(diagnostics.first).to_contain_text(hour + ":15:54")
        browser.close()


def test_automatic_download_history_groups_rows_at_local_midnight() -> None:
    history = AutomaticDownloadHistory(
        entries=tuple(
            AutomaticDownload(
                datetime(2026, 12, 7, hour, 30, tzinfo=UTC), title, "Artist", "release_watcher"
            )
            for hour, title in ((23, "Night"), (21, "Midnight"), (20, "Evening"))
        ),
        has_older=False,
    )
    markup = AdminTemplateRenderer().render(
        "automatic_download_history.html",
        locale="ru",
        context={"history": history, "history_page": 1},
    )
    local_time_script = (
        files("autplay.web").joinpath("static/admin-local-time-v1.js").read_text(encoding="utf-8")
    )

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(timezone_id="Europe/Moscow")
        page.set_content(f'<html lang="ru"><body>{markup}</body></html>')
        expect(page.locator("tbody")).to_have_count(1)
        page.add_script_tag(content=local_time_script)
        groups = page.locator("tbody")
        expect(groups).to_have_count(2)
        expect(page.locator("th[data-local-day]")).to_contain_text(["8 декабря", "7 декабря"])
        expect(groups.nth(0).locator("tr[data-download-entry]")).to_have_count(2)
        expect(groups.nth(0)).to_contain_text("Midnight")
        expect(groups.nth(0).locator("time").last).to_contain_text("00:30")
        expect(groups.nth(1)).to_contain_text("Evening")
        browser.close()

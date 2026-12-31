"""Exercise the owner maintenance workflow in Chromium against the AdminWeb router."""

from __future__ import annotations

import json
from pathlib import Path
from unittest.mock import Mock
from urllib.parse import urlsplit

import pytest
from autplay.adapters.postgresql.readiness import ReadinessResult
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from playwright.sync_api import Locator, Page, Route, expect, sync_playwright
from starlette.testclient import TestClient

from .test_admin_web_http import _Commands, _Views, _Web

_ORIGIN = "https://admin.test"
_REPORT_PATH = "/admin/maintenance/report.json"


def _tab_to(page: Page, link: Locator) -> None:
    expect(link).to_be_visible()
    page.locator("main").focus()
    for _ in range(32):
        page.keyboard.press("Tab")
        if link.evaluate("a => a === document.activeElement"):
            break
    expect(link).to_be_focused()
    expect(link).to_be_in_viewport()
    assert link.evaluate(
        "a => a.matches(':focus-visible') && parseFloat(getComputedStyle(a).outlineWidth) > 0"
    )


@pytest.mark.parametrize(("locale", "title"), (("ru", "Обслуживание"), ("en", "Maintenance")))
def test_owner_can_check_and_download_maintenance_report(
    locale: str, title: str, tmp_path: Path
) -> None:
    check = Mock(return_value=ReadinessResult(ready=True, component="postgresql"))
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=_Web(),
            views=_Views(),
            commands=_Commands(),
            origin=_ORIGIN,
            renderer=AdminTemplateRenderer(),
            source_secret=b"s" * 32,
            readiness_check=check,
        )
    )
    client = TestClient(app, base_url=_ORIGIN)
    client.cookies.set("__Host-autplay_admin", "session")
    reports: list[str] = []

    def serve(route: Route) -> None:
        request = route.request
        response = client.request(request.method, request.url, follow_redirects=False)
        if urlsplit(request.url).path == _REPORT_PATH:
            reports.append(response.headers["content-type"].split(";")[0])
        route.fulfill(
            status=response.status_code, headers=dict(response.headers), body=response.content
        )

    with client, sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 390, "height": 844}, reduced_motion="reduce")
        page.route(_ORIGIN + "/**", serve)
        page.goto(f"{_ORIGIN}/admin/?lang={locale}")
        path = f"/admin/maintenance?lang={locale}"
        _tab_to(page, page.locator(f'main a[href="{path}"]'))
        check.assert_not_called()
        page.keyboard.press("Enter")
        expect(page).to_have_url(_ORIGIN + path)
        expect(page.get_by_role("heading", level=1, name=title, exact=True)).to_be_visible()
        check.assert_called_once_with()
        database = page.locator('[data-check="postgresql"]')
        expect(database).to_have_attribute("data-tone", "good")
        root = page.locator("html")
        expect(root).to_have_attribute("lang", locale)
        refresh = page.locator("a[data-maintenance-refresh]")
        report = page.locator("a[data-maintenance-report]")
        for theme in ("dark", "light"):
            if theme == "light":
                page.locator("[data-theme-toggle]").click()
            expect(root).to_have_attribute("data-admin-theme", theme)
            for width in (1440, 1024, 390, 320):
                page.set_viewport_size({"width": width, "height": 844})
                root.evaluate("el => el.style.fontSize = '200%'")
                assert root.evaluate("el => el.scrollWidth === el.clientWidth"), (theme, width, 2)
                root.evaluate("el => el.style.fontSize = ''")
                assert root.evaluate("el => el.scrollWidth === el.clientWidth"), (theme, width)
                for link in (refresh, report):
                    expect(link).to_be_visible()
                    assert link.evaluate(
                        "a => { const r = a.getBoundingClientRect(); "
                        "return r.left >= 0 && r.right <= document.documentElement.clientWidth; }"
                    ), (theme, width)

        check.return_value = ReadinessResult(
            ready=False, component="postgresql_schema", code="database_migration_mismatch"
        )
        _tab_to(page, refresh)
        with page.expect_navigation(url=_ORIGIN + path):
            page.keyboard.press("Enter")
        expect(root).to_have_attribute("data-admin-theme", "light")
        expect(database).to_have_attribute("data-tone", "bad")
        assert check.call_count == 2
        _tab_to(page, report)
        assert not reports
        with page.expect_download() as downloaded:
            page.keyboard.press("Enter")
        download = downloaded.value
        assert urlsplit(download.url).path == _REPORT_PATH
        assert reports == ["application/json"]
        assert download.suggested_filename == "sona-diagnostics.json"
        target = tmp_path / download.suggested_filename
        download.save_as(target)
        data = target.read_text(encoding="utf-8")
        payload = json.loads(data)
        assert payload["schema_version"] == 1
        assert payload["checks"]["postgresql"]["code"] == "database_mismatch"
        assert "Test server" not in data
        expect(page).to_have_url(_ORIGIN + path)
        browser.close()

"""Exercise keyboard navigation, private filters and archive actions in Chromium."""

import socket
import threading
from collections.abc import Iterator
from pathlib import Path
from unittest.mock import ANY, Mock

import pytest
import uvicorn
from playwright.sync_api import expect, sync_playwright

from .test_backup_control_browser import _wait_until_started
from .test_preservation_archive_http import archive_app


@pytest.fixture
def archive_server(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> Iterator[tuple[str, Mock, Mock]]:
    with socket.create_server(("127.0.0.1", 0)) as listener:
        port = listener.getsockname()[1]
        origin = f"http://127.0.0.1:{port}"
        app, _, review, source = archive_app(tmp_path, origin, monkeypatch)
        server = uvicorn.Server(
            uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error", access_log=False)
        )
        thread = threading.Thread(target=server.run, kwargs={"sockets": [listener]}, daemon=True)
        thread.start()
        try:
            _wait_until_started(server)
            yield origin, review, source
        finally:
            server.should_exit = True
            thread.join(5)
            assert not thread.is_alive()


def test_archive_views(archive_server: tuple[str, Mock, Mock]) -> None:
    origin, review, source = archive_server
    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 375, "height": 850})
        page.context.add_cookies([{"name": "autplay_admin_dev", "value": "session", "url": origin}])
        errors = []
        page.on("pageerror", lambda exc: errors.append(str(exc)))
        url = origin + "/admin/acquisition?lang=ru"
        page.goto(url + "#preservation")
        overview = page.locator("#archive-overview")
        expect(overview).to_be_visible()
        expect(overview.locator(".archive-summary dd")).to_have_text(["2", "1", "1"])
        expect(overview).to_contain_text("Частичная проверка")
        page.locator(".archive-menu a[href='#archive-copies']").press("Enter")
        copies = page.locator("#archive-copies")
        expect(copies).to_be_visible()
        expect(copies.locator(".archive-summary dd")).to_have_text(["2", "1", "1", "1"])
        expect(copies.locator("li").first).to_contain_text("a1234567890")
        expect(copies.locator("li").first).to_contain_text("Полный Chromaprint")
        expect(copies.locator("li").last).to_contain_text("Нет ID публикации")
        expect(copies.locator("li").last).to_contain_text("Нет полного отпечатка")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        page.locator(".archive-menu a[href='#archive-changes']").press("Enter")
        expect(copies).to_be_hidden()
        expect(overview).to_be_hidden()
        visible = page.locator("[data-archive-change]:visible")
        expect(visible).to_have_count(2)
        for key, value in {
            "artist": "green",
            "version": "master",
            "source": "library",
            "region": "DE",
            "date": "2026-03-01",
        }.items():
            page.locator(f"[data-archive-filter='{key}']").fill(value)
            expect(visible).to_have_count(1)
            page.locator("[data-archive-reset]").click()
            expect(visible).to_have_count(2)
        page.locator("[data-archive-filter=change]").select_option("audio_changed")
        expect(visible).to_have_count(1)
        assert page.url == url + "#archive-changes"
        visible.locator("a[href^='#archive-job-']").click()
        services = page.locator("#archive-services")
        expect(services).to_be_visible()
        expect(services.locator(":target")).to_contain_text("Original master")
        expect(services.locator(".archive-counts dd")).to_have_text(
            ["Готов", "Нет связи", "1", "0"]
        )
        expect(services).to_contain_text("Истекло время ожидания")
        page.locator(".archive-menu a[href='#archive-review']").click()
        page.locator("#archive-review a[href^='#archive-version']").click()
        version = page.locator("#archive-version-0")
        expect(version.locator("table")).to_be_visible()
        expect(version).to_contain_text("Remastered")
        expect(version).to_contain_text("Расхождение")
        expect(version.locator("summary").first).to_contain_text("Возможна скрытая замена аудио")
        samples = version.locator(".archive-fingerprints li")
        expect(samples.locator("code")).to_have_text(["a" * 64, "b" * 64])
        expect(samples.last).to_contain_text("Отпечаток изменился")
        expect(samples.locator("strong")).to_have_text(["Подключённая библиотека · track-001"] * 2)
        expect(samples.locator("dl > div:first-child dd")).to_have_text(["2020-03-01"] * 2)
        search = version.locator(".archive-origins")
        expect(search).to_contain_text("Недоступные источники · MusicBrainz")
        ranked = search.locator("li")
        expect(ranked).to_have_count(3)
        expect(ranked.first).to_contain_text("Предварительный выбор")
        expect(ranked.first).to_contain_text("Совпадает аудиоотпечаток")
        expect(ranked.first.locator("dt")).to_have_text(["Загрузка", "Публикация", "Релиз"])
        expect(ranked.first.locator("dd")).to_have_text(["2020-03-01", "2020-03-12", "2020-04-04"])
        expect(ranked.nth(1).locator("dd")).to_have_text(["2020-04-20", "—", "2020-04-04"])
        expect(ranked.nth(1).locator("a")).to_have_count(0)
        expect(ranked.last.locator("dd")).to_have_text(["—", "2018-01-01", "2020-04-04"])
        expect(search.locator(".archive-choice")).to_have_count(1)
        expect(page.locator("#archive-version-1 .archive-evidence")).to_have_count(0)
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        version.locator("form[action*='/review'] input[name=basis]").fill("Alternate mix")
        version.locator("button[value=reject]").click()
        expect(page).to_have_url(url + "#preservation")
        review.assert_called_once_with(ANY, ANY, "demo-1", "reject", "Alternate mix", "revision-1")
        page.set_viewport_size({"width": 1440, "height": 960})
        page.goto(origin + "/admin/acquisition?lang=en#archive-version-0")
        expect(search).to_contain_text("Original source search")
        expect(samples.last).to_contain_text("Fingerprint changed")
        expect(ranked.first.locator("dt")).to_have_text(["Upload", "Publication", "Release"])
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        page.goto(origin + "/admin/acquisition?lang=en#archive-services")
        expect(services).to_be_visible()
        with page.expect_navigation():
            services.get_by_role("button", name="Recheck").click()
        expect(page).to_have_url(origin + "/admin/acquisition?lang=en#archive-services")
        source.assert_called_once_with(ANY, ANY, ANY, "musicbrainz")
        assert not errors
        browser.close()

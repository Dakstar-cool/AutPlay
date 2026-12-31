"""Game controls use a separate JSON receipt, even with the global forms script loaded."""

from __future__ import annotations

import json
import socket
import threading
import time
from pathlib import Path
from typing import cast

import uvicorn
from autplay.application.acquisition_control import AcquisitionControlService
from autplay.entrypoints.acquisition_control_http import create_acquisition_control_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from playwright.sync_api import Page, Route, expect, sync_playwright

from .test_admin_web_http import _client
from .test_backup_control_browser import _wait_until_started


def _publish(root: Path, *, remaining: int = 0, operation: str | None = None) -> None:
    temporary = root / "heartbeat.tmp"
    temporary.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "last_seen_unix": time.time(),
                "sources": ["jamendo"],
                "network_game": {
                    "version": 1,
                    "base_kib_s": 2048,
                    "remaining_ms": remaining,
                    "operation_id": operation,
                    "result": "applied" if operation else None,
                },
            }
        ),
        encoding="utf-8",
    )
    temporary.replace(root / "agent.json")


def _layout(page: Page) -> None:
    assert page.locator("#game-mode").evaluate(
        "card => card.scrollWidth <= card.clientWidth && "
        "card.getBoundingClientRect().right <= window.innerWidth"
    )


def test_game_mode_in_admin(tmp_path: Path) -> None:
    # Keep the port reserved between building the Origin allowlist and starting Uvicorn.
    listener = socket.create_server(("127.0.0.1", 0))
    port = listener.getsockname()[1]
    origin = f"http://127.0.0.1:{port}"
    renderer = AdminTemplateRenderer()
    client, web = _client(renderer, origin=origin, acquisition_enabled=True)
    app = FastAPI()
    app.include_router(
        create_acquisition_control_router(
            web=web,
            acquisition=AcquisitionControlService(tmp_path),
            renderer=renderer,
            origin=origin,
        )
    )
    # Match the production order. The generic admin router has a /{surface} fallback.
    app.include_router(cast(FastAPI, client.app).router)
    server = uvicorn.Server(
        uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error", access_log=False)
    )
    thread = threading.Thread(target=server.run, kwargs={"sockets": [listener]}, daemon=True)
    thread.start()
    try:
        _wait_until_started(server)
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            page = browser.new_page(viewport={"width": 1350, "height": 960})
            page.context.add_cookies(
                [{"name": "autplay_admin_dev", "value": "session", "url": origin}]
            )
            errors: list[str] = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            card = page.locator("#game-mode")
            button = card.locator("button[type=submit]")
            slot = tmp_path / "requests/network-game.request"
            _publish(tmp_path)
            page.goto(origin + "/admin/acquisition?lang=ru")
            expect(button).to_be_enabled()
            expect(card).to_contain_text("Ночной лимит")
            _layout(page)
            card.locator("select").select_option("custom")
            duration = card.get_by_role("spinbutton")
            expect(duration).to_be_focused()
            duration.fill("1441")
            duration.press("Enter")
            assert not slot.exists() and web.mutation_calls == 0
            duration.fill("75")
            duration.press("Enter")
            expect(card.get_by_role("status").last).to_contain_text("Ждём подтверждения")
            expect(button).to_be_disabled()
            expect(card.locator("[data-badge]")).to_have_text("Выключен")
            card.locator("form").evaluate("form => form.requestSubmit()")
            queued = json.loads(slot.read_bytes())
            assert web.mutation_calls == 1 and queued["minutes"] == 75
            _publish(tmp_path, remaining=4_500_000, operation=queued["operation_id"])
            slot.unlink()
            expect(button).to_have_text("Отключить досрочно")
            expect(button).to_be_focused()
            expect(card.get_by_role("timer")).to_contain_text("01:")
            _layout(page)
            button.press("Enter")
            expect(card.locator("[data-feedback]")).to_contain_text("Ждём подтверждения")
            cancellation = json.loads(slot.read_bytes())
            assert cancellation["minutes"] == 0
            assert cancellation["operation_id"] != queued["operation_id"]
            _publish(tmp_path, operation=cancellation["operation_id"])
            slot.unlink()
            expect(button).to_have_text("Включить")
            expect(button).to_be_enabled()
            expect(card.get_by_role("timer")).not_to_be_visible()
            assert web.mutation_calls == 2

            page.set_viewport_size({"width": 390, "height": 950})
            page.emulate_media(reduced_motion="reduce")
            page.locator("[data-theme-toggle]").click()
            page.goto(origin + "/admin/acquisition?lang=en")
            expect(page.locator("html")).to_have_attribute("data-admin-theme", "light")
            expect(card).to_contain_text("Game mode")
            expect(card.locator("select")).to_have_value("60")
            _layout(page)
            card.locator("select").select_option("custom")
            _layout(page)
            page.evaluate("document.documentElement.style.fontSize = '200%'")
            _layout(page)
            page.evaluate("document.documentElement.style.fontSize = ''")
            _lost_response(page)
            assert web.mutation_calls == 2
            (tmp_path / "agent.json").unlink()
            page.reload()
            expect(card).to_contain_text("Unavailable")
            expect(button).not_to_be_visible()
            _check_live_drafts(page, origin)
            assert web.mutation_calls == 2
            assert not errors
            browser.close()
    finally:
        server.should_exit = True
        thread.join(5)
        listener.close()
        assert not thread.is_alive()


def _check_live_drafts(page: Page, origin: str) -> None:
    page.clock.install()
    url = f"{origin}/admin/acquisition?lang=en&live=1"
    page.goto(url)
    title = page.locator("form[action^='/admin/acquisition/track'] [name=title]")
    toggle = page.locator("[data-live-control] button")
    paused = page.locator("[data-refresh-paused]")
    title.fill("Draft title")
    title.blur()
    page.clock.fast_forward(11_000)
    expect(paused).to_be_visible()
    expect(title).to_have_value("Draft title")
    toggle.press("Enter")
    expect(paused).to_be_hidden()
    assert "live=" not in page.url
    toggle.press("Enter")
    expect(title).to_have_value("Draft title")
    expect(paused).to_be_visible()
    title.clear()
    title.blur()
    with page.expect_response(url):
        page.clock.fast_forward(11_000)
    expect(paused).to_be_hidden()


def _lost_response(page: Page) -> None:
    requests: list[str] = []

    def lose_post(route: Route) -> None:
        if route.request.method == "POST":
            requests.append(route.request.method)
            route.abort()
        else:
            route.continue_()

    page.route("**/acquisition/game-mode", lose_post)
    card = page.locator("#game-mode")
    card.get_by_role("spinbutton").fill("20")
    with page.expect_response(
        lambda res: res.request.method == "GET" and res.url.endswith("/acquisition/game-mode")
    ):
        card.get_by_role("button", name="Turn on").click()
    expect(card.locator("[data-feedback]")).to_contain_text("not confirmed")
    expect(card.locator("[data-badge]")).to_have_text("Off")
    assert requests == ["POST"]

"""Render an entirely intercepted address preview, including a delayed credential prompt."""

import os
from datetime import UTC, datetime
from hashlib import sha256
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import pytest
from autplay.application.web_passkeys import access_overview, key_state
from autplay.domain.web_passkeys import PasskeyMetadata
from autplay.web.presentation import navigation
from autplay.web.renderer import AdminTemplateRenderer, read_static_asset
from playwright.sync_api import Route, expect, sync_playwright


@pytest.mark.parametrize(("lang", "width"), [("ru", 1280), ("en", 390)])
def test_address_preview_is_inert_and_slow_registration_is_sent_once(lang: str, width: int) -> None:
    origin = "https://private.example.test"
    candidate = "https://admin.autplay.win"
    now = datetime.now(UTC)
    verified = PasskeyMetadata(
        uuid4(),
        "Laptop",
        now,
        now,
        None,
        sha256(b"private.example.test").digest(),
        sha256(origin.encode()).digest(),
        True,
        1,
    )
    keys = (verified, PasskeyMetadata(uuid4(), "A55", now, now, None))
    html = AdminTemplateRenderer().render(
        "passkeys.html",
        locale=lang,
        context={
            "authenticated": True,
            "development_mode": False,
            "flash": None,
            "language_url": "/admin/passkeys",
            "navigation": navigation(
                "passkeys", passkeys_enabled=True, users_enabled=True, maintenance_enabled=True
            ),
            "origin": origin,
            "next_origin": candidate,
            "passkeys": keys,
            "overview": access_overview(keys, origin, candidate),
            "states": {key.passkey_id: key_state(key, origin) for key in keys},
            "csrf_token": "fixture",
            "operation_id": str(uuid4()),
            "revoke_operations": {key.passkey_id: str(uuid4()) for key in keys},
        },
    )
    pending: list[Route] = []
    unexpected: list[str] = []

    def respond(route: Route) -> None:
        request = route.request
        path = urlsplit(request.url).path
        if not request.url.startswith(origin + "/"):
            unexpected.append(path)
            route.abort()
        elif path == "/admin/passkeys":
            route.fulfill(content_type="text/html; charset=utf-8", body=html)
        elif path.startswith("/admin/static/"):
            data, _ = read_static_asset(path.split("/")[-1])
            route.fulfill(
                content_type="text/css" if path.endswith(".css") else "text/javascript", body=data
            )
        elif path == "/admin/passkeys/options" and request.method == "POST":
            pending.append(route)
        else:
            unexpected.append(path)
            route.abort()

    with sync_playwright() as pw:
        browser = pw.chromium.launch()
        page = browser.new_page(viewport={"width": width, "height": 920}, reduced_motion="reduce")
        page.route("**/*", respond)
        page.goto(origin + "/admin/passkeys")
        expect(page.locator(".access-change")).to_contain_text(candidate)
        assert not page.locator("a[href*='admin.autplay.win']").count()
        expect(page.locator("[data-key-state=unknown]")).to_have_count(1)
        if directory := os.environ.get("AUTPLAY_PASSKEY_EVIDENCE_DIR"):
            Path(directory).mkdir(parents=True, exist_ok=True)
            page.screenshot(path=str(Path(directory) / f"preview-{lang}.png"), full_page=True)
        page.add_style_tag(content="html { font-size: 200% !important }")
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        current = page.locator("[data-current-key=true]")
        current.locator("summary").click()
        expect(current.locator(".notice")).to_have_count(2)
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        form = page.locator("form[data-passkey=register]")
        form.locator("input[name=label]").fill("Test")
        button = form.get_by_role("button")
        button.press("Enter")
        expect(button).to_be_disabled()
        expect(button).to_have_attribute("aria-busy", "true")
        form.evaluate("el => el.requestSubmit()")
        status = form.get_by_role("status")
        expect(status).not_to_be_empty()
        assert status.inner_text() == form.get_attribute("data-pending")
        assert len(pending) == 1
        pending[0].fulfill(status=403, body="{}")
        expect(button).to_be_enabled()
        assert status.inner_text() == form.get_attribute("data-error")
        assert len(pending) == 1 and not unexpected
        browser.close()

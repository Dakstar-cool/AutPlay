"""Exercise the bundled form handler without sending data to a live server."""

from datetime import UTC, datetime, timedelta
from pathlib import Path

import pytest
from autplay.web.renderer import AdminTemplateRenderer
from playwright.sync_api import Route, expect, sync_playwright


@pytest.mark.parametrize(
    ("locale", "pending", "error"),
    [
        ("ru", "Ждём ответа сервера", "Обновите страницу"),
        ("en", "Waiting for the server", "Reload the page"),
    ],
)
def test_form_wait_retry_and_fast_response(locale: str, pending: str, error: str) -> None:
    html = AdminTemplateRenderer().render(
        "login.html",
        locale=locale,
        context={
            "authenticated": False,
            "development_mode": False,
            "error_code": None,
            "flash": None,
            "language_url": "/admin/login",
            "challenge_id": "test",
            "operation_id": "test",
            "page_title": "Test",
            "preauth_nonce": "test",
        },
    )
    static = Path(__file__).resolve().parents[2] / "src" / "autplay" / "web" / "static"
    submissions: list[Route] = []

    def serve(route: Route) -> None:
        if route.request.method == "POST":
            submissions.append(route)
        elif "/admin/static/" in route.request.url:
            route.fulfill(path=static / route.request.url.split("?")[0].rsplit("/", 1)[1])
        else:
            route.fulfill(content_type="text/html", body=html)

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 360, "height": 800}, reduced_motion="reduce")
        page.route("**/*", serve)
        start = datetime(2026, 1, 1, tzinfo=UTC)
        page.clock.install(time=start)
        page.clock.pause_at(start + timedelta(minutes=1))
        page.goto("https://sona.invalid/admin/login")
        form = page.locator("form[method=post]")
        button = form.locator("button[type=submit]")
        form.evaluate("""form => {
            const locked = document.createElement('button');
            locked.disabled = true;
            locked.id = 'locked';
            form.append(locked);
        }""")
        invitation = page.locator("#browser-invitation")
        invitation.fill("x" * 40)
        toggle = page.locator("[data-invitation-toggle]")
        expect(invitation).to_have_attribute("type", "password")
        toggle.press("Enter")
        expect(invitation).to_have_attribute("type", "text")
        expect(toggle).to_have_text("Скрыть" if locale == "ru" else "Hide")
        page.clock.fast_forward(15_000)
        expect(invitation).to_have_attribute("type", "password")
        expect(invitation).to_have_value("x" * 40)
        toggle.click()
        page.evaluate("window.dispatchEvent(new Event('blur'))")
        expect(invitation).to_have_attribute("type", "password")
        toggle.click()
        assert not submissions
        button.focus()
        with page.expect_request(lambda request: request.method == "POST"):
            page.keyboard.press("Enter")
        expect(invitation).to_have_attribute("type", "password")
        status = form.get_by_role("status")
        expect(button).to_be_disabled()
        expect(button).to_have_attribute("aria-busy", "true")
        expect(status).to_be_empty()
        form.evaluate("form => form.requestSubmit()")
        page.clock.fast_forward(500)
        expect(status).to_contain_text(pending)
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        assert len(submissions) == 1
        submissions[0].abort()
        expect(status).to_contain_text(error)
        expect(button).to_be_enabled()
        expect(button).to_be_focused()
        expect(form.locator("#locked")).to_be_disabled()
        assert button.get_attribute("aria-busy") is None

        with page.expect_request(lambda request: request.method == "POST"):
            page.keyboard.press("Enter")
        expect(status).to_be_empty()
        assert len(submissions) == 2
        submissions[1].fulfill(content_type="text/html", body=html)
        expect(page.locator("#main")).to_be_focused()
        page.clock.fast_forward(500)
        expect(status).to_be_empty()
        assert len(submissions) == 2
        browser.close()

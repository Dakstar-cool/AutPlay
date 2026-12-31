from __future__ import annotations

import os
import threading
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID

import uvicorn
from autplay.domain.web_admin import WebActor
from autplay.entrypoints.admin_web_http import PendingDeviceAdmission
from autplay.web.renderer import AdminTemplateRenderer
from playwright.sync_api import Route, expect, sync_playwright

from .test_admin_web_http import _Admission, _client
from .test_backup_control_browser import _free_loopback_port, _wait_until_started


class _PendingAdmission(_Admission):
    def __init__(self) -> None:
        super().__init__()
        self.visible = False
        self.reads = 0

    def pending_reviews(self, actor: WebActor) -> tuple[PendingDeviceAdmission, ...]:
        self.reads += 1
        return super().pending_reviews(actor) if self.visible else ()

    def decide_pending_review(
        self,
        actor: WebActor,
        request_id: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
        device_name: str | None,
    ) -> None:
        super().decide_pending_review(
            actor, request_id, action, operation_id, request_sha256, device_name
        )
        self.visible = False


def test_pending_requests_refresh_preserve_names_and_submit_under_csp(tmp_path: Path) -> None:
    admission = _PendingAdmission()
    port = _free_loopback_port()
    origin = f"http://127.0.0.1:{port}"
    client, _ = _client(
        AdminTemplateRenderer(),
        admission,
        mobile_api_origin="https://mobile.test:8443",
        origin=origin,
    )
    evidence = Path(os.environ.get("AUTPLAY_DEVICE_EVIDENCE_DIR", str(tmp_path)))
    evidence.mkdir(parents=True, exist_ok=True)
    server = uvicorn.Server(
        uvicorn.Config(client.app, host="127.0.0.1", port=port, log_level="error", access_log=False)
    )
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    _wait_until_started(server)
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            page = browser.new_page(viewport={"width": 1440, "height": 1100})
            page.context.add_cookies(
                [{"name": "autplay_admin_dev", "value": "session", "url": origin}]
            )
            errors: list[str] = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            now = datetime.now(UTC)
            page.clock.install(time=now - timedelta(minutes=1))
            page.clock.pause_at(now)
            pending_url = f"{origin}/admin/connection-requests?lang=ru"
            page.goto(pending_url)
            assert page.locator(".pending-device").count() == 0
            admission.visible = True
            with page.expect_response(pending_url) as refresh:
                page.clock.run_for(5_000)
            assert refresh.value.status == 200
            name = page.locator('input[name="device_name"]')
            name.wait_for(state="visible")
            name.fill("Kitchen phone")
            page.evaluate("document.activeElement.blur()")
            before_edit = admission.reads
            # A request could be in flight before the server-side counter increments.
            requests: list[str] = []
            page.on("request", lambda request: requests.append(request.url))
            page.clock.run_for(5_500)
            assert name.input_value() == "Kitchen phone"
            assert page.locator('input[name="review_locator"]').count() == 0
            for width in (1440, 390):
                page.set_viewport_size({"width": width, "height": 1100})
                assert page.evaluate(
                    "document.documentElement.scrollWidth === document.documentElement.clientWidth"
                )
                page.screenshot(path=evidence / f"pending-devices-ru-{width}.png", full_page=True)
            assert pending_url not in requests
            assert admission.reads == before_edit

            # With the original name and no focused field, polling must still
            # leave an outstanding decision alone, even on a lost response.
            name.evaluate("input => { input.value = input.defaultValue; }")
            prefix = f"{origin}/admin/connection-requests/pending"
            post_url = f"{prefix}/{admission.request_id}/trust?lang=ru"
            held: list[Route] = []
            page.route(post_url, lambda route: held.append(route))
            trust = page.locator(".pending-device button").first
            with page.expect_request(post_url):
                trust.press("Enter")
            page.evaluate("document.activeElement.blur()")
            page.clock.run_for(5_500)
            assert pending_url not in requests and len(held) == 1
            assert trust.is_disabled()
            status = page.locator(".pending-device [data-form-status]")
            body = page.locator("body")
            assert status.text_content() == body.get_attribute("data-action-pending")
            held[0].abort()
            page.unroute(post_url)
            expect(trust).to_be_enabled()
            assert status.text_content() == body.get_attribute("data-action-error")
            assert not admission.calls
            name.fill("Kitchen phone")
            page.clock.resume()
            with page.expect_response(lambda response: response.request.method == "POST") as posted:
                page.locator('.pending-device button[type="submit"]').first.click()
            assert posted.value.status == 303, (page.url, posted.value.status, admission.calls)
            expect(page.locator(".pending-device")).to_have_count(0)
            assert page.url == pending_url
            assert admission.calls[-1][0] == "TRUST_DEVICE"
            assert admission.calls[-1][-1] == "Kitchen phone"

            # The form defaults to permanent trust. Each alternative must submit its
            # own endpoint and only the two approval actions require a device name.
            for action, expected, entered in (
                ("approve-once", "APPROVE_ONCE", "Study"),
                ("reject", "REJECT", ""),
                ("block", "BLOCK_DEVICE", ""),
            ):
                admission.visible = True
                page.goto(pending_url)
                name.fill(entered)
                button = page.locator(f'button[formaction*="/{action}?"]')
                before = len(admission.calls)
                with page.expect_response(
                    lambda response: response.request.method == "POST"
                ) as decision:
                    button.press("Enter")
                assert decision.value.status == 303
                assert decision.value.url.endswith(f"/{action}?lang=ru")
                expect(page.locator(".pending-device")).to_have_count(0)
                assert page.url == pending_url
                assert len(admission.calls) == before + 1
                assert admission.calls[-1][0] == expected
                assert admission.calls[-1][-1] == (entered or None)
            assert not errors
            browser.close()
    finally:
        server.should_exit = True
        thread.join(timeout=5)
        assert not thread.is_alive()

"""Verify that losing a committed job response leaves only an outcome check."""

from dataclasses import replace
from datetime import UTC, datetime
from unittest.mock import Mock
from uuid import uuid4

from autplay.domain.admin_views import AdminJobItem, AdminJobOperation, AdminPage
from playwright.sync_api import Route, expect, sync_playwright

from .test_admin_job_operations import ORIGIN, _client
from .test_admin_web_http import _Web


def test_slow_confirmation_loses_response_and_keeps_keyboard_lookup() -> None:
    views, commands = Mock(), Mock()
    now = datetime.now(UTC)
    job = AdminJobItem(
        uuid4(), "music.metadata.enrich", "FAILED", now, 0, 2, command="retry", group="attention"
    )
    views.page.return_value = AdminPage((job,), None)
    commands.job_selection.return_value = {
        "eligible": 1,
        "dependencies": 0,
        "skipped": 0,
        "targets": [(job.kind, str(job.job_id)[-8:])],
        "digest": "1" * 64,
    }
    commands.job_operation.return_value = AdminJobOperation(
        "retry", now, now, 1, 1, (replace(job, state="RUNNING", progress_current=1),)
    )
    delayed: list[tuple[Route, str]] = []
    with _client(_Web(), views, commands) as client, sync_playwright() as playwright:

        def serve(route: Route) -> None:
            request = route.request
            response = client.request(
                request.method,
                request.url,
                content=request.post_data_buffer,
                headers={"content-type": "application/x-www-form-urlencoded"},
            )
            if request.method == "POST" and response.status_code == 303:
                delayed.append((route, response.headers["location"]))
                return
            route.fulfill(
                status=response.status_code, headers=dict(response.headers), body=response.content
            )

        browser = playwright.chromium.launch()
        page = browser.new_page(viewport={"width": 320, "height": 844}, reduced_motion="reduce")
        page.route(ORIGIN + "/**", serve)
        page.goto(ORIGIN + "/admin/jobs?lang=en")
        page.get_by_role("checkbox").press("Space")
        page.locator("button[value=retry]").press("Enter")
        confirm = page.locator("form button.danger")
        lookup = page.locator("[data-operation-lookup]")
        expect(confirm).to_be_visible()
        expect(lookup).to_be_hidden()
        confirm.press("Enter")
        expect(page.locator("[data-form-status]")).not_to_have_text("")
        expect(confirm).to_be_disabled()
        expect(confirm).to_have_attribute("aria-busy", "true")
        page.locator("form").evaluate("form => form.requestSubmit()")
        assert len(delayed) == 1
        pending, destination = delayed[0]
        pending.abort()
        expect(lookup).to_be_focused()
        expect(lookup).to_have_attribute("href", destination)
        expect(confirm).to_be_disabled()
        page.locator("form").evaluate("form => form.requestSubmit()")
        lookup.press("Enter")
        expect(page.get_by_role("progressbar")).to_be_visible()
        commands.job_operation.return_value = AdminJobOperation(
            "retry", now, now, 1, 1, (replace(job, state="COMPLETED"),)
        )
        page.get_by_role("link", name="Check again").press("Enter")
        expect(page.locator("main [role=status]")).to_contain_text("All retried jobs completed")
        assert commands.job_selection.call_count == 2  # Preview and exactly one confirmation.
        browser.close()

"""Check owner previews, submission and recovery of a lost Vault response."""

from __future__ import annotations

import threading
from collections.abc import Iterator
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
import uvicorn
from autplay.application.vault_integrity import VaultPlan, VaultProgress
from autplay.application.vault_integrity_jobs import IntegrityJob, VaultIntegrityJobs
from autplay.domain.web_admin import WebAdminError
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from playwright.sync_api import Page, Route, expect, sync_playwright

from .test_admin_maintenance_browser import _tab_to
from .test_admin_vault import _vault
from .test_admin_web_http import _Commands, _Views, _Web
from .test_backup_control_browser import _free_loopback_port, _wait_until_started

_NOW = datetime(2026, 12, 30, 12, tzinfo=UTC)
_PLAN = VaultPlan(3, 4096, "a" * 64)
_FORM = "form[data-vault-command]"
type VaultPage = tuple[Page, Mock, str]


@pytest.fixture
def vault_page() -> Iterator[VaultPage]:
    # A real loopback redirect exercises both the POST and the subsequent GET.
    port = _free_loopback_port()
    origin = f"http://127.0.0.1:{port}"
    jobs = Mock(spec=VaultIntegrityJobs)
    jobs.recent.return_value = ()
    jobs.preview.return_value = _PLAN
    views = Mock(spec=_Views)
    views.status.return_value = _vault()
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=_Web(),
            views=views,
            commands=_Commands(),
            renderer=AdminTemplateRenderer(),
            origin=origin,
            source_secret=b"s" * 32,
            integrity_jobs=jobs,
        )
    )
    server = uvicorn.Server(
        uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error", access_log=False)
    )
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    try:
        _wait_until_started(server)
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            page = browser.new_page(viewport={"width": 390, "height": 844}, reduced_motion="reduce")
            errors: list[str] = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.context.add_cookies(
                [{"name": "autplay_admin_dev", "value": "session", "url": origin}]
            )
            yield page, jobs, origin
            browser.close()
            assert not errors
    finally:
        server.should_exit = True
        thread.join(timeout=5)
        assert not thread.is_alive()


def _job(operation: UUID) -> IntegrityJob:
    return IntegrityJob(
        uuid4(),
        operation,
        "VERIFY",
        "RUNNING",
        _NOW,
        VaultProgress(total=3, checked=1, healthy=1),
        False,
        None,
    )


def _check_width(page: Page) -> None:
    assert page.evaluate(
        "document.documentElement.scrollWidth <= document.documentElement.clientWidth"
    )


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_vault_preview_submit_progress_and_recheck(vault_page: VaultPage, locale: str) -> None:
    page, jobs, origin = vault_page
    home = f"{origin}/admin/vault/integrity?lang={locale}"
    page.goto(f"{origin}/admin/vault?lang={locale}")
    _tab_to(page, page.locator("[data-vault-integrity]"))
    page.keyboard.press("Enter")
    expect(page).to_have_url(home)
    expect(page.locator("html")).to_have_attribute("lang", locale)
    expect(page.locator("h1")).to_have_text(
        "Проверка и восстановление Vault" if locale == "ru" else "Vault checks and recovery"
    )
    expect(page.locator("a[data-plan]")).to_have_count(3)
    if locale == "ru":
        page.locator("[data-theme-toggle]").click()
    for width in (1440, 390, 320):
        page.set_viewport_size({"width": width, "height": 844})
        _check_width(page)
    jobs.preview.assert_not_called()
    verify = page.locator('[data-plan="VERIFY"]')
    _tab_to(page, verify)
    page.keyboard.press("Enter")
    expect(page).to_have_url(home + "&preview=VERIFY")
    expect(page.locator("[data-vault-preview] dd").first).to_have_text("3")
    assert jobs.preview.call_args.args[1] == "VERIFY"
    jobs.request.assert_not_called()
    form = page.locator(_FORM)
    operation = UUID(form.locator('[name="operation_id"]').input_value())
    job = _job(operation)
    jobs.recent.return_value = (job,)
    _check_width(page)
    _tab_to(page, form.get_by_role("button"))
    with page.expect_response(lambda response: response.request.method == "POST") as submitted:
        page.keyboard.press("Enter")
    assert submitted.value.status == 303
    expect(page).to_have_url(f"{home}&operation={operation}")
    result = page.locator("[data-vault-result]")
    expect(result).to_have_attribute("data-state", "RUNNING")
    expect(result.locator("progress")).to_have_attribute("value", "1")
    expect(verify).to_have_count(0)
    assert jobs.request.call_args.kwargs["operation"] == operation
    assert jobs.request.call_args.kwargs["revision"] == _PLAN.revision
    assert jobs.request.call_args.kwargs["action"] == job.action
    assert jobs.recent.call_args.kwargs["operation"] == operation
    _check_width(page)
    jobs.recent.return_value = (
        replace(job, state="COMPLETED", progress=VaultProgress(total=3, checked=3, healthy=3)),
    )
    result.locator("[data-vault-refresh-operation]").press("Enter")
    expect(result).to_have_attribute("data-state", "COMPLETED")
    expect(result.locator("progress")).to_have_attribute("value", "3")
    expect(page.locator("html")).to_have_attribute(
        "data-admin-theme", "light" if locale == "ru" else "dark"
    )
    _check_width(page)
    _tab_to(page, verify)
    page.keyboard.press("Enter")
    expect(page).to_have_url(home + "&preview=VERIFY")
    assert UUID(form.locator('[name="operation_id"]').input_value()) != operation
    jobs.request.assert_called_once()


def test_missing_replica_and_changed_reindex_plan_do_not_start_work(vault_page: VaultPage) -> None:
    page, jobs, origin = vault_page
    home = origin + "/admin/vault/integrity?lang=ru"
    page.goto(home)
    jobs.preview.return_value = replace(_PLAN, reason="vault.replica_unconfigured")
    page.locator('[data-plan="RESTORE"]').click()
    expect(page).to_have_url(home + "&preview=RESTORE")
    expect(page.locator("[data-vault-preview] [role=status]")).to_contain_text(
        "Источник восстановления не подключён"
    )
    _check_width(page)
    expect(page.locator(_FORM)).to_have_count(0)
    jobs.request.assert_not_called()
    page.locator("[data-vault-preview] a").click()
    jobs.preview.return_value = _PLAN
    page.locator('[data-plan="REINDEX"]').click()
    expect(page).to_have_url(home + "&preview=REINDEX")
    jobs.request.side_effect = WebAdminError("vault.plan_changed")
    with page.expect_response(lambda response: response.request.method == "POST") as submitted:
        page.locator(_FORM).get_by_role("button").press("Enter")
    assert submitted.value.status == 409
    expect(page.get_by_role("alert")).to_contain_text("план устарел")
    expect(page.locator("#main")).to_be_focused()
    expect(page.locator(_FORM)).to_have_count(0)
    expect(page.locator("[data-vault-result]")).to_have_count(0)
    _check_width(page)
    page.locator("main a").click()
    expect(page).to_have_url(home)
    jobs.request.assert_called_once()


def test_lost_reply_offers_lookup_without_resubmitting(vault_page: VaultPage) -> None:
    page, jobs, origin = vault_page
    home = origin + "/admin/vault/integrity?lang=en"
    page.clock.install(time=_NOW)
    page.clock.pause_at(_NOW + timedelta(minutes=1))
    page.goto(home + "&preview=VERIFY")
    pending: list[Route] = []

    def hold_post(route: Route) -> None:
        if route.request.method == "POST":
            pending.append(route)
        else:
            route.continue_()

    page.route("**/admin/vault/integrity?*", hold_post)
    form = page.locator(_FORM)
    operation = UUID(form.locator('[name="operation_id"]').input_value())
    button = form.get_by_role("button")
    lookup = form.locator("[data-operation-lookup]")
    expect(lookup).to_be_hidden()
    with page.expect_request(lambda request: request.method == "POST"):
        button.press("Enter")
    expect(button).to_be_disabled()
    form.evaluate("form => form.requestSubmit()")
    page.clock.fast_forward(500)
    expect(form.get_by_role("status")).not_to_be_empty()
    assert len(pending) == 1
    # Let the server accept the command, then lose only the response.
    accepted = pending[0].fetch(max_redirects=0)
    assert accepted.status == 303
    pending[0].abort()
    expect(lookup).to_be_visible()
    expect(lookup).to_be_focused()
    expect(button).to_be_disabled()
    form.evaluate("form => form.requestSubmit()")
    page.clock.fast_forward(31_000)
    _check_width(page)
    jobs.recent.return_value = (_job(operation),)
    lookup.press("Enter")
    expect(page).to_have_url(f"{home}&operation={operation}")
    expect(page.locator("[data-vault-result]")).to_have_attribute("data-state", "RUNNING")
    assert jobs.recent.call_args.kwargs["operation"] == operation
    jobs.request.assert_called_once()
    assert len(pending) == 1


def test_live_progress_and_stop_stay_bound_to_the_selected_operation(vault_page: VaultPage) -> None:
    page, jobs, origin = vault_page
    home = origin + "/admin/vault/integrity?lang=en"
    job = _job(uuid4())
    target = f"{home}&operation={job.operation_id}"
    jobs.recent.return_value = (job,)
    page.clock.install(time=_NOW)
    page.clock.pause_at(_NOW + timedelta(minutes=1))
    page.goto(target)
    result = page.locator("[data-vault-result]")
    stop = result.locator("[data-vault-stop]")
    _tab_to(page, stop)
    expect(result.locator("progress")).to_have_attribute("value", "1")
    job = replace(job, progress=VaultProgress(total=3, checked=2, healthy=2))
    jobs.recent.return_value = (job,)
    with page.expect_response(target):
        page.clock.fast_forward(5100)
    expect(result.locator("progress")).to_have_attribute("value", "2")
    expect(stop).to_be_focused()
    assert jobs.recent.call_args.kwargs["operation"] == job.operation_id
    page.keyboard.press("Enter")
    expect(page).to_have_url(target + "&preview=CANCEL")
    form = page.locator(_FORM)
    cancel = UUID(form.locator('[name="operation_id"]').input_value())
    assert cancel != job.operation_id
    expect(form.locator('[name="revision"]')).to_have_value(str(job.job_id))
    jobs.request.assert_not_called()
    jobs.recent.return_value = (replace(job, cancelling=True),)
    form.get_by_role("button").press("Enter")
    expect(page).to_have_url(f"{home}&operation={cancel}")
    expect(result.get_by_role("status")).to_contain_text("Stop requested")
    expect(stop).to_have_count(0)
    assert jobs.request.call_args.kwargs["action"] == "CANCEL"
    assert jobs.request.call_args.kwargs["revision"] == str(job.job_id)
    assert jobs.request.call_args.kwargs["operation"] == cancel
    jobs.recent.return_value = (replace(job, state="CANCELLED"),)
    with page.expect_response(target):
        page.clock.fast_forward(5100)
    expect(result).to_have_attribute("data-state", "CANCELLED")
    expect(result.get_by_role("status")).to_contain_text("Stopped")
    expect(result.locator("progress")).to_have_attribute("value", "2")
    assert result.get_attribute("data-vault-live") is None
    reads = jobs.recent.call_count
    page.clock.fast_forward(15_000)
    assert jobs.recent.call_count == reads
    jobs.request.assert_called_once()

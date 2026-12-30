"""Account restrictions and safe links from aggregate connection diagnostics."""

from dataclasses import replace
from datetime import UTC, datetime, timedelta
from urllib.parse import urlsplit
from uuid import uuid4

import pytest
from autplay.domain.admin_users import ManagedAccount, ManagedAccountDetails, ManagedDeletion
from autplay.domain.resource_admission import AccountLimits
from autplay.domain.resource_policy import QuotaUsageSummary
from autplay.runtime.diagnostic_history import DiagnosticFilter
from autplay.web.presentation import navigation
from autplay.web.renderer import AdminTemplateRenderer, read_static_asset
from playwright.sync_api import Route, expect, sync_playwright

from .test_admin_diagnostic_history_ui import _page

_NOW = datetime(2026, 12, 30, 8, tzinfo=UTC)
_ACCOUNT = ManagedAccount(uuid4(), "listener", "USER", "ACTIVE", _NOW, 1)
_CARD = ManagedAccountDetails(
    account=_ACCOUNT,
    devices=(),
    sessions=(),
    limits=AccountLimits(devices=2, playbacks=2, transfers=2),
    usage=QuotaUsageSummary(2, 1, 3, 1, 2),
    next_device=None,
    next_session=None,
    active_devices=2,
    active_sessions=0,
    recent_actions=(),
    can_edit_quota=False,
    deletion=None,
)


def _card(view: ManagedAccountDetails, *, locale: str = "en", io: bool = True) -> str:
    return AdminTemplateRenderer().render(
        "user.html",
        locale=locale,
        context={
            "view": view,
            "authenticated": True,
            "development_mode": False,
            "navigation": navigation("users", users_enabled=True, quotas_enabled=io),
            "flash": None,
            "language_url": f"/admin/users/{view.account.user_id}?lang=ru",
            "account_query": f"lang={locale}&q=listener",
            "deletion_enabled": True,
            "can_cancel_deletion": True,
            "resource_io_enabled": io,
            "device_after": None,
            "session_after": None,
        },
    )


def test_full_device_and_transfer_limits_are_distinct_from_waiting_for_server_capacity() -> None:
    html = _card(_CARD)
    assert "device limit has been reached" in html and "transfer limit has been reached" in html
    assert "playback limit has been reached" not in html and "requests may be queued" in html
    assert "/admin/quotas?lang=en#usage-title" in html
    assert "/admin/quotas/accounts/" not in html and "created with your invitations" in html
    policy_only = _card(replace(_CARD, can_edit_quota=True), io=False)
    assert "device limit has been reached" in policy_only
    assert "/admin/quotas" not in policy_only and "transfer limit" not in policy_only
    assert "requests may be queued" not in policy_only
    owner = _card(
        replace(
            _CARD,
            account=replace(_ACCOUNT, role="OWNER"),
            can_edit_quota=True,
            usage=QuotaUsageSummary(2, 2, 0, 1, 0),
        )
    )
    assert "playback limit has been reached" in owner and "requests may be queued" not in owner
    assert f"/admin/quotas/accounts/{_ACCOUNT.user_id}?lang=en" in owner
    assert 'href="/admin/devices?lang=en">Review linked devices' in owner
    assert "/suspend?" not in owner


def test_account_state_takes_priority_over_quota_advice_and_gates_restore_links() -> None:
    suspended = _card(replace(_CARD, account=replace(_ACCOUNT, status="SUSPENDED")))
    assert "temporarily blocked" in suspended and "device limit" not in suspended
    assert "/restore?lang=en&amp;q=listener" in suspended
    disabled = _card(replace(_CARD, account=replace(_ACCOUNT, status="DISABLED")))
    assert "cannot restore a disabled account" in disabled and "/restore?" not in disabled
    deletion = ManagedDeletion(
        uuid4(), _NOW, _NOW + timedelta(days=30), "PENDING", None, False, False
    )
    pending = replace(
        _CARD, account=replace(_ACCOUNT, status="DELETION_PENDING"), deletion=deletion
    )
    personal = _card(pending)
    assert "recovery code" in personal and "/cancel-delete?" not in personal
    managed = replace(deletion, previous_status="SUSPENDED", managed=True, can_cancel=True)
    cancellable = _card(replace(pending, deletion=managed))
    assert "/cancel-delete?lang=en&amp;q=listener" in cancellable and "Suspended" in cancellable
    expired = _card(replace(pending, deletion=replace(managed, can_cancel=False)))
    assert "Cancellation is unavailable" in expired and "/cancel-delete?" not in expired


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_connection_help_links_to_enabled_tools_and_only_relevant_data(locale: str) -> None:
    def help_for(reason: str, *, owner: bool) -> str:
        html = _page(
            locale,
            filters=DiagnosticFilter(reason=reason),
            navigation=navigation(
                "connection-history",
                history_enabled=True,
                users_enabled=owner,
                maintenance_enabled=owner,
            ),
        )
        return html.split("data-diagnostic-help>", 1)[1].split("</section>", 1)[0]

    users = f"/admin/users?lang={locale}&amp;status=ACTIVE"
    assert users in help_for("account_limit", owner=True)
    assert users not in help_for("account_limit", owner=False)
    assert "/admin/vault" not in help_for("data_limit", owner=True)
    for reason in ("timeout", "server", "unavailable"):
        assert f"/admin/maintenance?lang={locale}" in help_for(reason, owner=True)
        assert "/admin/maintenance" not in help_for(reason, owner=False)


def test_device_limit_guidance_fits_mobile_and_leads_to_devices_by_keyboard() -> None:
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
        page = browser.new_page(viewport={"width": 320, "height": 844}, reduced_motion="reduce")
        page.route("https://admin.test/**", serve)
        for locale in ("ru", "en"):
            markup = _card(_CARD, locale=locale)
            page.goto(f"https://admin.test/admin/users/{_ACCOUNT.user_id}?lang={locale}")
            for _ in range(2):
                assert page.evaluate(
                    "document.documentElement.scrollWidth <= document.documentElement.clientWidth"
                )
                page.locator("[data-theme-toggle]").click()
            review = page.locator('.user-limits a[href="#devices-title"]')
            review.focus()
            page.keyboard.press("Enter")
            expect(page.locator("#devices-title")).to_be_focused()
        browser.close()

from __future__ import annotations

import re
from collections.abc import Mapping
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.application.vault_name_jobs import VaultNameJobs
from autplay.application.web_admin import LoginChallenge
from autplay.domain.admin_commands import AdminCommand
from autplay.domain.admin_views import (
    AdminAuditItem,
    AdminConfirmationTarget,
    AdminDashboard,
    AdminDeviceItem,
    AdminJobItem,
    AdminPage,
    AdminSessionFilters,
    AdminUnavailable,
)
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import (
    AuthenticatedWebSession,
    WebActor,
    WebAdminError,
    WebSessionCredentials,
)
from autplay.entrypoints.admin_web_http import (
    DeviceAdmissionReview,
    PendingDeviceAdmission,
    Renderer,
    TrustedDeviceWebItem,
    create_admin_web_router,
)
from autplay.runtime.diagnostic_history import (
    DiagnosticFilter,
    DiagnosticReport,
    DiagnosticSample,
    DiagnosticStore,
)
from autplay.runtime.metrics import RuntimeMetrics
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy.exc import SQLAlchemyError
from starlette.testclient import TestClient


class _Renderer:
    def render(
        self, template: str, *, locale: str, context: Mapping[str, object] | None = None
    ) -> str:
        del locale
        return f"{template}:{context!r}"


class _Web:
    commands: _Commands

    def __init__(self) -> None:
        self.challenge = LoginChallenge(
            uuid4(), uuid4(), b"preauth", b"nonce", datetime.now(UTC) + timedelta(minutes=5)
        )
        self.rate_sources: list[bytes] = []
        self.challenge_sources: list[bytes] = []
        self.login_fails = False
        self.login_receipt = False
        self.rate_limited = False
        self.challenge_rate_limited = False
        self.rotate = False
        self.head_calls: list[bool] = []
        self.actor = WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0)
        self.mutation_calls = 0
        self.retry_calls = 0
        self.mutation_due = False
        self.revoked = False

    def begin_login(self) -> LoginChallenge:
        return self.challenge

    def login_challenge_rate_gate(self, source: bytes) -> None:
        self.challenge_sources.append(source)
        if self.challenge_rate_limited:
            raise WebAdminError("rate_limited")

    def login_rate_gate(self, source: bytes, invitation: bytes, request_hash: bytes) -> None:
        assert source != b"testclient"
        assert invitation == b"invite" and len(request_hash) == 32
        self.rate_sources.append(source)
        if self.rate_limited:
            raise WebAdminError("rate_limited")

    def login_retry_outcome(self, operation_id: UUID, request_hash: bytes) -> None:
        del operation_id, request_hash
        raise WebAdminError(
            "browser_login_outcome_unknown"
            if self.login_receipt
            else "browser_invitation_unavailable"
        )

    def login(
        self, challenge: LoginChallenge, invitation: bytes, request_hash: bytes
    ) -> WebSessionCredentials:
        assert (
            challenge.challenge_id == self.challenge.challenge_id and challenge.cookie == b"preauth"
        )
        assert invitation == b"invite" and len(request_hash) == 32
        if self.login_fails:
            self.login_receipt = True
            raise WebAdminError("browser_invitation_unavailable")
        return WebSessionCredentials(
            WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0),
            datetime.now(UTC),
            b"session",
            b"csrf",
        )

    def authenticate(self, bearer: bytes, *, mutation: bool) -> AuthenticatedWebSession:
        if mutation:
            self.mutation_calls += 1
            if self.mutation_due:
                raise WebAdminError("browser_session_rotation_required")
        if self.revoked:
            raise WebAdminError("authentication_required")
        if bearer != b"session":
            raise WebAdminError("authentication_required")
        return AuthenticatedWebSession(self.actor, b"c" * 32)

    def authenticate_safe_get(
        self, bearer: bytes, *, head: bool = False
    ) -> AuthenticatedWebSession:
        self.head_calls.append(head)
        actor = self.authenticate(bearer, mutation=False).actor
        return AuthenticatedWebSession(
            actor, b"c" * 32, b"rotated" if self.rotate and not head else None
        )

    def validate_csrf(self, actor: WebActor, csrf: bytes, operation_id: UUID) -> None:
        if actor != self.actor or csrf != b"c" * 32 or operation_id is None:
            raise WebAdminError("csrf_invalid")

    def revoked_lifecycle_retry(
        self, bearer: bytes, operation_id: UUID, action: str, request_hash: bytes
    ) -> str:
        assert bearer == b"session" and operation_id and action and len(request_hash) == 32
        self.retry_calls += 1
        return "LOGGED_OUT"

    def logout_current(
        self,
        actor: WebActor,
        operation_id: UUID,
        request_hash: bytes,
        reason_code: str | None = None,
    ) -> None:
        assert actor == self.actor and operation_id and len(request_hash) == 32 and reason_code

    def logout_all_browser(
        self,
        actor: WebActor,
        operation_id: UUID,
        request_hash: bytes,
        reason_code: str | None = None,
    ) -> None:
        assert actor == self.actor and operation_id and len(request_hash) == 32 and reason_code

    def revoke_browser_session(
        self,
        actor: WebActor,
        target_id: UUID,
        operation_id: UUID,
        request_hash: bytes,
        reason_code: str | None = None,
    ) -> None:
        assert actor == self.actor and target_id and operation_id and len(request_hash) == 32
        assert reason_code


class _Views:
    session_filters = AdminSessionFilters()

    def dashboard(self, actor: WebActor) -> AdminDashboard:
        del actor
        return AdminDashboard("Test server", True, 3, True)

    def confirmation(
        self, actor: WebActor, action: str, target_id: UUID
    ) -> AdminConfirmationTarget:
        kinds = {
            "invitation": "ENROLLMENT_INVITATION",
            "device": "ANDROID_DEVICE",
            "session": "ANDROID_SESSION",
            "browser-session": "BROWSER_SESSION",
            "logout-current": "CURRENT_BROWSER_SESSION",
            "logout-all": "ALL_BROWSER_SESSIONS",
        }
        if action == "logout-current" and target_id != actor.web_session_id:
            raise WebAdminError("forbidden")
        if action == "logout-all" and target_id != actor.user_id:
            raise WebAdminError("forbidden")
        return AdminConfirmationTarget(
            target_id, kinds[action], "Phone" if action == "device" else None
        )

    def page(
        self,
        actor: WebActor,
        surface: str,
        *,
        limit: int = 100,
        after: str | None = None,
        session_filters: AdminSessionFilters | None = None,
        audit_search: str = "",
        hide_completed: bool = False,
    ) -> AdminPage:
        del actor, limit
        if surface == "audit":
            item = AdminAuditItem(
                datetime(2026, 12, 1, 0, 0, 17, tzinfo=UTC), "web.login", "SESSION", None
            )
            if audit_search not in {"", "web.login"}:
                return AdminPage((), None)
            return AdminPage((item,), None if after else str(uuid4()))
        if surface == "sessions":
            self.session_filters = session_filters or AdminSessionFilters()
            return AdminPage((), None)
        if surface == "devices":
            return AdminPage(
                (AdminDeviceItem(uuid4(), "Phone", "ANDROID", datetime.now(UTC)),), None
            )
        if surface == "jobs":
            return AdminPage(
                (AdminJobItem(uuid4(), "discovery.acquire", "RUNNING", datetime.now(UTC), 1, 3),),
                None,
            )
        raise WebAdminError("admin_surface_unavailable")

    def status(self, actor: WebActor, surface: str) -> object:
        del actor, surface
        return AdminUnavailable("unavailable")


class _Commands:
    def __init__(self) -> None:
        self.calls: list[AdminCommand] = []

    def cancel_enrollment_invitation(self, command: AdminCommand) -> dict[str, object]:
        self.calls.append(command)
        return {}

    cancel_waiting_job = cancel_enrollment_invitation
    job_selection = cancel_enrollment_invitation

    def job_operation(self, actor: WebActor, operation_id: UUID) -> None:
        return None

    def revoke_android_device(self, command: AdminCommand) -> dict[str, object]:
        self.calls.append(command)
        return {}

    def revoke_android_session(self, command: AdminCommand) -> dict[str, object]:
        self.calls.append(command)
        return {}


class _Admission:
    def __init__(self) -> None:
        self.request_id = uuid4()
        self.key_reference = uuid4()
        self.device_id = uuid4()
        self.calls: list[tuple[object, ...]] = []

    def resolve_review_locator(
        self, actor: WebActor, locator: str, operation_id: UUID, request_sha256: bytes
    ) -> None:
        assert actor and locator == "locator-secret" and operation_id and len(request_sha256) == 32
        self.calls.append(("resolve", actor.user_id, operation_id))

    def review(self, actor: WebActor) -> DeviceAdmissionReview:
        assert actor
        return DeviceAdmissionReview(
            request_id=self.request_id,
            device_label="Phone <script>",
            platform="ANDROID",
            app_version="1.0",
            device_model_hint="Test Model",
            api_major=1,
            requested_at=datetime.now(UTC),
            expires_at=datetime.now(UTC),
            sas_3x4=("0123", "4567", "8901"),
        )

    def pending_reviews(self, actor: WebActor) -> tuple[PendingDeviceAdmission, ...]:
        review = self.review(actor)
        return (
            PendingDeviceAdmission(
                review.request_id,
                review.device_label,
                review.platform,
                review.app_version,
                review.device_model_hint,
                review.requested_at,
                review.expires_at,
            ),
        )

    def decide_pending_review(
        self,
        actor: WebActor,
        request_id: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
        device_name: str | None,
    ) -> None:
        self.decide_review(actor, request_id, action, operation_id, request_sha256)
        self.calls[-1] += (device_name,)

    def decide_review(
        self,
        actor: WebActor,
        request_id: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
    ) -> None:
        assert actor and request_id == self.request_id and len(request_sha256) == 32
        self.calls.append((action, actor.user_id, operation_id))

    def trusted_devices(self, actor: WebActor) -> tuple[TrustedDeviceWebItem, ...]:
        assert actor
        return (
            TrustedDeviceWebItem(
                self.key_reference, "Phone", "ANDROID", "TRUSTED", 1, self.device_id, False
            ),
        )

    def manage_trusted_device(
        self,
        actor: WebActor,
        key_reference: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
    ) -> None:
        assert actor and key_reference == self.key_reference and len(request_sha256) == 32
        self.calls.append((action, actor.user_id, operation_id))

    def manage_device_developer_mode(
        self,
        actor: WebActor,
        device_id: UUID,
        enabled: bool,
        operation_id: UUID,
        request_sha256: bytes,
    ) -> None:
        assert actor and device_id == self.device_id and len(request_sha256) == 32
        self.calls.append(("DEVELOPER_MODE", enabled, actor.user_id, operation_id))


def _client(
    renderer: Renderer | None = None,
    admission: _Admission | None = None,
    *,
    discovery_enabled: bool = False,
    discovery_automation_enabled: bool = False,
    mobile_api_origin: str | None = None,
    metrics: RuntimeMetrics | None = None,
    diagnostics: DiagnosticStore | None = None,
    name_jobs: VaultNameJobs | None = None,
    acquisition_enabled: bool = False,
    origin: str = "https://admin.test",
) -> tuple[TestClient, _Web]:
    web = _Web()
    commands = _Commands()
    web.commands = commands
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=_Views(),
            commands=commands,
            renderer=renderer or _Renderer(),
            origin=origin,
            mobile_api_origin=mobile_api_origin,
            metrics=metrics,
            diagnostic_store=diagnostics,
            name_jobs=name_jobs,
            acquisition_enabled=acquisition_enabled,
            source_secret=b"s" * 32,
            discovery_enabled=discovery_enabled,
            discovery_automation_enabled=discovery_automation_enabled,
            device_admission=admission,
        )
    )
    return TestClient(app, base_url=origin), web


def _form(text: str) -> dict[str, str]:
    return dict(re.findall(r'name="([^\"]+)" value="([^\"]*)"', text))


def test_music_operations_launch_from_music_and_check_role_and_csrf() -> None:
    jobs = Mock(spec=VaultNameJobs)
    jobs.latest.return_value = None
    client, web = _client(AdminTemplateRenderer(), name_jobs=jobs, acquisition_enabled=True)
    client.cookies.set("__Host-autplay_admin", "session")
    overview = client.get("/admin/?lang=ru")
    assert "/admin/operations/normalize-names" not in overview.text
    assert "/admin/acquisition/track" not in overview.text
    assert "/admin/audit?lang=ru" in overview.text
    assert "/admin/jobs?lang=ru" in overview.text
    assert "/admin/connection-history" not in overview.text
    jobs.latest.assert_not_called()
    page = client.get("/admin/music?lang=ru")
    assert page.status_code == 200
    form = re.search(
        r'<form method="post" action="/admin/operations/normalize-names[^"]*">(.*?)</form>',
        page.text,
        re.S,
    )
    assert form and "Запустить нормализацию" in form[1]
    assert "/admin/acquisition?lang=ru" in page.text
    data = _form(form[1])
    url = "/admin/operations/normalize-names?lang=ru"
    headers = {"Origin": "https://admin.test"}
    assert client.post(url, data=data, follow_redirects=False).status_code == 403
    assert client.post(url, data={**data, "csrf_token": "bad"}, headers=headers).status_code == 403
    jobs.request.assert_not_called()
    result = client.post(url, data=data, headers=headers, follow_redirects=False)
    assert result.status_code == 303 and result.headers["Location"].endswith(
        "/music?lang=ru#music-operations"
    )
    jobs.request.assert_called_once_with(web.actor, UUID(data["operation_id"]))
    jobs.latest.return_value = {"state": "RUNNING", "progress_current": 7, "progress_total": 12}
    assert "7 / 12" in client.get("/admin/music?lang=ru").text
    web.actor = replace(web.actor, role=AccountRole.ADMIN)
    admin_page = client.get("/admin/music?lang=ru")
    assert "Запустить нормализацию" not in admin_page.text
    assert "/admin/acquisition?" not in admin_page.text
    assert client.post(url, data=data, headers=headers, follow_redirects=False).status_code == 403
    assert jobs.request.call_count == 1


def test_session_http_filters_are_validated_and_forwarded(monkeypatch: pytest.MonkeyPatch) -> None:
    seen: list[AdminSessionFilters] = []

    def sessions_page(
        self: _Views,
        actor: WebActor,
        surface: str,
        *,
        limit: int = 100,
        after: str | None = None,
        session_filters: AdminSessionFilters | None = None,
    ) -> AdminPage:
        assert surface == "sessions" and limit == 100 and after is None
        seen.append(session_filters or AdminSessionFilters())
        return AdminPage((), None)

    monkeypatch.setattr(_Views, "page", sessions_page)
    client, _web = _client(AdminTemplateRenderer())
    path = "/admin/sessions?lang=ru&state=ACTIVE&expires=24h&current=no&action=revoke"
    anonymous = client.get(path, follow_redirects=False)
    assert anonymous.status_code == 303 and not seen
    client.cookies.set("__Host-autplay_admin", "session")
    response = client.get(path)
    assert response.status_code == 200
    assert seen == [AdminSessionFilters("ACTIVE", "24h", "no", "revoke")]
    assert 'value="ACTIVE" selected' in response.text
    assert "no-store" in response.headers["cache-control"]
    for field in ("state", "expires", "current", "action"):
        assert client.get(f"/admin/sessions?{field}=unknown").status_code == 404
    assert len(seen) == 1


@pytest.mark.parametrize("locale", ["en", "ru"])
def test_connection_setup_exposes_mobile_address_only_to_authenticated_admins(locale: str) -> None:
    mobile_origin = "https://mobile.test:8443"
    client, _web = _client(AdminTemplateRenderer(), _Admission(), mobile_api_origin=mobile_origin)
    anonymous = client.get("/admin/connection-requests", follow_redirects=False)
    assert anonymous.status_code == 303 and mobile_origin not in anonymous.text
    client.cookies.set("__Host-autplay_admin", "session")
    response = client.get(f"/admin/connection-requests?lang={locale}&server=https://wrong.test")
    assert response.status_code == 200
    assert f'data-server-origin="{mobile_origin}"' in response.text
    assert f'href="{mobile_origin}"' in response.text
    assert 'href="https://admin.test/admin/"' in response.text
    assert 'data-server-origin="https://admin.test"' not in response.text
    assert "https://wrong.test" not in response.text
    assert 'name="device_name"' in response.text
    assert 'name="review_locator"' not in response.text
    assert "locator-secret" not in response.text
    assert 'src="/admin/static/qrcodegen-v1.js"' in response.text
    assert 'src="/admin/static/server-connection-v1.js"' in response.text


def test_connection_setup_does_not_encode_admin_url_when_mobile_address_is_unconfigured() -> None:
    client, _web = _client(AdminTemplateRenderer(), _Admission())
    client.cookies.set("__Host-autplay_admin", "session")
    response = client.get("/admin/connection-requests")
    assert response.status_code == 200 and 'name="device_name"' in response.text
    assert "data-server-origin=" not in response.text


@pytest.mark.parametrize(
    "asset", ["qrcodegen-v1.js", "server-connection-v1.js", "pending-devices-v1.js"]
)
def test_server_connection_scripts_use_verified_same_origin_assets(asset: str) -> None:
    client, _web = _client()
    response = client.get(f"/admin/static/{asset}")
    assert response.status_code == 200
    assert response.headers["content-type"].startswith("text/javascript")
    assert "immutable" in response.headers["cache-control"]
    assert "sha256-" in response.headers["etag"]


def test_connection_request_uses_body_only_locator_and_session_scoped_review() -> None:
    admission = _Admission()
    client, web = _client(AdminTemplateRenderer(), admission)
    client.cookies.set("__Host-autplay_admin", "session")
    start = client.get("/admin/connection-requests")
    assert start.status_code == 200 and "locator-secret" not in start.text
    form = {key: value for key, value in _form(start.text).items() if key != "device_name"} | {
        "review_locator": "locator-secret"
    }
    missing_origin = client.post("/admin/connection-requests/resolve", data=form)
    assert missing_origin.status_code == 403 and not admission.calls
    resolved = client.post(
        "/admin/connection-requests/resolve?lang=ru&unknown=drop",
        data=form,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    assert resolved.status_code == 303
    assert resolved.headers["location"] == "/admin/connection-requests/review?lang=ru"
    reviewed = client.get(resolved.headers["location"])
    assert reviewed.status_code == 200 and "&lt;script&gt;" in reviewed.text
    assert "0123" in reviewed.text and "4567" in reviewed.text and "8901" in reviewed.text
    assert "locator-secret" not in reviewed.text and "review_binding" not in reviewed.text
    decision = _form(reviewed.text)
    applied = client.post(
        "/admin/connection-requests/decision/approve-once?lang=ru",
        data=decision,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    assert applied.status_code == 303 and admission.calls[-1][0] == "APPROVE_ONCE"
    assert applied.headers["location"] == "/admin/connection-requests?lang=ru"
    assert admission.calls[-1][1] == web.actor.user_id


@pytest.mark.parametrize("action", ["trust", "approve-once", "reject", "block"])
def test_pending_request_decision_needs_no_locator_and_keeps_admin_name(action: str) -> None:
    admission = _Admission()
    client, web = _client(AdminTemplateRenderer(), admission)
    client.cookies.set("__Host-autplay_admin", "session")
    start = client.get("/admin/connection-requests?lang=ru")
    assert start.status_code == 200 and 'name="review_locator"' not in start.text
    assert "Название устройства" in start.text and "0123" not in start.text
    form = _form(start.text) | {"device_name": "Kitchen phone"}
    url = f"/admin/connection-requests/pending/{admission.request_id}/{action}"
    assert client.post(url, data=form).status_code == 403
    assert not admission.calls
    submitted = client.post(
        url, data=form, headers={"Origin": "https://admin.test"}, follow_redirects=False
    )
    assert submitted.status_code == 303
    assert admission.calls[-1][1] == web.actor.user_id
    assert admission.calls[-1][-1] == (
        "Kitchen phone" if action in {"trust", "approve-once"} else None
    )


def test_pending_request_disallows_account_override_and_invalid_csrf() -> None:
    admission = _Admission()
    client, _ = _client(AdminTemplateRenderer(), admission)
    client.cookies.set("__Host-autplay_admin", "session")
    form = _form(client.get("/admin/connection-requests").text)
    url = f"/admin/connection-requests/pending/{admission.request_id}/trust"
    for invalid in (form | {"account_id": str(uuid4())}, form | {"csrf_token": "bad"}):
        assert (
            client.post(url, data=invalid, headers={"Origin": "https://admin.test"}).status_code
            == 403
        )
    assert not admission.calls


def test_trusted_device_actions_are_exact_and_consequence_specific() -> None:
    admission = _Admission()
    client, _ = _client(AdminTemplateRenderer(), admission)
    client.cookies.set("__Host-autplay_admin", "session")
    page = client.get("/admin/trusted-devices")
    assert page.status_code == 200
    assert ">Delete</summary>" in page.text and ">Block</button>" in page.text
    assert ">Revoke access and remove trust</button>" in page.text
    assert f"/admin/trusted-devices/{admission.key_reference}/remove-trust" not in page.text
    assert f"/admin/trusted-devices/{admission.key_reference}/revoke-access" not in page.text
    assert f"/admin/trusted-devices/{admission.key_reference}/unblock" not in page.text
    form = _form(page.text)
    response = client.post(
        f"/admin/trusted-devices/{admission.key_reference}/revoke-and-remove",
        data=form,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    assert response.status_code == 303 and admission.calls[-1][0] == "REVOKE_AND_REMOVE"


def test_developer_mode_requires_exact_admin_web_device_action() -> None:
    admission = _Admission()
    client, _ = _client(AdminTemplateRenderer(), admission)
    client.cookies.set("__Host-autplay_admin", "session")
    page = client.get("/admin/trusted-devices")
    assert page.status_code == 200 and "/developer-mode/" not in page.text
    form = _form(page.text)
    denied = client.post(
        f"/admin/trusted-devices/device/{admission.device_id}/developer-mode/enable",
        data=form,
    )
    assert denied.status_code == 403
    approved = client.post(
        f"/admin/trusted-devices/device/{admission.device_id}/developer-mode/enable",
        data=form,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    assert approved.status_code == 303
    assert admission.calls[-1][0:2] == ("DEVELOPER_MODE", True)


@pytest.mark.parametrize("locale", ["en", "ru"])
@pytest.mark.parametrize(
    "query, expected",
    [
        ("", ("Bravo", "alpha", "Undated")),
        ("&sort=name&direction=asc", ("alpha", "Bravo", "Undated")),
        ("&sort=name&direction=desc", ("Undated", "Bravo", "alpha")),
        ("&sort=connected_at&direction=asc", ("alpha", "Bravo", "Undated")),
        ("&sort=connected_at&direction=desc", ("Bravo", "alpha", "Undated")),
        ("&sort=unsupported&direction=invalid", ("Bravo", "alpha", "Undated")),
    ],
)
def test_trusted_devices_sort_real_dates_and_case_insensitive_names(
    locale: str, query: str, expected: tuple[str, ...]
) -> None:
    class SortingAdmission(_Admission):
        def trusted_devices(self, actor: WebActor) -> tuple[TrustedDeviceWebItem, ...]:
            assert actor
            return (
                TrustedDeviceWebItem(
                    uuid4(),
                    "alpha",
                    "ANDROID",
                    "ACTIVE",
                    1,
                    connected_at=datetime(2025, 12, 20, tzinfo=UTC),
                ),
                TrustedDeviceWebItem(uuid4(), "Undated", "ANDROID", "ACTIVE", 0),
                TrustedDeviceWebItem(
                    uuid4(),
                    "Bravo",
                    "ANDROID",
                    "ACTIVE",
                    1,
                    connected_at=datetime(2026, 1, 2, tzinfo=UTC),
                ),
            )

    admission = SortingAdmission()
    client, _ = _client(AdminTemplateRenderer(), admission)
    client.cookies.set("__Host-autplay_admin", "session")
    response = client.get(f"/admin/trusted-devices?lang={locale}{query}")
    assert response.status_code == 200
    names = re.findall(r'<h2 id="trusted-device-\d+">([^<]+)</h2>', response.text)
    assert tuple(names) == expected
    assert '<time datetime="2026-01-02T00:00:00+00:00" data-local-time>' in response.text
    assert '<time datetime="2025-12-20T00:00:00+00:00" data-local-time>' in response.text
    assert not admission.calls


def test_audit_search_preserves_language_cursor_and_explicit_empty_state() -> None:
    client, _ = _client(AdminTemplateRenderer())
    path = "/admin/audit?lang=ru&q=web.login"
    assert client.get(path, follow_redirects=False).status_code == 303
    client.cookies.set("__Host-autplay_admin", "session")
    first = client.get(path)
    assert first.status_code == 200 and 'name="q"' in first.text
    assert "00:00:17 UTC" in first.text and "SESSION" in first.text
    assert "/admin/audit?lang=en&amp;q=web.login" in first.text
    match = re.search(r"/admin/audit\?after=([a-f0-9-]+)&amp;lang=ru&amp;q=web.login", first.text)
    assert match
    last = client.get(path + "&after=" + match[1])
    assert f"/admin/audit?lang=en&amp;q=web.login&amp;after={match[1]}" in last.text
    assert "/admin/audit?lang=ru&amp;q=web.login" in last.text
    assert "последним событиям" in last.text
    empty = client.get("/admin/audit", params={"q": "<test>"})
    assert "No matching events" in empty.text and "&lt;test&gt;" in empty.text
    assert "<test>" not in empty.text and "SESSION" not in empty.text
    for invalid in ("x" * 65, "a%00b", "one&q=two"):
        assert client.get("/admin/audit?q=" + invalid).status_code == 400


def test_diagnostics_redirects_to_single_audit_page_with_current_authority() -> None:
    client, _ = _client(AdminTemplateRenderer())
    cursor = uuid4()
    path = f"/admin/diagnostics?lang=ru&after={cursor}"
    anonymous = client.get(path, follow_redirects=False)
    assert anonymous.status_code == 303 and anonymous.headers["location"] == "/admin/login"
    client.cookies.set("__Host-autplay_admin", "session")
    response = client.get(path, follow_redirects=False)
    assert response.status_code == 303
    assert response.headers["location"] == f"/admin/audit?lang=ru&after={cursor}"
    assert "no-store" in response.headers["cache-control"]
    assert "content-security-policy" in response.headers
    server = client.get("/admin/server?lang=ru")
    assert server.status_code == 200 and 'href="/admin/audit?lang=ru"' in server.text
    assert "/admin/diagnostics" not in server.text


def test_login_and_security_headers() -> None:
    client, web = _client()
    get = client.get("/admin/login")
    assert (
        get.status_code == 200
        and "no-store" in get.headers["cache-control"]
        and "__Host-autplay_login=" in get.headers["set-cookie"]
    )
    form = {
        "preauth_nonce": "nonce",
        "challenge_id": str(web.challenge.challenge_id),
        "operation_id": str(web.challenge.login_operation_id),
        "browser_invitation": "invite",
    }
    post = client.post(
        "/admin/login", data=form, headers={"Origin": "https://admin.test"}, follow_redirects=False
    )
    assert post.status_code == 303 and "__Host-autplay_admin=" in post.headers["set-cookie"]


def test_bad_origin_clears_preauth_and_static_is_immutable() -> None:
    client, web = _client()
    client.get("/admin/login")
    form = {
        "preauth_nonce": "nonce",
        "challenge_id": str(web.challenge.challenge_id),
        "operation_id": str(web.challenge.login_operation_id),
        "browser_invitation": "invite",
    }
    failed = client.post("/admin/login", data=form, headers={"Origin": "https://wrong.test"})
    assert failed.status_code == 403 and "Max-Age=0" in failed.headers["set-cookie"]
    asset = client.get("/admin/static/admin-v1.css")
    assert (
        asset.status_code == 200
        and "immutable" in asset.headers["cache-control"]
        and asset.headers["etag"].startswith('"sha256-')
        and asset.headers["content-security-policy"]
    )


def test_protected_page_redirects_without_cookie() -> None:
    client, _ = _client()
    response = client.get("/admin/", follow_redirects=False)
    assert response.status_code == 303 and response.headers["location"] == "/admin/login"


def test_login_outcome_unknown_is_stable_and_rate_key_is_not_source() -> None:
    client, web = _client()
    client.get("/admin/login")
    web.login_fails = True
    failed = client.post(
        "/admin/login",
        data={
            "preauth_nonce": "nonce",
            "challenge_id": str(web.challenge.challenge_id),
            "operation_id": str(web.challenge.login_operation_id),
            "browser_invitation": "invite",
        },
        headers={"Origin": "https://admin.test"},
    )
    assert failed.status_code == 403
    assert "browser_login_outcome_unknown" in failed.text
    assert web.rate_sources and web.rate_sources[-1] != b"testclient"


def test_committed_login_receipt_precedes_rate_limit_and_get_is_bounded() -> None:
    client, web = _client()
    login = client.get("/admin/login")
    assert login.status_code == 200 and web.challenge_sources
    web.login_receipt = True
    web.rate_limited = True
    failed = client.post(
        "/admin/login",
        data={
            "preauth_nonce": "nonce",
            "challenge_id": str(web.challenge.challenge_id),
            "operation_id": str(web.challenge.login_operation_id),
            "browser_invitation": "invite",
        },
        headers={"Origin": "https://admin.test"},
    )
    assert failed.status_code == 403
    assert "browser_login_outcome_unknown" in failed.text
    assert web.rate_sources == []

    web.challenge_rate_limited = True
    limited = client.get("/admin/login")
    assert limited.status_code == 429 and limited.headers["retry-after"] == "900"


def test_safe_get_rotates_only_when_due_and_head_never_rotates() -> None:
    client, web = _client()
    client.cookies.set("__Host-autplay_admin", "session")
    plain = client.get("/admin/devices")
    assert plain.status_code == 200 and "__Host-autplay_admin=" not in plain.headers.get(
        "set-cookie", ""
    )
    web.rotate = True
    rotated = client.get("/admin/")
    assert (
        rotated.status_code == 200
        and "__Host-autplay_admin=rotated" in rotated.headers["set-cookie"]
    )
    head = client.head("/admin/devices")
    assert head.status_code == 200 and "__Host-autplay_admin=" not in head.headers.get(
        "set-cookie", ""
    )
    assert web.head_calls[-1] is True


def test_actual_renderer_renders_dashboard_table_and_status() -> None:
    client, _ = _client(AdminTemplateRenderer())
    login = client.get("/admin/login")
    assert login.status_code == 200 and 'name="challenge_id"' in login.text
    client.cookies.set("__Host-autplay_admin", "session")
    for path, text in (
        ("/admin/", "Test server"),
        ("/admin/accounts", "Connect devices"),
        ("/admin/music", "Follow imports"),
        ("/admin/server", "Check storage"),
        ("/admin/devices", "Phone"),
        ("/admin/jobs?live=1", "33%"),
    ):
        response = client.get(path)
        assert response.status_code == 200 and text in response.text
    jobs = client.get("/admin/jobs?live=1")
    assert '<meta http-equiv="refresh"' in jobs.text
    assert "<strong>Download music</strong>" in jobs.text
    assert "discovery.acquire" not in jobs.text
    vault = client.get("/admin/vault")
    assert vault.status_code == 503 and "This information is unavailable" in vault.text


def test_dashboard_shows_private_server_addresses_only_after_login() -> None:
    client, _ = _client(
        AdminTemplateRenderer(),
        mobile_api_origin="https://mobile.test:8443",
    )
    login = client.get("/admin/login")
    assert "https://mobile.test:8443" not in login.text
    unauthenticated = client.get("/admin/", follow_redirects=False)
    assert unauthenticated.status_code == 303
    client.cookies.set("__Host-autplay_admin", "session")
    dashboard = client.get("/admin/?lang=ru")
    assert dashboard.status_code == 200
    assert "Адреса сервера" in dashboard.text
    assert "https://admin.test" in dashboard.text
    assert "https://mobile.test:8443" in dashboard.text


@pytest.mark.parametrize("section", ["accounts", "music", "server"])
def test_section_hubs_require_current_browser_authority(section: str) -> None:
    client, _ = _client(AdminTemplateRenderer())
    response = client.get(f"/admin/{section}", follow_redirects=False)
    assert response.status_code == 303
    assert response.headers["location"] == "/admin/login"


def test_music_navigation_discovers_enabled_automation() -> None:
    client, _ = _client(
        AdminTemplateRenderer(),
        discovery_enabled=True,
        discovery_automation_enabled=True,
    )
    client.cookies.set("__Host-autplay_admin", "session")

    page = client.get("/admin/music?lang=ru")

    assert page.status_code == 200
    assert "Автопоиск музыки" in page.text
    assert 'href="/admin/discovery/automation?lang=ru"' in page.text


def test_router_rejects_short_source_secret() -> None:
    with pytest.raises(ValueError, match="at least 32"):
        create_admin_web_router(
            web=_Web(),
            views=_Views(),
            commands=_Commands(),
            renderer=_Renderer(),
            origin="https://admin.test",
            source_secret=b"short",
        )


def _confirmation_form(
    client: TestClient, web: _Web, action: str, target_id: UUID
) -> dict[str, str]:
    client.cookies.set("__Host-autplay_admin", "session")
    page = client.get(f"/admin/confirm/{action}/{target_id}")
    assert page.status_code == 200
    fields = dict(re.findall(r'name="([^\"]+)" value="([^\"]*)"', page.text))
    assert fields["csrf_token"] == "Y2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2M"
    return fields


def test_confirmation_cancel_origin_csrf_and_exact_duplicate_are_guarded() -> None:
    client, web = _client(AdminTemplateRenderer())
    target = uuid4()
    form = _confirmation_form(client, web, "invitation", target)
    assert not web.commands.calls
    wrong_origin = client.post(f"/admin/confirm/invitation/{target}", data=form)
    assert wrong_origin.status_code == 400 and not web.commands.calls
    form["csrf_token"] = "wrong"
    rejected = client.post(
        f"/admin/confirm/invitation/{target}", data=form, headers={"Origin": "https://admin.test"}
    )
    assert rejected.status_code == 403 and not web.commands.calls
    form["csrf_token"] = "Y2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2NjY2M"
    applied = client.post(
        f"/admin/confirm/invitation/{target}",
        data=form,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    repeated = client.post(
        f"/admin/confirm/invitation/{target}",
        data=form,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    assert applied.status_code == repeated.status_code == 303
    assert len(web.commands.calls) == 2
    assert web.commands.calls[0].operation_id == web.commands.calls[1].operation_id


def test_due_rotation_refuses_command_and_revoked_retry_clears_cookie() -> None:
    client, web = _client(AdminTemplateRenderer())
    target = web.actor.web_session_id
    form = _confirmation_form(client, web, "logout-current", target)
    web.mutation_due = True
    due = client.post(
        f"/admin/confirm/logout-current/{target}",
        data=form,
        headers={"Origin": "https://admin.test"},
    )
    assert due.status_code == 409 and not web.commands.calls
    web.mutation_due = False
    web.revoked = True
    retried = client.post(
        f"/admin/confirm/logout-current/{target}",
        data=form,
        headers={"Origin": "https://admin.test"},
        follow_redirects=False,
    )
    assert retried.status_code == 303 and web.retry_calls == 1
    assert "Max-Age=0" in retried.headers["set-cookie"]


def test_diagnostic_history_protects_filters_rotates_and_refreshes_alerts() -> None:
    store = Mock(spec=DiagnosticStore)
    sample = DiagnosticSample(29000000, "android", "login", "dns", 0, "1.1.10", 6, 0, 0)
    store.report.return_value = DiagnosticReport(
        (sample,), ("1.1.10",), 6, 6, 1, (("2026-01-03", 6, 6),)
    )
    store.recent.return_value = (sample,)
    client, web = _client(AdminTemplateRenderer(), diagnostics=store)
    path = (
        "/admin/connection-history?lang=ru&days=30&source=android"
        "&reason=dns&stage=login&version=1.1.10"
    )
    assert client.get(path, follow_redirects=False).status_code == 303
    client.cookies.set("__Host-autplay_admin", "session")
    web.actor = replace(web.actor, role=AccountRole.USER)
    assert client.get(path).status_code == 403
    assert "data-diagnostic-alerts" not in client.get("/admin/").text
    assert not store.mock_calls
    web.actor = replace(web.actor, role=AccountRole.ADMIN)
    for query in ("days=90", "reason=secret", "version=raw", "days=7&days=30", "source=phone"):
        assert client.get("/admin/connection-history?" + query).status_code == 400
    assert not store.mock_calls
    for page in ("/admin/", "/admin/?fragment=health"):
        response = client.get(page)
        assert "data-diagnostic-alerts" in response.text and "1.1.10" in response.text
        assert "/admin/connection-history?" in response.text
    assert client.get("/admin/static/diagnostics-v1.css?v=2").status_code == 200
    users_css = client.get("/admin/static/users-v1.css?v=1")
    assert users_css.status_code == 200 and ".user-meta" in users_css.text
    web.rotate = True
    response = client.get(path)
    assert "rotated" in response.headers["set-cookie"]
    assert response.headers["cache-control"] == "no-store"
    assert "data-diagnostic-history" in response.text
    assert 'data-source="android" data-stage="login" data-reason="dns"' in response.text
    assert "lang=en&amp;days=30&amp;source=android" in response.text
    store.report.assert_called_once_with(DiagnosticFilter(30, "android", "login", "dns", "1.1.10"))
    web.revoked = True
    assert client.get(path, follow_redirects=False).status_code == 303
    assert store.report.call_count == 1


def test_diagnostic_database_error_does_not_break_dashboard_or_imply_no_failures() -> None:
    store = Mock(spec=DiagnosticStore)
    store.report.side_effect = store.recent.side_effect = SQLAlchemyError("private_sql")
    client, _ = _client(AdminTemplateRenderer(), metrics=RuntimeMetrics(), diagnostics=store)
    client.cookies.set("__Host-autplay_admin", "session")
    for path in ("/admin/", "/admin/?fragment=health", "/admin/connection-history"):
        response = client.get(path)
        assert response.status_code == 200 and "private_sql" not in response.text
        assert "data-diagnostic-alerts" in response.text
        assert "unavailable" in response.text.lower()


@pytest.mark.parametrize("path", ["/admin/?lang=ru", "/admin/?lang=ru&fragment=health"])
def test_api_diagnostics_require_current_session_and_hide_private_data(path: str) -> None:
    metrics = RuntimeMetrics()
    private_id = str(uuid4())
    for code in (
        "account_device_limit_reached",
        f"fixture_login https://private.test/{private_id}",
    ):
        metrics.observe_http(
            method="POST",
            route="/api/v1/portable-accounts/{kind}",
            status_code=409,
            duration_seconds=0.2,
            kind="complete",
            code=code,
        )
    client, web = _client(AdminTemplateRenderer(), metrics=metrics)
    anonymous = client.get(path, follow_redirects=False)
    assert anonymous.status_code == 303 and anonymous.headers["location"] == "/admin/login"
    assert "data-api-diagnostics" not in anonymous.text

    client.cookies.set("__Host-autplay_admin", "session")
    response = client.get(path, follow_redirects=False)
    assert response.status_code == 200 and response.headers["cache-control"] == "no-store"
    assert "data-api-diagnostics" in response.text
    table = response.text.split("data-api-diagnostics", 1)[1].split("</table>", 1)[0]
    row = re.search(r'<tr\b[^>]*data-api-reason="device_limit"[^>]*>.*?</tr>', table, re.S)
    assert row and 'data-api-stage="complete"' in row[0] and 'data-api-status="409"' in row[0]
    assert "Достигнут лимит устройств" in row[0]
    for private in (
        "fixture_login",
        "private.test",
        private_id,
        str(web.actor.user_id),
        str(web.actor.web_session_id),
        "/api/v1/",
        "account_device_limit_reached",
    ):
        assert private not in table

    web.actor = replace(web.actor, role=AccountRole.USER)
    assert "data-api-diagnostics" not in client.get(path, follow_redirects=False).text
    web.actor = replace(web.actor, role=AccountRole.ADMIN)
    assert "data-api-diagnostics" in client.get(path, follow_redirects=False).text
    web.revoked = True
    revoked = client.get(path, follow_redirects=False)
    assert revoked.status_code == 303 and "data-api-diagnostics" not in revoked.text


def test_health_fragment_has_identical_authentication_and_cookie_rotation() -> None:
    client, web = _client(AdminTemplateRenderer())
    anonymous = client.get("/admin/?lang=ru&fragment=health", follow_redirects=False)
    assert anonymous.status_code == 303 and anonymous.headers["location"] == "/admin/login"
    client.cookies.set("__Host-autplay_admin", "session")
    web.rotate = True
    fragment = client.get("/admin/?lang=ru&fragment=health")
    assert fragment.status_code == 200
    assert fragment.text.count('data-component="') == 5
    assert 'data-component="component_job_queue"' in fragment.text
    assert 'data-component="component_backup"' not in fragment.text
    for url in ("/admin/", "/admin/server", "/admin/vault"):
        assert "/admin/recovery" not in client.get(url).text
    assert "<html" not in fragment.text
    assert "rotated" in fragment.headers["set-cookie"]
    assert fragment.headers["cache-control"] == "no-store"
    assert "content-security-policy" in fragment.headers
    web.actor = replace(web.actor, role=AccountRole.ADMIN)
    web.rotate = False
    client.cookies.clear()
    client.cookies.set("__Host-autplay_admin", "session")
    admin = client.get("/admin/?lang=ru&fragment=health")
    assert admin.status_code == 200
    assert 'data-component="component_job_queue"' in admin.text
    assert 'data-component="component_backup"' not in admin.text


def test_recovery_failure_has_safe_next_steps_and_no_secret_echo() -> None:
    client, web = _client(AdminTemplateRenderer())
    client.get("/admin/login")
    web.login_receipt = True
    failed = client.post(
        "/admin/login?lang=ru",
        data={
            "preauth_nonce": "nonce",
            "challenge_id": str(web.challenge.challenge_id),
            "operation_id": str(web.challenge.login_operation_id),
            "browser_invitation": "SENSITIVE_TEST_INVITATION",
        },
        headers={"Origin": "https://admin.test"},
    )
    assert failed.status_code == 403
    assert "вводите приглашение повторно" in failed.text
    assert "SENSITIVE_TEST_INVITATION" not in failed.text
    assert 'href="/admin/login?lang=ru"' in failed.text
    web.challenge_rate_limited = True
    limited = client.get("/admin/login?lang=en")
    assert limited.status_code == 429 and "Wait 15 minutes" in limited.text
    assert limited.headers["retry-after"] == "900"

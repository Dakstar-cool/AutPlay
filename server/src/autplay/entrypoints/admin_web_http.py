"""Optional M6 browser adapter; all authority and mutations stay in injected services."""

from __future__ import annotations

import hmac
from collections.abc import Callable, Mapping
from contextlib import suppress
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta, timezone
from pathlib import Path
from typing import Protocol
from urllib.parse import urlencode
from uuid import UUID, uuid4

from fastapi import APIRouter, Request
from sqlalchemy.exc import OperationalError, SQLAlchemyError
from starlette.concurrency import run_in_threadpool
from starlette.responses import (
    HTMLResponse,
    JSONResponse,
    PlainTextResponse,
    RedirectResponse,
    Response,
)

from autplay.adapters.postgresql.readiness import ReadinessResult
from autplay.adapters.postgresql.service_control import ServiceAuthorizations
from autplay.application.follow_admin import FollowAdmin
from autplay.application.follow_policy import FollowPolicy
from autplay.application.sona_collection import SonaCollectionService
from autplay.application.vault_integrity_jobs import VaultIntegrityJobs
from autplay.application.vault_name_jobs import VaultNameJobs
from autplay.application.web_admin import LoginChallenge
from autplay.domain.admin_commands import WAITING_JOB_CANCELLED, AdminCommand
from autplay.domain.admin_views import (
    AdminConfirmationTarget,
    AdminDashboard,
    AdminJobOperation,
    AdminPage,
    AdminSessionFilters,
    AdminVaultStatus,
)
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import (
    AuthenticatedWebSession,
    WebActor,
    WebAdminError,
    WebSessionCredentials,
)
from autplay.entrypoints.service_control_http import owner_access, service_router
from autplay.entrypoints.vault_integrity_http import create_integrity_router
from autplay.runtime.api_diagnostics import STAGES
from autplay.runtime.api_metrics_peers import ApiMetricsPeers
from autplay.runtime.diagnostic_history import (
    HISTORY_REASONS,
    DiagnosticFilter,
    DiagnosticSample,
    DiagnosticStore,
    active_alerts,
)
from autplay.runtime.metrics import ApiMetricPoint, RuntimeMetrics
from autplay.runtime.web_security import (
    MAX_FORM_BYTES,
    WebCookieProfile,
    apply_admin_security_headers,
    canonical_form_request_hash,
    decode_request_integrity_token,
    encode_request_integrity_token,
    parse_urlencoded_form,
    require_exact_origin,
    source_rate_key,
)
from autplay.web.job_selection import parse_selection, sign_selection, sign_waiting_job
from autplay.web.maintenance import connection_errors, maintenance_context, maintenance_report
from autplay.web.presentation import (
    NavigationItem,
    api_traffic_context,
    dashboard_context,
    job_operation_context,
    job_queue_context,
    job_title_key,
    jobs_context,
    navigation,
    page_context,
    section_context,
    status_context,
)
from autplay.web.renderer import read_static_asset, resolve_locale
from autplay.web.vault import vault_context


class Renderer(Protocol):
    def render(
        self, template: str, *, locale: str, context: Mapping[str, object] | None = None
    ) -> str: ...


class AdminViewsHttp(Protocol):
    def dashboard(self, actor: WebActor) -> AdminDashboard: ...
    def confirmation(
        self, actor: WebActor, action: str, target_id: UUID
    ) -> AdminConfirmationTarget: ...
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
    ) -> AdminPage: ...
    def status(self, actor: WebActor, surface: str) -> object: ...


class AdminCommandsHttp(Protocol):
    """Narrow command surface; the HTTP adapter never accesses persistence directly."""

    def cancel_enrollment_invitation(self, command: AdminCommand) -> dict[str, object]: ...
    def job_selection(self, command: AdminCommand) -> dict[str, object]: ...
    def cancel_waiting_job(self, command: AdminCommand) -> dict[str, object]: ...
    def job_operation(self, actor: WebActor, operation_id: UUID) -> AdminJobOperation | None: ...
    def revoke_android_device(self, command: AdminCommand) -> dict[str, object]: ...
    def revoke_android_session(self, command: AdminCommand) -> dict[str, object]: ...


class WebAdminHttp(Protocol):
    def begin_login(self) -> LoginChallenge: ...
    def login_challenge_rate_gate(self, source_key: bytes) -> None: ...
    def login_rate_gate(
        self, source_key: bytes, invitation: bytes, request_sha256: bytes
    ) -> None: ...
    def login_retry_outcome(self, operation_id: UUID, request_sha256: bytes) -> None: ...
    def login(
        self, challenge: LoginChallenge, invitation: bytes, request_sha256: bytes
    ) -> WebSessionCredentials: ...
    def authenticate(self, bearer: bytes, *, mutation: bool) -> AuthenticatedWebSession: ...
    def authenticate_safe_get(
        self, bearer: bytes, *, head: bool = False
    ) -> AuthenticatedWebSession: ...
    def validate_csrf(self, actor: WebActor, csrf: bytes, operation_id: UUID) -> None: ...
    def revoked_lifecycle_retry(
        self, bearer: bytes, operation_id: UUID, action: str, request_sha256: bytes
    ) -> str: ...
    def logout_current(
        self,
        actor: WebActor,
        operation_id: UUID,
        request_sha256: bytes,
        reason_code: str | None = None,
    ) -> None: ...
    def logout_all_browser(
        self,
        actor: WebActor,
        operation_id: UUID,
        request_sha256: bytes,
        reason_code: str | None = None,
    ) -> None: ...
    def revoke_browser_session(
        self,
        actor: WebActor,
        target_session_id: UUID,
        operation_id: UUID,
        request_sha256: bytes,
        reason_code: str | None = None,
    ) -> None: ...


@dataclass(frozen=True, slots=True)
class DeviceAdmissionReview:
    """Bounded, non-secret review data bound to one M6 browser session."""

    request_id: UUID
    device_label: str
    platform: str
    app_version: str
    device_model_hint: str | None
    api_major: int
    requested_at: datetime
    expires_at: datetime
    sas_3x4: tuple[str, str, str]
    contract_version: str = "v1"
    request_sha256: str | None = None

    def __post_init__(self) -> None:
        if len(self.sas_3x4) != 3 or any(
            len(group) != 4 or not group.isascii() or not group.isdecimal()
            for group in self.sas_3x4
        ):
            raise ValueError("admission SAS must contain exactly three four-digit groups")


@dataclass(frozen=True, slots=True)
class TrustedDeviceWebItem:
    """Safe exact-key metadata for one owner-scoped device lifecycle control."""

    key_reference: UUID
    device_label: str
    platform: str
    trust_state: str
    active_session_count: int
    device_id: UUID | None = None
    developer_mode_enabled: bool = False
    blocked: bool = False
    connected_at: datetime | None = None


@dataclass(frozen=True, slots=True)
class PendingDeviceAdmission:
    """Non-secret metadata for an explicit pending-device approval."""

    request_id: UUID
    device_label: str
    platform: str
    app_version: str
    device_model_hint: str | None
    requested_at: datetime
    expires_at: datetime
    contract_version: str = "v1"


class DeviceAdmissionWebHttp(Protocol):
    """S1B presentation seam; implementations enforce account and binding ownership."""

    def resolve_review_locator(
        self, actor: WebActor, locator: str, operation_id: UUID, request_sha256: bytes
    ) -> None: ...

    def review(self, actor: WebActor) -> DeviceAdmissionReview: ...

    def pending_reviews(self, actor: WebActor) -> tuple[PendingDeviceAdmission, ...]: ...

    def decide_pending_review(
        self,
        actor: WebActor,
        request_id: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
        device_name: str | None,
    ) -> None: ...

    def decide_review(
        self,
        actor: WebActor,
        request_id: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
    ) -> None: ...

    def trusted_devices(self, actor: WebActor) -> tuple[TrustedDeviceWebItem, ...]: ...

    def manage_trusted_device(
        self,
        actor: WebActor,
        key_reference: UUID,
        action: str,
        operation_id: UUID,
        request_sha256: bytes,
    ) -> None: ...

    def manage_device_developer_mode(
        self,
        actor: WebActor,
        device_id: UUID,
        enabled: bool,
        operation_id: UUID,
        request_sha256: bytes,
    ) -> None: ...


def create_admin_web_router(
    *,
    web: WebAdminHttp,
    views: AdminViewsHttp,
    commands: AdminCommandsHttp,
    renderer: Renderer,
    origin: str,
    mobile_api_origin: str | None = None,
    source_secret: bytes,
    discovery_enabled: bool = False,
    acquisition_enabled: bool = False,
    discovery_automation_enabled: bool = False,
    sona_collection: SonaCollectionService | None = None,
    follow_admin: FollowAdmin | None = None,
    name_jobs: VaultNameJobs | None = None,
    integrity_jobs: VaultIntegrityJobs | None = None,
    service_authorizations: ServiceAuthorizations | None = None,
    service_socket: Path | None = None,
    device_admission: DeviceAdmissionWebHttp | None = None,
    passkeys_enabled: bool = False,
    users_enabled: bool = False,
    quotas_enabled: bool = False,
    vault_low_disk_bytes: int = 0,
    metrics: RuntimeMetrics | None = None,
    metrics_peers: ApiMetricsPeers | None = None,
    diagnostic_store: DiagnosticStore | None = None,
    readiness_check: Callable[[], ReadinessResult] | None = None,
) -> APIRouter:
    if len(source_secret) < 32:
        raise ValueError("admin Web source secret must be at least 32 bytes")
    cookies = WebCookieProfile.for_origin(origin)
    router = APIRouter(prefix="/admin")

    def admin_navigation(surface: str, actor: WebActor) -> tuple[NavigationItem, ...]:
        return navigation(
            surface,
            discovery_enabled=discovery_enabled,
            acquisition_enabled=acquisition_enabled and actor.role is AccountRole.OWNER,
            history_enabled=diagnostic_store is not None
            and actor.role in {AccountRole.OWNER, AccountRole.ADMIN},
            collection_enabled=sona_collection is not None,
            admission_enabled=device_admission is not None,
            artist_releases_enabled=follow_admin is not None,
            discovery_automation_enabled=discovery_automation_enabled,
            passkeys_enabled=passkeys_enabled,
            users_enabled=users_enabled and actor.role is AccountRole.OWNER,
            quotas_enabled=quotas_enabled and actor.role is AccountRole.OWNER,
            maintenance_enabled=actor.role is AccountRole.OWNER,
        )

    def render(template: str, request: Request | None = None, **context: object) -> str:
        locale = resolve_locale(
            request.query_params.get("lang") if request is not None else None,
            request.headers.get("accept-language") if request is not None else None,
        )
        path = request.url.path if request is not None else "/admin/"
        if template == "job_selection.html":
            path = "/admin/jobs"
        base = {
            "page_title": "Admin",
            "authenticated": False,
            "navigation": (),
            "flash": None,
            "development_mode": not cookies.secure,
            "passkeys_enabled": passkeys_enabled,
            "language_url": f"{path}?lang={'ru' if locale == 'en' else 'en'}",
            **context,
        }
        return renderer.render(template, locale=locale, context=base)

    def response(content: str, status: int = 200) -> Response:
        return apply_admin_security_headers(HTMLResponse(content, status_code=status))

    def error(code: str, status: int, *, retry_after: int | None = None) -> Response:
        value = response(
            render(
                "error.html",
                error_code=code,
                title="Unavailable",
                message="This action is unavailable.",
                retry_url=None,
            ),
            status,
        )
        if retry_after is not None:
            value.headers["Retry-After"] = str(retry_after)
        return value

    @router.get("/static/admin-v1.css")
    def static_css() -> Response:
        return stylesheet("admin-v1.css")

    @router.get("/static/admin-v2.css")
    def static_css_v2() -> Response:
        return stylesheet("admin-v2.css")

    @router.get("/static/users-v1.css")
    def static_users() -> Response:
        return stylesheet("users-v1.css")

    @router.get("/static/diagnostics-v1.css")
    def static_diagnostics() -> Response:
        return stylesheet("diagnostics-v1.css")

    @router.get("/static/admin-forms-v1.js")
    def static_forms() -> Response:
        return javascript("admin-forms-v1.js")

    @router.get("/static/qrcodegen-v1.js")
    def static_qrcodegen() -> Response:
        return javascript("qrcodegen-v1.js")

    @router.get("/static/server-connection-v1.js")
    def static_server_connection() -> Response:
        return javascript("server-connection-v1.js")

    @router.get("/static/pending-devices-v1.js")
    def static_pending_devices() -> Response:
        return javascript("pending-devices-v1.js")

    @router.get("/static/dispatch-status-v1.js")
    def static_dispatch_status() -> Response:
        return javascript("dispatch-status-v1.js")

    @router.get("/static/game-mode-v1.js")
    def static_game_mode_script() -> Response:
        return javascript("game-mode-v1.js")

    @router.get("/static/archive-v1.css")
    def static_archive_stylesheet() -> Response:
        return stylesheet("archive-v1.css")

    @router.get("/static/archive-v1.js")
    def static_archive_script() -> Response:
        return javascript("archive-v1.js")

    @router.get("/static/game-mode-v1.css")
    def static_game_mode_stylesheet() -> Response:
        return stylesheet("game-mode-v1.css")

    @router.get("/static/dashboard-health-v1.js")
    def static_dashboard_health() -> Response:
        return javascript("dashboard-health-v1.js")

    @router.get("/static/vault-v1.js")
    def static_vault_javascript() -> Response:
        return javascript("vault-v1.js")

    @router.get("/static/vault-v1.css")
    def static_vault_stylesheet() -> Response:
        return stylesheet("vault-v1.css")

    @router.get("/static/vault-disk-v1.css")
    def static_vault_disk_stylesheet() -> Response:
        return stylesheet("vault-disk-v1.css")

    @router.get("/static/admin-local-time-v1.js")
    def static_local_time_javascript() -> Response:
        return javascript("admin-local-time-v1.js")

    def javascript(name: str) -> Response:
        payload, digest = read_static_asset(name)
        value = apply_admin_security_headers(
            PlainTextResponse(payload, media_type="text/javascript")
        )
        value.headers["Cache-Control"] = "public, max-age=31536000, immutable"
        value.headers["ETag"] = f'"sha256-{digest}"'
        return value

    def stylesheet(name: str) -> Response:
        asset_bytes, asset_digest = read_static_asset(name)
        value = apply_admin_security_headers(PlainTextResponse(asset_bytes, media_type="text/css"))
        value.headers["Cache-Control"] = "public, max-age=31536000, immutable"
        value.headers["ETag"] = f'"sha256-{asset_digest}"'
        value.headers["X-Content-Type-Options"] = "nosniff"
        return value

    def login_error(request: Request, code: str) -> Response:
        key, status = {
            "rate_limited": ("access_rate", 429),
            "database_unavailable": ("access_offline", 503),
            "browser_login_outcome_unknown": ("access_uncertain", 403),
        }.get(code, ("access_declined", 403))
        value = response(
            render("login_error.html", request, error_code=code, message_key=key), status
        )
        if status in {429, 503}:
            value.headers["Retry-After"] = "900" if status == 429 else "3"
        return value

    @router.get("/login")
    def login_get(request: Request) -> Response:
        try:
            web.login_challenge_rate_gate(
                source_rate_key(source_secret, request.client.host if request.client else None)
            )
            challenge = web.begin_login()
        except OperationalError:
            return login_error(request, "database_unavailable")
        except WebAdminError as failure:
            if failure.code == "rate_limited":
                return login_error(request, "rate_limited")
            return login_error(request, "browser_login_unavailable")
        value = response(
            render(
                "login.html",
                request,
                preauth_nonce=challenge.nonce.decode(),
                challenge_id=str(challenge.challenge_id),
                operation_id=str(challenge.login_operation_id),
                error_code=None,
            )
        )
        cookies.set_preauth(value, challenge.cookie.decode())
        return value

    @router.post("/login")
    async def login_post(request: Request) -> Response:
        try:
            require_exact_origin(request.scope, origin)
            body = bytearray()
            async for chunk in request.stream():
                if len(body) + len(chunk) > MAX_FORM_BYTES:
                    raise ValueError("browser login form too large")
                body.extend(chunk)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                bytes(body),
                allowed_fields=frozenset(
                    {"preauth_nonce", "challenge_id", "operation_id", "browser_invitation"}
                ),
            )
            cookie = request.cookies.get(cookies.preauth_name, "")
            challenge = LoginChallenge(
                UUID(form["challenge_id"]),
                UUID(form["operation_id"]),
                cookie.encode(),
                form["preauth_nonce"].encode(),
                datetime.now(UTC) + timedelta(minutes=5),
            )
            request_hash = canonical_form_request_hash("POST", "/admin/login", form)
        except ValueError, WebAdminError:
            value = login_error(request, "browser_login_unavailable")
            cookies.clear_preauth(value)
            return value
        try:
            return await run_in_threadpool(
                exchange_invitation,
                request,
                challenge,
                request_hash,
                form["browser_invitation"].encode(),
            )
        except OperationalError:
            # The transaction may have committed before the connection failed.
            value = login_error(request, "browser_login_outcome_unknown")
            cookies.clear_preauth(value)
            return value

    def exchange_invitation(
        request: Request, challenge: LoginChallenge, request_hash: bytes, invitation: bytes
    ) -> Response:
        try:
            web.login_retry_outcome(challenge.login_operation_id, request_hash)
        except WebAdminError as outcome:
            if outcome.code == "browser_login_outcome_unknown":
                value = login_error(request, outcome.code)
                cookies.clear_preauth(value)
                return value
            if outcome.code != "browser_invitation_unavailable":
                value = login_error(request, "browser_login_unavailable")
                cookies.clear_preauth(value)
                return value
        try:
            web.login_rate_gate(
                source_rate_key(source_secret, request.client.host if request.client else None),
                invitation,
                request_hash,
            )
        except WebAdminError as failure:
            code = "rate_limited" if failure.code == "rate_limited" else "browser_login_unavailable"
            value = login_error(request, code)
            cookies.clear_preauth(value)
            return value
        try:
            credentials = web.login(
                challenge,
                invitation,
                request_hash,
            )
        except WebAdminError:
            try:
                web.login_retry_outcome(challenge.login_operation_id, request_hash)
            except WebAdminError as outcome:
                value = login_error(request, outcome.code)
                cookies.clear_preauth(value)
                return value
            value = login_error(request, "browser_invitation_unavailable")
            cookies.clear_preauth(value)
            return value
        value = apply_admin_security_headers(RedirectResponse("/admin/", status_code=303))
        cookies.set_session(value, credentials.bearer.decode(), max_age=1800)
        cookies.clear_preauth(value)
        return value

    def diagnostic_alerts(store: DiagnosticStore) -> tuple[DiagnosticSample, ...] | None:
        try:
            return active_alerts(store)
        except SQLAlchemyError:
            return None

    @router.get("/connection-history")
    def connection_history(request: Request) -> Response:
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
        except OperationalError:
            return error("database_unavailable", 503, retry_after=3)
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value
        actor = authenticated.actor
        if actor.role not in {AccountRole.OWNER, AccountRole.ADMIN}:
            return error("forbidden", 403)
        if diagnostic_store is None:
            return error("unavailable", 503)
        query = request.query_params
        try:
            days = query.get("days", "7")
            if days not in {"7", "30"} or len(query.multi_items()) != len(query):
                raise ValueError("invalid query")
            filters = DiagnosticFilter(
                days=int(days),
                source=query.get("source", ""),
                stage=query.get("stage", ""),
                reason=query.get("reason", ""),
                version=query.get("version", ""),
            )
        except ValueError:
            return error("invalid_request", 400)
        try:
            report = diagnostic_store.report(filters)
        except SQLAlchemyError:
            report = None
        locale = resolve_locale(query.get("lang"), request.headers.get("accept-language"))
        language_query = urlencode(
            {
                "lang": "ru" if locale == "en" else "en",
                "days": filters.days,
                "source": filters.source,
                "stage": filters.stage,
                "reason": filters.reason,
                "version": filters.version,
            }
        )
        value = response(
            render(
                "diagnostics.html",
                request,
                authenticated=True,
                navigation=admin_navigation("connection-history", actor),
                page_title="История подключений" if locale == "ru" else "Connection history",
                language_url=f"/admin/connection-history?{language_query}",
                filters=filters,
                report=report,
                stages=sorted(STAGES),
                reasons=sorted(HISTORY_REASONS),
                diagnostic_alerts=diagnostic_alerts(diagnostic_store),
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    def owner_maintenance(request: Request, *, download: bool) -> Response:
        head = request.method == "HEAD"
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode(), head=head
            )
        except SQLAlchemyError:
            return error("database_unavailable", 503, retry_after=3)
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value

        actor = authenticated.actor
        if actor.role is not AccountRole.OWNER:
            value = error("forbidden", 403)
        elif len(request.query_params.getlist("days")) > 1 or request.query_params.get(
            "days", "7"
        ) not in {"7", "30"}:
            value = error("invalid_request", 400)
        elif head:
            value = apply_admin_security_headers(
                Response(media_type="application/json" if download else "text/html")
            )
        else:
            try:
                status = readiness_check() if readiness_check else None
            except SQLAlchemyError, OSError:
                status = None
            snapshot = None
            if not (
                status
                and not status.ready
                and status.component in {"postgresql", "postgresql_schema"}
            ):
                try:
                    snapshot = views.dashboard(actor)
                except SQLAlchemyError, OSError:
                    # The probe may have succeeded before a separate read failed.
                    snapshot = None
            report = maintenance_report(
                snapshot,
                ready=status.ready if status else None,
                component=status.component if status else None,
                vault_low_disk_bytes=vault_low_disk_bytes,
            )
            days = int(request.query_params.get("days", "7"))
            history = None
            recent = None
            if diagnostic_store is not None and snapshot is not None:
                with suppress(SQLAlchemyError):
                    history = connection_errors(diagnostic_store, days)
            if integrity_jobs is not None and snapshot is not None:
                with suppress(SQLAlchemyError):
                    recent = integrity_jobs.recent(actor)
            if download:
                document = report.download()
                if diagnostic_store is not None:
                    document["connection_errors"] = history
                if integrity_jobs is not None:
                    document["vault_operations"] = (
                        [job.summary() for job in recent] if recent is not None else None
                    )
                value = apply_admin_security_headers(JSONResponse(document))
            else:
                locale = resolve_locale(
                    request.query_params.get("lang"), request.headers.get("accept-language")
                )
                value = response(
                    render(
                        "maintenance.html",
                        request,
                        authenticated=True,
                        navigation=admin_navigation("maintenance", actor),
                        days=days,
                        history=history,
                        history_enabled=diagnostic_store is not None,
                        recent=recent,
                        integrity_enabled=integrity_jobs is not None,
                        language_url=(
                            "/admin/maintenance?lang="
                            f"{'en' if locale == 'ru' else 'ru'}&days={days}"
                        ),
                        **maintenance_context(
                            report, locale=locale, history_enabled=diagnostic_store is not None
                        ),
                    )
                )
        if download and value.status_code == 200:
            value.headers["Content-Disposition"] = 'attachment; filename="sona-diagnostics.json"'
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.get("/maintenance")
    @router.head("/maintenance", include_in_schema=False)
    def maintenance(request: Request) -> Response:
        return owner_maintenance(request, download=False)

    @router.get("/maintenance/report.json")
    @router.head("/maintenance/report.json", include_in_schema=False)
    def maintenance_download(request: Request) -> Response:
        return owner_maintenance(request, download=True)

    @router.get("/")
    def dashboard(request: Request) -> Response:
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
            actor = authenticated.actor
            dashboard_value = views.dashboard(actor)
        except OperationalError:
            return error("database_unavailable", 503, retry_after=3)
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        health_only = request.query_params.get("fragment") == "health"
        missing_metrics_peers = 0
        traffic: tuple[ApiMetricPoint, ...] = ()
        diagnostics_context: dict[str, object] = {}
        if actor.role in {AccountRole.OWNER, AccountRole.ADMIN}:
            if diagnostic_store is not None:
                diagnostics_context["diagnostic_alerts"] = diagnostic_alerts(diagnostic_store)
            if metrics_peers is not None:
                traffic, missing_metrics_peers = metrics_peers.read()
            elif metrics is not None:
                traffic = metrics.api_history()
        value = response(
            render(
                "dashboard_live.html" if health_only else "dashboard.html",
                request,
                authenticated=True,
                navigation=admin_navigation("dashboard", actor),
                web_origin=origin,
                mobile_api_origin=mobile_api_origin,
                api_traffic=api_traffic_context(traffic, locale=locale),
                api_traffic_missing_peers=missing_metrics_peers,
                api_traffic_combined=metrics_peers is not None,
                **diagnostics_context,
                **dashboard_context(
                    dashboard_value,
                    actor,
                    locale=locale,
                    vault_low_disk_bytes=vault_low_disk_bytes,
                ),
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.post("/operations/normalize-names")
    async def normalize_names(request: Request) -> Response:
        if name_jobs is None:
            return error("unavailable", 503)
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id"}),
            )
            operation = UUID(form["operation_id"])
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor, decode_request_integrity_token(form["csrf_token"]), operation
            )
            if authenticated.actor.role != AccountRole.OWNER:
                raise WebAdminError("forbidden")
            await run_in_threadpool(name_jobs.request, authenticated.actor, operation)
        except WebAdminError as failure:
            if failure.code != "normalization_active":
                return error("forbidden", 403)
        except ValueError, KeyError:
            return error("forbidden", 403)
        except SQLAlchemyError:
            return error("unavailable", 503)
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        return apply_admin_security_headers(
            RedirectResponse(f"/admin/music?lang={locale}#music-operations", status_code=303)
        )

    @router.head("/", include_in_schema=False)
    def dashboard_head(request: Request) -> Response:
        try:
            web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode(), head=True
            )
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value
        return apply_admin_security_headers(Response(status_code=200))

    def confirmation_details(action: str) -> tuple[str, str, str]:
        try:
            return {
                "invitation": (
                    "web.enrollment_invitation_cancelled",
                    "cancel",
                    "/admin/invitations",
                ),
                "job": (WAITING_JOB_CANCELLED, "queue_remove_job", "/admin/job-queue"),
                "device": ("web.android_device_revoked", "revoke", "/admin/devices"),
                "session": ("web.android_session_revoked", "revoke", "/admin/sessions"),
                "browser-session": ("REVOKE_BROWSER_SESSION", "revoke", "/admin/sessions"),
                "logout-current": ("LOGOUT_CURRENT_BROWSER", "sign_out", "/admin/login"),
                "logout-all": ("LOGOUT_ALL_BROWSER", "logout_all", "/admin/login"),
            }[action]
        except KeyError as error:
            raise WebAdminError("admin_surface_unavailable") from error

    @router.get("/confirm/{action}/{target_id}")
    def confirmation(action: str, target_id: UUID, request: Request) -> Response:
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value
        try:
            receipt_action, label_key, cancel_url = confirmation_details(action)
            target = views.confirmation(authenticated.actor, action, target_id)
        except WebAdminError:
            return error("forbidden", 403)
        operation_id = uuid4()
        job_proof = None
        if action == "job":
            if target.job_version is None:
                return error("forbidden", 403)
            job_proof = sign_waiting_job(
                source_secret, authenticated.actor, operation_id, target_id, target.job_version
            )
        value = response(
            render(
                "confirm.html",
                request,
                authenticated=True,
                navigation=admin_navigation(
                    "jobs" if action == "job" else "sessions", authenticated.actor
                ),
                consequence_key={
                    "invitation": "confirm_cancel",
                    "job": "queue_remove_consequence",
                    "logout-current": "logout_current_consequence",
                    "logout-all": "logout_all_consequence",
                }.get(action, "confirm_revoke"),
                confirm_label_key=label_key,
                action_url=f"/admin/confirm/{action}/{target_id}",
                csrf_token=encode_request_integrity_token(authenticated.csrf),
                operation_id=str(operation_id),
                job_version=target.job_version,
                job_proof=job_proof,
                target_name=target.label,
                target_detail=target.detail,
                target_name_label=(
                    job_title_key(target.label) if action == "job" and target.label else None
                ),
                target_name_key={
                    "JOB": "queue_target_job",
                    "ANDROID_DEVICE": "target_android_device",
                    "ENROLLMENT_INVITATION": "target_enrollment_invitation",
                    "ANDROID_SESSION": "target_android_session",
                    "BROWSER_SESSION": "target_browser_session",
                    "CURRENT_BROWSER_SESSION": "target_current_browser_session",
                    "ALL_BROWSER_SESSIONS": "target_all_browser_sessions",
                }[target.kind],
                hidden_target=str(target.target_id),
                reason_code="admin_web_confirmation",
                cancel_url=cancel_url,
                receipt_action=receipt_action,
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    def job_outcome_unknown(request: Request, operation_id: UUID) -> Response:
        value = response(
            render(
                "job_selection.html",
                request,
                problem="jobs_fix_unknown",
                operation_id=operation_id,
            ),
            503,
        )
        value.headers["Retry-After"] = "3"
        return value

    @router.post("/confirm/{action}/{target_id}")
    async def confirmation_post(action: str, target_id: UUID, request: Request) -> Response:
        try:
            receipt_action, _, redirect_url = confirmation_details(action)
            require_exact_origin(request.scope, origin)
            fields = {"csrf_token", "operation_id", "target", "reason_code"}
            if action == "job":
                fields.update(("job_version", "proof"))
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(fields),
            )
            operation_id = UUID(form["operation_id"])
            if UUID(form["target"]) != target_id or not 1 <= len(form["reason_code"]) <= 64:
                raise ValueError("confirmation target or reason is invalid")
            request_hash = canonical_form_request_hash("POST", request.url.path, form)
        except ValueError, WebAdminError:
            return error("request_validation_failed", 400)
        if action == "job":
            locale = resolve_locale(
                request.query_params.get("lang"), request.headers.get("accept-language")
            )
            redirect_url += "?" + urlencode({"lang": locale})
        bearer = request.cookies.get(cookies.session_name, "").encode()
        try:
            authenticated = web.authenticate(bearer, mutation=True)
        except WebAdminError as failure:
            if failure.code == "browser_session_rotation_required":
                return error(failure.code, 409)
            try:
                web.revoked_lifecycle_retry(bearer, operation_id, receipt_action, request_hash)
            except WebAdminError:
                return error("authentication_required", 403)
            value = apply_admin_security_headers(RedirectResponse(redirect_url, status_code=303))
            cookies.clear_session(value)
            return value
        actor = authenticated.actor
        if action == "logout-current" and target_id != actor.web_session_id:
            return error("forbidden", 403)
        if action == "logout-all" and target_id != actor.user_id:
            return error("forbidden", 403)
        try:
            web.validate_csrf(
                actor, decode_request_integrity_token(form["csrf_token"]), operation_id
            )
            job_version = None
            if action == "job":
                job_version = int(form["job_version"])
                if (
                    actor.role not in (AccountRole.OWNER, AccountRole.ADMIN)
                    or form["reason_code"] != "admin_web_confirmation"
                    or not form["proof"].isascii()
                    or not hmac.compare_digest(
                        form["proof"],
                        sign_waiting_job(
                            source_secret, actor, operation_id, target_id, job_version
                        ),
                    )
                ):
                    return error("forbidden", 403)
            command = AdminCommand(
                actor,
                operation_id,
                target_id,
                request_hash,
                form["reason_code"],
                expected_job_version=job_version,
            )
            if action == "invitation":
                commands.cancel_enrollment_invitation(command)
            elif action == "job":
                try:
                    await run_in_threadpool(commands.cancel_waiting_job, command)
                except SQLAlchemyError:
                    return job_outcome_unknown(request, operation_id)
                redirect_url += f"&operation={operation_id}"
            elif action == "device":
                commands.revoke_android_device(command)
            elif action == "session":
                commands.revoke_android_session(command)
            elif action == "browser-session":
                web.revoke_browser_session(
                    actor, target_id, operation_id, request_hash, form["reason_code"]
                )
            elif action == "logout-current":
                web.logout_current(actor, operation_id, request_hash, form["reason_code"])
            else:
                web.logout_all_browser(actor, operation_id, request_hash, form["reason_code"])
        except WebAdminError as failure:
            if action == "job" and failure.code == "operation_conflict":
                return apply_admin_security_headers(
                    RedirectResponse(redirect_url + "&changed=1", status_code=303)
                )
            return error("admin_command_unavailable", 403)
        except ValueError:
            return error("admin_command_unavailable", 403)
        value = apply_admin_security_headers(RedirectResponse(redirect_url, status_code=303))
        if (
            action in {"logout-current", "logout-all", "browser-session"}
            and target_id == actor.web_session_id
        ):
            cookies.clear_session(value)
        if action == "logout-all":
            cookies.clear_session(value)
        return value

    def admission_unavailable() -> Response:
        return error("admin_surface_unavailable", 404)

    def admission_safe_get(request: Request) -> AuthenticatedWebSession | Response:
        try:
            return web.authenticate_safe_get(request.cookies.get(cookies.session_name, "").encode())
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value

    def release_page(
        request: Request,
        authenticated: AuthenticatedWebSession,
        *,
        before: UUID | None = None,
        notice: str | None = None,
        status: int = 200,
    ) -> Response:
        if follow_admin is None:
            return admission_unavailable()
        try:
            page = follow_admin.page(authenticated.actor, before)
        except WebAdminError as exc:
            if exc.code == "follow_page_expired":
                return release_page(request, authenticated, notice=exc.code)
            return error("forbidden", 403)
        except ValueError:
            return error("forbidden", 403)
        value = response(
            render(
                "artist_releases.html",
                request,
                authenticated=True,
                navigation=admin_navigation("artist-releases", authenticated.actor),
                page=page,
                notice=notice,
                older=before is not None,
                csrf_token=encode_request_integrity_token(authenticated.csrf),
                operation_id=str(uuid4()),
            ),
            status,
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.get("/artist-releases")
    def artist_releases(request: Request) -> Response:
        if follow_admin is None:
            return admission_unavailable()
        authenticated = admission_safe_get(request)
        if isinstance(authenticated, Response):
            return authenticated
        cursor = request.query_params.get("before")
        try:
            before = UUID(cursor) if cursor is not None else None
        except ValueError:
            return error("request_validation_failed", 400)
        return release_page(request, authenticated, before=before)

    @router.post("/artist-releases")
    async def set_artist_releases(request: Request) -> Response:
        if follow_admin is None:
            return admission_unavailable()
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(
                    {
                        "csrf_token",
                        "operation_id",
                        "revision",
                        "provider",
                        "enabled",
                        "include_guests",
                        "include_reissues",
                    }
                ),
            )
            operation = UUID(form["operation_id"])
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor, decode_request_integrity_token(form["csrf_token"]), operation
            )
        except ValueError, WebAdminError:
            return error("admin_command_unavailable", 403)
        options = {"on": True, "off": False}
        try:
            change = FollowPolicy(
                enabled=options[form["enabled"]],
                include_guests=options[form["include_guests"]],
                include_reissues=options[form["include_reissues"]],
                provider=form["provider"],
                revision=int(form["revision"]),
            )
            await run_in_threadpool(
                follow_admin.save,
                authenticated.actor,
                operation,
                canonical_form_request_hash("POST", request.url.path, form),
                change,
            )
        except KeyError, ValueError:
            return error("request_validation_failed", 422)
        except WebAdminError as exc:
            if exc.code in ("follow_conflict", "follow_invalid"):
                return release_page(
                    request,
                    authenticated,
                    notice=exc.code,
                    status=409 if exc.code == "follow_conflict" else 422,
                )
            return error("forbidden", 403)
        return release_page(request, authenticated, notice="follow_saved")

    schedule_zone = timezone(timedelta(hours=3))

    def form_datetime(raw: str, zone: timezone) -> datetime | None:
        if not raw:
            return None
        if len(raw) > 26 or raw[10:11] != "T":
            raise ValueError("invalid local date")
        value = datetime.fromisoformat(raw)
        if value.tzinfo is not None:
            raise ValueError("expected local time")
        return value.replace(tzinfo=zone).astimezone(UTC)

    def sona_page(
        request: Request,
        authenticated: AuthenticatedWebSession,
        notice: str = "",
        status: int = 200,
        draft: Mapping[str, str] | None = None,
    ) -> Response:
        if sona_collection is None:
            return admission_unavailable()
        try:
            window = sona_collection.get(authenticated.actor)
        except WebAdminError, ValueError:
            return error("forbidden", 403)

        # A legacy end in the last three hours of year 9999 is only representable in UTC.
        local_limit = datetime.max.replace(tzinfo=UTC) - timedelta(hours=3)
        zone = (
            UTC
            if any(
                date is not None and date > local_limit
                for date in (window.starts_at, window.ends_at)
            )
            else schedule_zone
        )

        def field(name: str, value: datetime | None) -> str:
            if draft is not None:
                return draft.get(name, "")
            if value is None or window.state not in {"active", "scheduled"}:
                return ""
            return value.astimezone(zone).replace(tzinfo=None).isoformat(timespec="milliseconds")

        value = response(
            render(
                "sona_collection.html",
                request,
                authenticated=True,
                navigation=admin_navigation("sona-collection", authenticated.actor),
                window=window,
                field=field,
                clock_label="UTC" if zone == UTC else "UTC+03:00",
                notice=notice,
                csrf_token=encode_request_integrity_token(authenticated.csrf),
                save_id=str(uuid4()),
                stop_id=str(uuid4()),
            ),
            status,
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.get("/sona-collection")
    def sona_collection_page(request: Request) -> Response:
        authenticated = admission_safe_get(request)
        if isinstance(authenticated, Response):
            return authenticated
        return sona_page(request, authenticated)

    @router.post("/sona-collection/{action}")
    async def update_sona_collection(action: str, request: Request) -> Response:
        if sona_collection is None or action not in {"save", "stop"}:
            return admission_unavailable()
        fields = {"csrf_token", "operation_id", "revision"}
        if action == "save":
            fields.update(("starts_at", "ends_at", "clock"))
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(fields),
            )
            operation_id = UUID(form["operation_id"])
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation_id,
            )
        except ValueError, WebAdminError:
            return error("admin_command_unavailable", 403)
        try:
            zone = {"UTC": UTC, "UTC+03:00": schedule_zone}[form.get("clock", "UTC+03:00")]
            start = form_datetime(form.get("starts_at", ""), zone)
            end = form_datetime(form.get("ends_at", ""), zone)
            revision = int(form["revision"])
        except KeyError, ValueError, OverflowError:
            return sona_page(request, authenticated, "sona_schedule_invalid", 422, draft=form)
        try:
            sona_collection.change(
                authenticated.actor,
                operation_id,
                canonical_form_request_hash("POST", request.url.path, form),
                revision,
                stop=action == "stop",
                starts_at=start,
                ends_at=end,
            )
        except WebAdminError as exc:
            if exc.code in {"sona_schedule_conflict", "sona_schedule_invalid"}:
                return sona_page(
                    request,
                    authenticated,
                    exc.code,
                    409 if exc.code == "sona_schedule_conflict" else 422,
                    draft=form if exc.code == "sona_schedule_invalid" else None,
                )
            return error("forbidden", 403)
        except ValueError:
            return error("forbidden", 403)
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        return apply_admin_security_headers(
            RedirectResponse(f"/admin/sona-collection?lang={locale}", status_code=303)
        )

    @router.get("/connection-requests")
    def connection_requests(request: Request) -> Response:
        if device_admission is None:
            return admission_unavailable()
        authenticated = admission_safe_get(request)
        if isinstance(authenticated, Response):
            return authenticated
        try:
            pending = device_admission.pending_reviews(authenticated.actor)
        except WebAdminError:
            return error("connection_request_unavailable", 403)
        value = response(
            render(
                "connection_requests.html",
                request,
                authenticated=True,
                mobile_api_origin=mobile_api_origin,
                web_origin=origin,
                navigation=admin_navigation("connection-requests", authenticated.actor),
                csrf_token=encode_request_integrity_token(authenticated.csrf),
                operation_id=str(uuid4()),
                pending_requests=pending,
                pending_operations={str(item.request_id): str(uuid4()) for item in pending},
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    def admission_redirect(request: Request, path: str) -> Response:
        # Carry only validated display preferences, never admission data, across the POST.
        params = request.query_params
        state = {}
        if params.get("lang") in {"en", "ru"}:
            state["lang"] = params["lang"]
        if path == "/admin/trusted-devices" and params.get("sort") in {"name", "connected_at"}:
            state["sort"] = params["sort"]
            if params.get("direction") in {"asc", "desc"}:
                state["direction"] = params["direction"]
        if state:
            path += "?" + urlencode(state)
        return apply_admin_security_headers(RedirectResponse(path, status_code=303))

    @router.post("/connection-requests/pending/{request_id}/{action}")
    async def connection_requests_pending_decision(
        request_id: UUID, action: str, request: Request
    ) -> Response:
        actions = {
            "approve-once": "APPROVE_ONCE",
            "trust": "TRUST_DEVICE",
            "reject": "REJECT",
            "block": "BLOCK_DEVICE",
        }
        if device_admission is None or action not in actions:
            return admission_unavailable()
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id", "device_name"}),
            )
            operation_id = UUID(form["operation_id"])
            device_name = form["device_name"] if action in {"approve-once", "trust"} else None
            request_hash = canonical_form_request_hash("POST", request.url.path, form)
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation_id,
            )
            device_admission.decide_pending_review(
                authenticated.actor,
                request_id,
                actions[action],
                operation_id,
                request_hash,
                device_name,
            )
        except ValueError, WebAdminError:
            return error("connection_request_unavailable", 403)
        return admission_redirect(request, "/admin/connection-requests")

    @router.post("/connection-requests/resolve")
    async def connection_requests_resolve(request: Request) -> Response:
        if device_admission is None:
            return admission_unavailable()
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id", "review_locator"}),
            )
            operation_id = UUID(form["operation_id"])
            if not 1 <= len(form["review_locator"]) <= 512:
                raise ValueError("invalid review locator")
            request_hash = canonical_form_request_hash("POST", request.url.path, form)
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation_id,
            )
            device_admission.resolve_review_locator(
                authenticated.actor, form["review_locator"], operation_id, request_hash
            )
        except ValueError, WebAdminError:
            return error("connection_request_unavailable", 403)
        return admission_redirect(request, "/admin/connection-requests/review")

    @router.get("/connection-requests/review")
    def connection_requests_review(request: Request) -> Response:
        if device_admission is None:
            return admission_unavailable()
        authenticated = admission_safe_get(request)
        if isinstance(authenticated, Response):
            return authenticated
        try:
            review = device_admission.review(authenticated.actor)
        except WebAdminError:
            return error("connection_request_unavailable", 403)
        value = response(
            render(
                "connection_request_review.html",
                request,
                authenticated=True,
                navigation=admin_navigation("connection-requests", authenticated.actor),
                review=review,
                csrf_token=encode_request_integrity_token(authenticated.csrf),
                operations={
                    action: str(uuid4()) for action in ("approve-once", "trust", "reject", "block")
                },
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.post("/connection-requests/decision/{action}")
    async def connection_requests_decision(action: str, request: Request) -> Response:
        if device_admission is None or action not in {"approve-once", "trust", "reject", "block"}:
            return admission_unavailable()
        actions = {
            "approve-once": "APPROVE_ONCE",
            "trust": "TRUST_DEVICE",
            "reject": "REJECT",
            "block": "BLOCK_DEVICE",
        }
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id", "request_id"}),
            )
            operation_id, request_id = UUID(form["operation_id"]), UUID(form["request_id"])
            request_hash = canonical_form_request_hash("POST", request.url.path, form)
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation_id,
            )
            device_admission.decide_review(
                authenticated.actor, request_id, actions[action], operation_id, request_hash
            )
        except ValueError, WebAdminError:
            return error("connection_request_unavailable", 403)
        return admission_redirect(request, "/admin/connection-requests")

    @router.get("/trusted-devices")
    def trusted_devices(request: Request) -> Response:
        if device_admission is None:
            return admission_unavailable()
        authenticated = admission_safe_get(request)
        if isinstance(authenticated, Response):
            return authenticated
        try:
            items = device_admission.trusted_devices(authenticated.actor)
        except WebAdminError:
            return error("trusted_device_unavailable", 403)
        sort_key = request.query_params.get("sort", "connected_at")
        if sort_key not in {"name", "connected_at"}:
            sort_key = "connected_at"
        default_direction = "asc" if sort_key == "name" else "desc"
        sort_direction = request.query_params.get("direction", default_direction)
        if sort_direction not in {"asc", "desc"}:
            sort_direction = default_direction
        reverse = sort_direction == "desc"
        if sort_key == "name":
            items = tuple(
                sorted(items, key=lambda item: item.device_label.casefold(), reverse=reverse)
            )
        else:
            dated = sorted(
                (item for item in items if item.connected_at is not None),
                key=lambda item: item.connected_at or datetime.min.replace(tzinfo=UTC),
                reverse=reverse,
            )
            items = tuple(dated) + tuple(item for item in items if item.connected_at is None)
        sort_urls = {
            key: "/admin/trusted-devices?"
            + urlencode(
                {
                    "sort": key,
                    "direction": ("desc" if sort_direction == "asc" else "asc")
                    if sort_key == key
                    else "asc"
                    if key == "name"
                    else "desc",
                }
            )
            for key in ("name", "connected_at")
        }
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        value = response(
            render(
                "trusted_devices.html",
                request,
                authenticated=True,
                navigation=admin_navigation("trusted-devices", authenticated.actor),
                items=items,
                sort_key=sort_key,
                sort_direction=sort_direction,
                sort_urls=sort_urls,
                language_url="/admin/trusted-devices?"
                + urlencode(
                    {
                        "sort": sort_key,
                        "direction": sort_direction,
                        "lang": "ru" if locale == "en" else "en",
                    }
                ),
                csrf_token=encode_request_integrity_token(authenticated.csrf),
                operations={
                    str(item.key_reference): {
                        "unblock" if item.blocked else "block": str(uuid4()),
                        "revoke-and-remove": str(uuid4()),
                    }
                    for item in items
                },
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.post("/trusted-devices/{key_reference}/{action}")
    async def trusted_devices_action(
        key_reference: UUID, action: str, request: Request
    ) -> Response:
        if device_admission is None or action not in {
            "remove-trust",
            "block",
            "unblock",
            "revoke-access",
            "revoke-and-remove",
        }:
            return admission_unavailable()
        actions = {
            "remove-trust": "REMOVE_TRUST",
            "block": "BLOCK_FUTURE_ADMISSION",
            "unblock": "UNBLOCK_FUTURE_ADMISSION",
            "revoke-access": "REVOKE_ACCESS",
            "revoke-and-remove": "REVOKE_AND_REMOVE",
        }
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id"}),
            )
            operation_id = UUID(form["operation_id"])
            request_hash = canonical_form_request_hash("POST", request.url.path, form)
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation_id,
            )
            device_admission.manage_trusted_device(
                authenticated.actor, key_reference, actions[action], operation_id, request_hash
            )
        except ValueError, WebAdminError:
            return error("trusted_device_unavailable", 403)
        return admission_redirect(request, "/admin/trusted-devices")

    @router.post("/trusted-devices/device/{device_id}/developer-mode/{action}")
    async def trusted_device_developer_mode(
        device_id: UUID, action: str, request: Request
    ) -> Response:
        if device_admission is None or action not in {"enable", "disable"}:
            return admission_unavailable()
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id"}),
            )
            operation_id = UUID(form["operation_id"])
            request_hash = canonical_form_request_hash("POST", request.url.path, form)
            authenticated = web.authenticate(
                request.cookies.get(cookies.session_name, "").encode(), mutation=True
            )
            web.validate_csrf(
                authenticated.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation_id,
            )
            device_admission.manage_device_developer_mode(
                authenticated.actor,
                device_id,
                action == "enable",
                operation_id,
                request_hash,
            )
        except ValueError, WebAdminError:
            return error("trusted_device_unavailable", 403)
        return admission_redirect(request, "/admin/trusted-devices")

    router.include_router(
        service_router(
            origin=origin,
            secret=source_secret,
            access=owner_access(
                web, origin, service_authorizations, service_socket, admin_navigation
            ),
            render=render,
        )
    )
    if integrity_jobs is not None:
        router.include_router(
            create_integrity_router(
                web=web,
                jobs=integrity_jobs,
                origin=origin,
                secret=source_secret,
                render=render,
                navigation=admin_navigation,
            )
        )

    @router.get("/vault")
    def vault_page(request: Request) -> Response:
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
        except SQLAlchemyError, OSError:
            value = response(
                render("vault.html", request, **vault_context(None, locale=locale)), 503
            )
            value.headers["Retry-After"] = "10"
            return value
        except WebAdminError:
            value = apply_admin_security_headers(
                RedirectResponse(f"/admin/login?lang={locale}", status_code=303)
            )
            cookies.clear_session(value)
            return value
        if authenticated.actor.role not in {AccountRole.OWNER, AccountRole.ADMIN}:
            return error("forbidden", 403)
        try:
            status = views.status(authenticated.actor, "vault")
        except SQLAlchemyError, OSError:
            status = None
        except WebAdminError as failure:
            if failure.code == "forbidden":
                return error("forbidden", 403)
            status = None
        context = vault_context(
            status,
            locale=locale,
            scope=request.query_params.get("scope", "all"),
            can_acquire=acquisition_enabled and authenticated.actor.role is AccountRole.OWNER,
        )
        value = response(
            render(
                "vault.html",
                request,
                authenticated=True,
                navigation=admin_navigation("vault", authenticated.actor),
                integrity_enabled=integrity_jobs is not None
                and authenticated.actor.role is AccountRole.OWNER,
                **context,
            ),
            200 if isinstance(status, AdminVaultStatus) else 503,
        )
        if value.status_code == 503:
            value.headers["Retry-After"] = "10"
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.post("/jobs/selection")
    async def job_selection(request: Request) -> Response:
        try:
            require_exact_origin(request.scope, origin)
            authenticated = await run_in_threadpool(
                web.authenticate,
                request.cookies.get(cookies.session_name, "").encode(),
                mutation=True,
            )
            actor = authenticated.actor
            if actor.role not in (AccountRole.OWNER, AccountRole.ADMIN):
                return error("forbidden", 403)
            command, csrf = parse_selection(
                request.headers.get("content-type"), await request.body(), actor, source_secret
            )
            await run_in_threadpool(web.validate_csrf, actor, csrf, command.operation_id)
            selection = command.selection
            assert selection is not None
            try:
                result = await run_in_threadpool(commands.job_selection, command)
            except SQLAlchemyError:
                if selection.digest is None:
                    raise
                return job_outcome_unknown(request, command.operation_id)
            if selection.digest is None:
                digest = str(result["digest"])
                targets = result.get("targets")
                return response(
                    render(
                        "job_selection.html",
                        request,
                        authenticated=True,
                        navigation=admin_navigation("jobs", actor),
                        csrf_token=encode_request_integrity_token(csrf),
                        operation_id=command.operation_id,
                        selection=selection,
                        counts=result,
                        targets=[(job_title_key(kind), suffix) for kind, suffix in targets]
                        if isinstance(targets, list)
                        else [],
                        proof=sign_selection(
                            source_secret, actor, command.operation_id, selection, digest
                        ),
                    )
                )
            locale = resolve_locale(
                request.query_params.get("lang"), request.headers.get("accept-language")
            )
            return apply_admin_security_headers(
                RedirectResponse(
                    f"/admin/jobs/operations/{command.operation_id}?lang={locale}",
                    status_code=303,
                )
            )
        except ValueError:
            return response(render("job_selection.html", request, problem="job_bad_selection"), 400)
        except WebAdminError as exc:
            if exc.code == "operation_conflict":
                return response(render("job_selection.html", request, problem="job_outdated"), 409)
            return error("forbidden", 403)
        except SQLAlchemyError:
            return error("database_unavailable", 503, retry_after=3)

    @router.get("/jobs/operations/{operation_id}")
    def job_operation(operation_id: UUID, request: Request) -> Response:
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
            actor = authenticated.actor
            if actor.role not in (AccountRole.OWNER, AccountRole.ADMIN):
                return error("forbidden", 403)
            result = commands.job_operation(actor, operation_id)
        except WebAdminError:
            return error("forbidden", 403)
        except SQLAlchemyError:
            return job_outcome_unknown(request, operation_id)
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        context = jobs_context(AdminPage(result.jobs if result else (), None), locale=locale)
        context.update(
            operation=job_operation_context(result, locale=locale),
            operation_id=operation_id,
            page_title_key="jobs_fix_status",
            can_select=False,
        )
        value = response(
            render(
                "jobs.html",
                request,
                authenticated=True,
                navigation=admin_navigation("jobs", actor),
                **context,
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.get("/{surface}")
    def page(surface: str, request: Request) -> Response:
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
            actor = authenticated.actor
        except OperationalError:
            return error("database_unavailable", 503, retry_after=3)
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value
        locale = resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )
        if surface == "diagnostics":
            query = urlencode(
                {
                    key: request.query_params[key]
                    for key in ("lang", "after")
                    if key in request.query_params
                }
            )
            value = apply_admin_security_headers(
                RedirectResponse("/admin/audit" + (f"?{query}" if query else ""), status_code=303)
            )
            if authenticated.rotated_bearer is not None:
                cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
            return value
        try:
            if surface in {"accounts", "music", "server"}:
                context = section_context(surface, admin_navigation(surface, actor))
                if surface == "music" and name_jobs is not None:
                    can_normalize = actor.role is AccountRole.OWNER
                    try:
                        name_status = name_jobs.latest()
                    except SQLAlchemyError:
                        name_status = {"state": "UNAVAILABLE"}
                        can_normalize = False
                    context.update(
                        name_status=name_status,
                        can_normalize=can_normalize,
                        csrf_token=encode_request_integrity_token(authenticated.csrf),
                        normalize_operation_id=str(uuid4()),
                    )
                template = "section.html"
            elif surface in {"vault", "recovery"}:
                context = status_context(views.status(actor, surface), surface, locale=locale)
                template = "status.html"
            else:
                after = request.query_params.get("after")
                session_filters = AdminSessionFilters()
                audit_search = ""
                hide_completed = surface == "jobs" and request.query_params.get("hide") == "1"
                if hide_completed:
                    page_value = views.page(actor, surface, after=after, hide_completed=True)
                elif surface == "audit":
                    audit_search = request.query_params.get("q", "").strip()
                    if (
                        len(request.query_params.getlist("q")) > 1
                        or len(audit_search) > 64
                        or not all(c.isprintable() for c in audit_search)
                    ):
                        return error("invalid_request", 400)
                    page_value = views.page(actor, surface, after=after, audit_search=audit_search)
                elif surface == "sessions":
                    session_filters = AdminSessionFilters(
                        state=request.query_params.get("state", "all"),
                        expires=request.query_params.get("expires", "all"),
                        current=request.query_params.get("current", "all"),
                        action=request.query_params.get("action", "all"),
                    )
                    page_value = views.page(
                        actor, surface, after=after, session_filters=session_filters
                    )
                else:
                    page_value = views.page(actor, surface, after=after)
                if surface == "jobs":
                    context = jobs_context(
                        page_value,
                        locale=locale,
                        live=after is None and request.query_params.get("live") == "1",
                        hide_completed=hide_completed,
                    )
                    context.update(
                        csrf_token=encode_request_integrity_token(authenticated.csrf),
                        operation_id=uuid4(),
                        show_history=acquisition_enabled and actor.role is AccountRole.OWNER,
                    )
                    template = "jobs.html"
                elif surface == "job-queue":
                    context = job_queue_context(page_value, locale=locale)
                    context["changed"] = request.query_params.get("changed") == "1"
                    if "operation" in request.query_params:
                        operation_id = UUID(request.query_params["operation"])
                        operation = commands.job_operation(actor, operation_id)
                        context.update(
                            operation=job_operation_context(operation, locale=locale),
                            operation_id=operation_id,
                        )
                    template = "job_queue.html"
                else:
                    context = page_context(
                        page_value,
                        surface,
                        locale=locale,
                        session_filters=session_filters,
                        audit_search=audit_search,
                        after=after,
                    )
                    template = "table.html"
        except OperationalError:
            return error("database_unavailable", 503, retry_after=3)
        except ValueError, WebAdminError:
            return error("admin_surface_unavailable", 404)
        value = response(
            render(
                template,
                request,
                authenticated=True,
                navigation=admin_navigation("jobs" if surface == "job-queue" else surface, actor),
                import_history=surface == "imports",
                can_download=surface == "imports"
                and acquisition_enabled
                and actor.role is AccountRole.OWNER,
                discovery_enabled=discovery_enabled,
                **context,
            )
        )
        if authenticated.rotated_bearer is not None:
            cookies.set_session(value, authenticated.rotated_bearer.decode(), max_age=1800)
        return value

    @router.head("/{surface}", include_in_schema=False)
    def page_head(surface: str, request: Request) -> Response:
        del surface
        try:
            web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode(), head=True
            )
        except OperationalError:
            return apply_admin_security_headers(
                Response(status_code=503, headers={"Retry-After": "3"})
            )
        except WebAdminError:
            value = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(value)
            return value
        return apply_admin_security_headers(Response(status_code=200))

    return router

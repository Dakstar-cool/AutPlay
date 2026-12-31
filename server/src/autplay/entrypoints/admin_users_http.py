"""Private Web routes for the bootstrap owner's local account directory."""

from collections.abc import Callable
from typing import Literal, Protocol
from urllib.parse import urlencode
from uuid import UUID, uuid4

from fastapi import APIRouter, Request
from sqlalchemy.exc import DBAPIError
from starlette.concurrency import run_in_threadpool
from starlette.responses import HTMLResponse, RedirectResponse, Response

from autplay.application.admin_commands import AdminCommandService
from autplay.application.admin_deletion import AdminDeletionService
from autplay.domain.admin_commands import AdminCommand
from autplay.domain.admin_users import (
    AccountSort,
    ManagedAccountDetails,
    ManagedAccountPage,
    ManagedDevice,
    ManagedSession,
)
from autplay.domain.auth import AccountRole
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.web_admin import AuthenticatedWebSession, WebActor, WebAdminError
from autplay.entrypoints.admin_web_http import Renderer, WebAdminHttp
from autplay.runtime.web_security import (
    MAX_FORM_BYTES,
    WebCookieProfile,
    WebRequestRejected,
    apply_admin_security_headers,
    canonical_form_request_hash,
    decode_request_integrity_token,
    encode_request_integrity_token,
    parse_urlencoded_form,
    require_exact_origin,
)
from autplay.web.presentation import navigation
from autplay.web.renderer import resolve_locale

type AccountAction = Literal[
    "disable", "suspend", "restore", "logout-all", "delete", "cancel-delete"
]
type UserAction = AccountAction | Literal["revoke", "end-app", "end-browser"]
type SessionKind = Literal["app", "browser"]


class ManagedUsers(Protocol):
    def page(
        self,
        actor: WebActor,
        after: UUID | None = None,
        *,
        before: UUID | None = None,
        identity: str = "",
        role: str = "",
        status: str = "",
        sort: AccountSort | None = None,
        descending: bool = False,
    ) -> ManagedAccountPage: ...

    def details(
        self,
        actor: WebActor,
        target: UUID,
        *,
        device_after: UUID | None = None,
        session_after: UUID | None = None,
    ) -> ManagedAccountDetails: ...

    def device(self, actor: WebActor, account: UUID, device: UUID) -> ManagedDevice: ...

    def session(
        self, actor: WebActor, account: UUID, identifier: UUID, *, browser: bool
    ) -> ManagedSession: ...


def create_admin_users_router(
    *,
    web: WebAdminHttp,
    directory: ManagedUsers,
    commands: AdminCommandService,
    renderer: Renderer,
    origin: str,
    acquisition_enabled: bool = False,
    discovery_enabled: bool = False,
    discovery_automation_enabled: bool = False,
    passkeys_enabled: bool = False,
    quotas_enabled: bool = False,
    deletion: AdminDeletionService | None = None,
) -> APIRouter:
    router = APIRouter(prefix="/admin/users")
    cookies = WebCookieProfile.for_origin(origin)

    def locale(request: Request) -> str:
        return resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )

    def render(request: Request, template: str, *, status: int = 200, **values: object) -> Response:
        language = locale(request)
        alternate = "en" if language == "ru" else "ru"
        return apply_admin_security_headers(
            HTMLResponse(
                renderer.render(
                    template,
                    locale=language,
                    context={
                        "page_title": "Пользователи" if language == "ru" else "Users",
                        "authenticated": status == 200,
                        "development_mode": not cookies.secure,
                        "navigation": navigation(
                            "users",
                            users_enabled=True,
                            acquisition_enabled=acquisition_enabled,
                            discovery_enabled=discovery_enabled,
                            discovery_automation_enabled=discovery_automation_enabled,
                            passkeys_enabled=passkeys_enabled,
                            quotas_enabled=quotas_enabled,
                        ),
                        "language_url": f"{request.url.path}?lang={alternate}",
                        "flash": None,
                        **values,
                    },
                ),
                status_code=status,
            )
        )

    def error(request: Request, exc: Exception) -> Response:
        if isinstance(exc, WebAdminError) and exc.code == "operation_conflict":
            status, key = 409, "user_action_stale"
        elif isinstance(exc, WebAdminError) and exc.code == "confirmation_mismatch":
            status, key = 400, "user_deletion_mismatch"
        elif isinstance(exc, (WebAdminError, WebRequestRejected)):
            status, key = 403, "quota_error_authority"
        elif isinstance(exc, (DBAPIError, ResourceAdmissionError)):
            status, key = 503, "quota_error_unavailable"
        else:
            status, key = 400, "users_error_input"
        return render(request, "user_error.html", status=status, error_key=key)

    def read(request: Request, visit: Callable[[AuthenticatedWebSession], Response]) -> Response:
        bearer = request.cookies.get(cookies.session_name)
        if not bearer:
            return apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
        try:
            auth = web.authenticate_safe_get(bearer.encode())
        except WebAdminError:
            return apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
        except DBAPIError as exc:
            return error(request, exc)
        try:
            if auth.actor.role is not AccountRole.OWNER:
                raise WebAdminError("forbidden")
            result = visit(auth)
        except (ValueError, WebAdminError, ResourceAdmissionError, DBAPIError) as exc:
            result = error(request, exc)
        if auth.rotated_bearer is not None:
            cookies.set_session(result, auth.rotated_bearer.decode(), max_age=1800)
        return result

    @router.get("")
    def users(request: Request) -> Response:
        def listing(auth: AuthenticatedWebSession) -> Response:
            params = _user_list_state(request)
            identity = params.get("q", "")
            role = params.get("role", "")
            status = params.get("status", "")
            sort = AccountSort(params["sort"]) if "sort" in params else None
            direction = params.get("order", "asc")
            accounts = directory.page(
                auth.actor,
                UUID(params["after"]) if "after" in params else None,
                before=UUID(params["before"]) if "before" in params else None,
                identity=identity,
                role=role,
                status=status,
                sort=sort,
                descending=direction == "desc",
            )
            language = locale(request)
            current = {"lang": language, **params}
            filtered = {k: v for k, v in current.items() if k not in {"after", "before"}}
            state = {k: v for k, v in filtered.items() if k in {"lang", "sort", "order"}}
            counts = dict(accounts.status_totals)
            columns = []
            for key, label in (
                (AccountSort.IDENTITY, "users_identity"),
                (AccountSort.ROLE, "role"),
                (AccountSort.STATUS, "status"),
                (AccountSort.CREATED, "created"),
            ):
                active = key is sort
                default_order = "desc" if key is AccountSort.CREATED else "asc"
                next_order = ("desc" if direction == "asc" else "asc") if active else default_order
                columns.append(
                    {
                        "label": label,
                        "selected": active,
                        "href": "/admin/users?"
                        + urlencode(filtered | {"sort": key.value, "order": next_order}),
                    }
                )
            return render(
                request,
                "users.html",
                accounts=accounts,
                identity=identity,
                role=role,
                selected_status=status,
                statuses=_USER_LIST_STATUSES,
                roles=tuple(item.value for item in AccountRole),
                totals=counts,
                total=sum(counts.values()),
                status_urls={
                    key: "/admin/users?" + urlencode(state | {"status": key})
                    for key in _USER_LIST_STATUSES
                },
                sort=sort,
                direction=direction,
                columns=columns,
                account_query=urlencode(current),
                language_url="/admin/users?"
                + urlencode(current | {"lang": "ru" if language == "en" else "en"}),
                clear_search_url="/admin/users?" + urlencode(state),
                first_url=(
                    "/admin/users?" + urlencode(filtered)
                    if "after" in current or "before" in current
                    else None
                ),
                previous_url=(
                    "/admin/users?"
                    + urlencode(filtered | {"before": str(accounts.previous_before)})
                    if accounts.previous_before is not None
                    else None
                ),
                next_url=(
                    "/admin/users?" + urlencode(filtered | {"after": str(accounts.next_after)})
                    if accounts.next_after is not None
                    else None
                ),
            )

        return read(request, listing)

    @router.get("/{user_id}")
    def user(user_id: UUID, request: Request) -> Response:
        return read(request, lambda auth: detail(request, auth.actor, user_id))

    def detail(request: Request, actor: WebActor, user_id: UUID) -> Response:
        device_after = _cursor(request, "device_after")
        session_after = _cursor(request, "session_after")
        state = _user_list_state(request)
        language = locale(request)
        alternate = {"lang": "en" if language == "ru" else "ru", **state}
        if device_after:
            alternate["device_after"] = str(device_after)
        if session_after:
            alternate["session_after"] = str(session_after)
        return render(
            request,
            "user.html",
            account_query=urlencode({"lang": language, **state}),
            language_url=f"{request.url.path}?" + urlencode(alternate),
            deletion_enabled=deletion is not None and deletion.accept_requests,
            can_cancel_deletion=deletion is not None,
            view=directory.details(
                actor, user_id, device_after=device_after, session_after=session_after
            ),
            resource_io_enabled=quotas_enabled,
            device_after=device_after,
            session_after=session_after,
        )

    def confirm(
        request: Request,
        auth: AuthenticatedWebSession,
        user_id: UUID,
        action: UserAction,
        identifier: UUID | None = None,
    ) -> Response:
        view = directory.details(auth.actor, user_id)
        if view.account.role == AccountRole.OWNER.value:
            raise WebAdminError("forbidden")
        if action == "delete":
            if (
                deletion is None
                or not deletion.accept_requests
                or view.deletion
                or view.account.status not in {"ACTIVE", "SUSPENDED", "DISABLED"}
            ):
                raise WebAdminError("forbidden")
        elif action == "cancel-delete":
            if deletion is None or not view.deletion or not view.deletion.can_cancel:
                raise WebAdminError("forbidden")
        elif view.account.status != ("SUSPENDED" if action == "restore" else "ACTIVE"):
            raise WebAdminError("forbidden")
        device = (
            directory.device(auth.actor, user_id, identifier)
            if identifier and action == "revoke"
            else None
        )
        if device and device.revoked:
            raise WebAdminError("forbidden")
        managed_session = (
            directory.session(auth.actor, user_id, identifier, browser=action == "end-browser")
            if identifier and action in {"end-app", "end-browser"}
            else None
        )
        state = _user_list_state(request)
        language = locale(request)
        return render(
            request,
            "user_confirm.html",
            account=view.account,
            view=view,
            account_query=urlencode({"lang": language, **state}),
            language_url=f"{request.url.path}?"
            + urlencode({"lang": "en" if language == "ru" else "ru", **state}),
            managed_session=managed_session,
            device=device,
            action=action,
            action_path=request.url.path,
            csrf_token=encode_request_integrity_token(auth.csrf),
            operation_id=str(uuid4()),
        )

    @router.get("/{user_id}/{action}")
    def confirm_account(user_id: UUID, action: AccountAction, request: Request) -> Response:
        return read(request, lambda auth: confirm(request, auth, user_id, action))

    @router.get("/{user_id}/devices/{device_id}/revoke")
    def confirm_revoke(user_id: UUID, device_id: UUID, request: Request) -> Response:
        return read(request, lambda auth: confirm(request, auth, user_id, "revoke", device_id))

    @router.get("/{user_id}/sessions/{kind}/{session_id}/revoke")
    def confirm_session(
        user_id: UUID, kind: SessionKind, session_id: UUID, request: Request
    ) -> Response:
        return read(
            request,
            lambda auth: confirm(
                request,
                auth,
                user_id,
                "end-browser" if kind == "browser" else "end-app",
                session_id,
            ),
        )

    def execute(
        request: Request,
        form: dict[str, str],
        user_id: UUID,
        action: UserAction,
        identifier: UUID | None,
    ) -> Response:
        auth = web.authenticate(
            request.cookies.get(cookies.session_name, "").encode(), mutation=True
        )
        if auth.actor.role is not AccountRole.OWNER:
            raise WebAdminError("forbidden")
        operation = UUID(form["operation_id"])
        web.validate_csrf(auth.actor, decode_request_integrity_token(form["csrf_token"]), operation)
        version = int(form["account_version"])
        query = urlencode({"lang": locale(request), **_user_list_state(request)})
        command = AdminCommand(
            auth.actor,
            operation,
            identifier or user_id,
            canonical_form_request_hash("POST", request.url.path, form),
            reason_code={"suspend": "ACCESS_SUSPENDED", "restore": "ACCESS_RESTORED"}.get(
                action, "ACCESS_ENDED"
            ),
            managed_user_id=user_id,
            expected_account_version=version,
        )
        if action in {"delete", "cancel-delete"}:
            if deletion is None:
                raise WebAdminError("forbidden")
            deletion.execute(
                command,
                confirm_label=form.get("confirm_label"),
                cancellation=UUID(form["deletion_id"]) if action == "cancel-delete" else None,
            )
        else:
            {
                "disable": commands.disable_managed_account,
                "suspend": commands.suspend_managed_account,
                "restore": commands.restore_managed_account,
                "revoke": commands.revoke_managed_device,
                "end-app": commands.revoke_managed_session,
                "end-browser": commands.revoke_managed_browser_session,
                "logout-all": commands.revoke_managed_sessions,
            }[action](command)
        return apply_admin_security_headers(
            RedirectResponse(f"/admin/users/{user_id}?{query}", status_code=303)
        )

    async def mutate(
        request: Request, user_id: UUID, action: UserAction, identifier: UUID | None = None
    ) -> Response:
        try:
            require_exact_origin(request.scope, origin)
            received = bytearray()
            async for chunk in request.stream():
                if len(received) + len(chunk) > MAX_FORM_BYTES:
                    raise ValueError("form too large")
                received.extend(chunk)
            expected = frozenset({"csrf_token", "operation_id", "account_version"})
            if action == "delete":
                expected |= {"confirm_label"}
            elif action == "cancel-delete":
                expected |= {"deletion_id"}
            form = parse_urlencoded_form(
                request.headers.get("content-type"), bytes(received), allowed_fields=expected
            )
            if set(form) != expected:
                raise ValueError("missing form fields")
            return await run_in_threadpool(execute, request, form, user_id, action, identifier)
        except (ValueError, WebAdminError, ResourceAdmissionError, DBAPIError) as exc:
            return error(request, exc)

    @router.post("/{user_id}/{action}")
    async def change_account(user_id: UUID, action: AccountAction, request: Request) -> Response:
        return await mutate(request, user_id, action)

    @router.post("/{user_id}/devices/{device_id}/revoke")
    async def revoke(user_id: UUID, device_id: UUID, request: Request) -> Response:
        return await mutate(request, user_id, "revoke", device_id)

    @router.post("/{user_id}/sessions/{kind}/{session_id}/revoke")
    async def end_session(
        user_id: UUID, kind: SessionKind, session_id: UUID, request: Request
    ) -> Response:
        return await mutate(
            request, user_id, "end-browser" if kind == "browser" else "end-app", session_id
        )

    return router


def _cursor(request: Request, key: str) -> UUID | None:
    values = request.query_params.getlist(key)
    if not values:
        return None
    if len(values) != 1 or len(values[0]) != 36:
        raise ValueError("invalid cursor")
    uuid = UUID(values[0])
    if str(uuid) != values[0]:
        raise ValueError("invalid cursor")
    return uuid


_USER_LIST_STATUSES = ("ACTIVE", "SUSPENDED", "DISABLED", "DELETION_PENDING")


def _user_list_state(request: Request) -> dict[str, str]:
    """Keep only validated local directory parameters on links back to the list."""
    params = request.query_params
    if any(len(params.getlist(key)) > 1 for key in ("q", "role", "status", "sort", "order")):
        raise ValueError("duplicate account filter")
    state: dict[str, str] = {}
    identity = params.get("q", "")
    if len(identity) > 36 or any(not c.isprintable() for c in identity):
        raise ValueError("invalid search")
    if identity.strip():
        state["q"] = identity.strip()
    if role := params.get("role"):
        state["role"] = AccountRole(role).value
    if status := params.get("status"):
        if status not in _USER_LIST_STATUSES:
            raise ValueError("invalid account status")
        state["status"] = status
    if "sort" in params:
        sort = AccountSort(params["sort"])
        direction = params.get("order", "desc" if sort is AccountSort.CREATED else "asc")
        if direction not in {"asc", "desc"}:
            raise ValueError("invalid sort direction")
        state.update(sort=sort.value, order=direction)
    elif "order" in params:
        raise ValueError("sorting column required")
    if "after" in params and "before" in params:
        raise ValueError("conflicting account cursors")
    for key in ("after", "before"):
        if cursor := _cursor(request, key):
            state[key] = str(cursor)
    return state

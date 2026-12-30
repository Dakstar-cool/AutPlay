"""Two-step owner controls for bounded Vault operations. GET never runs a pass."""

from __future__ import annotations

import hashlib
import hmac
from collections.abc import Callable
from typing import TYPE_CHECKING, cast
from uuid import UUID, uuid4

from fastapi import APIRouter, Request
from sqlalchemy.exc import SQLAlchemyError
from starlette.concurrency import run_in_threadpool
from starlette.responses import HTMLResponse, RedirectResponse, Response

from autplay.application.vault_integrity import VaultAction
from autplay.application.vault_integrity_jobs import ACTIONS, REASONS, VaultIntegrityJobs
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.runtime.web_security import (
    WebCookieProfile,
    apply_admin_security_headers,
    canonical_form_request_hash,
    decode_request_integrity_token,
    encode_request_integrity_token,
    parse_urlencoded_form,
    require_exact_origin,
)
from autplay.web.presentation import NavigationItem
from autplay.web.renderer import resolve_locale

if TYPE_CHECKING:
    from .admin_web_http import WebAdminHttp

_PATH = "/admin/vault/integrity"


def _proof(secret: bytes, actor: WebActor, operation: UUID, action: str, revision: str) -> str:
    fields = (
        "vault-v1",
        actor.server_instance_id,
        actor.web_session_id,
        actor.token_generation,
        actor.user_id,
        operation,
        action,
        revision,
    )
    return hmac.new(secret, "|".join(map(str, fields)).encode(), hashlib.sha256).hexdigest()


def create_integrity_router(
    *,
    web: WebAdminHttp,
    jobs: VaultIntegrityJobs,
    origin: str,
    secret: bytes,
    render: Callable[..., str],
    navigation: Callable[[str, WebActor], tuple[NavigationItem, ...]],
) -> APIRouter:
    router = APIRouter()
    cookies = WebCookieProfile.for_origin(origin)

    def locale(request: Request) -> str:
        return resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )

    def problem(
        request: Request, status: int, reason: str, operation: UUID | None = None
    ) -> Response:
        return apply_admin_security_headers(
            HTMLResponse(
                render(
                    "vault_operation_error.html",
                    request,
                    reason=reason,
                    operation=operation,
                    page_title_key="vault_fix_title",
                ),
                status_code=status,
            )
        )

    @router.get("/vault/integrity")
    @router.head("/vault/integrity", include_in_schema=False)
    def overview(request: Request) -> Response:
        query = request.query_params
        head = request.method == "HEAD"
        try:
            auth = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode(), head=head
            )
        except WebAdminError:
            result = apply_admin_security_headers(RedirectResponse("/admin/login", status_code=303))
            cookies.clear_session(result)
            return result
        except SQLAlchemyError:
            return problem(request, 503, "database")
        try:
            if auth.actor.role is not AccountRole.OWNER:
                raise WebAdminError("forbidden")
            if head:
                return apply_admin_security_headers(Response())
            preview = query.get("preview", "")
            lookup = UUID(query["operation"]) if "operation" in query else None
            if (
                len(query.multi_items()) != len(query)
                or set(query) - {"lang", "preview", "operation"}
                or (
                    "preview" in query
                    and (
                        preview not in (*ACTIONS, "CANCEL")
                        or (preview == "CANCEL") != (lookup is not None)
                    )
                )
            ):
                raise ValueError("invalid operation")
            recent = jobs.recent(auth.actor, operation=lookup)
            selected = recent[0] if recent else None
            plan = None
            revision = ""
            reason = None
            if preview == "CANCEL":
                if selected is None or not selected.active or selected.cancelling:
                    raise WebAdminError("operation_conflict")
                revision = str(selected.job_id)
            elif preview:
                if selected and selected.active:
                    raise WebAdminError("operation_conflict")
                plan = jobs.preview(auth.actor, cast(VaultAction, preview))
                revision = plan.revision
                reason = plan.reason.removeprefix("vault.") if plan.reason else None
                if reason and reason not in REASONS:
                    reason = "interrupted"
            operation = uuid4()
            language = "en" if locale(request) == "ru" else "ru"
            suffix = (f"&operation={lookup}" if lookup else "") + (
                f"&preview={preview}" if preview else ""
            )
            result = apply_admin_security_headers(
                HTMLResponse(
                    render(
                        "vault_integrity.html",
                        request,
                        page_title_key="vault_fix_title",
                        authenticated=True,
                        navigation=navigation("vault", auth.actor),
                        actions=ACTIONS,
                        lookup=lookup,
                        recent=recent,
                        selected=selected,
                        preview=preview,
                        language_url=f"{_PATH}?lang={language}{suffix}",
                        plan=plan,
                        reason=reason,
                        operation_id=operation,
                        revision=revision,
                        csrf_token=encode_request_integrity_token(auth.csrf),
                        proof=_proof(secret, auth.actor, operation, preview, revision),
                    )
                )
            )
        except ValueError:
            result = problem(request, 400, "plan_changed")
        except WebAdminError as failure:
            result = (
                problem(request, 403, "authority_lost")
                if failure.code == "forbidden"
                else problem(request, 409, "plan_changed")
            )
        except SQLAlchemyError:
            result = problem(request, 503, "database")
        if auth.rotated_bearer is not None:
            cookies.set_session(result, auth.rotated_bearer.decode(), max_age=1800)
        return result

    @router.post("/vault/integrity")
    async def submit(request: Request) -> Response:
        operation = None
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(
                    {"csrf_token", "operation_id", "action", "revision", "proof"}
                ),
            )
            operation = UUID(form["operation_id"])
            auth = await run_in_threadpool(
                web.authenticate,
                request.cookies.get(cookies.session_name, "").encode(),
                mutation=True,
            )
            action, revision = form["action"], form["revision"]
            if (
                auth.actor.role is not AccountRole.OWNER
                or action not in (*ACTIONS, "CANCEL")
                or not form["proof"].isascii()
                or not hmac.compare_digest(
                    form["proof"], _proof(secret, auth.actor, operation, action, revision)
                )
            ):
                raise WebAdminError("forbidden")
            await run_in_threadpool(
                web.validate_csrf,
                auth.actor,
                decode_request_integrity_token(form["csrf_token"]),
                operation,
            )
            await run_in_threadpool(
                jobs.request,
                auth.actor,
                operation=operation,
                action=action,
                revision=revision,
                digest=canonical_form_request_hash("POST", _PATH, form),
            )
        except ValueError:
            return problem(request, 403, "authority_lost")
        except WebAdminError as failure:
            if failure.code in (
                "operation_conflict",
                "vault.plan_changed",
                "vault.maintenance_busy",
            ):
                return problem(
                    request,
                    409,
                    "maintenance_busy"
                    if failure.code == "vault.maintenance_busy"
                    else "plan_changed",
                )
            return problem(request, 403, "authority_lost")
        except SQLAlchemyError:
            return problem(request, 503, "database", operation)
        return apply_admin_security_headers(
            RedirectResponse(
                f"{_PATH}?lang={locale(request)}&operation={operation}", status_code=303
            )
        )

    return router

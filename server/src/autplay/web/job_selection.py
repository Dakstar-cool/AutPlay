"""Strict browser form for a bounded, session-bound two-step job command."""

from __future__ import annotations

import hashlib
import hmac
from uuid import UUID

from autplay.domain.admin_commands import AdminCommand, JobSelection
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.runtime.web_security import (
    MAX_FORM_BYTES,
    canonical_form_request_hash,
    decode_request_integrity_token,
    parse_urlencoded_form,
)


def sign_selection(
    secret: bytes, actor: WebActor, operation: UUID, selection: JobSelection, digest: str
) -> str:
    fields = (
        "jobs-v1",
        actor.server_instance_id,
        actor.web_session_id,
        actor.token_generation,
        actor.user_id,
        actor.role.value,
        operation,
        selection.mode,
        *selection.ids,
        digest,
    )
    return hmac.new(secret, "|".join(map(str, fields)).encode(), hashlib.sha256).hexdigest()


def sign_waiting_job(
    secret: bytes, actor: WebActor, operation: UUID, job_id: UUID, version: int
) -> str:
    return sign_selection(
        secret, actor, operation, JobSelection("cancel", (job_id,)), f"waiting-job-v1:{version}"
    )


def parse_selection(
    content_type: str | None, body: bytes, actor: WebActor, secret: bytes
) -> tuple[AdminCommand, bytes]:
    if len(body) > MAX_FORM_BYTES:
        raise ValueError("selection too large")
    keys = {part.split("=", 1)[0] for part in body.decode("ascii").split("&")}
    selected = {key for key in keys if key.startswith("pick_")}
    fields = {"csrf_token", "operation_id", "mode"} | selected
    if "digest" in keys:
        fields.update(("digest", "proof"))
    form = parse_urlencoded_form(content_type, body, allowed_fields=frozenset(fields))
    if any(form[key] != "1" or str(UUID(key[5:])) != key[5:] for key in selected):
        raise ValueError("invalid selection")
    ids = tuple(sorted(UUID(key[5:]) for key in selected))
    operation = UUID(form["operation_id"])
    selection = JobSelection(form["mode"], ids, form.get("digest"))
    if selection.digest is not None and (
        not form["proof"].isascii()
        or not hmac.compare_digest(
            form["proof"], sign_selection(secret, actor, operation, selection, selection.digest)
        )
    ):
        raise WebAdminError("forbidden")
    request_hash = canonical_form_request_hash("POST", "/admin/jobs/selection", form)
    return AdminCommand(
        actor, operation, operation, request_hash, "admin_job_selection", selection=selection
    ), decode_request_integrity_token(form["csrf_token"])

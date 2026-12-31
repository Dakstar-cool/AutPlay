"""Address migration exercises real browser authority, not network or DNS settings."""

import io
import json
from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.adapters.postgresql.web_passkeys import SqlAlchemyWebPasskeyUnitOfWorkFactory
from autplay.adapters.webauthn import DuoWebPasskeyVerifier
from autplay.application.web_admin import WebAdminService
from autplay.application.web_passkeys import WebPasskeyService, access_overview, key_state
from autplay.domain.web_admin import WebAdminError
from autplay.entrypoints.admin import run_web_passkey_recovery
from sqlalchemy import text
from sqlalchemy.orm import sessionmaker
from test_webauthn import ORIGIN, _vector

from .test_web_passkey_http import _client
from .test_web_passkeys import (
    NONCE,
    PREAUTH,
    SECRET,
    Harness,
    _assertion,
    _decode,
    _finish,
    _register,
    web_harness,
)
from .test_web_passkeys import harness as harness

NEW = "https://new.example.test"


def test_rehearsal_is_not_a_second_login_host_or_a_credential_transfer(harness: Harness) -> None:
    actor = harness.bootstrap.actor
    _, key, handle = _register(harness)
    original = _finish(harness, *_assertion(harness, key, handle))
    pending = harness.web.issue_invitation(actor.user_id)
    challenge = harness.web.begin_login()
    new = web_harness(harness.engine, actor.user_id, NEW)
    for old in (harness.bootstrap, original):
        with pytest.raises(WebAdminError, match="authentication_required"):
            new.web.authenticate(old.bearer, mutation=True)
        with pytest.raises(WebAdminError, match="authentication_required"):
            new.web.authenticate_safe_get(old.bearer)
    with pytest.raises(WebAdminError, match="browser_invitation_unavailable"):
        new.web.login(new.web.begin_login(), pending.bearer, b"a" * 32)
    new_invite = new.web.issue_invitation(actor.user_id)
    with pytest.raises(WebAdminError, match="browser_invitation_unavailable"):
        new.web.login(challenge, new_invite.bearer, b"b" * 32)
    # A refused transfer must not destroy the valid recovery path at either host.
    assert harness.web.login(challenge, pending.bearer, b"c" * 32).actor.user_id == actor.user_id
    assert (
        new.web.login(new.web.begin_login(), new_invite.bearer, b"d" * 32).actor.user_id
        == actor.user_id
    )
    (row,) = new.passkeys.list_passkeys(new.bootstrap.actor)
    assert key_state(row, NEW) == "other" and not row.current
    assert key_state(row, ORIGIN) == "verified"
    registration = new.passkeys.begin_registration(new.bootstrap.actor, uuid4())
    options = json.loads(registration.options_json)
    assert not options.get("excludeCredentials")
    assert _decode(options["user"]["id"]) != handle
    # Even a synthetic assertion signed by the fixture key for the new domain
    # cannot rebind the server record after its RP was established.
    login = new.passkeys.begin_login(PREAUTH, NONCE)
    payload = _vector(
        key,
        registration=False,
        origin=NEW,
        rp_id="new.example.test",
        challenge=_decode(json.loads(login.options_json)["challenge"]),
        handle=handle,
        counter=3,
    )
    with pytest.raises(WebAdminError, match="passkey_invalid"):
        _finish(new, login, payload)
    assert harness.web.authenticate(original.bearer, mutation=False)
    assert key_state(new.passkeys.list_local(actor.user_id)[0], NEW) == "other"


def test_legacy_registration_is_only_bound_after_a_successful_login(harness: Harness) -> None:
    actor = harness.bootstrap.actor
    _, key, handle = _register(harness)
    with harness.engine.begin() as conn:
        conn.execute(text("UPDATE account.web_passkey SET rp_id_sha256=NULL, last_used_at=now()"))
    (row,) = harness.passkeys.list_local(actor.user_id)
    assert key_state(row, ORIGIN) == "unknown"
    preview = access_overview((row,), ORIGIN, NEW)
    assert (preview.active, preview.verified, preview.unknown, preview.slots_needed) == (0, 0, 1, 2)
    login, invalid = _assertion(harness, key, b"wrong-account-handle" * 2)
    with pytest.raises(WebAdminError, match="passkey_invalid"):
        _finish(harness, login, invalid)
    assert key_state(harness.passkeys.list_local(actor.user_id)[0], ORIGIN) == "unknown"
    logged = _finish(harness, *_assertion(harness, key, handle))
    (row,) = harness.passkeys.list_passkeys(logged.actor)
    assert row.current and row.active_sessions == 1
    assert key_state(row, ORIGIN) == "verified"
    assert key_state(row, NEW) == "other"
    assert key_state(row, ORIGIN + ":8443") == "pending"
    assert access_overview((row,), ORIGIN, ORIGIN + ":8443").slots_needed == 1
    rotated = harness.web.authenticate_safe_get(
        logged.bearer, now=datetime.now(UTC) + timedelta(minutes=16)
    )
    assert rotated.rotated_bearer
    other_port = web_harness(harness.engine, actor.user_id, ORIGIN + ":8443")
    with pytest.raises(WebAdminError, match="authentication_required"):
        other_port.web.authenticate_safe_get(rotated.rotated_bearer)
    assert harness.web.authenticate_safe_get(rotated.rotated_bearer).actor == rotated.actor


def test_access_preview_is_private_and_never_issues_session_or_invitation(harness: Harness) -> None:
    actor = harness.bootstrap.actor
    _register(harness)
    harness.passkeys = WebPasskeyService(
        SqlAlchemyWebPasskeyUnitOfWorkFactory(sessionmaker(harness.engine, expire_on_commit=False)),
        DuoWebPasskeyVerifier(ORIGIN),
        SECRET,
        next_origin=NEW,
    )
    client = _client(harness)
    anonymous = client.get("/admin/login")
    assert NEW not in anonymous.text
    client.cookies.set("__Host-autplay_admin", harness.bootstrap.bearer.decode())
    for locale in ("en", "ru"):
        page = client.get("/admin/passkeys?lang=" + locale)
        assert page.status_code == 200 and page.headers["cache-control"] == "no-store"
        assert NEW in page.text and f'href="{NEW}' not in page.text
        assert 'data-verified-count="0"' in page.text and 'data-active-count="1"' in page.text
    response = client.post("/admin/passkeys/options", headers={"Origin": NEW}, data={})
    assert response.status_code == 403
    for target, expected in [(actor.user_id, 0), (uuid4(), 4)]:
        stdout, stderr = io.StringIO(), io.StringIO()
        assert (
            run_web_passkey_recovery(
                harness.passkeys,
                ["web-passkey-check", "--user-id", str(target)],
                stdout=stdout,
                stderr=stderr,
            )
            == expected
        )
        assert NEW not in stdout.getvalue() and ORIGIN not in stdout.getvalue()
        if expected == 0:
            assert json.loads(stdout.getvalue()) == {
                "free_slots": 7,
                "active": 1,
                "verified": 0,
                "other": 0,
                "unknown": 0,
                "next_registered": 0,
                "slots_needed": 2,
                "changes_rp": True,
                "active_sessions": 1,
                "free_sessions": 7,
            }
        else:
            assert stdout.getvalue() == ""
    with harness.engine.connect() as conn:
        for table in ("web_session", "web_session_invitation"):
            assert conn.scalar(text(f"SELECT count(*) FROM account.{table}")) == 1


def test_cross_domain_records_still_obey_the_global_limit(harness: Harness) -> None:
    _register(harness)
    with harness.engine.begin() as conn:
        for i in range(7):
            conn.execute(
                text("""
                INSERT INTO account.web_passkey (
                    passkey_id, server_instance_id, user_id, user_handle, credential_id,
                    public_key, sign_count, backup_eligible, backed_up, label, created_at)
                SELECT :id, server_instance_id, user_id, user_handle, :cred, public_key, 0,
                       false, false, 'Legacy', now()
                FROM account.web_passkey LIMIT 1
                """),
                {"id": uuid4(), "cred": i.to_bytes(32, "big")},
            )
    new = web_harness(harness.engine, harness.bootstrap.actor.user_id, NEW)
    summary, _ = new.passkeys.check_local(new.bootstrap.actor.user_id)
    assert summary.free_slots == 0 and summary.slots_needed == 2 and summary.other == 1
    with pytest.raises(WebAdminError, match="passkey_limit"):
        new.passkeys.begin_registration(new.bootstrap.actor, uuid4())
    client = _client(new, NEW)
    client.cookies.set("__Host-autplay_admin", new.bootstrap.bearer.decode())
    page = client.get("/admin/passkeys?lang=en")
    assert "All eight slots" in page.text and 'data-passkey="register"' not in page.text


def test_full_legacy_browser_quota_can_be_cleared_without_an_active_cookie(
    harness: Harness,
) -> None:
    actor = harness.bootstrap.actor
    user = actor.user_id
    legacy = WebAdminService(
        SqlAlchemyWebAdminUnitOfWorkFactory(sessionmaker(harness.engine, expire_on_commit=False)),
        SECRET,
    )
    harness.web.logout_current(actor, uuid4(), b"a" * 32)
    for _ in range(8):
        token = legacy.issue_invitation(user)
        old = legacy.login(legacy.begin_login(), token.bearer, b"b" * 32)
    with pytest.raises(WebAdminError, match="authentication_required"):
        harness.web.authenticate_safe_get(old.bearer)
    assert harness.passkeys.check_local(user)[1] == 8
    # The initial invitation and eight legacy sessions leave one issuance this hour.
    # An operator can explicitly clear the orphan sessions before using that slot.
    op = uuid4()
    assert harness.web.secure_browser_access_local(user, op) == (8, 0)
    invitation = harness.web.issue_invitation(user)
    fresh = harness.web.login(harness.web.begin_login(), invitation.bearer, b"c" * 32)
    assert harness.web.secure_browser_access_local(user, op) == (8, 0)
    assert harness.web.authenticate_safe_get(fresh.bearer).actor == fresh.actor
    assert harness.passkeys.check_local(user)[1] == 1

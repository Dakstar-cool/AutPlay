"""Verify the approved OWNER boundary through real Web sessions and PostgreSQL."""

from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.admin_commands import SqlAlchemyAdminCommandRepository
from autplay.adapters.postgresql.admin_users import SqlAlchemyAdminUsers
from autplay.adapters.postgresql.models import (
    AuditEventRow,
    DeviceRow,
    TrustedDeviceKeyRow,
    UserAccountRow,
    UserSessionRow,
)
from autplay.adapters.postgresql.models.playlist import PlaylistRow
from autplay.adapters.postgresql.models.public_id import PublicIdRegistrationRow
from autplay.adapters.postgresql.models.social import FriendshipRow, PresenceSettingsRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow
from autplay.application.admin_commands import AdminCommandService
from autplay.domain.web_admin import WebAdminError
from autplay.entrypoints.admin_users_http import create_admin_users_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy import func, select
from starlette.testclient import TestClient

from .test_resource_admission_runtime import present
from .test_resource_policy import PolicyHarness
from .test_resource_policy import policy as policy
from .test_resource_policy_web import ORIGIN, Forms


def test_owner_can_manage_uninvited_account_without_touching_other_accounts(
    policy: PolicyHarness,
) -> None:
    target, other, admin = (policy.account(linked=False) for _ in range(3))
    devices = [uuid4(), uuid4(), uuid4()]
    credentials = [uuid4(), uuid4(), uuid4()]
    thumbprints = (b"a" * 32, b"b" * 32, b"c" * 32)
    now = datetime.now(UTC)
    with policy.sessions.begin() as session:
        present(session.get(UserAccountRow, admin)).role = "ADMIN"
        session.add(PublicIdRegistrationRow(user_id=target, public_id="nightwave"))
        for owner, device_id, session_id, thumbprint in zip(
            (target, target, other), devices, credentials, thumbprints, strict=True
        ):
            session.add(
                DeviceRow(
                    device_id=device_id,
                    user_id=owner,
                    device_name="test-device",
                    platform="ANDROID",
                    app_version="1",
                    public_key_thumbprint_sha256=thumbprint,
                )
            )
            session.flush()
            session.add(
                TrustedDeviceKeyRow(
                    user_id=owner,
                    device_key_thumbprint_sha256=thumbprint,
                    device_public_key_spki=b"fixture public key",
                    approved_request_id=uuid4(),
                    key_reference=uuid4(),
                    revision=1,
                )
            )
            session.add(
                UserSessionRow(
                    session_id=session_id,
                    user_id=owner,
                    device_id=device_id,
                    refresh_token_hash=session_id.bytes * 2,
                    issued_at=now,
                    expires_at=now + timedelta(days=1),
                    last_rotated_at=now,
                    session_mode="LEGACY",
                )
            )
    owner_token = policy.web.login(
        policy.web.begin_login(),
        policy.web.issue_invitation(policy.actor.user_id).bearer,
        b"a" * 32,
    )
    admin_token = policy.web.login(
        policy.web.begin_login(), policy.web.issue_invitation(admin).bearer, b"b" * 32
    )
    app = FastAPI()
    app.include_router(
        create_admin_users_router(
            web=policy.web,
            directory=SqlAlchemyAdminUsers(policy.sessions),
            commands=AdminCommandService(SqlAlchemyAdminCommandRepository(policy.sessions)),
            renderer=AdminTemplateRenderer(),
            origin=ORIGIN,
        )
    )
    with TestClient(app, base_url=ORIGIN) as client:
        client.cookies.set("__Host-autplay_admin", admin_token.bearer.decode())
        assert client.get("/admin/users").status_code == 403
        assert client.get(f"/admin/users/{target}").status_code == 403
        client.cookies.set("__Host-autplay_admin", owner_token.bearer.decode())
        listing = client.get("/admin/users")
        assert listing.status_code == 200 and "@nightwave" in listing.text
        assert listing.headers["cache-control"] == "no-store"
        for identity in ("@Nightwave", str(target)):
            found = client.get("/admin/users", params={"q": identity})
            assert found.status_code == 200 and "@nightwave" in found.text
            assert f"/admin/users/{other}" not in found.text
        detail = client.get(f"/admin/users/{target}")
        assert detail.status_code == 200 and "2 / 5" in detail.text and "test-device" in detail.text
        assert other.hex not in detail.text
        assert client.get(f"/admin/users/{policy.actor.user_id}/disable").status_code == 403
        wrong_device = f"/admin/users/{target}/devices/{devices[2]}/revoke"
        assert client.get(wrong_device).status_code == 403
        revoke = f"/admin/users/{target}/devices/{devices[0]}/revoke?lang=en"
        fields = Forms(client.get(revoke).text).forms[revoke]
        assert client.post(revoke, data=fields).status_code == 403
        assert client.post(wrong_device, data=fields, headers={"Origin": ORIGIN}).status_code == 403
        for _ in range(2):
            assert (
                client.post(
                    revoke, data=fields, headers={"Origin": ORIGIN}, follow_redirects=False
                ).status_code
                == 303
            )
        with policy.sessions() as session:
            assert present(session.get(DeviceRow, devices[0])).revoked_at is not None
            assert present(session.get(UserSessionRow, credentials[0])).revoked_at is not None
            assert present(session.get(UserSessionRow, credentials[1])).revoked_at is None
            trust = present(session.get(TrustedDeviceKeyRow, (target, thumbprints[0])))
            assert trust.removed_at is not None and trust.revision == 2
            assert (
                present(session.get(TrustedDeviceKeyRow, (target, thumbprints[1]))).removed_at
                is None
            )
        disable = f"/admin/users/{target}/disable?lang=en"
        fields = Forms(client.get(disable).text).forms[disable]
        assert (
            client.post(
                disable, data=fields, headers={"Origin": ORIGIN}, follow_redirects=False
            ).status_code
            == 303
        )
        assert client.get(f"/admin/users/{target}").status_code == 200
        admin_detail = client.get(f"/admin/users/{admin}?lang=en")
        assert admin_detail.status_code == 200 and "Browser" in admin_detail.text
        disable_admin = f"/admin/users/{admin}/disable?lang=en"
        fields = Forms(client.get(disable_admin).text).forms[disable_admin]
        assert (
            client.post(
                disable_admin, data=fields, headers={"Origin": ORIGIN}, follow_redirects=False
            ).status_code
            == 303
        )
    with policy.sessions() as session:
        assert present(session.get(UserAccountRow, target)).status == "DISABLED"
        assert present(session.get(UserAccountRow, other)).status == "ACTIVE"
        assert present(session.get(UserSessionRow, credentials[1])).revoked_at is not None
        assert present(session.get(UserSessionRow, credentials[2])).revoked_at is None
        assert (
            present(session.get(WebSessionRow, admin_token.actor.web_session_id)).revoked_at
            is not None
        )
        assert (
            present(session.get(WebSessionRow, owner_token.actor.web_session_id)).revoked_at is None
        )
        count = session.scalar(
            select(func.count())
            .select_from(AuditEventRow)
            .where(
                AuditEventRow.action.in_(
                    ("web.managed_account_disabled", "web.managed_device_revoked")
                )
            )
        )
        assert count == 3


def test_suspension_ends_access_and_restores_without_retiring_user_data(
    policy: PolicyHarness,
) -> None:
    target, friend = (policy.account(linked=False) for _ in range(2))
    playlist_id, device_id, session_id = uuid4(), uuid4(), uuid4()
    friendship = tuple(sorted((target, friend)))
    now = datetime.now(UTC)
    with policy.sessions.begin() as session:
        present(session.get(UserAccountRow, target)).role = "ADMIN"
        session.add_all(
            [
                PlaylistRow(
                    playlist_id=playlist_id, owner_user_id=target, name="Preserved playlist"
                ),
                FriendshipRow(lower_user_id=friendship[0], higher_user_id=friendship[1]),
                PresenceSettingsRow(user_id=target, friend_presence_visibility_enabled=True),
                PublicIdRegistrationRow(user_id=target, public_id="suspended_test"),
                DeviceRow(
                    device_id=device_id,
                    user_id=target,
                    device_name="Phone",
                    platform="ANDROID",
                    app_version="1",
                ),
            ]
        )
        session.flush()
        session.add(
            UserSessionRow(
                session_id=session_id,
                user_id=target,
                device_id=device_id,
                refresh_token_hash=session_id.bytes * 2,
                issued_at=now,
                expires_at=now + timedelta(hours=1),
                last_rotated_at=now,
                session_mode="LEGACY",
            )
        )

    login = policy.web.login
    issue = policy.web.issue_invitation
    owner = login(policy.web.begin_login(), issue(policy.actor.user_id).bearer, b"o" * 32)
    original = login(policy.web.begin_login(), issue(target).bearer, b"t" * 32)
    app = FastAPI()
    app.include_router(
        create_admin_users_router(
            web=policy.web,
            directory=SqlAlchemyAdminUsers(policy.sessions),
            commands=AdminCommandService(SqlAlchemyAdminCommandRepository(policy.sessions)),
            renderer=AdminTemplateRenderer(),
            origin=ORIGIN,
        )
    )
    suspend = f"/admin/users/{target}/suspend?lang=en"
    restore = f"/admin/users/{target}/restore?lang=en"
    with TestClient(app, base_url=ORIGIN, follow_redirects=False) as client:
        client.cookies.set("__Host-autplay_admin", original.bearer.decode())
        assert client.get(suspend).status_code == 403
        client.cookies.set("__Host-autplay_admin", owner.bearer.decode())
        assert client.get(f"/admin/users/{owner.actor.user_id}/suspend").status_code == 403
        assert client.get(restore).status_code == 403
        fields = Forms(client.get(suspend).text).forms[suspend]
        assert client.post(suspend, data=fields).status_code == 403
        assert client.post(suspend, data=fields, headers={"Origin": ORIGIN}).status_code == 303
        with pytest.raises(WebAdminError):
            policy.web.authenticate_safe_get(original.bearer)
        with pytest.raises(ValueError, match="forbidden"):
            issue(target)
        unused_restore = Forms(client.get(restore).text).forms[restore]
        restore_fields = Forms(client.get(restore).text).forms[restore]
        assert (
            client.post(restore, data=restore_fields, headers={"Origin": ORIGIN}).status_code == 303
        )
        assert client.post(suspend, data=fields, headers={"Origin": ORIGIN}).status_code == 303
        with pytest.raises(WebAdminError):
            policy.web.authenticate_safe_get(original.bearer)
        renewed = login(policy.web.begin_login(), issue(target).bearer, b"t" * 32)
        assert policy.web.authenticate_safe_get(renewed.bearer).actor.user_id == target
        another_suspend = Forms(client.get(suspend).text).forms[suspend]
        assert (
            client.post(suspend, data=another_suspend, headers={"Origin": ORIGIN}).status_code
            == 303
        )
        assert (
            client.post(restore, data=unused_restore, headers={"Origin": ORIGIN}).status_code == 409
        )
        final_restore = Forms(client.get(restore).text).forms[restore]
        assert (
            client.post(restore, data=final_restore, headers={"Origin": ORIGIN}).status_code == 303
        )

    with policy.sessions() as session:
        assert present(session.get(UserAccountRow, target)).status == "ACTIVE"
        assert present(session.get(PlaylistRow, playlist_id)).name == "Preserved playlist"
        assert session.get(FriendshipRow, friendship) is not None
        assert present(session.get(PresenceSettingsRow, target)).friend_presence_visibility_enabled
        assert present(session.get(PublicIdRegistrationRow, target)).public_id == "suspended_test"
        assert present(session.get(DeviceRow, device_id)).revoked_at is None
        assert present(session.get(UserSessionRow, session_id)).revoked_at is not None
        assert set(
            session.scalars(
                select(AuditEventRow.action).where(
                    AuditEventRow.target_id == target,
                    AuditEventRow.action.in_(
                        ("web.managed_account_suspended", "web.managed_account_restored")
                    ),
                )
            )
        ) == {"web.managed_account_suspended", "web.managed_account_restored"}


def test_account_header_sort_spans_pages_and_retains_search(
    policy: PolicyHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr("autplay.adapters.postgresql.admin_users._PAGE_SIZE", 2)
    newest, middle, oldest = (policy.account(linked=False) for _ in range(3))
    now = datetime.now(UTC)
    with policy.sessions.begin() as session:
        for index, (account, login) in enumerate(
            ((newest, "zulu"), (middle, "alpha"), (oldest, "beta"), (policy.actor.user_id, "omega"))
        ):
            row = present(session.get(UserAccountRow, account))
            row.created_at = now - timedelta(days=index)
            session.add(PublicIdRegistrationRow(user_id=account, public_id=login))
    token = policy.web.login(
        policy.web.begin_login(),
        policy.web.issue_invitation(policy.actor.user_id).bearer,
        b"a" * 32,
    )
    app = FastAPI()
    app.include_router(
        create_admin_users_router(
            web=policy.web,
            directory=SqlAlchemyAdminUsers(policy.sessions),
            commands=AdminCommandService(SqlAlchemyAdminCommandRepository(policy.sessions)),
            renderer=AdminTemplateRenderer(),
            origin=ORIGIN,
        )
    )
    with TestClient(app, base_url=ORIGIN) as client:
        client.cookies.set("__Host-autplay_admin", token.bearer.decode())
        first = client.get("/admin/users?lang=en&sort=identity&order=asc")
        assert first.status_code == 200 and 'aria-sort="ascending"' in first.text
        assert first.text.index("@alpha") < first.text.index("@beta")
        assert "@zulu" not in first.text
        assert f"sort=identity&amp;order=asc&amp;after={oldest}" in first.text
        second = client.get(f"/admin/users?lang=en&sort=identity&order=asc&after={oldest}")
        assert second.status_code == 200 and "@zulu" in second.text and "@beta" not in second.text
        for column in ("role", "status", "created"):
            for order, aria in (("asc", "ascending"), ("desc", "descending")):
                filtered = client.get(
                    "/admin/users", params={"q": "@zulu", "sort": column, "order": order}
                )
                assert filtered.status_code == 200 and f'aria-sort="{aria}"' in filtered.text
                assert "@zulu" in filtered.text and "@beta" not in filtered.text
                assert "q=%40zulu" in filtered.text
        latest = client.get("/admin/users?sort=created&order=desc")
        assert latest.text.index("@zulu") < latest.text.index("@alpha")

        # A filter change restarts paging. The previous page, account links and
        # language switch must keep all selected filters on subsequent pages.
        criteria = "role=USER&status=ACTIVE&sort=identity&order=asc"
        suffix = criteria.replace("&", "&amp;")
        query = f"/admin/users?lang=ru&{criteria}"
        result = client.get(query)
        assert result.status_code == 200 and "@omega" not in result.text
        assert f'{suffix}&amp;after={oldest}" rel="next"' in result.text
        result = client.get(f"{query}&after={oldest}")
        assert "@zulu" in result.text and "@alpha" not in result.text
        assert f'{suffix}&amp;before={newest}" rel="prev"' in result.text
        assert f'/admin/users?lang=en&amp;{suffix}&amp;after={oldest}"' in result.text
        assert f'/admin/users/{newest}?lang=ru&amp;{suffix}&amp;after={oldest}"' in result.text
        assert '/admin/users?lang=ru&amp;sort=identity&amp;order=asc"' in result.text
        assert "role=USER&amp;status=ACTIVE&amp;sort=created&amp;order=desc" in result.text
        previous = client.get(f"{query}&before={newest}")
        assert previous.text.index("@alpha") < previous.text.index("@beta")
        assert "@zulu" not in previous.text and 'rel="prev"' not in previous.text

        matches = client.get("/admin/users?q=%40A&role=USER&status=ACTIVE")
        assert "@alpha" in matches.text and "@beta" in matches.text
        assert "@omega" not in matches.text and "@zulu" not in matches.text
        for invalid in (
            "role=ROOT",
            "role=ADMIN&role=USER",
            "status=DELETED",
            "status=ACTIVE&status=ACTIVE",
            "q=abc&q=def",
            "before=bad",
            f"before={middle}&after={oldest}",
        ):
            assert client.get(f"/admin/users?{invalid}").status_code == 400


def test_directory_counts_ignore_cursors_and_search_treats_wildcards_literally(
    policy: PolicyHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr("autplay.adapters.postgresql.admin_users._PAGE_SIZE", 1)
    with policy.sessions.begin() as session:
        for login, status in (
            ("night_one", "ACTIVE"),
            ("night_two", "ACTIVE"),
            ("nightowl", "SUSPENDED"),
            ("other", "DISABLED"),
        ):
            account = UserAccountRow(
                user_id=uuid4(), role="USER", status=status, display_name="Test"
            )
            session.add(account)
            session.flush()
            session.add(PublicIdRegistrationRow(user_id=account.user_id, public_id=login))
    directory = SqlAlchemyAdminUsers(policy.sessions)
    page = directory.page(policy.actor, identity="@IGHt_", role="USER")
    assert dict(page.status_totals) == {
        "ACTIVE": 3,
        "SUSPENDED": 1,
        "DISABLED": 1,
    }
    assert page.matched == 2 and len(page.accounts) == 1 and page.next_after
    older = directory.page(policy.actor, page.next_after, identity="_")
    assert older.matched == 2 and len(older.accounts) == 1 and older.next_after is None
    assert older.accounts != page.accounts
    assert directory.page(policy.actor, identity="%").matched == 0
    assert directory.page(policy.actor, identity="@").matched == 0
    assert directory.page(policy.actor, identity="night", status="SUSPENDED").matched == 1
    assert directory.page(policy.actor, role="ADMIN").matched == 0

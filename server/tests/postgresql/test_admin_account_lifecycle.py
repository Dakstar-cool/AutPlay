"""End-to-end owner decisions on isolated accounts with real independent evidence."""

from collections.abc import Iterator
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.deletion_ledger import FilesystemDeletionLedger
from autplay.adapters.postgresql.admin_commands import SqlAlchemyAdminCommandRepository
from autplay.adapters.postgresql.admin_users import SqlAlchemyAdminUsers
from autplay.adapters.postgresql.models import (
    AuditEventRow,
    DeviceRow,
    UserAccountRow,
    UserSessionRow,
)
from autplay.adapters.postgresql.models.account_deletion import AccountDeletionRequestRow
from autplay.adapters.postgresql.models.public_id import PublicIdRegistrationRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow
from autplay.adapters.postgresql.retained_deletion_reservations import (
    configure_retained_deletion_reservations,
)
from autplay.application.admin_commands import AdminCommandService
from autplay.application.admin_deletion import AdminDeletionService
from autplay.application.privacy_deletion import PrivacyDeletionService
from autplay.domain.privacy_deletion import DeletionEvidenceError
from autplay.entrypoints.admin_users_http import create_admin_users_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy import select
from starlette.testclient import TestClient

from .test_resource_admission_runtime import present
from .test_resource_policy import PolicyHarness
from .test_resource_policy import policy as policy
from .test_resource_policy_web import ORIGIN, Forms

_HEADERS = {"Origin": ORIGIN}


@pytest.fixture
def admin(
    policy: PolicyHarness, tmp_path: Path
) -> Iterator[tuple[TestClient, FilesystemDeletionLedger]]:
    ledger = FilesystemDeletionLedger(tmp_path / "privacy.sqlite3", b"v" * 32, "fixture-v1")
    ledger.initialize(coverage_started_at=datetime.now(UTC) - timedelta(days=60))
    configure_retained_deletion_reservations(
        policy.sessions, ledger=ledger, evidence_ready=lambda: True
    )
    app = FastAPI()
    app.include_router(
        create_admin_users_router(
            web=policy.web,
            directory=SqlAlchemyAdminUsers(policy.sessions),
            commands=AdminCommandService(SqlAlchemyAdminCommandRepository(policy.sessions)),
            deletion=AdminDeletionService(policy.sessions, ledger),
            renderer=AdminTemplateRenderer(),
            origin=ORIGIN,
            quotas_enabled=True,
        )
    )
    token = policy.web.login(
        policy.web.begin_login(),
        policy.web.issue_invitation(policy.actor.user_id).bearer,
        b"x" * 32,
    )
    with TestClient(app, base_url=ORIGIN, follow_redirects=False) as client:
        client.cookies.set("__Host-autplay_admin", token.bearer.decode())
        yield client, ledger


def _form(client: TestClient, path: str) -> dict[str, str]:
    response = client.get(path)
    assert response.status_code == 200
    return Forms(response.text).forms[path]


def _device(policy: PolicyHarness, target: UUID) -> tuple[UUID, UUID]:
    device, identifier = uuid4(), uuid4()
    now = datetime.now(UTC)
    with policy.sessions.begin() as s:
        s.add(
            DeviceRow(
                device_id=device,
                user_id=target,
                device_name="Test phone",
                platform="ANDROID",
                app_version="1.1.12",
            )
        )
        s.flush()
        s.add(
            UserSessionRow(
                session_id=identifier,
                user_id=target,
                device_id=device,
                refresh_token_hash=identifier.bytes * 2,
                issued_at=now,
                expires_at=now + timedelta(days=1),
                last_rotated_at=now,
                session_mode="LEGACY",
            )
        )
    return device, identifier


def test_owner_deletion_is_confirmed_bounded_replayable_and_reversible(
    policy: PolicyHarness,
    admin: tuple[TestClient, FilesystemDeletionLedger],
) -> None:
    client, ledger = admin
    target, other = policy.account(linked=True), policy.account(linked=False)
    device, identifier = _device(policy, target)
    with policy.sessions.begin() as s:
        s.add(PublicIdRegistrationRow(user_id=target, public_id="nightwave"))
    path = f"/admin/users/{target}"
    assert f"/admin/quotas/accounts/{target}" in client.get(path).text
    assert f"/admin/quotas/accounts/{other}" not in client.get(f"/admin/users/{other}").text
    assert client.get(f"/admin/users/{policy.actor.user_id}/delete").status_code == 403
    delete = path + "/delete?lang=en"
    cancel = path + "/cancel-delete?lang=en"
    fields = _form(client, delete)
    assert client.post(delete, data=fields, headers=_HEADERS).status_code == 400
    fields["confirm_label"] = "@nightwave"
    assert client.post(delete, data=fields).status_code == 403
    assert (
        client.post(f"/admin/users/{other}/delete", data=fields, headers=_HEADERS).status_code
        == 400
    )
    assert not ledger.request_read()
    for _ in range(2):
        assert client.post(delete, data=fields, headers=_HEADERS).status_code == 303
    assert len(ledger.request_read()) == 1
    pending = SqlAlchemyAdminUsers(policy.sessions).page(policy.actor, status="DELETION_PENDING")
    assert pending.matched == 1 and pending.accounts[0].user_id == target
    assert dict(pending.status_totals)["DELETION_PENDING"] == 1
    request = UUID(fields["operation_id"])
    with policy.sessions() as s:
        row = present(s.get(AccountDeletionRequestRow, request))
        assert row.contract_version == "admin-v1" and row.admin_previous_status == "ACTIVE"
        assert row.cancel_before - row.requested_at == timedelta(hours=720)
        assert row.actor_device_id is None and row.code_verifier_sha256 is None
        assert present(s.get(UserAccountRow, target)).status == "DELETION_PENDING"
        assert present(s.get(DeviceRow, device)).revoked_at is not None
        assert present(s.get(UserSessionRow, identifier)).revoked_at is not None
        assert present(s.get(UserAccountRow, other)).status == "ACTIVE"
    purge = PrivacyDeletionService(policy.sessions, ledger)
    assert purge.run_due() == 0
    assert purge.restore_guard() == 0
    assert client.get(delete).status_code == 403
    cancel_fields = _form(client, cancel)
    assert (
        client.post(
            cancel, data=cancel_fields | {"deletion_id": str(uuid4())}, headers=_HEADERS
        ).status_code
        == 409
    )
    for _ in range(2):
        assert client.post(cancel, data=cancel_fields, headers=_HEADERS).status_code == 303
    assert client.get(cancel).status_code == 403
    assert ledger.request_read()[0].cancel_operation_id == UUID(cancel_fields["operation_id"])
    assert purge.restore_guard() == 0
    with policy.sessions() as s:
        assert present(s.get(UserAccountRow, target)).status == "ACTIVE"
        assert present(s.get(DeviceRow, device)).revoked_at is not None
        assert present(s.get(UserSessionRow, identifier)).revoked_at is not None
        assert sorted(
            s.scalars(
                select(AuditEventRow.action).where(
                    AuditEventRow.target_id == target,
                    AuditEventRow.action.like("web.managed_deletion%"),
                )
            )
        ) == ["web.managed_deletion_cancelled", "web.managed_deletion_requested"]


def test_cancellation_keeps_suspension_and_refuses_stale_form(
    policy: PolicyHarness,
    admin: tuple[TestClient, FilesystemDeletionLedger],
) -> None:
    client, ledger = admin
    target = policy.account(linked=False)
    path = f"/admin/users/{target}"
    delete = path + "/delete?lang=en"
    fields = _form(client, delete) | {"confirm_label": str(target)}
    suspend = path + "/suspend?lang=en"
    assert client.post(suspend, data=_form(client, suspend), headers=_HEADERS).status_code == 303
    assert client.post(delete, data=fields, headers=_HEADERS).status_code == 409
    assert not ledger.request_read()
    for action in ("delete", "cancel-delete"):
        command = f"{path}/{action}?lang=en"
        fields = _form(client, command)
        if action == "delete":
            fields["confirm_label"] = str(target)
        assert client.post(command, data=fields, headers=_HEADERS).status_code == 303
    with policy.sessions() as s:
        assert present(s.get(UserAccountRow, target)).status == "SUSPENDED"


def test_elapsed_admin_request_purges_only_its_account_and_survives_restore(
    policy: PolicyHarness,
    admin: tuple[TestClient, FilesystemDeletionLedger],
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    client, ledger = admin
    target, other = policy.account(linked=False), policy.account(linked=False)
    _device(policy, target)
    delete = f"/admin/users/{target}/delete?lang=en"
    # Age only this synthetic decision. The purge worker uses the real database clock.
    old = datetime.now(UTC) - timedelta(days=31)
    monkeypatch.setattr("autplay.application.admin_deletion.database_now", lambda session: old)
    assert (
        client.post(
            delete, data=_form(client, delete) | {"confirm_label": str(target)}, headers=_HEADERS
        ).status_code
        == 303
    )
    assert client.get(f"/admin/users/{target}/cancel-delete").status_code == 403
    purge = PrivacyDeletionService(policy.sessions, ledger)
    assert purge.run_due() == 1
    assert purge.run_due() == 0
    assert purge.restore_guard() == 0
    assert ledger.read()[0].completed_at is not None
    with policy.sessions() as s:
        assert s.get(UserAccountRow, target) is None
        assert present(s.get(UserAccountRow, other)).status == "ACTIVE"
        assert present(s.get(UserAccountRow, policy.actor.user_id)).status == "ACTIVE"


def test_unavailable_evidence_rolls_back_the_decision(
    policy: PolicyHarness,
    admin: tuple[TestClient, FilesystemDeletionLedger],
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    client, ledger = admin
    target = policy.account(linked=False)
    device, identifier = _device(policy, target)

    def unavailable(*args: object) -> None:
        raise DeletionEvidenceError()

    monkeypatch.setattr(ledger, "request_record", unavailable)
    path = f"/admin/users/{target}/delete?lang=en"
    with pytest.raises(DeletionEvidenceError):
        client.post(
            path, data=_form(client, path) | {"confirm_label": str(target)}, headers=_HEADERS
        )
    with policy.sessions() as s:
        assert present(s.get(UserAccountRow, target)).status == "ACTIVE"
        assert present(s.get(DeviceRow, device)).revoked_at is None
        assert present(s.get(UserSessionRow, identifier)).revoked_at is None
        assert (
            s.scalar(
                select(AccountDeletionRequestRow).where(AccountDeletionRequestRow.user_id == target)
            )
            is None
        )


def test_end_one_session_and_all_sessions_preserves_devices_and_other_users(
    policy: PolicyHarness,
    admin: tuple[TestClient, FilesystemDeletionLedger],
) -> None:
    client, _ = admin
    target, other = policy.account(linked=False), policy.account(linked=False)
    with policy.sessions.begin() as s:
        present(s.get(UserAccountRow, target)).role = "ADMIN"
    browser = policy.web.login(
        policy.web.begin_login(), policy.web.issue_invitation(target).bearer, b"t" * 32
    ).actor
    device, first = _device(policy, target)
    _, second = _device(policy, target)
    _, foreign = _device(policy, other)
    path = f"/admin/users/{target}"
    for kind, identifier in (("app", first), ("browser", browser.web_session_id)):
        command = f"{path}/sessions/{kind}/{identifier}/revoke?lang=en"
        fields = _form(client, command)
        assert client.get(command.replace(str(target), str(other))).status_code == 403
        assert (
            client.post(
                command.replace(str(target), str(other)), data=fields, headers=_HEADERS
            ).status_code
            == 403
        )
        for _ in range(2):
            assert client.post(command, data=fields, headers=_HEADERS).status_code == 303
    with policy.sessions() as s:
        assert present(s.get(UserSessionRow, first)).revoked_at is not None
        assert present(s.get(WebSessionRow, browser.web_session_id)).revoked_at is not None
        assert present(s.get(UserSessionRow, second)).revoked_at is None
    end = path + "/logout-all?lang=en"
    assert client.post(end, data=_form(client, end), headers=_HEADERS).status_code == 303
    with policy.sessions() as s:
        assert present(s.get(UserSessionRow, second)).revoked_at is not None
        assert present(s.get(UserSessionRow, foreign)).revoked_at is None
        assert present(s.get(DeviceRow, device)).revoked_at is None
        assert present(s.get(UserAccountRow, target)).status == "ACTIVE"

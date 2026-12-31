"""Focused application facade coverage for M6-C browser administration."""

from __future__ import annotations

from dataclasses import replace
from uuid import UUID, uuid4

import pytest
from autplay.application.admin_commands import AdminCommandService
from autplay.domain.admin_commands import AdminCommand
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor


class _Repository:
    def __init__(self) -> None:
        self.calls: list[tuple[str, str]] = []

    def job_operation(self, actor: WebActor, operation_id: UUID) -> None:
        return None

    def execute(self, command: AdminCommand, *, action: str, target_type: str) -> dict[str, object]:
        self.calls.append((action, target_type))
        return {"operation_id": str(command.operation_id), "outcome": "APPLIED"}


def _command() -> AdminCommand:
    return AdminCommand(
        WebActor(uuid4(), uuid4(), uuid4(), AccountRole.OWNER, 0), uuid4(), uuid4(), b"r" * 32
    )


@pytest.mark.parametrize(
    ("method", "expected"),
    [
        (
            "cancel_enrollment_invitation",
            ("web.enrollment_invitation_cancelled", "ENROLLMENT_INVITATION"),
        ),
        ("revoke_android_device", ("web.android_device_revoked", "DEVICE")),
        ("revoke_android_session", ("web.android_session_revoked", "USER_SESSION")),
    ],
)
def test_commands_route_only_to_fixed_actions(method: str, expected: tuple[str, str]) -> None:
    repository = _Repository()
    result = getattr(AdminCommandService(repository), method)(_command())

    assert repository.calls == [expected]
    assert result["outcome"] == "APPLIED"


def test_command_rejects_non_sha256_request_hash() -> None:
    actor = WebActor(uuid4(), uuid4(), uuid4(), AccountRole.ADMIN, 1)
    with pytest.raises(ValueError, match="32 bytes"):
        AdminCommand(actor, uuid4(), uuid4(), b"short")


@pytest.mark.parametrize(
    ("method", "action", "target_type"),
    [
        ("revoke_managed_session", "web.managed_session_revoked", "USER_SESSION"),
        ("revoke_managed_browser_session", "web.managed_browser_session_revoked", "WEB_SESSION"),
        ("revoke_managed_sessions", "web.managed_sessions_revoked", "USER_ACCOUNT"),
    ],
)
def test_managed_session_commands_have_distinct_audit_actions(
    method: str, action: str, target_type: str
) -> None:
    repository = _Repository()
    user_id = uuid4()
    command = replace(
        _command(),
        target_id=user_id if target_type == "USER_ACCOUNT" else uuid4(),
        managed_user_id=user_id,
        expected_account_version=3,
    )
    result = getattr(AdminCommandService(repository), method)(command)

    assert repository.calls == [(action, target_type)]
    assert result["operation_id"] == str(command.operation_id)


@pytest.mark.parametrize("version", [True, 0, -1])
def test_managed_account_version_must_be_a_positive_integer(version: int) -> None:
    with pytest.raises(ValueError, match="expected_account_version"):
        replace(_command(), expected_account_version=version)

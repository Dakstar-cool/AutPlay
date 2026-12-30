"""PostgreSQL boundaries between owner decisions and signed device deletion."""

from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from psycopg import Connection
from psycopg.errors import CheckViolation, RaiseException
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .schema_contract import snapshot_schema
from .test_resource_policy import PolicyHarness
from .test_resource_policy import policy as policy

_REQUEST = "web.managed_deletion_requested"
_CANCEL = "web.managed_deletion_cancelled"


def _receipt(
    connection: Connection[object],
    policy: PolicyHarness,
    operation: UUID,
    target: UUID,
    now: datetime,
    action: str = _REQUEST,
    digest: bytes = b"r" * 32,
) -> None:
    connection.execute(
        """INSERT INTO account.web_terminal_receipt (
            operation_id,server_instance_id,user_id,web_session_id,token_generation,
            token_sha256,action,target_type,target_id,request_sha256,outcome,
            terminal_at,receipt_expires_at)
           SELECT %s,server_instance_id,user_id,web_session_id,token_generation,
            token_sha256,%s,'USER_ACCOUNT',%s,%s,'APPLIED',%s,
            absolute_expires_at+interval '5 minutes'
           FROM account.web_session WHERE web_session_id=%s""",
        (operation, action, target, digest, now, policy.actor.web_session_id),
    )


def _request(
    connection: Connection[object],
    policy: PolicyHarness,
    operation: UUID,
    target: UUID,
    now: datetime,
    *,
    previous: str | None = "ACTIVE",
    contract: str = "admin-v1",
    generation: int | None = None,
) -> None:
    connection.execute(
        """INSERT INTO account.account_deletion_request (
              deletion_request_id,user_id,server_instance_id,identity_epoch,
              identity_thumbprint_sha256,request_sha256,authority_generation,
              requested_at,cancel_before,state,revision,contract_version,
              admin_previous_status,code_generation)
           VALUES (%s,%s,%s,1,%s,%s,2,%s,%s,'PENDING',1,%s,%s,%s)""",
        (
            operation,
            target,
            policy.actor.server_instance_id,
            b"t" * 32,
            b"r" * 32,
            now,
            now + timedelta(hours=720),
            contract,
            previous,
            generation,
        ),
    )
    connection.execute(
        "UPDATE account.user_account SET status='DELETION_PENDING', authority_generation=2 "
        "WHERE user_id=%s",
        (target,),
    )


def _cancel(connection: Connection[object], operation: UUID, target: UUID, now: datetime) -> None:
    connection.execute(
        """UPDATE account.account_deletion_request
           SET state='CANCELLED',revision=2,cancel_operation_id=%s,cancelled_at=%s
           WHERE user_id=%s""",
        (operation, now, target),
    )
    connection.execute(
        "UPDATE account.user_account SET status='ACTIVE' WHERE user_id=%s", (target,)
    )


def test_only_fresh_matching_owner_command_can_request_or_cancel(
    policy: PolicyHarness,
    database_connection: Connection[object],
    database_harness: DatabaseHarness,
    database_name: str,
) -> None:
    conn = database_connection
    target, operation, now = policy.account(linked=False), uuid4(), datetime.now(UTC)
    missing = "active owner deletion receipt is missing"
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _request(conn, policy, operation, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _receipt(conn, policy, operation, policy.actor.user_id, now)
        _request(conn, policy, operation, policy.actor.user_id, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _receipt(conn, policy, operation, uuid4(), now)
        _request(conn, policy, operation, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _receipt(conn, policy, operation, target, now, digest=b"x" * 32)
        _request(conn, policy, operation, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        conn.execute(
            "INSERT INTO account.user_account (display_name,role) VALUES ('Second','OWNER')"
        )
        _receipt(conn, policy, operation, target, now)
        _request(conn, policy, operation, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        conn.execute(
            "UPDATE account.web_session SET revoked_at=%s WHERE web_session_id=%s",
            (now, policy.actor.web_session_id),
        )
        _receipt(conn, policy, operation, target, now)
        _request(conn, policy, operation, target, now)
    with conn.transaction():
        _receipt(conn, policy, operation, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _request(conn, policy, operation, target, now)

    operation, cancel = uuid4(), uuid4()
    with conn.transaction():
        _receipt(conn, policy, operation, target, now)
        _request(conn, policy, operation, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _cancel(conn, cancel, target, now)
    with pytest.raises(CheckViolation, match=missing), conn.transaction():
        _receipt(conn, policy, cancel, target, now, _REQUEST)
        _cancel(conn, cancel, target, now)
    with conn.transaction():
        _receipt(conn, policy, cancel, target, now, _CANCEL)
        _cancel(conn, cancel, target, now)
    with pytest.raises(DBAPIError, match="Refusing to discard retained admin deletion decisions"):
        database_harness.downgrade(database_name, "0100_diagnostic_history")
    assert conn.execute(
        "SELECT state,admin_previous_status FROM account.account_deletion_request "
        "WHERE deletion_request_id=%s",
        (operation,),
    ).fetchone() == ("CANCELLED", "ACTIVE")


def test_admin_and_device_evidence_cannot_be_mixed(
    policy: PolicyHarness, database_connection: Connection[object]
) -> None:
    conn = database_connection
    target, operation, now = policy.account(linked=False), uuid4(), datetime.now(UTC)
    for previous, generation in [(None, None), ("DELETION_PENDING", None), ("ACTIVE", 1)]:
        with pytest.raises(CheckViolation, match="deletion_request_v2_check"), conn.transaction():
            _receipt(conn, policy, operation, target, now)
            _request(conn, policy, operation, target, now, previous=previous, generation=generation)
    with pytest.raises(CheckViolation, match="deletion_request_v2_check"), conn.transaction():
        _request(conn, policy, operation, target, now, previous=None, contract="v1")
    # The v2 BEFORE trigger validates the signed document before table checks run.
    with (
        pytest.raises(RaiseException, match="deletion request original mismatch"),
        conn.transaction(),
    ):
        _request(conn, policy, operation, target, now, previous=None, contract="v2")


def test_purge_outlives_web_receipt_without_relaxing_privacy_guard(
    policy: PolicyHarness, database_connection: Connection[object]
) -> None:
    conn = database_connection
    target, operation = policy.account(linked=False), uuid4()
    now = datetime.now(UTC) - timedelta(days=31)
    with conn.transaction():
        _receipt(conn, policy, operation, target, now)
        _request(conn, policy, operation, target, now)
    with conn.transaction():
        conn.execute("DELETE FROM account.web_terminal_receipt WHERE operation_id=%s", (operation,))
    with pytest.raises(CheckViolation, match="active owner deletion receipt"), conn.transaction():
        cancel = uuid4()
        _receipt(conn, policy, cancel, target, now, _CANCEL)
        _cancel(conn, cancel, target, now)
    with conn.transaction():
        conn.execute(
            """UPDATE account.account_deletion_request
               SET state='PURGING',revision=2,purge_started_at=clock_timestamp()
               WHERE deletion_request_id=%s""",
            (operation,),
        )
    with pytest.raises(RaiseException, match="cannot be discarded"), conn.transaction():
        conn.execute(
            "DELETE FROM account.account_deletion_request WHERE deletion_request_id=%s",
            (operation,),
        )
    with conn.transaction():
        conn.execute("SELECT account.purge_account(%s,%s)", (target, operation))
    assert (
        conn.execute(
            "SELECT user_id FROM account.user_account WHERE user_id=%s", (target,)
        ).fetchone()
        is None
    )
    assert conn.execute(
        "SELECT request_id FROM account.account_purge_receipt WHERE request_id=%s", (operation,)
    ).fetchone() == (operation,)


def test_admin_deletion_round_trip_restores_device_guards(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    guards = """SELECT pg_get_functiondef('account.guard_deletion_request()'::regprocedure),
                       pg_get_functiondef('app_private.check_deletion_v2()'::regprocedure)"""
    database_harness.upgrade(empty_database_name, "0100_diagnostic_history")
    with database_harness.connect(empty_database_name) as conn:
        before = snapshot_schema(conn)
        original = conn.execute(guards).fetchone()
    database_harness.upgrade(empty_database_name)
    database_harness.downgrade(empty_database_name, "0100_diagnostic_history")
    with database_harness.connect(empty_database_name) as conn:
        assert snapshot_schema(conn) == before
        assert conn.execute(guards).fetchone() == original

"""Verify ownership, admission and rollback of Vault integrity reservations."""

from typing import LiteralString
from uuid import UUID, uuid4

import pytest
from psycopg import Connection
from psycopg.errors import CheckViolation, ObjectNotInPrerequisiteState, UniqueViolation
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .schema_contract import snapshot_schema

_PREVIOUS = "0101_admin_deletion"
_HEAD = "0107_preservation_copy"
_LEASE_ERROR = "Vault integrity requires a live owner job lease"


def _job(conn: Connection[object]) -> tuple[UUID, UUID]:
    owner, job = uuid4(), uuid4()
    conn.execute(
        "INSERT INTO account.user_account(user_id,display_name,role) VALUES (%s,'Owner','OWNER')",
        (owner,),
    )
    conn.execute(
        """INSERT INTO jobs.job (
               job_id,user_id,job_type,schema_version,state,attempt_count,
               lease_owner,lease_deadline,heartbeat_at)
           VALUES (%s,%s,'vault.integrity',1,'RUNNING',1,'worker-1',
                   clock_timestamp()+interval '5 minutes',clock_timestamp())""",
        (job, owner),
    )
    return owner, job


def _reserve(
    conn: Connection[object],
    claim: UUID,
    *,
    action: str = "INTEGRITY",
    execution: UUID | None = None,
    state: str = "PREPARED",
    key: str | None = None,
) -> UUID:
    identifier = execution or uuid4()
    conn.execute(
        """INSERT INTO vault.provider_maintenance (
               execution_id,owner_run_id,claim_id,action,singleton_id,state,storage_key,created_at)
           VALUES (%s,%s,%s,%s,1,%s,%s,clock_timestamp())""",
        (identifier, uuid4(), claim, action, state, key),
    )
    return identifier


def test_integrity_does_not_bypass_internal_io_budget(
    database_connection: Connection[object],
) -> None:
    conn = database_connection
    _, job = _job(conn)
    with pytest.raises(ObjectNotInPrerequisiteState, match="internal_io_budget_unconfigured"):
        _reserve(conn, job)


@pytest.mark.usefixtures("internal_io_budget")
def test_integrity_requires_a_live_owner_lease_and_an_independent_execution(
    database_connection: Connection[object],
) -> None:
    conn = database_connection
    owner, job = _job(conn)
    # Preserve the last-owner invariant while testing a demoted or disabled job owner.
    conn.execute("INSERT INTO account.user_account(display_name,role) VALUES ('Other','OWNER')")
    changes: tuple[LiteralString, ...] = (
        "UPDATE jobs.job SET job_type='vault.ingest' WHERE job_id=%s",
        "UPDATE jobs.job SET schema_version=2 WHERE job_id=%s",
        "UPDATE jobs.job SET user_id=NULL WHERE job_id=%s",
        "UPDATE jobs.job SET lease_deadline=NULL WHERE job_id=%s",
        "UPDATE jobs.job SET lease_deadline=clock_timestamp() WHERE job_id=%s",
        "UPDATE jobs.job SET lease_owner=NULL WHERE job_id=%s",
        "UPDATE jobs.job SET cancel_requested_at=clock_timestamp() WHERE job_id=%s",
        "UPDATE jobs.job SET state='QUEUED',lease_owner=NULL,lease_deadline=NULL,"
        " heartbeat_at=NULL WHERE job_id=%s",
    )
    for update in changes:
        with pytest.raises(CheckViolation, match=_LEASE_ERROR), conn.transaction():
            conn.execute(update, (job,))
            _reserve(conn, job)
    for update_owner in (
        "UPDATE account.user_account SET role='ADMIN' WHERE user_id=%s",
        "UPDATE account.user_account SET status='DISABLED' WHERE user_id=%s",
        "UPDATE account.user_account SET deleted_at=clock_timestamp() WHERE user_id=%s",
    ):
        with pytest.raises(CheckViolation, match=_LEASE_ERROR), conn.transaction():
            conn.execute(update_owner, (owner,))
            _reserve(conn, job)
    with pytest.raises(CheckViolation, match=_LEASE_ERROR), conn.transaction():
        _reserve(conn, uuid4())
    with pytest.raises(CheckViolation, match=_LEASE_ERROR), conn.transaction():
        _reserve(conn, job, state="RUNNING")
    target = "provider_maintenance_target_check"
    with pytest.raises(CheckViolation, match=target), conn.transaction():
        _reserve(conn, job, execution=job)
    with pytest.raises(CheckViolation, match=target), conn.transaction():
        _reserve(conn, job, key="unused")
    with pytest.raises(CheckViolation, match=target), conn.transaction():
        _reserve(conn, job, action="INVENTORY")
    _reserve(conn, job)


@pytest.mark.usefixtures("internal_io_budget")
def test_integrity_holds_the_slot_after_cancellation_and_retains_exit_evidence(
    database_connection: Connection[object],
    database_harness: DatabaseHarness,
    database_name: str,
) -> None:
    conn = database_connection
    with conn.transaction():
        _, job = _job(conn)
        run = _reserve(conn, job)
        conn.execute(
            """UPDATE vault.provider_maintenance SET state='RUNNING',
               started_at=clock_timestamp(),child_pid=1,child_identity_sha256=%s
               WHERE execution_id=%s""",
            (b"p" * 32, run),
        )
        conn.execute(
            "UPDATE jobs.job SET cancel_requested_at=clock_timestamp() WHERE job_id=%s", (job,)
        )
        inventory = uuid4()
        with (
            pytest.raises(UniqueViolation, match="uq_provider_maintenance_active"),
            conn.transaction(),
        ):
            _reserve(conn, inventory, action="INVENTORY", execution=inventory)
        with pytest.raises(CheckViolation, match="immutable"), conn.transaction():
            conn.execute(
                "UPDATE vault.provider_maintenance SET claim_id=%s WHERE execution_id=%s",
                (uuid4(), run),
            )
        conn.execute(
            """UPDATE vault.provider_maintenance SET state='CLOSED',closed_at=clock_timestamp(),
               closure_kind='PROCESS_EXIT',closure_evidence_sha256=%s,exit_code=1
               WHERE execution_id=%s""",
            (b"e" * 32, run),
        )
        conn.execute(
            """UPDATE jobs.job SET state='CANCELLED',lease_owner=NULL,lease_deadline=NULL,
               heartbeat_at=NULL WHERE job_id=%s""",
            (job,),
        )
        _reserve(conn, inventory, action="INVENTORY", execution=inventory)
    # The fixture's SET statements already opened the outer transaction.
    # Release its table locks before Alembic opens a separate connection.
    conn.commit()
    with pytest.raises(DBAPIError, match="Refusing to discard Vault integrity ownership"):
        database_harness.downgrade(database_name, _PREVIOUS)
    assert conn.execute("SELECT version_num FROM alembic_version").fetchone() == (_HEAD,)
    assert conn.execute(
        "SELECT claim_id,state,closure_evidence_sha256 FROM vault.provider_maintenance "
        "WHERE execution_id=%s",
        (run,),
    ).fetchone() == (job, "CLOSED", b"e" * 32)


def test_downgrade_rejects_integrity_work_before_reservation(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    with database_harness.connect(database_name) as conn:
        conn.execute("INSERT INTO jobs.job(job_type,schema_version) VALUES ('vault.integrity',1)")
    with pytest.raises(DBAPIError, match="Refusing to abandon unfinished Vault integrity jobs"):
        database_harness.downgrade(database_name, _PREVIOUS)
    with database_harness.connect(database_name) as conn:
        assert conn.execute("SELECT version_num FROM alembic_version").fetchone() == (_HEAD,)
        assert conn.execute("SELECT state FROM jobs.job").fetchone() == ("QUEUED",)


@pytest.mark.usefixtures("internal_io_budget")
def test_integrity_upgrade_and_downgrade_preserve_earlier_reservations(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    database_harness.downgrade(database_name, _PREVIOUS)
    inventory = uuid4()
    with database_harness.connect(database_name) as conn:
        _reserve(conn, inventory, action="INVENTORY", execution=inventory)
        before = snapshot_schema(conn)
        original = conn.execute("SELECT * FROM vault.provider_maintenance").fetchall()
    database_harness.upgrade(database_name, _HEAD)
    with database_harness.connect(database_name) as conn:
        assert conn.execute("SELECT * FROM vault.provider_maintenance").fetchall() == original
    database_harness.downgrade(database_name, _PREVIOUS)
    with database_harness.connect(database_name) as conn:
        assert conn.execute("SELECT * FROM vault.provider_maintenance").fetchall() == original
        assert snapshot_schema(conn) == before

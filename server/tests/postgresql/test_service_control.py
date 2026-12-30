"""Verify committed owner approvals and independent host reads against PostgreSQL."""

from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from datetime import UTC, datetime, timedelta
from typing import LiteralString
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import AuditEventRow
from autplay.adapters.postgresql.models.jobs import JobRow
from autplay.adapters.postgresql.models.profile_pairing import ServerInstanceRow
from autplay.adapters.postgresql.models.web_admin import WebTerminalReceiptRow
from autplay.adapters.postgresql.service_control import HostChecks, ServiceAuthorizations, Worker
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.adapters.postgresql.worker_health import PostgreSqlWorkerHealth
from autplay.application.service_control import Command, ControlError
from autplay.application.web_admin import WebAdminService
from autplay.domain.jobs import JobKey, LeaseTransition
from autplay.domain.web_admin import WebActor
from autplay.runtime.worker_health import WorkerSample
from psycopg import Connection, sql
from psycopg.errors import InsufficientPrivilege
from sqlalchemy import create_engine, select
from sqlalchemy.orm import Session, sessionmaker

from .conftest import SERVER_ROOT, DatabaseHarness
from .test_vault_integrity_schema import _job, _reserve
from .test_web_admin_m6 import _seed_owner


@pytest.fixture
def sessions(database_url: str) -> Iterator[sessionmaker[Session]]:
    engine = create_engine(database_url)
    try:
        yield sessionmaker(engine, expire_on_commit=False)
    finally:
        engine.dispose()


@pytest.fixture
def host_dsn(database_harness: DatabaseHarness, database_name: str) -> str:
    return database_harness._conninfo(database_name)


def _login(web: WebAdminService, owner: UUID) -> WebActor:
    now = datetime.now(UTC) - timedelta(minutes=9)
    challenge = web.begin_login(now=now)
    invitation = web.issue_invitation(owner, now=now)
    return web.login(challenge, invitation.bearer, uuid4().bytes * 2, now=now).actor


def test_host_grants_allow_both_queries_but_deny_secrets_and_writes(
    database_connection: Connection[object],
    sessions: sessionmaker[Session],
    host_dsn: str,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    conn = database_connection
    owner, instance = _seed_owner(conn)
    actor = _login(WebAdminService(SqlAlchemyWebAdminUnitOfWorkFactory(sessions)), owner)
    command = Command(operation=uuid4(), action="restart_worker", revision="d" * 64)
    ServiceAuthorizations(sessions).approve(actor, command)
    PostgreSqlWorkerHealth(sessions).publish(WorkerSample(None, None, None, busy=False))
    host = HostChecks(instance, dsn=host_dsn)
    grants = (SERVER_ROOT / "operations" / "service_agent_read.sql").read_text(encoding="utf-8")
    name = f"control_reader_{uuid4().hex}"
    role = sql.Identifier(name)
    # Keep even the cluster-wide role creation inside the rolled-back transaction.
    with conn.transaction(force_rollback=True):
        conn.execute(sql.SQL("CREATE ROLE {} NOLOGIN NOINHERIT").format(role))
        conn.execute(grants.replace("autplay_control_reader", role.as_string(conn)), prepare=False)
        conn.execute(sql.SQL("SET LOCAL ROLE {}").format(role))
        assert conn.execute("SELECT current_user").fetchone() == (name,)
        # Execute HostChecks' actual SQL in this transaction without closing its connection.
        monkeypatch.setattr(host, "_connect", lambda: nullcontext(conn))
        assert host.check(command) == owner
        assert host.active_owner(owner)
        assert not host.active_owner(uuid4())
        worker = host.worker()
        assert worker.fresh and worker.process is not None and not worker.pending
        denied: tuple[LiteralString, ...] = (
            "SELECT token_sha256 FROM account.web_session LIMIT 0",
            "SELECT csrf_sha256 FROM account.web_session LIMIT 0",
            "SELECT token_sha256 FROM account.web_terminal_receipt LIMIT 0",
            "SELECT login_cookie_sha256 FROM account.web_terminal_receipt LIMIT 0",
            "SELECT secret_sha256 FROM account.web_session_invitation LIMIT 0",
            "SELECT display_name FROM account.user_account LIMIT 0",
            "SELECT payload FROM jobs.job LIMIT 0",
            "UPDATE account.web_terminal_receipt SET outcome='APPLIED' WHERE false",
            "UPDATE jobs.job SET state='RUNNING' WHERE false",
        )
        for statement in denied:
            with pytest.raises(InsufficientPrivilege), conn.transaction():
                conn.execute(statement)
    assert conn.execute("SELECT 1 FROM pg_roles WHERE rolname=%s", (name,)).fetchone() is None


def test_approval_is_bound_to_instance_browser_and_exact_command_and_cannot_be_extended(
    database_connection: Connection[object], sessions: sessionmaker[Session], host_dsn: str
) -> None:
    owner, instance = _seed_owner(database_connection)
    web = WebAdminService(SqlAlchemyWebAdminUnitOfWorkFactory(sessions))
    actor = _login(web, owner)
    approvals = ServiceAuthorizations(sessions)
    host = HostChecks(instance, dsn=host_dsn)
    command = Command(operation=uuid4(), action="restart_worker", revision="a" * 64)
    with pytest.raises(ControlError, match="forbidden"):
        host.check(command)
    with ThreadPoolExecutor(max_workers=2) as pool:
        requests = [pool.submit(approvals.approve, actor, command) for _ in range(2)]
        for request in requests:
            request.result(timeout=10)
    host.check(command)
    with sessions() as session:
        receipt = session.get(WebTerminalReceiptRow, command.operation)
        assert receipt is not None
        assert receipt.action == "web.service_restart_worker" and receipt.outcome == "APPLIED"
        assert receipt.server_instance_id == instance == receipt.target_id
        assert receipt.user_id == owner and receipt.web_session_id == actor.web_session_id
        assert receipt.token_generation == actor.token_generation
        assert receipt.request_sha256 == command.digest()
        event = session.scalars(
            select(AuditEventRow).where(AuditEventRow.request_id == command.operation)
        ).one()
        assert event.actor_user_id == owner and event.action == receipt.action
        assert event.target_type == receipt.target_type == "SERVICE"
        assert event.target_id == instance
        assert event.metadata_sanitized == {"outcome": "AUTHORIZED"}
    with pytest.raises(ControlError, match="forbidden"):
        HostChecks(uuid4(), dsn=host_dsn).check(command)
    with pytest.raises(ControlError, match="changed"):
        approvals.approve(_login(web, owner), command)
    for changed in (
        command.model_copy(update={"action": "start_worker"}),
        command.model_copy(update={"revision": "b" * 64}),
    ):
        with pytest.raises(ControlError, match="changed"):
            approvals.approve(actor, changed)
        with pytest.raises(ControlError, match="forbidden"):
            host.check(changed)
    database_connection.execute(
        """UPDATE account.web_terminal_receipt
           SET terminal_at=clock_timestamp()-interval '31 seconds'
           WHERE operation_id=%s""",
        (command.operation,),
    )
    database_connection.commit()
    approvals.approve(actor, command)
    with pytest.raises(ControlError, match="forbidden"):
        host.check(command)


@pytest.mark.parametrize(
    "change", ("ten_minutes", "future", "revoked", "demoted", "rotated", "idle")
)
def test_host_and_web_recheck_session_and_role_after_approval(
    database_connection: Connection[object],
    sessions: sessionmaker[Session],
    host_dsn: str,
    change: str,
) -> None:
    conn = database_connection
    owner, instance = _seed_owner(conn)
    web = WebAdminService(SqlAlchemyWebAdminUnitOfWorkFactory(sessions))
    actor = _login(web, owner)
    approvals = ServiceAuthorizations(sessions)
    host = HostChecks(instance, dsn=host_dsn)
    command = Command(operation=uuid4(), action="cleanup", revision="c" * 64)
    approvals.approve(actor, command)
    host.check(command)
    if change == "ten_minutes":
        # A recently refreshed token cannot extend the original sign-in deadline.
        conn.execute(
            """UPDATE account.web_session SET issued_at=clock_timestamp()-interval '10 minutes',
               token_issued_at=clock_timestamp(),last_activity_at=clock_timestamp()
               WHERE web_session_id=%s""",
            (actor.web_session_id,),
        )
    elif change == "future":
        conn.execute(
            """UPDATE account.web_session SET issued_at=clock_timestamp()+interval '1 minute'
               WHERE web_session_id=%s""",
            (actor.web_session_id,),
        )
    elif change == "revoked":
        assert web.revoke_browser_session_local(owner, actor.web_session_id, uuid4())
    elif change == "demoted":
        conn.execute(
            "INSERT INTO account.user_account(display_name,role) VALUES ('Replacement','OWNER')"
        )
        conn.execute("UPDATE account.user_account SET role='ADMIN' WHERE user_id=%s", (owner,))
    elif change == "rotated":
        conn.execute(
            """UPDATE account.web_session SET token_generation=token_generation+1
               WHERE web_session_id=%s""",
            (actor.web_session_id,),
        )
    else:
        conn.execute(
            """UPDATE account.web_session SET idle_expires_at=clock_timestamp()
               WHERE web_session_id=%s""",
            (actor.web_session_id,),
        )
    conn.commit()
    assert host.active_owner(owner) == (change != "demoted")
    with pytest.raises(ControlError, match="forbidden"):
        host.check(command)
    with pytest.raises(ControlError, match="forbidden"):
        approvals.approve(actor, command)
    new = command.model_copy(update={"operation": uuid4()})
    with pytest.raises(ControlError, match="forbidden"):
        approvals.approve(actor, new)
    with sessions() as session:
        assert session.get(WebTerminalReceiptRow, new.operation) is None


def test_host_reads_worker_heartbeat_and_unfinished_attempts_independently(
    database_connection: Connection[object], sessions: sessionmaker[Session], host_dsn: str
) -> None:
    owner, instance = _seed_owner(database_connection)
    host = HostChecks(instance, dsn=host_dsn)
    with pytest.raises(ControlError, match="database"):
        HostChecks(uuid4(), dsn=host_dsn).worker()
    with host._connect() as conn:
        assert conn.execute("SHOW transaction_read_only").fetchone() == ("on",)
    assert host.worker() == Worker(None, False, False, 0, False)
    health = PostgreSqlWorkerHealth(sessions)
    idle = WorkerSample(None, None, None, busy=False)
    health.publish(idle)
    process = host.worker().process
    assert isinstance(process, UUID)
    assert host.worker() == Worker(process, True, False, 0, False)
    health.publish(WorkerSample(None, None, None, busy=True))
    assert host.worker() == Worker(process, True, True, 0, False)
    health.publish(idle)
    kind = "music.metadata.enrich"
    with sessions.begin() as session:
        session.add(JobRow(job_id=uuid4(), job_type=kind, schema_version=1, user_id=owner))
    with sessions.begin() as session:
        (lease,) = PostgresJobRepository(session).claim(
            worker_id="test-worker",
            supported=[JobKey(kind, 1)],
            lease_interval=timedelta(minutes=3),
            limit=1,
        )
    assert host.worker() == Worker(process, True, False, 1, True)
    with sessions.begin() as session:
        assert PostgresJobRepository(session).complete(lease.fence) is LeaseTransition.APPLIED
    assert host.worker() == Worker(process, True, False, 0, False)
    database_connection.execute(
        """UPDATE jobs.worker_health SET started_at=clock_timestamp()-interval '1 minute',
           observed_at=clock_timestamp()-interval '31 seconds' WHERE server_instance_id=%s""",
        (instance,),
    )
    database_connection.commit()
    assert host.worker() == Worker(process, False, False, 0, False)
    health.publish(idle, running=False)
    assert host.worker() == Worker(process, False, False, 0, False)


@pytest.mark.usefixtures("internal_io_budget")
def test_host_detects_retained_integrity_execution_even_with_expired_lease(
    database_connection: Connection[object], sessions: sessionmaker[Session], host_dsn: str
) -> None:
    conn = database_connection
    with sessions() as session:
        instance = session.scalars(select(ServerInstanceRow.server_instance_id)).one()
    host = HostChecks(instance, dsn=host_dsn)
    _, job = _job(conn)
    conn.commit()
    assert host.worker() == Worker(None, False, False, 1, False)
    run = _reserve(conn, job)
    conn.execute("UPDATE jobs.job SET lease_deadline=clock_timestamp() WHERE job_id=%s", (job,))
    conn.commit()
    assert host.worker() == Worker(None, False, False, 1, True)
    conn.execute(
        """UPDATE vault.provider_maintenance SET state='CLOSED',closed_at=clock_timestamp(),
           closure_kind='NOT_STARTED',closure_evidence_sha256=%s WHERE execution_id=%s""",
        (b"e" * 32, run),
    )
    conn.commit()
    assert host.worker() == Worker(None, False, False, 1, False)

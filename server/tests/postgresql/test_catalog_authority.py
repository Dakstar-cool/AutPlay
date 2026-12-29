"""Overlapping sync, artist requests and authority changes on real PostgreSQL."""

from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from pathlib import Path
from time import monotonic, sleep
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.auth_runtime import SqlAlchemyAuthRepository
from autplay.adapters.postgresql.catalog_execution import PostgresCatalogExecutionRepository
from autplay.adapters.postgresql.resource_limits import RESOURCE_ADMISSION_LOCK
from autplay.adapters.postgresql.runtime_database import create_resource_control_engine
from autplay.application.portable_account_data import PortableAccountDataService
from autplay.application.sync import SyncService, _acquire_sync_owner_publish_lock
from autplay.domain.auth import Principal
from autplay.domain.profile_pairing import ProfilePairingError
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.runtime.settings import load_api_settings
from cryptography.hazmat.primitives.asymmetric import ec
from sqlalchemy import Connection, event, text
from sqlalchemy.orm import Session, sessionmaker

from .test_catalog_gate import _closed
from .test_ingest_cleanup import IDENTITY
from .test_metadata_execution import MetadataFixture, metadata_work
from .test_portable_account_data import EPOCH, _listening, _register
from .test_sync_runtime import _bind, _event

__all__ = ["metadata_work"]


@pytest.mark.parametrize("operation", ["push", "put", "get"])
def test_artist_request_during_sync(database_url: str, tmp_path: Path, operation: str) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    sync = SyncService(engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
    control = create_resource_control_engine(
        load_api_settings(
            overrides={
                "database_url": database_url,
                "auth_signing_secret": "a" * 32,
                "public_access_source_hmac_secret": "p" * 32,
            },
            environ={},
        )
    )
    repo = PostgresCatalogExecutionRepository(sessionmaker(control))
    completed = False

    def before_commit(connection: Connection) -> None:
        # Exercise every DB boundary of an artist request without a provider
        # or delegated process tree. Sync still holds its FK and authority locks.
        nonlocal completed
        ticket = repo.plan(actor, uuid4())
        repo.prepare(ticket)
        repo.start(ticket, IDENTITY)
        repo.renew(ticket, IDENTITY)
        repo.confirm(ticket, _closed())
        repo.require_current(ticket)
        completed = True

    try:
        binding = _bind(sync, actor, uuid4())
        event.listen(engine, "commit", before_commit, once=True)
        if operation == "push":
            change = _event(actor, uuid4(), 1, "PLAYLIST_CREATED", "PLAYLIST", {"name": "Sync"})
            result = sync.push(actor, {**binding, "events": [change]}, uuid4())
            assert result["acks"][0]["outcome"] == "APPLIED"
        elif operation == "put":
            record = _listening(uuid4(), uuid4(), datetime.now(UTC))
            result = data.put(actor, {"account_id": str(actor.user_id), "records": [record]})
            assert result["accepted"] == [record["record_id"]]
        else:
            assert data.get(actor, "records", EPOCH, UUID(int=0))["records"] == []
        assert completed
    finally:
        control.dispose()
        engine.dispose()


def _wait_for_waiter(blocker: Session, count: int = 1) -> None:
    # Include writers waiting indirectly through the device cursor.
    deadline = monotonic() + 5
    while not blocker.scalar(
        text("""
            WITH RECURSIVE blocked(pid) AS (
                SELECT pg_backend_pid()
                UNION
                SELECT l.pid FROM pg_locks l
                JOIN blocked b ON b.pid = ANY(pg_blocking_pids(l.pid))
                WHERE NOT l.granted
            )
            SELECT count(*) - 1 >= :count FROM blocked
        """),
        {"count": count},
    ):
        assert monotonic() < deadline, "Expected overlapping database transactions"
        sleep(0.005)


def test_portable_page_keeps_one_snapshot_across_a_concurrent_put(
    database_url: str, tmp_path: Path
) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    record = _listening(uuid4(), uuid4(), datetime.now(UTC))
    body = {"account_id": str(actor.user_id), "records": [record]}

    class Reader(PortableAccountDataService):
        @staticmethod
        def _owner(session: Session, actor: Principal) -> UUID | None:
            reset = data._owner(session, actor)
            pool.submit(data.put, actor, body).result(timeout=5)
            return reset

    try:
        with ThreadPoolExecutor(max_workers=1) as pool:
            reader = Reader(data.sessions)
            assert reader.get(actor, "records", EPOCH, UUID(int=0))["records"] == []
        assert data.get(actor, "records", EPOCH, UUID(int=0))["records"] == [record]
    finally:
        engine.dispose()


def test_portable_transfers_serialize_per_owner_and_recheck_after_logout(
    database_url: str, tmp_path: Path
) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    sync = SyncService(engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
    record = _listening(uuid4(), uuid4(), datetime.now(UTC))
    body = {"account_id": str(actor.user_id), "records": [record]}
    try:
        binding = _bind(sync, actor, uuid4())
        change = _event(actor, uuid4(), 1, "PLAYLIST_CREATED", "PLAYLIST", {"name": "Sync"})
        with ThreadPoolExecutor(max_workers=3) as pool:
            with data.sessions.begin() as owner:
                _acquire_sync_owner_publish_lock(owner, actor.user_id)
                put = pool.submit(data.put, actor, body)
                push = pool.submit(sync.push, actor, {**binding, "events": [change]}, uuid4())
                _wait_for_waiter(owner, count=2)
                page = pool.submit(data.get, actor, "records", EPOCH, UUID(int=0))
                assert page.result(timeout=5)["records"] == []
                # Waiting for a user's journal must not stall server-wide admission.
                with data.sessions() as observer:
                    assert observer.scalar(
                        text("SELECT pg_try_advisory_xact_lock(:key)"),
                        {"key": RESOURCE_ADMISSION_LOCK},
                    )
            assert put.result(timeout=5)["accepted"] == [record["record_id"]]
            assert push.result(timeout=5)["acks"][0]["outcome"] == "APPLIED"
            assert data.get(actor, "records", EPOCH, UUID(int=0))["records"] == [record]
            with data.sessions.begin() as writer:
                SqlAlchemyAuthRepository(writer).revoke_session(
                    actor.session_id, revoked_at=datetime.now(UTC)
                )
                page = pool.submit(data.get, actor, "records", EPOCH, UUID(int=0))
                _wait_for_waiter(writer)
            with pytest.raises(ProfilePairingError, match="account_authentication_failed"):
                page.result(timeout=5)
            with pytest.raises(ProfilePairingError, match="account_authentication_failed"):
                data.put(actor, body)
    finally:
        engine.dispose()


def test_push_can_publish_while_bind_and_portable_put_wait_for_its_cursor(
    database_url: str, tmp_path: Path
) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    sync = SyncService(engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
    record = _listening(uuid4(), uuid4(), datetime.now(UTC))
    body = {"account_id": str(actor.user_id), "records": [record]}
    try:
        binding = _bind(sync, actor, uuid4())
        with ThreadPoolExecutor(max_workers=2) as pool:
            with data.sessions.begin() as push:
                # Pause a push between the cursor lock and publication.
                cursor_id = push.scalar(
                    text(
                        "SELECT device_id FROM sync.device_sync_cursor "
                        "WHERE device_id = :device FOR UPDATE"
                    ),
                    {"device": actor.device_id},
                )
                assert cursor_id == actor.device_id
                bind = pool.submit(sync.bind, actor, binding)
                _wait_for_waiter(push)
                put = pool.submit(data.put, actor, body)
                _wait_for_waiter(push, count=2)
                # A PUT that already held the owner lock would close a cycle
                # with bind's device update and this push's locked cursor.
                push.execute(text("SET LOCAL lock_timeout = '500ms'"))
                _acquire_sync_owner_publish_lock(push, actor.user_id)
            bind.result(timeout=5)
            assert put.result(timeout=5)["accepted"] == [record["record_id"]]
    finally:
        engine.dispose()


@pytest.mark.parametrize("kind", ["account", "device", "session", "expiry"])
def test_catalog_waits_for_current_authority(metadata_work: MetadataFixture, kind: str) -> None:
    item = metadata_work
    repo = PostgresCatalogExecutionRepository(item.sessions)
    ticket = repo.plan(item.principal, uuid4())
    repo.prepare(ticket)
    repo.start(ticket, IDENTITY)
    statement, identity = {
        "account": (
            "UPDATE account.user_account SET authority_generation=authority_generation+1 "
            "WHERE user_id=:id",
            ticket.user_id,
        ),
        "device": (
            "UPDATE account.device SET revoked_at=clock_timestamp() WHERE device_id=:id",
            ticket.device_id,
        ),
        "session": (
            "UPDATE account.user_session SET revoked_at=clock_timestamp() WHERE session_id=:id",
            ticket.session_id,
        ),
        "expiry": (
            "SELECT pg_sleep_until(expires_at) FROM account.user_session WHERE session_id=:id",
            ticket.session_id,
        ),
    }[kind]
    with ThreadPoolExecutor(max_workers=1) as pool:
        if kind == "expiry":
            with item.sessions.begin() as writer:
                writer.execute(
                    text(
                        "UPDATE account.user_session SET expires_at=clock_timestamp()+"
                        "interval '1 second' WHERE session_id=:id"
                    ),
                    {"id": identity},
                )
        with item.sessions.begin() as writer:
            if kind == "expiry":
                writer.execute(
                    text("SELECT FROM account.user_session WHERE session_id=:id FOR UPDATE"),
                    {"id": identity},
                )
            else:
                writer.execute(text(statement), {"id": identity})
            pending = pool.submit(repo.require_current, ticket)
            _wait_for_waiter(writer)
            if kind == "expiry":
                writer.execute(text(statement), {"id": identity})
        with pytest.raises(ResourceAdmissionError, match="unauthorized"):
            pending.result(timeout=5)
    with pytest.raises(ResourceAdmissionError, match="unauthorized"):
        repo.renew(ticket, IDENTITY)
    repo.confirm(ticket, _closed())

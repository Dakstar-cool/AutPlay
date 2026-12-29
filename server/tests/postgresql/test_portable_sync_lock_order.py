"""A rebinding phone can transfer records while its journal is committing."""

from __future__ import annotations

from concurrent.futures import Future, ThreadPoolExecutor
from datetime import UTC, datetime
from pathlib import Path
from threading import Event
from time import monotonic, sleep
from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.application.sync import SyncService
from cryptography.hazmat.primitives.asymmetric import ec
from sqlalchemy import event, text

from .test_portable_account_data import EPOCH, _listening, _register
from .test_sync_runtime import _bind, _event


@pytest.mark.parametrize("operation", ["read", "write"])
def test_portable_records_during_bind_waiting_for_push_cursor(
    database_url: str, tmp_path: Path, operation: str
) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    cursor_locked, release_push = Event(), Event()
    sync = SyncService(engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
    record = _listening(uuid4(), uuid4(), datetime.now(UTC))

    def transfer() -> dict[str, object]:
        if operation == "read":
            return data.get(actor, "records", EPOCH, UUID(int=0))
        return data.put(actor, {"account_id": str(actor.user_id), "records": [record]})

    def pause_first_push(_conn: Any, _cursor: Any, statement: str, *_args: Any) -> None:
        if (
            not cursor_locked.is_set()
            and "FROM sync.device_sync_cursor" in statement
            and statement.endswith("FOR UPDATE")
        ):
            cursor_locked.set()
            assert release_push.wait(20), "push did not get released"

    try:
        body = _bind(sync, actor, uuid4())
        event.listen(engine, "after_cursor_execute", pause_first_push)
        create = _event(
            actor, uuid4(), 1, "USER_TRACK_REF_CREATED", "USER_TRACK_REF", {"title": "Offline"}
        )
        with (
            engine.connect().execution_options(isolation_level="AUTOCOMMIT") as observer,
            ThreadPoolExecutor(max_workers=3) as workers,
        ):

            def wait_for_blockers(count: int, future: Future[Any]) -> None:
                # Count only actual lock waits in this test's private database.
                deadline = monotonic() + 6
                while not future.done():
                    waiting = observer.scalar(
                        text(
                            "SELECT count(*) FROM pg_stat_activity "
                            "WHERE datname=current_database() "
                            "AND cardinality(pg_blocking_pids(pid))>0"
                        )
                    )
                    if waiting == count:
                        return
                    assert monotonic() < deadline, "worker did not reach its lock"
                    sleep(0.01)

            push = workers.submit(sync.push, actor, {**body, "events": [create]}, uuid4())
            try:
                assert cursor_locked.wait(5)
                bind = workers.submit(sync.bind, actor, body)
                wait_for_blockers(1, bind)
                assert not bind.done(), "bind must wait for the journal cursor"
                records = workers.submit(transfer)
                wait_for_blockers(2, records)
            finally:
                release_push.set()
            assert push.result(timeout=10)["acks"][0]["outcome"] == "APPLIED"
            assert bind.result(timeout=10) == body
            result = records.result(timeout=10)
            if operation == "read":
                assert result["records"] == []
            else:
                assert result["accepted"] == [record["record_id"]]
    finally:
        engine.dispose()

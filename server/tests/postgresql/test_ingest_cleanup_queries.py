"""Regression for serialized PostgreSQL cleanup of the same upload across attempts."""

import pytest
from autplay.adapters.postgresql.ingest_cleanup import PostgresIngestCleanupRepository
from autplay.adapters.postgresql.resource_upload_guard import upload_has_unclosed_writer
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.resource_execution import ExitKind, ProcessExitEvidence
from sqlalchemy import event

from .test_ingest_cleanup import IDENTITY, cleanup_ticket, finalized
from .test_vault_ingest_fence import IngestFixture, ingest

__all__ = ["ingest"]


@pytest.mark.usefixtures("internal_io_budget")
def test_cleanup_rechecks_successor_and_locks_upload_then_claim_once(
    ingest: IngestFixture,
) -> None:
    _, claim = finalized(ingest)
    repo = PostgresIngestCleanupRepository(ingest.sessions)
    first, successor = cleanup_ticket(claim), cleanup_ticket(claim)
    repo.prepare(first)
    repo.start(first, IDENTITY)
    repo.confirm(first, ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"e" * 32, 0, IDENTITY))
    repo.prepare(successor)

    engine = ingest.sessions.kw["bind"]
    locks: list[str] = []
    calls = 0

    def observe(_conn: object, _cursor: object, sql: str, *_args: object) -> None:
        nonlocal calls
        calls += 1
        if "FOR UPDATE" in sql:
            for table in ("vault.upload_session", "vault.ingest_cleanup_claim"):
                if table in sql:
                    locks.append(table)

    event.listen(engine, "before_cursor_execute", observe)
    try:
        with ingest.sessions() as session:
            assert upload_has_unclosed_writer(
                session, claim.claim_id, exclude_cleanup=first.execution_id
            )
            assert calls == 1
            assert not upload_has_unclosed_writer(
                session, claim.claim_id, exclude_cleanup=successor.execution_id
            )
            assert calls == 2
        with pytest.raises(ResourceAdmissionError, match="ingest_cleanup_busy"):
            repo.complete(claim, first.execution_id)
        assert locks == ["vault.upload_session", "vault.ingest_cleanup_claim"]
        repo.confirm(successor, ProcessExitEvidence(ExitKind.NOT_STARTED, b"n" * 32))
        locks.clear()
        repo.complete(claim, first.execution_id)
        assert locks == ["vault.upload_session", "vault.ingest_cleanup_claim"]
    finally:
        event.remove(engine, "before_cursor_execute", observe)
    assert repo.pending() == ()

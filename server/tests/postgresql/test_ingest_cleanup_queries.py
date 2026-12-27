"""Regression for serialized PostgreSQL cleanup of the same upload across attempts."""

from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.ingest_cleanup import PostgresIngestCleanupRepository
from autplay.adapters.postgresql.internal_io import internal_io_usage
from autplay.adapters.postgresql.models import UploadSessionRow
from autplay.adapters.postgresql.models.ingest_cleanup import IngestCleanupClaimRow
from autplay.adapters.postgresql.resource_limits import RESOURCE_ADMISSION_LOCK
from autplay.adapters.postgresql.resource_upload_guard import upload_has_unclosed_writer
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.resource_execution import ExecutionState, ExitKind, ProcessExitEvidence
from sqlalchemy import event, text

from .test_ingest_cleanup import IDENTITY, cleanup_ticket, finalized
from .test_vault_ingest_fence import IngestFixture, ingest

__all__ = ["ingest"]


@pytest.mark.usefixtures("internal_io_budget")
@pytest.mark.parametrize("target", ["upload", "claim"])
def test_busy_row_defers_new_cleanup_without_parking_admission(
    ingest: IngestFixture, target: str
) -> None:
    _, claim = finalized(ingest)
    ticket = cleanup_ticket(claim)
    repo = PostgresIngestCleanupRepository(ingest.sessions)
    with ThreadPoolExecutor(max_workers=1) as pool, ingest.sessions.begin() as hold:
        if target == "upload":
            hold.get_one(UploadSessionRow, claim.claim_id, with_for_update=True)
        else:
            hold.get_one(IngestCleanupClaimRow, claim.claim_id, with_for_update=True)
        # A blocking query could only succeed after the test transaction exits.
        with pytest.raises(ResourceAdmissionError, match="ingest_cleanup_busy"):
            pool.submit(repo.prepare, ticket).result(timeout=3)
        assert repo.status(ticket) is None
        assert internal_io_usage(hold) == 0
        assert repo.pending() == (claim.claim_id,) and repo.get(claim.claim_id) == claim
        with ingest.sessions.begin() as check:
            assert check.scalar(
                text("SELECT pg_try_advisory_xact_lock(:key)"), {"key": RESOURCE_ADMISSION_LOCK}
            )

    prepared = repo.prepare(ticket)
    assert prepared.state == ExecutionState.PREPARED
    with ThreadPoolExecutor(max_workers=1) as pool, ingest.sessions.begin() as hold:
        hold.get_one(UploadSessionRow, claim.claim_id, with_for_update=True)
        assert pool.submit(repo.prepare, ticket).result(timeout=3) == prepared
    repo.confirm(ticket, ProcessExitEvidence(ExitKind.NOT_STARTED, b"n" * 32))
    with pytest.raises(ResourceAdmissionError, match="ingest_cleanup_stale"):
        repo.prepare(replace(cleanup_ticket(claim), claim_id=uuid4()))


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

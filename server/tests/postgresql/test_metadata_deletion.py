"""PostgreSQL regressions for metadata cancellation at the library deletion boundary."""

from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from time import sleep
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.internal_io import internal_io_usage
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.library_runtime import LibraryRepository
from autplay.adapters.postgresql.metadata_execution import PostgresMetadataExecutionRepository
from autplay.adapters.postgresql.models import (
    JobRow,
    LibraryEntryRow,
    SyncEventRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.application.job_worker import JobLeaseLost
from autplay.application.music_library import MusicError
from autplay.application.sync import SyncService
from autplay.application.track_metadata import METADATA_JOB, TrackMetadataService
from autplay.domain.auth import Principal
from autplay.domain.jobs import JobError, LeaseTransition, RetryPolicy
from autplay.domain.library import StaleVersionError
from autplay.domain.resource_execution import ExecutionState, ExitKind, ProcessExitEvidence
from autplay.domain.track_metadata import FieldEvidence, album_group_document, album_group_for
from sqlalchemy import func, select, text
from sqlalchemy.orm import Session, sessionmaker

from .test_ingest_cleanup import IDENTITY
from .test_music_library import owner
from .test_sync_runtime import _bind, _event, _rehash
from .test_track_metadata import setup
from .test_track_metadata_acquisition import candidate, claim, native, publish_audio

ROUTES = ("track", "entry", "upsert", "repository")
POLICY = RetryPolicy(max_attempts=6)


@dataclass
class LibraryTrack:
    sessions: sessionmaker[Session]
    actor: Principal
    ref: UUID
    entry: UUID
    job_id: UUID
    metadata: TrackMetadataService
    sync: SyncService
    binding: dict[str, object]

    def job(self, job_id: UUID | None = None) -> JobRow:
        with self.sessions() as session:
            return session.get_one(JobRow, job_id or self.job_id)

    def publication(self) -> tuple[int, int]:
        with self.sessions() as session:
            row = session.get_one(TrackMetadataRow, self.ref)
            patches = session.scalar(
                select(func.count())
                .select_from(SyncEventRow)
                .where(
                    SyncEventRow.user_id == self.actor.user_id,
                    SyncEventRow.aggregate_id == self.ref,
                    SyncEventRow.event_type == "USER_TRACK_REF_PATCHED",
                )
            )
            assert patches is not None
            return row.revision, patches

    def change(self, route: str, *, restore: bool = False, stale: bool = False) -> None:
        with self.sessions.begin() as session:
            entry = session.get_one(LibraryEntryRow, self.entry)
            if route == "repository":
                repository = LibraryRepository(session)
                method = (
                    repository.restore_library_entry if restore else repository.remove_library_entry
                )
                method(
                    self.actor, self.entry, base_version=entry.row_version, now=datetime.now(UTC)
                )
                return
            track = route == "track"
            base = (
                session.get_one(UserTrackRefRow, self.ref).row_version
                if track
                else entry.row_version
            )
        upsert = route == "upsert"
        event = _event(
            self.actor,
            uuid4(),
            2 if restore else 1,
            "LIBRARY_ENTRY_UPSERTED" if upsert else "AGGREGATE_DELETED",
            "USER_TRACK_REF" if track else "LIBRARY_ENTRY",
            {"removed_at_ms": None if restore else 1_800_000_000_000} if upsert else {},
            base=base + 1 if stale else base,
        )
        event["aggregate_server_id"] = str(self.ref if track else self.entry)
        _rehash(event)
        request = {**self.binding, "events": [event]}
        result = self.sync.push(self.actor, request, uuid4())
        assert result["acks"][0]["outcome"] == ("CONFLICT" if stale else "APPLIED")
        if not stale:
            replay = self.sync.push(self.actor, request, uuid4())
            assert replay["acks"][0]["outcome"] == "DUPLICATE"

    def refresh(self) -> UUID:
        current = self.metadata.get(self.actor, self.ref)
        self.metadata.command(
            self.actor,
            self.ref,
            operation_id=uuid4(),
            action="REFRESH",
            expected_revision=current["revision"],
        )
        with self.sessions() as session:
            new = session.get_one(TrackMetadataRow, self.ref).job_id
            assert new is not None and new != self.job_id
            return new

    def assert_removed(self) -> None:
        before = self.publication()
        with pytest.raises(MusicError) as error:
            self.metadata.get(self.actor, self.ref)
        assert error.value.status_code == 404
        for _ in range(2):
            assert self.metadata.enqueue_missing(self.actor.user_id) == 0
        with self.sessions.begin() as session:
            assert not PostgresJobRepository(session).claim(
                worker_id="after-delete",
                supported=(METADATA_JOB,),
                lease_interval=timedelta(seconds=30),
                limit=1,
            )
        assert self.publication() == before


@pytest.fixture
def track(database_url: str) -> Iterator[LibraryTrack]:
    engine, sessions, actor, ref, service = setup(database_url)
    try:
        publish_audio(sessions, actor, ref)
        service.accept_acquisition(actor, ref, operation_id=uuid4(), evidence=native())
        with sessions() as session:
            job_id = session.get_one(TrackMetadataRow, ref).job_id
            entry = session.scalars(
                select(LibraryEntryRow.library_entry_id).where(
                    LibraryEntryRow.user_track_ref_id == ref, LibraryEntryRow.removed_at.is_(None)
                )
            ).one()
        assert job_id is not None
        sync = SyncService(engine, cursor_secret=uuid4().bytes * 2)
        yield LibraryTrack(
            sessions, actor, ref, entry, job_id, service, sync, _bind(sync, actor, uuid4())
        )
    finally:
        engine.dispose()


@pytest.mark.parametrize("route", ROUTES)
@pytest.mark.parametrize("retry", [False, True], ids=("queued", "retry_wait"))
def test_removal_cancels_pending_metadata(track: LibraryTrack, route: str, retry: bool) -> None:
    if retry:
        lease, _ = claim(track.sessions)
        with track.sessions.begin() as session:
            result = PostgresJobRepository(session).fail_retryable(
                lease.fence, JobError("provider_busy", {"retry_after_seconds": 60}), POLICY
            )
            assert result == LeaseTransition.APPLIED
    assert track.job().state == ("RETRY_WAIT" if retry else "QUEUED")
    before = track.publication()
    track.change(route)
    assert track.job().state == "CANCELLED"
    assert track.job().attempt_count == int(retry)
    track.assert_removed()
    assert track.publication() == before


@pytest.mark.parametrize("route", ROUTES)
def test_finished_metadata_is_not_republished_after_removal(
    track: LibraryTrack, route: str
) -> None:
    lease, _ = claim(track.sessions)
    with track.sessions.begin() as session:
        closed = PostgresJobRepository(session).fail_terminal(
            lease.fence, JobError("metadata_child_failed", {})
        )
        assert closed == LeaseTransition.APPLIED
    # A worker can exit before it publishes a final metadata state. The sweep must
    # not turn that stale state into a new reference revision after deletion.
    assert track.job().state == "FAILED"
    before = track.publication()
    track.change(route)
    track.assert_removed()
    assert track.publication() == before
    assert track.job().state == "FAILED"


@pytest.mark.parametrize("route", ("track", "entry"))
def test_expired_running_metadata_cannot_return_to_retry_wait(
    track: LibraryTrack, route: str
) -> None:
    with track.sessions.begin() as session:
        lease = PostgresJobRepository(session).claim(
            worker_id="expired-metadata",
            supported=(METADATA_JOB,),
            lease_interval=timedelta(seconds=1),
            limit=1,
        )[0]
        assert lease.fence.job_id == track.job_id
    track.change(route)
    # Observe natural lease expiry. No backdating of jobs or attempts.
    with track.sessions() as session:
        now = session.scalar(select(func.clock_timestamp()))
        assert isinstance(now, datetime)
        wait = (lease.lease_deadline - now).total_seconds()
    sleep(max(wait, 0) + 0.05)
    with track.sessions.begin() as session:
        PostgresJobRepository(session).recover_expired(
            supported=(METADATA_JOB,), limit=1, policy=POLICY
        )
    job = track.job()
    assert job.state == "CANCELLED" and job.attempt_count == 1
    track.assert_removed()


@pytest.mark.parametrize("path", ("repository", "upsert", "readd"))
def test_restored_track_rejects_late_first_result_and_accepts_refresh(
    track: LibraryTrack,
    internal_io_budget: None,
    path: str,
) -> None:
    with track.sessions.begin() as session:
        session.execute(text("UPDATE account.internal_io_policy SET workload_version=3"))
    lease, context = claim(track.sessions)
    repository = PostgresMetadataExecutionRepository(track.sessions)
    ticket = repository.plan(track.ref, 1, lease.fence, uuid4())
    repository.prepare(ticket)
    running = repository.start(ticket, IDENTITY)
    stale = TrackMetadataService(track.sessions, execution=running)
    before = track.publication()
    try:
        track.change("entry" if path == "readd" else path)
        assert track.job().cancel_requested_at is not None
        if path == "readd":
            with track.sessions.begin() as session:
                entry = LibraryRepository(session).add_library_entry(
                    track.actor,
                    library_entry_id=uuid4(),
                    user_track_ref_id=track.ref,
                    source="RESTORE",
                    availability_status="VAULT",
                    now=datetime.now(UTC),
                )
                assert entry != track.entry
        else:
            track.change(path, restore=True)
        # Even with a live entry again, the old execution cannot publish or renew.
        with pytest.raises(JobLeaseLost):
            repository.renew(ticket, IDENTITY)
        with pytest.raises(JobLeaseLost):
            stale.apply_worker(
                track.ref,
                1,
                context,
                fields={"album": "Late"},
                state="READY",
                evidence=FieldEvidence("MUSICBRAINZ", "release:old", datetime.now(UTC).isoformat()),
            )
        assert track.publication() == before
    finally:
        proof = ProcessExitEvidence(ExitKind.PROCESS_EXIT, b"x" * 32, 0, IDENTITY)
        assert repository.confirm(ticket, proof).state == ExecutionState.CLOSED
    with track.sessions.begin() as session:
        assert internal_io_usage(session) == 0
        result = PostgresJobRepository(session).fail_retryable(
            lease.fence, JobError("provider_busy", {}), POLICY
        )
        assert result == LeaseTransition.CANCELLED
    assert track.job().state == "CANCELLED"
    new = track.refresh()
    assert track.job(new).state == "QUEUED"
    current, fresh = claim(track.sessions)
    assert current.fence.job_id == new and current.payload["generation"] == 2
    track.metadata.apply_worker(
        track.ref,
        2,
        fresh,
        fields={"album": "Current"},
        state="READY",
        audio_variant_id=ticket.audio.audio_variant_id if ticket.audio else None,
        evidence=FieldEvidence("EMBEDDED", "sha256:test", datetime.now(UTC).isoformat()),
    )
    with track.sessions.begin() as session:
        assert PostgresJobRepository(session).complete(current.fence) == LeaseTransition.APPLIED
    assert track.metadata.get(track.actor, track.ref)["fields"]["album"] == "Current"
    assert track.metadata.enqueue_missing(track.actor.user_id) == 0


def test_removal_reaches_all_generations_but_keeps_other_tracks(
    track: LibraryTrack,
) -> None:
    old, _ = claim(track.sessions)
    newer = track.refresh()
    assert track.job().state == "RUNNING" and track.job(newer).state == "QUEUED"
    with track.sessions.begin() as session:
        second = UserTrackRefRow(
            user_id=track.actor.user_id, raw_title="Other", resolution_status="UNRESOLVED"
        )
        session.add(second)
        session.flush()
        LibraryRepository(session).add_library_entry(
            track.actor,
            library_entry_id=uuid4(),
            user_track_ref_id=second.user_track_ref_id,
            source="IMPORT",
            availability_status="LOCAL",
            now=datetime.now(UTC),
        )
    assert track.metadata.enqueue_missing(track.actor.user_id) == 1
    with track.sessions() as session:
        unaffected = session.get_one(TrackMetadataRow, second.user_track_ref_id).job_id
        assert unaffected
    track.change("repository")
    assert track.job(newer).state == "CANCELLED"
    assert track.job().cancel_requested_at is not None
    with track.sessions.begin() as session:
        assert PostgresJobRepository(session).complete(old.fence) == LeaseTransition.CANCELLED
    assert track.job().state == "CANCELLED"
    assert track.job(unaffected).state == "QUEUED"
    selected, _ = claim(track.sessions)
    assert selected.fence.job_id == unaffected


@pytest.mark.parametrize("route", ("entry", "track", "upsert"))
def test_rejected_sync_does_not_cancel_metadata(track: LibraryTrack, route: str) -> None:
    track.change(route, stale=True)
    assert track.job().state == "QUEUED" and track.job().cancel_requested_at is None
    lease, _ = claim(track.sessions)
    assert lease.fence.job_id == track.job_id


def test_foreign_removal_does_not_cancel_metadata(track: LibraryTrack) -> None:
    other = owner(track.sessions)
    with track.sessions.begin() as session, pytest.raises(StaleVersionError):
        version = session.get_one(LibraryEntryRow, track.entry).row_version
        LibraryRepository(session).remove_library_entry(
            other, track.entry, base_version=version, now=datetime.now(UTC)
        )
    assert track.job().state == "QUEUED" and track.job().cancel_requested_at is None


@pytest.mark.parametrize("route", ROUTES)
def test_catalog_backfill_uses_only_current_library_entries(
    track: LibraryTrack, route: str
) -> None:
    lease, context = claim(track.sessions)
    chosen = candidate()
    proof = FieldEvidence(
        "MUSICBRAINZ", chosen.source_id, datetime.now(UTC).isoformat(), locked=True
    )
    group = album_group_for(chosen, proof)
    assert group is not None
    track.metadata.apply_worker(
        track.ref,
        1,
        context,
        fields={**chosen.fields, "mb_recording_id": str(uuid4())},
        evidence=proof,
        album_group=album_group_document(group),
        explicit_selection=True,
        state="READY",
    )
    with track.sessions.begin() as session:
        assert PostgresJobRepository(session).complete(lease.fence) == LeaseTransition.APPLIED

    def page(*, apply: bool = False) -> dict[str, object]:
        with track.sessions.begin() as session:
            return track.metadata.catalog_backfill_page(
                session, track.actor.user_id, after=None, limit=1, apply=apply
            )

    assert page()["eligible"] == 1
    track.change(route)
    before = track.publication()
    for apply in (False, True):
        counts = page(apply=apply)
        assert counts["scanned"] == counts["eligible"] == counts["queued"] == 0
        assert counts["next_cursor"] is None
    assert track.publication() == before
    if route in {"upsert", "repository"}:
        track.change(route, restore=True)
        assert page()["eligible"] == 1
        assert page(apply=True)["queued"] == 1
        assert page(apply=True)["queued"] == 0


def _upsert_removed_at(track: LibraryTrack, value: bool | None) -> None:
    with track.sessions() as session:
        version = session.get_one(LibraryEntryRow, track.entry).row_version
    # The legacy tombstone was not created by this device. Its first event is sequence 1.
    event = _event(
        track.actor,
        uuid4(),
        1,
        "LIBRARY_ENTRY_UPSERTED",
        "LIBRARY_ENTRY",
        {"removed_at_ms": value},
        base=version,
    )
    event["aggregate_server_id"] = str(track.entry)
    _rehash(event)
    result = track.sync.push(track.actor, {**track.binding, "events": [event]}, uuid4())
    ack = result["acks"][0]
    if value is None:
        assert ack["outcome"] == "APPLIED"
    else:
        assert ack["outcome"] == "REJECTED"
        assert ack["error"]["code"] == "REQUEST_VALIDATION_FAILED"
        with track.sessions() as session:
            entry = session.get_one(LibraryEntryRow, track.entry)
            assert entry.removed_at is None and entry.row_version == version


@pytest.mark.parametrize("path", ("sweep", "repository", "upsert", "readd"))
def test_legacy_tombstone_fences_queued_metadata(track: LibraryTrack, path: str) -> None:
    before = track.publication()
    with track.sessions.begin() as session:
        # Simulate the old version that removed the entry without cancelling the job.
        entry = session.get_one(LibraryEntryRow, track.entry)
        entry.removed_at = entry.updated_at = datetime.now(UTC)
        entry.row_version += 1
    assert track.job().state == "QUEUED" and track.job().cancel_requested_at is None
    if path == "sweep":
        assert track.metadata.enqueue_missing(track.actor.user_id) == 0
    elif path == "repository":
        track.change("repository", restore=True)
    elif path == "upsert":
        _upsert_removed_at(track, None)
    else:
        with track.sessions.begin() as session:
            restored = LibraryRepository(session).add_library_entry(
                track.actor,
                library_entry_id=uuid4(),
                user_track_ref_id=track.ref,
                source="RESTORE",
                availability_status="VAULT",
                now=datetime.now(UTC),
            )
            assert restored != track.entry
    # Observe the old job before any other maintenance or explicit refresh.
    job = track.job()
    assert job.state == "CANCELLED" and job.attempt_count == 0
    if path == "sweep":
        track.assert_removed()
        assert track.publication() == before
    else:
        track.metadata.get(track.actor, track.ref)


@pytest.mark.parametrize("value", [False, True])
def test_boolean_removal_cannot_cancel_metadata(track: LibraryTrack, value: bool) -> None:
    before = track.publication()
    _upsert_removed_at(track, value)
    job = track.job()
    assert job.state == "QUEUED" and job.cancel_requested_at is None
    assert track.publication() == before

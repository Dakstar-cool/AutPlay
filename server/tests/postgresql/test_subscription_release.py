"""Only synthetic provider approvals are exercised here. No live policy is selected."""

import asyncio
import os
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.models import FollowAdditionRow, FollowPolicyRow, JobRow
from autplay.adapters.postgresql.models.catalogue_context import CatalogBrowsePageRow
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_library import MusicError
from autplay.application.subscription_release import ApprovedReleaseTrack, follow_consumer
from autplay.domain.auth import Principal
from autplay.domain.dispatch import ingest_priority
from sqlalchemy import select

from .test_acquisition_authority import Provider
from .test_catalogue_context import card
from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


def _approval(
    admission: AdmissionHarness, actor: Principal
) -> tuple[InternetMusicService, ApprovedReleaseTrack, ApprovedReleaseTrack]:
    follows = ArtistSubscriptions(admission.sessions)
    service = InternetMusicService(admission.sessions, object(), Provider())
    now = datetime.now(UTC)
    a, b = uuid4(), uuid4()
    ids = [
        UUID(str(follows.state(actor, artist, subscribe=True)["subscription_id"]))
        for artist in (a, b)
    ]
    edition = replace(
        card(),
        title="Track 0",
        recording_title="Track 0",
        duration_ms=150000,
        release_date=now.date().isoformat(),
    )
    assert edition.release_mbid
    receipt = uuid4()
    with admission.sessions.begin() as s:
        s.add(FollowPolicyRow(user_id=actor.user_id, enabled=True, provider="YouTube"))
        PostgresCatalogueContextRepository(s).create(actor.user_id, receipt, edition, now)
        for artist in (a, b):
            s.add(
                CatalogBrowsePageRow(
                    page_key=f"musicbrainz:artist-overview-v1:{artist}",
                    observed_at=now,
                    document={
                        "latest": [
                            {
                                "release_id": str(edition.release_mbid),
                                "release_date": edition.release_date,
                            }
                        ]
                    },
                )
            )
    search = UUID(service.search(actor, "Artist Track 0", uuid4(), receipt)["search_id"])
    track = ApprovedReleaseTrack(
        actor.user_id,
        ids[0],
        a,
        edition.release_mbid,
        edition.recording_mbid,
        "YouTube",
        "candidate00",
        search,
        now + timedelta(minutes=5),
        policy_revision=1,
        guest=False,
        reissue=False,
    )
    return service, track, replace(track, artist=b, subscription=ids[1])


@pytest.mark.parametrize("manual", [False, True])
def test_shared_follow_only_controls_its_own_work(
    admission: AdmissionHarness, manual: bool
) -> None:
    actor = admission.actor()
    second = admission.actor(actor.user_id)
    service, track, other = _approval(admission, actor)
    follows = ArtistSubscriptions(admission.sessions)
    a, b = track.artist, other.artist
    ids = [track.subscription, other.subscription]
    search = track.search
    now = datetime.now(UTC)
    for denied in (
        replace(track, policy_revision=2),
        replace(track, guest=True),
        replace(track, reissue=True),
        replace(track, owner=uuid4()),
        replace(track, recording=uuid4()),
        replace(track, provider="none"),
        replace(track, subscription=uuid4()),
        replace(track, expires_at=now),
        replace(track, release=uuid4()),
        replace(track, candidate="candidate01"),
    ):
        with pytest.raises(MusicError, match="release_not_authorized"):
            service.select_followed(actor, denied)
    with admission.sessions() as s:
        assert not s.scalar(select(JobRow))
    first = service.select_followed(actor, track)
    assert service.select_followed(second, track) == first
    assert service.select_followed(second, other) == first
    with admission.sessions() as s:
        job = s.scalars(select(JobRow)).one()
        assert job.priority == 4 and ingest_priority(job.priority) == 3
        assert isinstance(job.checkpoint, dict)
        assert job.checkpoint["catalogue_consumers"] == [follow_consumer(i) for i in ids]
    follows.state(second, a, subscribe=False, expected=ids[0])
    with pytest.raises(MusicError):
        service.select_followed(actor, track)
    assert service.select_followed(actor, other) == first
    if manual:
        assert service.select(actor, search, "candidate00") == first
    follows.state(actor, b, subscribe=False, expected=ids[1])
    with pytest.raises(MusicError):
        service.select_followed(actor, other)
    with admission.sessions() as s:
        job = s.scalars(select(JobRow)).one()
        assert (job.state, job.priority) == (("QUEUED", 2) if manual else ("CANCELLED", 4))


@pytest.mark.skipif(os.name != "nt", reason="Windows Job Object and local synthetic provider")
@pytest.mark.parametrize("when", ["handoff", "manual", "prepared", "expired", "ready"])
def test_follow_release_after_provider_exit(
    admission: AdmissionHarness, tmp_path: Path, when: str
) -> None:
    from autplay.adapters.filesystem.vault import FilesystemVaultStorage
    from autplay.adapters.postgresql.internet_acquisition import (
        PostgresInternetAcquisitionRepository,
    )
    from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
    from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
    from autplay.adapters.postgresql.models import (
        AudioVariantRow,
        InternetAcquisitionRow,
        UploadSessionRow,
    )
    from autplay.adapters.postgresql.vault_uow import (
        SqlAlchemyVaultUnitOfWorkFactory,
        TransactionalIngestRepository,
    )
    from autplay.adapters.windows_process_tree import WindowsJobTree
    from autplay.application.internet_acquisition import ControlledInternetAcquisitionHandler
    from autplay.application.internet_music import INTERNET_ACQUIRE_JOB
    from autplay.application.job_worker import JobHandlerRegistry, JobWorker, WorkerOutcome
    from autplay.domain.jobs import LeaseTransition
    from autplay.domain.vault import VaultLimits
    from autplay.runtime.provider_io import ProviderIoExecutor
    from autplay.runtime.vault_io import VaultIoCoordinator
    from provider_download_support import local_provider

    from .test_vault_ingest_fence import EVIDENCE, INGEST, METADATA

    admission.budget(transfers=1)
    actor = admission.actor()
    second = admission.actor(actor.user_id)
    service, one, two = _approval(admission, actor)
    follows = ArtistSubscriptions(admission.sessions)
    selected = service.select_followed(actor, one)
    identity = UUID(selected["acquisition_id"])
    assert service.select_followed(second, two) == selected
    storage = FilesystemVaultStorage(tmp_path)
    coordinator = VaultIoCoordinator(admission.service, maximum=1)
    coordinator.start()
    # Synthetic bytes and fixture metadata exercise publication, not codec detection.
    payload = b"synthetic release" * 2048
    try:
        with local_provider(payload) as provider:
            handler = ControlledInternetAcquisitionHandler(
                PostgresInternetAcquisitionRepository(admission.sessions),
                admission.service,
                ProviderIoExecutor(
                    coordinator,
                    root=tmp_path,
                    limits=VaultLimits(),
                    tree_factory=WindowsJobTree,
                    launch=provider.launch,
                ),
            )
            worker = JobWorker(
                uow_factory=SqlAlchemyJobUnitOfWorkFactory(admission.sessions),
                worker_id="follow",
                registry=JobHandlerRegistry({INTERNET_ACQUIRE_JOB: handler}),
            )
            tick = worker.run_once()
            if tick.outcome is not WorkerOutcome.COMPLETED:
                with admission.sessions() as s:
                    job = s.get_one(JobRow, s.get_one(InternetAcquisitionRow, identity).job_id)
                    pytest.fail(
                        f"local provider: {tick.outcome}, code={job.error_code}, "
                        f"requested={provider.requested.is_set()}"
                    )
            assert provider.requested.is_set()
    finally:
        assert not asyncio.run(coordinator.shutdown())
    with admission.sessions() as s:
        assert not s.scalar(select(FollowAdditionRow))
        source = s.get_one(InternetAcquisitionRow, identity)
        parent = s.get_one(JobRow, source.job_id)
        assert parent.state == "COMPLETED" and parent.priority == 4
        assert source.upload_id
        upload_id = source.upload_id
        upload = s.get_one(UploadSessionRow, upload_id)
        assert upload.job_id and s.get_one(JobRow, upload.job_id).priority == 3
    follows.state(second, one.artist, subscribe=False, expected=one.subscription)
    assert service.select_followed(second, two)["acquisition_id"] == str(identity)
    if when == "manual":
        assert service.select(actor, one.search, one.candidate)["acquisition_id"] == str(identity)
    if when in {"handoff", "manual"}:
        follows.state(actor, two.artist, subscribe=False, expected=two.subscription)
    with admission.sessions.begin() as s:
        lease = PostgresJobRepository(s).claim(
            worker_id="vault", supported=(INGEST,), lease_interval=timedelta(minutes=1), limit=1
        )[0]
    repository = TransactionalIngestRepository(SqlAlchemyVaultUnitOfWorkFactory(admission.sessions))
    if when == "handoff":
        with pytest.raises(MusicError, match="music_search_expired"):
            service.select(actor, one.search, one.candidate)
    started = repository.start_ingest(upload_id, lease.fence.job_id, fence=lease.fence)
    if when == "handoff":
        assert started is None
        with admission.sessions() as s:
            assert s.get_one(UploadSessionRow, upload_id).state == "QUARANTINED"
            assert s.scalar(select(AudioVariantRow)) is None
            assert s.scalar(select(FollowAdditionRow)) is None
        assert service.status(actor, identity)["error_code"] == "music_acquisition_cancelled"
        return
    assert started
    verified = storage.verify_staging(started.staging_key)
    assert repository.prepare_commit(started, verified, METADATA, EVIDENCE) == "PUBLISH"
    committed = storage.commit_staging(started.staging_key, verified)
    if when in {"prepared", "expired"}:
        if when == "prepared":
            follows.state(actor, two.artist, subscribe=False, expected=two.subscription)
        else:
            with admission.sessions.begin() as s:
                pending = s.get_one(JobRow, parent.job_id)
                assert isinstance(pending.checkpoint, dict)
                pending.checkpoint = {
                    **pending.checkpoint,
                    "follow_until": {follow_consumer(two.subscription): 0},
                }
        assert not repository.finalize_published(
            started, committed.storage_key, METADATA, EVIDENCE, reused=False
        )
        with admission.sessions() as s:
            assert s.scalar(select(AudioVariantRow)) is None
            assert s.scalar(select(FollowAdditionRow)) is None
        if when == "prepared":
            assert service.status(second, identity)["error_code"] == "music_acquisition_cancelled"
        else:
            assert service.status(second, identity)["state"] == "FAILED"
        return
    assert repository.finalize_published(
        started, committed.storage_key, METADATA, EVIDENCE, reused=False
    )
    with admission.sessions.begin() as s:
        assert PostgresJobRepository(s).complete(lease.fence) is LeaseTransition.APPLIED
    if when == "ready":
        follows.state(actor, two.artist, subscribe=False, expected=two.subscription)
    assert service.status(second, identity)["state"] == "READY"
    with admission.sessions() as s:
        assert s.scalars(select(AudioVariantRow)).one().validation_status == "VALID"
        assert s.scalars(select(UploadSessionRow)).one().state == "COMMITTED"
        if when == "ready":
            event = s.scalars(select(FollowAdditionRow)).one()
            assert event.user_id == actor.user_id and event.request_id == identity
            assert event.track_id == source.user_track_ref_id
        else:
            assert s.scalar(select(FollowAdditionRow)) is None


def test_follow_approval_expires_before_bytes_and_cannot_be_extended_by_worker(
    admission: AdmissionHarness,
) -> None:
    from autplay.adapters.postgresql.internet_acquisition import (
        PostgresInternetAcquisitionRepository,
    )
    from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
    from autplay.application.internet_music import INTERNET_ACQUIRE_JOB
    from autplay.domain.jobs import TerminalJobError
    from autplay.domain.resource_admission import AcquisitionClaim, ResourceAdmissionError

    actor = admission.actor()
    service, one, two = _approval(admission, actor)
    identity = UUID(service.select_followed(actor, one)["acquisition_id"])
    service.select_followed(actor, two)
    admission.budget()
    with admission.sessions.begin() as s:
        repo = PostgresJobRepository(s)
        lease = repo.claim(
            worker_id="follow",
            supported=(INTERNET_ACQUIRE_JOB,),
            lease_interval=timedelta(minutes=1),
            limit=1,
        )[0]
        job = s.get_one(JobRow, lease.fence.job_id)
        assert isinstance(job.checkpoint, dict)
        deadlines = job.checkpoint.get("follow_until")
        assert isinstance(deadlines, dict)
        assert deadlines[follow_consumer(one.subscription)] == int(
            one.expires_at.timestamp() * 1000
        )
        # Simulate one expired grant while the second consumer is still valid.
        first_key = follow_consumer(one.subscription)
        second_key = follow_consumer(two.subscription)
        job.checkpoint = {
            **job.checkpoint,
            "follow_until": {first_key: 0, second_key: int(two.expires_at.timestamp() * 1000)},
        }
    claim = AcquisitionClaim(lease.fence, "INTERNET_ACQUISITION", identity)
    from autplay.adapters.postgresql.resource_authority import ResourceAuthorityGate

    with admission.sessions.begin() as s:
        ResourceAuthorityGate(s, automatic_acquisition_enabled=False).authenticate_acquisition(
            claim, datetime.now(UTC)
        )
    ArtistSubscriptions(admission.sessions).state(
        actor, two.artist, subscribe=False, expected=two.subscription
    )
    with pytest.raises(ResourceAdmissionError):
        admission.service.acquire_worker(claim)
    with admission.sessions.begin() as s:
        assert PostgresJobRepository(s).save_checkpoint(
            lease.fence,
            {"stage": "test", "follow_until": {first_key: 9999999999999}},
            progress_current=None,
            progress_total=None,
        )
    with admission.sessions() as s:
        row = s.get_one(JobRow, lease.fence.job_id)
        assert isinstance(row.checkpoint, dict) and row.checkpoint["follow_until"] == {first_key: 0}
    with pytest.raises(TerminalJobError):
        PostgresInternetAcquisitionRepository(admission.sessions).prepare(claim)
    # A separate manual request for the track keeps its own authority.
    assert service.select(actor, one.search, one.candidate)["acquisition_id"] == str(identity)
    with admission.sessions() as s:
        row = s.get_one(JobRow, lease.fence.job_id)
        assert isinstance(row.checkpoint, dict) and "follow_until" not in row.checkpoint
    assert admission.service.acquire_worker(claim).operation.fence is not None

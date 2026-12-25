"""Exercise each queue route against real jobs, replay and owner-Vault publication."""

import json
import time
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from unittest.mock import Mock, patch
from uuid import UUID, uuid4

import pytest
from sqlalchemy import select

from autplay.adapters.postgresql.internet_acquisition import PostgresInternetAcquisitionRepository
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    InternetAcquisitionRow,
    JobRow,
    LibraryEntryRow,
    UserAccountRow,
    UserTrackRefRow,
    VaultObjectRow,
)
from autplay.adapters.postgresql.models.playlist import (
    ImportedTrackReferenceRow,
    PlaylistEntryRow,
    PlaylistRow,
)
from autplay.adapters.postgresql.popular_releases import PostgresPopularReleaseQueue
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB, InternetMusicService
from autplay.application.job_worker import JobHandler, JobHandlerRegistry, JobWorker, WorkerOutcome
from autplay.application.playlist_vault import (
    PLAYLIST_TRACK,
    PlaylistVaultHandler,
    enqueue_playlist_track,
)
from autplay.application.popular_releases import POPULAR_RELEASE_JOB, PopularReleaseHandler
from autplay.application.shared_acquisition import SharedAcquisition
from autplay.domain.auth import AccountRole
from autplay.domain.popular_releases import ReleasePolicy, ReleaseSignal, ReleaseTrack
from autplay.entrypoints.music_http import SelectBody
from autplay.entrypoints.music_worker import MusicSourceRouter

from .test_acquisition_authority import Provider
from .test_resource_admission_runtime import AdmissionHarness, admission, present
from .test_track_metadata_acquisition import publish_audio

__all__ = ["admission"]


@pytest.mark.parametrize("route", ["phone", "phone_fallback", "bar", "playlist", "release"])
def test_agent_wait_and_owner_publication(
    admission: AdmissionHarness, tmp_path: Path, route: str
) -> None:
    sessions = admission.sessions
    actor = replace(admission.actor(), role=AccountRole.OWNER)
    with sessions.begin() as s:
        s.get_one(UserAccountRow, actor.user_id).role = "OWNER"
    agent = SharedAcquisition(tmp_path, actor.user_id, sessions)
    sources = ["jamendo", "hitmo"] if route == "bar" else ["jamendo"]
    recording = str(uuid4())
    song = {
        "artist": "Artist",
        "title": "Original",
        "duration_ms": 180000,
    }
    (tmp_path / "agent.json").write_text(
        json.dumps(
            {
                "schema_version": 1,
                "catalogue_version": 1,
                "catalogue_execution_version": 1,
                "catalogue_cancel_version": 1,
                "sources": sources,
                "search_bar_version": 1,
                "shared_acquisition_version": 1,
                "authorized_sources": sources,
                "last_seen_unix": time.time(),
            }
        )
    )
    provider = Mock(spec=Provider)
    provider.search.return_value = [dict(song, provider="YouTube", candidate_id="candidate00")]
    lookup = Mock(return_value=[dict(song, _recording_mbid=recording)])
    if route == "phone_fallback":
        provider.search.side_effect = RuntimeError("metadata unavailable")
    service = InternetMusicService(
        sessions, object(), provider, agent=agent, recording_lookup=lookup
    )
    native = Mock(side_effect=AssertionError("native provider must not run"))
    router: JobHandler
    identity = uuid4()
    if route in {"phone", "phone_fallback", "bar"}:
        request = uuid4()
        with patch.object(agent.control, "search_sources", return_value={"hitmo": [song]}) as find:
            search = service.search(actor, "Original", request, search_bar=route == "bar")
            assert service.search(actor, "Original", request, search_bar=route == "bar") == search
            assert find.call_count == int(route == "bar")
        assert search["candidates"][0]["provider"] == ("Hitmo" if route == "bar" else "AutPlay")
        assert "_search_source" not in search["candidates"][0]
        if route == "bar":
            provider.search.assert_not_called()
        assert "_recording_mbid" not in search["candidates"][0]
        assert lookup.call_count == int(route == "phone_fallback")
        candidate = SelectBody(
            search_id=request, candidate_id=search["candidates"][0]["candidate_id"]
        )
        selection = service.select(actor, request, candidate.candidate_id)
        identity = UUID(selection["acquisition_id"])
        replay = service.select(actor, request, candidate.candidate_id)
        assert replay["acquisition_id"] == str(identity)
        router = MusicSourceRouter(native, PostgresInternetAcquisitionRepository(sessions), agent)
        key = INTERNET_ACQUIRE_JOB
    elif route == "playlist":
        with sessions.begin() as s:
            playlist = PlaylistRow(name="Fixture", owner_user_id=actor.user_id)
            member = UserTrackRefRow(
                user_id=actor.user_id,
                raw_artist="Artist",
                raw_title="Original",
                raw_duration_ms=180000,
                resolution_status="UNRESOLVED",
            )
            s.add_all([playlist, member])
            s.flush()
            identity = member.user_track_ref_id
            s.add(
                PlaylistEntryRow(
                    playlist_id=playlist.playlist_id,
                    user_track_ref_id=identity,
                    position_key="A",
                    added_by_user_id=actor.user_id,
                )
            )
            s.flush()
            enqueue_playlist_track(s, actor.user_id, playlist.playlist_id, identity, complete=False)
        router = PlaylistVaultHandler(
            sessions, native, native, agent=agent, authorize=lambda: actor
        )
        key = PLAYLIST_TRACK
    else:
        now = datetime.now(UTC)
        track = ReleaseTrack(
            "Artist",
            "Original",
            "apple:1",
            (ReleaseSignal("apple", "apple", rank=1),),
            first_released_on=now.date(),
            duration_ms=180000,
            recording_mbid=recording,
            agent_route=True,
        )
        queue = PostgresPopularReleaseQueue(sessions, actor.user_id)
        assert queue.enqueue([track], ReleasePolicy(), now)[track.key] == "queued"
        assert queue.enqueue([track], ReleasePolicy(), now)[track.key] == "already_scheduled"
        router = PopularReleaseHandler(
            owner=actor.user_id,
            search=native,
            acquire=native,
            present=queue.present,
            authorize=lambda: actor,
            enabled=lambda: True,
            agent=agent,
        )
        key = POPULAR_RELEASE_JOB
    worker = JobWorker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
        worker_id="agent-test",
        registry=JobHandlerRegistry({key: router}),
    )
    tick = worker.run_once()
    with sessions.begin() as s:
        job = s.scalars(select(JobRow).where(JobRow.job_type == key.job_type)).one()
        job_id = job.job_id
        assert tick.outcome is WorkerOutcome.RESOURCE_WAIT, job.error_code
        assert job.resource_wait_count == 1 and job.state == "RETRY_WAIT"
        ref = UserTrackRefRow(
            user_id=actor.user_id,
            raw_artist="Artist",
            raw_title="Original",
            resolution_status="UNRESOLVED",
        )
        s.add(ref)
        s.flush()
        ref_id = ref.user_track_ref_id
        s.add(
            LibraryEntryRow(
                user_id=actor.user_id,
                user_track_ref_id=ref_id,
                source="IMPORT",
                availability_status="LOCAL",
            )
        )
        job.scheduled_at = datetime.now(UTC) - timedelta(seconds=1)
    variant = publish_audio(sessions, actor, ref_id)
    with sessions() as s:
        digest = present(
            s.scalar(
                select(VaultObjectRow.sha256)
                .join(
                    AudioVariantRow,
                    AudioVariantRow.vault_object_id == VaultObjectRow.vault_object_id,
                )
                .where(AudioVariantRow.audio_variant_id == variant)
            )
        )
    (command,) = (tmp_path / "requests").glob("*.json")
    tsv = (tmp_path / "playlists" / command.with_suffix(".txt").name).read_text()
    request_id, artist, title, _, duration, mbid = tsv.splitlines()[1].split("\t")
    assert (artist, title, duration) == ("Artist", "Original", "180000")
    assert mbid == (recording if route in {"phone_fallback", "release"} else "")
    result = tmp_path / "catalogue-results" / command.name
    result.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "finished_unix": time.time(),
                "receipts": {request_id: dict(song, provider="jamendo", sha256=digest.hex())},
            }
        )
    )
    tick = worker.run_once()
    native.assert_not_called()
    with sessions() as s:
        job = s.get_one(JobRow, job_id)
        assert tick.outcome is WorkerOutcome.COMPLETED, job.error_code
        actual = s.get_one(AudioVariantRow, variant).recording_id
        if route == "release":
            assert isinstance(job.checkpoint, dict)
            assert job.checkpoint["recording_id"] == str(actual)
            return
        if route == "playlist":
            link = s.get_one(ImportedTrackReferenceRow, identity)
            assert link.source_recording_id == actual
            return
        source = s.get_one(InternetAcquisitionRow, identity)
        assert source.state == "READY" and source.user_track_ref_id == ref_id
        assert source.audio_variant_id == variant and source.upload_id is None
    assert service.status(actor, identity)["state"] == "READY"

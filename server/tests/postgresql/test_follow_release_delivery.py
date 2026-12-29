"""Two device sessions, an offline MusicBrainz response and generated PCM in a private Vault."""

import json
from contextlib import nullcontext
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any, cast
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.internet_music import InternetMusicProvider
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.internet_acquisition import PostgresInternetAcquisitionRepository
from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    FollowAdditionRow,
    FollowPolicyRow,
    InternetAcquisitionRow,
    JobRow,
    LibraryEntryRow,
    SyncEventRow,
    TombstoneRow,
    UploadSessionRow,
)
from autplay.adapters.postgresql.vault_uow import (
    SqlAlchemyVaultUnitOfWorkFactory,
    TransactionalIngestRepository,
)
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.follow_refresh import FollowReleaseRefresh
from autplay.application.internet_acquisition import ControlledInternetAcquisitionHandler
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB, InternetMusicService
from autplay.application.job_worker import JobHandlerRegistry, JobWorker, WorkerOutcome
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.sync import _bootstrap_projections
from autplay.application.vault_ingest import VaultIngestHandler
from autplay.domain.jobs import JobKey
from sqlalchemy import select

from .test_foksin_vault import DURATION, Catalogue, SyntheticProvider, WavTools, inventory
from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


@pytest.mark.parametrize("scenario", ["ready", "cancel", "personal"])
def test_approved_edition_survives_grouping_and_delivers_once(
    admission: AdmissionHarness, tmp_path: Path, scenario: str
) -> None:
    admission.budget(transfers=1)
    first = admission.actor()
    second = admission.actor(first.user_id)
    data = Catalogue(
        {"artist": "Amber Ridge", "releases": [{"album": "North", "tracks": ["First Snow"]}]},
        first,
    )
    artist, release, recording = data.artist_id, data.release_ids[0], data.ids[0]
    follows = ArtistSubscriptions(admission.sessions)
    subscription = UUID(str(follows.state(first, artist, subscribe=True)["subscription_id"]))
    assert follows.state(second, artist, subscribe=True)["subscription_id"] == str(subscription)
    with admission.sessions.begin() as s:
        s.add(FollowPolicyRow(user_id=first.user_id, provider="YouTube", enabled=True))

    now = datetime.now(UTC)
    credit = [{"artist": {"id": str(artist), "name": data.artist}}]
    album: dict[str, Any] = {
        "id": str(release),
        "title": "North",
        "date": now.date().isoformat(),
        "status": "Official",
        "artist-credit": credit,
        "release-group": {"id": str(uuid4())},
    }
    # The visible preview and the authorized edition deliberately have different MBIDs.
    visible = dict(album, id=str(UUID(int=2**128 - 1)))
    track = {
        "id": str(uuid4()),
        "position": 1,
        "recording": {
            "id": str(recording),
            "title": data.titles[0],
            "length": DURATION,
            "artist-credit": credit,
        },
    }
    rights = tmp_path / "rights.json"
    grant = {
        "owner": str(first.user_id),
        "artist": str(artist),
        "release": str(release),
        "recording": str(recording),
        "candidate": data.candidates[0],
        "provider": "YouTube",
        "guest": False,
        "reissue": False,
        "expires_at": (now + timedelta(minutes=10)).isoformat(),
    }

    def authorize(enabled: bool) -> None:
        rights.write_text(
            json.dumps({"version": 1, "approvals": [grant] if enabled else []}), encoding="utf-8"
        )

    def edition(url: str) -> dict[str, Any]:
        if "/recording?" in url:
            return {"recordings": [], "recording-count": 0}
        if "/release?" in url:
            return {"releases": [album, visible], "release-count": 2}
        assert f"/release/{release}?" in url
        # A grant withdrawn while the catalogue was answering must not trigger a search.
        authorize(False)
        return {**album, "media": [{"position": 1, "tracks": [track]}]}

    http = Mock()
    http.json.side_effect = edition
    discovery = MusicDiscoveryService(
        lambda _: nullcontext(MusicBrainzDiscoveryProvider(http)),
        CatalogPageCache(admission.sessions),
    )
    root = tmp_path / "vault"
    storage = FilesystemVaultStorage(root)
    source = Mock(wraps=data)
    service = InternetMusicService(admission.sessions, storage, cast(InternetMusicProvider, source))
    refresh = FollowReleaseRefresh(discovery, service, rights, bulk_slots=1)
    preview = discovery.artist_overview(first, artist, Mock())
    assert "recent_editions" not in preview
    latest = preview["latest"]
    assert isinstance(latest, dict) and len(latest["items"]) == 1
    assert latest["items"][0]["release_id"] == visible["id"]
    assert latest["items"][0]["acquisition_allowed"] is False
    authorize(False)
    refresh(first, artist)
    assert http.json.call_count == 2
    authorize(True)
    refresh(second, artist)
    assert http.json.call_count == 3
    source.search.assert_not_called()
    with admission.sessions() as s:
        assert s.scalar(select(JobRow)) is None and s.scalar(select(LibraryEntryRow)) is None

    authorize(True)
    refresh(second, artist)
    refresh(first, artist)
    source.search.assert_called_once()
    with admission.sessions() as s:
        request = s.scalars(select(InternetAcquisitionRow)).one()
        identity = request.acquisition_id
        assert request.device_id == second.device_id
        assert s.scalars(select(JobRow)).one().priority == 4
    provider = SyntheticProvider(data, storage, admission.service)
    worker = JobWorker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(admission.sessions),
        worker_id="follow-local-pcm",
        registry=JobHandlerRegistry(
            {
                INTERNET_ACQUIRE_JOB: ControlledInternetAcquisitionHandler(
                    PostgresInternetAcquisitionRepository(admission.sessions),
                    admission.service,
                    provider,
                ),
                JobKey("vault.ingest", 1): VaultIngestHandler(
                    repository=TransactionalIngestRepository(
                        SqlAlchemyVaultUnitOfWorkFactory(admission.sessions)
                    ),
                    storage=storage,
                    media=WavTools(),
                    fingerprints=WavTools(),
                ),
            }
        ),
    )
    assert worker.run_once().outcome == WorkerOutcome.COMPLETED
    assert service.status(first, identity)["state"] == "PROCESSING"
    refresh(first, artist)
    if scenario != "ready":
        with admission.sessions.begin() as s:
            pending = s.scalars(select(LibraryEntryRow)).one()
            entry_id = pending.library_entry_id
            assert pending.availability_status == "PENDING" and pending.row_version == 1
            if scenario == "personal":
                # The same entry was explicitly saved by the user after bootstrap.
                pending.updated_at = datetime.now(UTC)
                pending.row_version += 1
        follows.state(first, artist, subscribe=False, expected=subscription)
        follows.state(second, artist, subscribe=False, expected=subscription)
    assert worker.run_once().outcome == WorkerOutcome.COMPLETED
    refresh(second, artist)
    assert worker.run_once().outcome == WorkerOutcome.IDLE
    assert provider.transfers == [0]
    if scenario != "ready":
        assert service.status(second, identity)["error_code"] == "music_acquisition_cancelled"
        with admission.sessions() as s:
            assert s.scalars(select(UploadSessionRow)).one().state == "QUARANTINED"
            assert s.scalar(select(AudioVariantRow)) is None
            assert s.scalar(select(FollowAdditionRow)) is None
            projected = _bootstrap_projections(s, first.user_id, personal_library=True)
            entries = [key for kind, key, _, _ in projected if kind == "LIBRARY_ENTRY"]
            if scenario == "personal":
                assert entries == [entry_id] and s.scalar(select(TombstoneRow)) is None
                return
            assert not entries
            tombstone = s.scalars(select(TombstoneRow)).one()
            assert tombstone.aggregate_id == entry_id and tombstone.user_id == second.user_id
            event = s.scalars(
                select(SyncEventRow).where(SyncEventRow.aggregate_id == entry_id)
            ).one()
            assert event.event_id == tombstone.deleted_by_event_id
            assert event.operation == "DELETE" and event.server_row_version == 2
        assert not storage.inventory().object_keys
        # A new subscription has a new approval receipt. Neither phone can revive
        # the cancelled transfer or create a second active library entry.
        renewed = follows.state(second, artist, subscribe=True)
        assert renewed["subscription_id"] != str(subscription)
        refresh(second, artist)
        refresh(first, artist)
        assert worker.run_once().outcome == WorkerOutcome.COMPLETED
        assert worker.run_once().outcome == WorkerOutcome.COMPLETED
        assert worker.run_once().outcome == WorkerOutcome.IDLE
        assert len(storage.inventory().object_keys) == 1
        with admission.sessions() as s:
            projected = _bootstrap_projections(s, second.user_id, personal_library=True)
            live = [key for kind, key, _, _ in projected if kind == "LIBRARY_ENTRY"]
            assert len(live) == 1 and live[0] != entry_id
            assert s.get_one(LibraryEntryRow, live[0]).availability_status == "VAULT"
            assert s.scalars(select(FollowAdditionRow)).one().request_id != identity
        return
    assert service.status(first, identity)["state"] == "READY"
    inventory_before = inventory(admission, data, storage, root, {0})
    refresh(first, artist)
    follows.state(second, artist, subscribe=False, expected=subscription)
    assert service.status(second, identity)["state"] == "READY"
    assert inventory(admission, data, storage, root, {0}) == inventory_before
    with admission.sessions() as s:
        assert s.scalars(select(FollowAdditionRow)).one().request_id == identity

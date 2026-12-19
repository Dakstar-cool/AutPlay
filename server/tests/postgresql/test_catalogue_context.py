"""Real PostgreSQL owner receipts, search replay and delayed lookup boundaries."""

import hashlib
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from contextlib import nullcontext
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from threading import Barrier, Event
from typing import Any
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
import rfc8785
from autplay.adapters.internet_music import InternetMusicProvider
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    LibraryEntryRow,
    ListeningEventRow,
    RecordingCanonicalVariantRow,
    RecordingRow,
    UserSessionRow,
    UserTrackRefRow,
    VaultObjectRow,
)
from autplay.adapters.postgresql.models.catalogue_context import (
    CatalogBrowsePageRow,
    InternetCatalogueContextRow,
    InternetSearchContextRow,
)
from autplay.adapters.postgresql.models.internet_music import (
    InternetAcquisitionRow,
    InternetSearchRow,
)
from autplay.adapters.postgresql.models.jobs import JobRow
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.catalogue_context import CatalogueContextService
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal
from autplay.domain.catalogue_context import CatalogueContextEntity, CatalogueTrackCard
from autplay.domain.music_search import SEARCH_POLICY
from autplay.ports.track_metadata import MetadataProviderError
from sqlalchemy import func, select, text
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import sessionmaker

from .conftest import DatabaseHarness
from .test_account_deletion import PairingHarness
from .test_account_deletion import base_pair as base_pair
from .test_account_deletion import pair as pair
from .test_acquisition_authority import Provider
from .test_music_library import owner
from .test_privacy_purge import overdue
from .test_resource_admission_runtime import AdmissionHarness, present
from .test_resource_admission_runtime import admission as admission


def card() -> CatalogueTrackCard:
    return CatalogueTrackCard(
        CatalogueContextEntity.RELEASE_TRACK,
        uuid4(),
        uuid4(),
        "Song",
        "Artist",
        uuid4(),
        "Edition",
        "2001",
        180000,
        1,
        2,
        "Song",
    )


def context(admission: AdmissionHarness, actor: Principal, *, expired: bool = False) -> UUID:
    now = datetime.now(UTC) - (timedelta(days=2) if expired else timedelta())
    identity = uuid4()
    with admission.sessions.begin() as session:
        PostgresCatalogueContextRepository(session).create(actor.user_id, identity, card(), now)
    return identity


def test_live_edition_admits_only_the_matching_recording(admission: AdmissionHarness) -> None:
    from dataclasses import replace

    principal = admission.actor()
    receipt = uuid4()
    selection = replace(
        card(), title="Song (Live at Wembley)", recording_title="Song (Live at Wembley)"
    )
    with admission.sessions.begin() as session:
        PostgresCatalogueContextRepository(session).create(
            principal.user_id, receipt, selection, datetime.now(UTC)
        )
    provider = Mock(spec_set=InternetMusicProvider)
    candidate = {
        "candidate_id": "candidate00",
        "provider": "YouTube",
        "artist": "Artist",
        "rank": 1,
        "duration_ms": 180000,
        "title": selection.title,
    }
    provider.search_released_performance.return_value = [
        candidate,
        {**candidate, "candidate_id": "candidate01", "title": "Song"},
    ]
    service = InternetMusicService(admission.sessions, object(), provider)
    result = service.search(principal, "Artist Song (Live at Wembley)", uuid4(), receipt)
    assert [row["candidate_id"] for row in result["candidates"]] == ["candidate00"]
    operation = service.select(principal, UUID(result["search_id"]), "candidate00")
    with admission.sessions() as session:
        record = session.get_one(InternetAcquisitionRow, UUID(operation["acquisition_id"]))
        assert record.selected_snapshot["policy"] == "catalogue-performance-v1"
    provider.search.assert_not_called()


def test_editorial_candidates_cannot_be_queued_from_a_legacy_snapshot(
    admission: AdmissionHarness,
) -> None:
    principal = admission.actor()
    provider = Mock(spec_set=InternetMusicProvider)
    track: dict[str, Any] = {
        "candidate_id": "candidate00",
        "provider": "YouTube",
        "artist": "Artist",
        "rank": 1,
        "duration_ms": 15000,
        "title": "Chemical Reaction",
    }
    teaser = {**track, "candidate_id": "candidate01", "title": "Chemical Reaction (Teaser)"}
    provider.search.return_value = [teaser, track]
    service = InternetMusicService(admission.sessions, object(), provider)
    search_id = uuid4()
    query = "Artist Chemical Reaction"
    assert service.search(principal, query, search_id)["candidates"] == [track]

    legacy_id = uuid4()
    candidates = [dict(item, policy=SEARCH_POLICY) for item in (teaser, track)]
    with admission.sessions.begin() as session:
        session.add(
            InternetSearchRow(
                search_id=legacy_id,
                user_id=principal.user_id,
                query=query,
                candidates=candidates,
                snapshot_sha256=hashlib.sha256(rfc8785.dumps(candidates)).digest(),
                expires_at=datetime.now(UTC) + timedelta(hours=1),
            )
        )
    assert service.search(principal, query, legacy_id)["candidates"] == [track]
    with pytest.raises(MusicError) as expired:
        service.select(principal, legacy_id, "candidate01")
    assert expired.value.code == "music_search_expired"
    assert service.select(principal, legacy_id, "candidate00")["state"] == "QUEUED"


def test_private_catalogue_handle_without_audio_is_idempotent(admission: AdmissionHarness) -> None:
    actor = admission.actor()
    other = admission.actor()
    receipt = context(admission, actor)
    service = CatalogueContextService(
        admission.sessions, lambda _: pytest.fail("Unexpected catalogue HTTP request")
    )
    first = service.track_reference(actor, receipt)
    assert first == service.track_reference(actor, receipt)
    assert first["recording_id"] is None and first["title"] == "Song"
    with pytest.raises(MusicError, match="music_catalogue_context_not_found"):
        service.track_reference(other, receipt)
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetAcquisitionRow)) == 0
        assert (
            session.get_one(UserTrackRefRow, UUID(str(first["user_track_ref_id"]))).user_id
            == actor.user_id
        )


def test_operator_receipt_reuses_owned_vault_bytes_with_matching_recording_evidence(
    admission: AdmissionHarness,
) -> None:
    actor, other = admission.actor(), admission.actor()
    selection = card()
    different_artist = replace(selection, recording_mbid=uuid4(), artist="Different Artist")
    variant_id = admission.variant(actor)
    with admission.sessions.begin() as session:
        variant = session.get_one(AudioVariantRow, variant_id)
        variant.duration_ms = 180000
        session.add(
            RecordingCanonicalVariantRow(
                recording_id=variant.recording_id,
                audio_variant_id=variant_id,
                policy_version="owner-verified-upload-v1",
                reason={"test": "operator-reuse"},
            )
        )
        ref = session.scalars(
            select(UserTrackRefRow).where(
                UserTrackRefRow.recording_id == variant.recording_id,
                UserTrackRefRow.user_id == actor.user_id,
            )
        ).one()
        ref.raw_title, ref.raw_artist = selection.title, selection.artist
        entry = session.scalars(
            select(LibraryEntryRow).where(
                LibraryEntryRow.user_track_ref_id == ref.user_track_ref_id
            )
        ).one()
        entry.availability_status = "VAULT"
        digest = session.get_one(VaultObjectRow, variant.vault_object_id).sha256.hex()
    control = Mock()
    control.catalogue_receipts.return_value = (
        1.0,
        {
            str(target.recording_mbid): {
                "sha256": digest,
                "title": target.title,
                "artist": target.artist,
                "duration_ms": target.duration_ms,
            }
            for target in (selection, different_artist)
        },
    )
    downloads = CatalogDownloads(
        admission.sessions, Mock(), Mock(), Mock(), catalogue_acquisition=control
    )

    def items() -> dict[str, dict[str, Any]]:
        return {
            str(target.recording_mbid): {
                "state": "available",
                "operator_card": target.document(),
                "title": target.title,
                "artist": target.artist,
                "duration_ms": target.duration_ms,
            }
            for target in (selection, different_artist)
        }

    own_items = items()
    assert not downloads._operator_pass(
        actor, uuid4(), {"operator_submitted": True, "recordings": own_items}
    )
    assert own_items[str(selection.recording_mbid)]["operator_ref"] == str(ref.user_track_ref_id)
    assert own_items[str(different_artist.recording_mbid)]["state"] == "pending"
    other_items = items()
    assert not downloads._operator_pass(
        other, uuid4(), {"operator_submitted": True, "recordings": other_items}
    )
    assert other_items[str(selection.recording_mbid)]["state"] == "pending"


@pytest.mark.parametrize("association", ["metadata", "native", "operator"])
def test_saved_catalogue_target_changes_with_owner_audio_and_stays_private(
    admission: AdmissionHarness,
    association: str,
) -> None:
    from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
    from autplay.adapters.postgresql.confirmed_edition import musicbrainz_reference
    from autplay.adapters.postgresql.shared_catalog import (
        playlist_catalog_handles,
        refresh_playlist_catalog_handles,
    )
    from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
    from autplay.application.vault_uploads import VaultNotFoundError

    actor, other = admission.actor(), admission.actor()
    selection = card()
    receipts = []
    private_refs = []
    service = CatalogueContextService(
        admission.sessions, lambda _: pytest.fail("Unexpected catalogue HTTP request")
    )
    for principal in (actor, other):
        receipt = uuid4()
        receipts.append(receipt)
        with admission.sessions.begin() as session:
            PostgresCatalogueContextRepository(session).create(
                principal.user_id, receipt, selection, datetime.now(UTC)
            )
        ref = service.track_reference(principal, receipt)
        assert ref["resolution_status"] == "CATALOG_ONLY"
        private_refs.append(UUID(str(ref["user_track_ref_id"])))
    variant_id = admission.variant(actor)
    with admission.sessions.begin() as session:
        variant = session.get_one(AudioVariantRow, variant_id)
        variant.validation_status = "VALID"
        session.add(
            RecordingCanonicalVariantRow(
                recording_id=variant.recording_id,
                audio_variant_id=variant_id,
                policy_version="owner-verified-upload-v1",
                reason={"test": "catalog"},
            )
        )
        if association == "metadata":
            musicbrainz_reference(
                session, "RECORDING", str(selection.recording_mbid)
            ).recording_id = variant.recording_id
    from autplay.adapters.postgresql.models import CatalogDownloadRow, LibraryEntryRow

    acq_id = None
    if association == "native":
        sources = InternetMusicService(admission.sessions, object(), Provider())
        lookup = sources.search(actor, "Artist Song", uuid4(), receipts[0])
        selected = sources.select(actor, UUID(lookup["search_id"]), "candidate00")
        acq_id = UUID(selected["acquisition_id"])
        with admission.sessions.begin() as session:
            acquired = session.get_one(InternetAcquisitionRow, acq_id)
            variant = session.get_one(AudioVariantRow, variant_id)
            acquired.user_track_ref_id = session.scalars(
                select(UserTrackRefRow.user_track_ref_id).where(
                    UserTrackRefRow.user_id == actor.user_id,
                    UserTrackRefRow.recording_id == variant.recording_id,
                )
            ).one()
            acquired.audio_variant_id = variant_id
            acquired.state = "READY"
        mbid = str(selection.recording_mbid)
        assert not CatalogPageCache(admission.sessions).available_recordings(actor.user_id, [mbid])
        with admission.sessions.begin() as session:
            session.add(
                CatalogDownloadRow(
                    operation_id=uuid4(),
                    user_id=actor.user_id,
                    document={"recordings": {mbid: {"acquisition": str(acq_id)}}},
                )
            )
    if association == "operator":
        mbid = str(selection.recording_mbid)
        pages = CatalogPageCache(admission.sessions)
        assert pages.available_recordings(actor.user_id, [mbid]) == {}
        invalid_mbid = str(uuid4())
        with admission.sessions.begin() as session:
            variant = session.get_one(AudioVariantRow, variant_id)
            entry = session.scalars(
                select(LibraryEntryRow)
                .join(
                    UserTrackRefRow,
                    UserTrackRefRow.user_track_ref_id == LibraryEntryRow.user_track_ref_id,
                )
                .where(
                    LibraryEntryRow.user_id == actor.user_id,
                    UserTrackRefRow.recording_id == variant.recording_id,
                )
            ).one()
            entry.availability_status = "VAULT"
            verified_item = {"state": "vault", "operator_ref": str(entry.user_track_ref_id)}
            for principal in (actor, other):
                session.add(
                    CatalogDownloadRow(
                        operation_id=uuid4(),
                        user_id=principal.user_id,
                        document={
                            "phase": "complete",
                            "recordings": {
                                mbid: verified_item,
                                invalid_mbid: {"state": "vault", "operator_ref": "invalid"},
                            },
                        },
                    )
                )
        assert pages.available_recordings(actor.user_id, [mbid, invalid_mbid]) == {
            mbid: str(variant.recording_id)
        }
    with admission.sessions.begin() as session:
        refresh_playlist_catalog_handles(session, actor.user_id)
        refresh_playlist_catalog_handles(session, actor.user_id)
        assert (
            playlist_catalog_handles(session, actor.user_id)[private_refs[0]]["resolution_status"]
            == "RESOLVED"
        )
        assert (
            playlist_catalog_handles(session, other.user_id)[private_refs[1]]["resolution_status"]
            == "CATALOG_ONLY"
        )
        vault = PostgresVaultRuntime(session)
        assert (
            vault.resolve_owner_playback_variant(
                actor.user_id, private_refs[0], include_catalog=True
            )
            == variant_id
        )
        with pytest.raises(VaultNotFoundError):
            vault.resolve_owner_playback_variant(
                other.user_id, private_refs[1], include_catalog=True
            )
    from autplay.application.catalog_downloads import CatalogDownloads
    from autplay.application.music_discovery import MusicDiscoveryService

    operation = uuid4()
    selected_item = {
        "state": "vault",
        "title": selection.title,
        "artist": selection.artist,
        "duration_ms": selection.duration_ms,
    }
    if acq_id is not None:
        selected_item["acquisition"] = str(acq_id)
    with admission.sessions.begin() as session:
        session.add(
            CatalogDownloadRow(
                operation_id=operation,
                user_id=actor.user_id,
                document={
                    "phase": "complete",
                    "recordings": {str(selection.recording_mbid): selected_item},
                },
            )
        )
    downloads = CatalogDownloads(
        admission.sessions,
        Mock(spec=MusicDiscoveryService, page_cache=CatalogPageCache(admission.sessions)),
        service,
        InternetMusicService(admission.sessions, object(), Provider()),
    )
    files = downloads.device_files(actor, operation, 0)
    assert files["files"][0]["audio_variant_id"] == str(variant_id)
    assert files["next_offset"] is None and files["unavailable"] == []
    assert files == downloads.device_files(actor, operation, 0)
    assert downloads.device_files(actor, operation, 50)["files"] == []
    with pytest.raises(MusicError, match="catalog_download_missing"):
        downloads.device_files(other, operation, 0)
    pages = CatalogPageCache(admission.sessions)
    assert pages.available_recordings(actor.user_id, [str(selection.recording_mbid)])
    assert not pages.available_recordings(other.user_id, [str(selection.recording_mbid)])
    with admission.sessions.begin() as session:
        session.get_one(AudioVariantRow, variant_id).deleted_at = datetime.now(UTC)
    assert not pages.available_recordings(actor.user_id, [str(selection.recording_mbid)])
    assert downloads.device_files(actor, operation, 0)["unavailable"] == [selection.title]
    with admission.sessions.begin() as session:
        refresh_playlist_catalog_handles(session, actor.user_id)
        assert (
            playlist_catalog_handles(session, actor.user_id)[private_refs[0]]["resolution_status"]
            == "CATALOG_ONLY"
        )

    if association == "metadata":
        from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow

        recording_mbid = str(selection.recording_mbid)
        release_mbid = str(uuid4())
        with admission.sessions.begin() as session:
            variant = session.get_one(AudioVariantRow, variant_id)
            variant.deleted_at = None
            musicbrainz_reference(session, "RECORDING", recording_mbid).recording_id = None
            owner_ref = session.scalars(
                select(UserTrackRefRow).where(
                    UserTrackRefRow.user_id == actor.user_id,
                    UserTrackRefRow.recording_id == variant.recording_id,
                )
            ).one()
            tags = TrackMetadataRow(
                user_track_ref_id=owner_ref.user_track_ref_id,
                document={
                    "fields": {"mb_recording_id": recording_mbid, "mb_release_id": release_mbid},
                    "provenance": {"mb_recording_id": {"source": "EMBEDDED"}},
                },
            )
            session.add(tags)
        assert downloads.device_files(actor, operation, 0)["unavailable"] == [selection.title]
        with admission.sessions.begin() as session:
            session.get_one(TrackMetadataRow, tags.user_track_ref_id).document = {
                **tags.document,
                "provenance": {
                    "mb_recording_id": {
                        "source": "MUSICBRAINZ",
                        "source_id": f"musicbrainz:release:{release_mbid}",
                    },
                },
            }
        legacy = downloads.device_files(actor, operation, 0)
        assert legacy["unavailable"] == []
        assert legacy["files"][0]["audio_variant_id"] == str(variant_id)
        assert legacy["files"][0]["user_track_ref_id"] == str(owner_ref.user_track_ref_id)


def test_idle_catalogue_downloads_release_capacity_and_resume_at_the_saved_offset(
    admission: AdmissionHarness,
) -> None:
    from autplay.adapters.postgresql.models import CatalogDownloadRow
    from autplay.application.catalog_downloads import CatalogDownloads
    from autplay.application.music_discovery import MusicDiscoveryService

    actor, artist = admission.actor(), uuid4()
    discovery = Mock(spec=MusicDiscoveryService)
    downloads = CatalogDownloads(admission.sessions, discovery, Mock(), Mock())
    operations = [uuid4() for _ in range(20)]
    for operation in operations:
        downloads.preview(actor, operation, "artist", artist, False)
    fresh = uuid4()
    with pytest.raises(MusicError, match="music_catalogue_busy"):
        downloads.preview(actor, fresh, "artist", artist, False)

    idle = operations[0]
    with admission.sessions.begin() as session:
        row = session.get_one(CatalogDownloadRow, idle)
        row.document = {**row.document, "offset": 50}
        row.updated_at = datetime.now(UTC) - timedelta(days=1)
    downloads.preview(actor, fresh, "artist", artist, False)
    with pytest.raises(MusicError, match="music_catalogue_busy"):
        downloads.command(actor, idle, "advance")
    with admission.sessions.begin() as session:
        row = session.get_one(CatalogDownloadRow, fresh)
        row.document = {**row.document, "phase": "preview"}
    assert downloads.command(actor, idle, "advance")["phase"] == "discovery"
    discovery.artist_tracks.assert_not_called()
    with pytest.raises(MusicError, match="music_catalogue_busy"):
        downloads.command(actor, fresh, "start")
    discovery.artist_tracks.return_value = {"items": [], "next_offset": None}
    discovery.artist_releases.return_value = {"items": [], "next_offset": None}
    assert downloads.command(actor, idle, "advance")["phase"] == "discovery"
    assert downloads.command(actor, idle, "advance")["phase"] == "inspect"
    discovery.artist_tracks.assert_called_once_with(actor, artist, limit=50, offset=50)
    assert downloads.command(actor, idle, "advance")["phase"] == "preview"
    assert downloads.command(actor, fresh, "start")["phase"] == "downloading"


def test_discography_pause_resume_and_cancel_preserve_checkpoint(
    admission: AdmissionHarness,
) -> None:
    from autplay.adapters.postgresql.models import CatalogDownloadRow
    from autplay.application.catalog_downloads import CatalogDownloads

    actor, other, artist, operation = admission.actor(), admission.actor(), uuid4(), uuid4()
    discovery = Mock()
    downloads = CatalogDownloads(admission.sessions, discovery, Mock(), Mock())
    downloads.preview(actor, operation, "artist", artist, False)
    with admission.sessions.begin() as session:
        row = session.get_one(CatalogDownloadRow, operation)
        wait = (datetime.now(UTC) + timedelta(minutes=5)).isoformat()
        row.document = {
            **row.document,
            "offset": 50,
            "queued_at": wait,
            "retry_at": wait,
            "wait_reason": "music_catalogue_busy",
        }

    with pytest.raises(MusicError, match="catalog_download_missing"):
        downloads.command(other, operation, "pause")
    for action in ("pause", "pause", "advance", "start", "status"):
        paused = downloads.command(actor, operation, action)
        assert paused["phase"] == "paused" and "retry_after_seconds" not in paused
        assert "wait_reason" not in paused
    discovery.artist_tracks.assert_not_called()

    active = [uuid4() for _ in range(20)]
    for competing in active:
        downloads.preview(actor, competing, "artist", artist, False)
    with pytest.raises(MusicError, match="music_catalogue_busy"):
        downloads.command(actor, operation, "resume")
    assert downloads.command(actor, operation, "status")["phase"] == "paused"
    assert downloads.command(actor, active[0], "cancel")["phase"] == "cancelled"
    assert downloads.command(actor, operation, "resume")["phase"] == "discovery"
    assert downloads.command(actor, operation, "resume")["phase"] == "discovery"
    discovery.artist_tracks.return_value = {"items": [], "next_offset": None}
    assert downloads.command(actor, operation, "advance")["phase"] == "discovery"
    discovery.artist_tracks.assert_called_once_with(actor, artist, limit=50, offset=50)

    for action in ("cancel", "cancel", "resume", "advance", "start"):
        assert downloads.command(actor, operation, action)["phase"] == "cancelled"
    assert downloads.preview(actor, operation, "artist", artist, False)["phase"] == "cancelled"
    assert downloads.preview(actor, uuid4(), "artist", artist, False)["phase"] == "discovery"
    discovery.artist_tracks.assert_called_once()


def test_discography_leaves_capacity_for_an_interactive_track_selection(
    admission: AdmissionHarness,
) -> None:
    from autplay.application.catalog_downloads import CatalogDownloads

    actor, artist, operation, recording = admission.actor(), uuid4(), uuid4(), uuid4()
    http = Mock()
    http.json.return_value = {
        "id": str(recording),
        "title": "Song",
        "artist-credit": [{"name": "Artist"}],
    }
    contexts = CatalogueContextService(admission.sessions, lambda _: nullcontext(http))
    discovery = Mock()
    discovery.page_cache = None
    discovery.official_recordings.return_value = set()
    discovery.artist_tracks.return_value = {
        "items": [
            {
                "recording_id": str(uuid4()),
                "title": "Song",
                "artist": "Artist",
                "duration_ms": 150000,
                "download_search_query": "Artist Song",
            }
            for _ in range(13)
        ],
        "next_offset": None,
    }
    sources = InternetMusicService(admission.sessions, object(), EmptyProvider())
    downloads = CatalogDownloads(admission.sessions, discovery, contexts, sources)
    downloads.preview(actor, operation, "artist", artist, False)
    discovery.artist_releases.return_value = {"items": [], "next_offset": None}
    assert downloads.command(actor, operation, "advance")["phase"] == "discovery"
    assert downloads.command(actor, operation, "advance")["phase"] == "inspect"
    for _ in range(12):
        downloads.command(actor, operation, "advance")
    waiting = downloads.command(actor, operation, "advance")
    assert waiting["retry_after_seconds"] > 0
    assert waiting["wait_reason"] == "music_catalogue_busy"
    assert downloads.command(actor, operation, "status")["wait_reason"] == waiting["wait_reason"]
    assert waiting["counts"]["pending"] == 1
    assert downloads.command(actor, operation, "advance")["counts"]["pending"] == 1
    selected = contexts.create(actor, CatalogueContextEntity.RECORDING, recording)
    result = sources.search(
        actor, "Artist Song", uuid4(), UUID(str(selected["catalogue_context_id"]))
    )
    assert result["candidates"] == []


def test_discographies_take_turns_when_the_server_has_one_slot(
    admission: AdmissionHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.adapters.postgresql.models import CatalogDownloadRow
    from autplay.application.catalog_downloads import _BULK_LOCK_NAMESPACE, CatalogDownloads

    actor = admission.actor()
    artist_ids, operations = [uuid4(), uuid4()], [uuid4(), uuid4()]
    recording, single_operation = uuid4(), uuid4()

    def card(identity: UUID) -> dict[str, Any]:
        return {
            "recording_id": str(identity),
            "title": "Song",
            "artist": "Artist",
            "duration_ms": 150000,
        }

    cards = {artist: [card(uuid4()) for _ in range(51)] for artist in artist_ids}

    def artist_tracks(actor: Principal, artist: UUID, *, limit: int, offset: int) -> dict[str, Any]:
        items = cards[artist]
        end = offset + limit
        return {"items": items[offset:end], "next_offset": end if end < len(items) else None}

    discovery = Mock()
    discovery.artist_tracks.side_effect = artist_tracks
    discovery.artist_releases.return_value = {"items": [], "next_offset": None}
    discovery.page_cache.available_recordings.side_effect = lambda owner, keys: set(keys)
    contexts = Mock()
    contexts.create.return_value = {"lookup_metadata": card(recording)}
    downloads = CatalogDownloads(admission.sessions, discovery, contexts, Mock(), bulk_slots=1)
    for operation, artist in zip(operations, artist_ids, strict=True):
        downloads.preview(actor, operation, "artist", artist, False)
    downloads.preview(actor, single_operation, "recording", recording, False)
    with admission.sessions.begin() as occupied:
        occupied.execute(select(func.pg_advisory_xact_lock(_BULK_LOCK_NAMESPACE, 0)))
        for operation in operations:
            view = downloads.command(actor, operation, "advance")
            assert view["retry_after_seconds"] > 0
            assert view["wait_reason"] == "catalog_download_waiting_for_turn"
        for action, phase in (
            ("advance", "inspect"),
            ("advance", "inspect"),
            ("advance", "preview"),
            ("start", "downloading"),
            ("advance", "complete"),
        ):
            single = downloads.command(actor, single_operation, action)
            assert single["phase"] == phase and "wait_reason" not in single
        assert single["counts"]["vault"] == 1
    discovery.artist_tracks.assert_not_called()

    def make_due(*identities: UUID) -> None:
        with admission.sessions.begin() as session:
            for identity in identities:
                row = session.get_one(CatalogDownloadRow, identity)
                row.document = {
                    **row.document,
                    "retry_at": (datetime.now(UTC) - timedelta(seconds=1)).isoformat(),
                }

    make_due(*operations)
    first, second = operations
    second_yielded, allow_wait_to_commit = Event(), Event()
    wait = downloads._wait

    def pause_second_wait(
        state: dict[str, Any], seconds: int, now: datetime, reason: str
    ) -> dict[str, Any]:
        if state["scope"]["id"] == str(artist_ids[1]):
            second_yielded.set()
            assert allow_wait_to_commit.wait(timeout=5)
        return wait(state, seconds, now, reason)

    monkeypatch.setattr(downloads, "_wait", pause_second_wait)
    with ThreadPoolExecutor(max_workers=1) as executor:
        later = executor.submit(downloads.command, actor, second, "advance")
        try:
            assert second_yielded.wait(timeout=5)
            advanced = downloads.command(actor, first, "advance")
            assert "retry_after_seconds" not in advanced and "wait_reason" not in advanced
        finally:
            allow_wait_to_commit.set()
        assert later.result(timeout=5)["retry_after_seconds"] > 0
    make_due(second)
    assert "retry_after_seconds" not in downloads.command(actor, second, "advance")
    assert [call.args[1] for call in discovery.artist_tracks.call_args_list] == artist_ids
    restarted = CatalogDownloads(admission.sessions, discovery, contexts, Mock(), bulk_slots=1)
    for action, phase in (
        ("advance", "discovery"),
        ("advance", "inspect"),
        ("advance", "inspect"),
        ("advance", "inspect"),
        ("advance", "preview"),
        ("start", "downloading"),
        ("advance", "complete"),
    ):
        for operation in operations:
            current = restarted.command(actor, operation, action)
            assert current["phase"] == phase and "wait_reason" not in current
            assert current["total"] == 51
            if phase == "complete":
                assert current["counts"]["vault"] == 51


def test_discography_reuses_only_a_matching_recent_search_for_its_owner(
    admission: AdmissionHarness,
) -> None:
    from dataclasses import replace

    actor = admission.actor()
    other = admission.actor()
    selection = card()
    identity, receipt = uuid4(), uuid4()
    with admission.sessions.begin() as session:
        PostgresCatalogueContextRepository(session).create(
            actor.user_id, receipt, selection, datetime.now(UTC)
        )
    provider = Mock(spec_set=InternetMusicProvider)
    provider.search.return_value = [
        {
            "candidate_id": "candidate00",
            "provider": "YouTube",
            "title": "Song",
            "artist": "Artist",
            "duration_ms": 180000,
        }
    ]
    service = InternetMusicService(admission.sessions, object(), provider)
    response = service.search(actor, "Artist Song", identity, receipt)
    assert (
        service.reusable_catalogue_search(actor, " Artist  Song ", selection, frozenset())
        == response
    )
    assert service.reusable_catalogue_search(other, "Artist Song", selection, frozenset()) is None
    assert (
        service.reusable_catalogue_search(
            actor, "Artist Song", replace(selection, title="Song (Live)"), frozenset()
        )
        is None
    )
    assert (
        service.reusable_catalogue_search(
            actor, "Artist Song", selection, frozenset({"candidate00"})
        )
        is None
    )
    selected = service.select(
        actor, identity, "candidate00", recording_mbid=selection.recording_mbid, bulk=True
    )
    acquisition_id = UUID(selected["acquisition_id"])
    with admission.sessions.begin() as session:
        acquisition = session.get_one(InternetAcquisitionRow, acquisition_id)
        acquisition.state = "DOWNLOADING"
        job = session.get_one(JobRow, acquisition.job_id)
        job.state = "FAILED"
        job.error_code = "job.retry_exhausted"
        job.completed_at = datetime.now(UTC)
    assert service.status(actor, acquisition_id)["state"] == "FAILED"
    assert service.reusable_catalogue_search(actor, "Artist Song", selection, frozenset()) is None
    provider.search.assert_called_once_with("Artist Song")


def test_artist_download_pages_all_recordings_and_editions_before_idempotent_start(
    admission: AdmissionHarness,
) -> None:
    from autplay.application.catalog_downloads import CatalogDownloads
    from autplay.application.music_discovery import MusicDiscoveryService

    actor = admission.actor()
    other = admission.actor()
    artist, shared, guest, edition = (uuid4() for _ in range(4))
    edition_track, bonus, unrelated, withdrawn = uuid4(), uuid4(), uuid4(), uuid4()
    missing = [uuid4() for _ in range(15)]
    release_calls = []

    def page(items: list[dict[str, object]], next_offset: int | None = None) -> dict[str, object]:
        return {"items": items, "next_offset": next_offset, "truncated": False}

    def track(identity: UUID, name: str, duration: int | None = None) -> dict[str, object]:
        return {
            "recording_id": str(identity),
            "artist": "Artist",
            "title": name,
            "duration_ms": duration,
            "download_search_query": f"Artist {name}",
        }

    class Discography:
        def artist_tracks(
            self, owner: Principal, identity: UUID, *, limit: int, offset: int
        ) -> dict[str, object]:
            assert owner == actor and identity == artist
            if offset == 0:
                return page(
                    [
                        track(shared, "Track 0", 150000),
                        {**track(uuid4(), "Cover without suffix"), "performance_types": ["cover"]},
                        {**track(uuid4(), "Unmarked title"), "disambiguation": "live at Brixton"},
                        track(uuid4(), "Song (Лайв)"),
                        track(uuid4(), "Song — кавер"),
                    ],
                    5,
                )
            assert offset == 5
            return page(
                [
                    track(shared, "Track 0", 150000),
                    {**track(guest, "Track 1", 150000), "guest_artist_ids": [str(artist)]},
                    *[track(i, "Live Forever") for i in missing],
                ]
            )

        def release_tracks(
            self, owner: Principal, identity: UUID, *, limit: int, offset: int
        ) -> dict[str, object]:
            release_calls.append(identity)
            if identity == withdrawn:
                raise MusicError("music_discovery_entity_not_found", "Withdrawn edition", 404)
            if offset == 0:
                return {
                    **page(
                        [
                            {
                                **track(shared, "Track 0", 150000),
                                "release_id": str(edition),
                                "entity_id": str(edition_track),
                                "disc_number": 1,
                                "track_number": 3,
                            },
                            *[track(i, "Missing") for i in missing],
                        ],
                        16,
                    ),
                    "edition_title": "Album",
                }
            return page(
                [
                    track(shared, "Track 0", 150000),
                    {**track(bonus, "Bonus"), "artist_members": [{"mbid": str(artist)}]},
                    {
                        **track(unrelated, "Other performer"),
                        "artist_members": [{"mbid": str(uuid4())}],
                    },
                ]
            )

    def service() -> CatalogDownloads:
        fixture = Discography()
        discovery = Mock(spec_set=MusicDiscoveryService(lambda _: pytest.fail("Unexpected HTTP")))
        discovery.page_cache = None
        discovery.artist_tracks.side_effect = fixture.artist_tracks
        discovery.artist_releases.return_value = page(
            [
                {"entity_id": str(withdrawn), "release_date": "1999"},
                {"entity_id": str(edition), "release_date": "2001"},
            ]
        )
        discovery.official_recordings.return_value = {str(shared)}
        discovery.release_tracks.side_effect = fixture.release_tracks
        return CatalogDownloads(
            admission.sessions,
            discovery,
            CatalogueContextService(admission.sessions, lambda _: pytest.fail("Unexpected HTTP")),
            InternetMusicService(admission.sessions, object(), Provider()),
        )

    operation = uuid4()
    service().preview(actor, operation, "artist", artist, False)
    with pytest.raises(MusicError, match="catalog_preview_incomplete"):
        service().command(actor, operation, "start")
    with pytest.raises(MusicError, match="catalog_download_missing"):
        service().command(other, operation, "status")
    for _ in range(40):
        state = service().command(actor, operation, "advance")
        if state["phase"] == "preview":
            break
    assert (
        state["total"] == 22
        and state["counts"]["available"] == 2
        and state["counts"]["missing"] == 20
    )
    assert release_calls == [withdrawn, edition, edition]
    with admission.sessions() as session:
        edition_card = session.scalars(
            select(InternetCatalogueContextRow.card).where(
                InternetCatalogueContextRow.card["recording_mbid"].astext == str(shared)
            )
        ).one()
        assert edition_card["entity_id"] == str(edition_track)
        assert edition_card["release_mbid"] == str(edition) and edition_card["album"] == "Album"
        assert edition_card["disc_number"] == 1 and edition_card["track_number"] == 3
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetAcquisitionRow)) == 0
    for _ in range(2):
        assert service().command(actor, operation, "start")["phase"] == "downloading"
    assert service().command(actor, operation, "advance")["counts"]["queued"] == 1
    with admission.sessions() as session:
        selected = session.scalars(select(InternetAcquisitionRow)).one()
        assert selected.selected_snapshot["title"] == "Track 0"
    queued = service().command(actor, operation, "advance")
    assert queued["counts"]["queued"] == 2
    assert queued["wait_reason"] == "catalog_download_waiting_for_acquisition"
    assert service().command(actor, operation, "status")["wait_reason"] == queued["wait_reason"]
    repeated = uuid4()
    service().preview(actor, repeated, "release", edition, False)
    for _ in range(28):
        state = service().command(actor, repeated, "advance")
        if state["phase"] == "preview":
            break
    assert state["counts"]["queued"] == 1 and state["counts"]["available"] == 0
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetAcquisitionRow)) == 2


@pytest.mark.parametrize("revoked", [False, True])
def test_receipt_uses_principal_bound_server_hydration_and_current_authority(
    admission: AdmissionHarness,
    revoked: bool,
) -> None:
    actor = admission.actor()
    recording_id = uuid4()

    class Http:
        def json(self, url: str) -> dict[str, Any]:
            assert str(recording_id) in url
            if revoked:
                with admission.sessions.begin() as session:
                    present(
                        session.get(UserSessionRow, actor.session_id)
                    ).revoked_at = datetime.now(UTC)
            return {
                "id": str(recording_id),
                "title": "Server title",
                "length": 180000,
                "artist-credit": [{"name": "Server performer"}],
                "first-release-date": "2001",
            }

    bound: list[Principal] = []

    def factory(principal: Principal) -> nullcontext[Http]:
        bound.append(principal)
        return nullcontext(Http())

    service = CatalogueContextService(admission.sessions, factory)
    if revoked:
        with pytest.raises(MusicError, match="auth_invalid"):
            service.create(actor, CatalogueContextEntity.RECORDING, recording_id)
    else:
        result = service.create(actor, CatalogueContextEntity.RECORDING, recording_id)
        assert result["acquisition_allowed"] is False
        assert str(result["expires_at"]).endswith("+00:00")
        identity = UUID(str(result["catalogue_context_id"]))
        with admission.sessions() as session:
            saved = PostgresCatalogueContextRepository(session).load(
                actor.user_id, identity, admission=True
            )
            assert saved.card.title == "Server title" and saved.card.artist == "Server performer"
            assert saved.card.album is None and saved.card.release_mbid is None
    assert bound == [actor]
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetCatalogueContextRow)) == (
            0 if revoked else 1
        )


def test_browsed_edition_track_reuses_exact_tags_for_private_selection(
    admission: AdmissionHarness,
) -> None:
    actor, other = admission.actor(), admission.actor()
    release, track, recording = uuid4(), uuid4(), uuid4()
    cache = CatalogPageCache(admission.sessions)
    http = Mock()
    http.json.return_value = {
        "id": str(release),
        "title": "Edition",
        "date": "2001",
        "media": [
            {
                "position": 1,
                "tracks": [
                    {
                        "id": str(track),
                        "title": "Album title",
                        "position": 2,
                        "length": 180000,
                        "recording": {
                            "id": str(recording),
                            "title": "Recording title",
                            "artist-credit": [{"name": "Performer"}],
                        },
                    }
                ],
            }
        ],
    }
    discovery = MusicDiscoveryService(
        lambda _: nullcontext(MusicBrainzDiscoveryProvider(http, cache.remember_tracks)), cache
    )
    browsed = discovery.release_tracks(actor, release)
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetCatalogueContextRow)) == 0
        assert session.scalar(select(func.count()).select_from(UserTrackRefRow)) == 0
        assert session.scalar(select(func.count()).select_from(AudioVariantRow)) == 0

    factory = Mock(return_value=nullcontext(http))
    service = CatalogueContextService(admission.sessions, factory, cache)
    kind = CatalogueContextEntity.RELEASE_TRACK
    selected = service.create(actor, kind, track, release)
    assert selected["acquisition_allowed"] is False
    tags = selected["lookup_metadata"]
    assert isinstance(tags, dict) and tags["recording_mbid"] == str(recording)
    assert tags["album"] == "Edition" and tags["disc_number"] == 1 and tags["track_number"] == 2
    assert tags["title"] == "Album title" and tags["recording_title"] == "Recording title"
    factory.assert_not_called()
    with pytest.raises(MusicError, match="music_catalogue_context_not_found"):
        service.track_reference(other, UUID(str(selected["catalogue_context_id"])))
    with admission.sessions.begin() as session:
        for row in session.scalars(select(CatalogBrowsePageRow)):
            row.observed_at = datetime.now(UTC) - timedelta(days=2)
    http.json.side_effect = MetadataProviderError("metadata_provider_busy")
    tasks: list[Callable[[], None]] = []
    assert discovery.release_tracks(other, release, schedule=tasks.append) == browsed
    assert len(tasks) == 1
    http.json.assert_called_once()
    assert service.create(other, kind, track, release)["lookup_metadata"] == tags
    factory.assert_called_once_with(other)
    with pytest.raises(MusicError, match="music_catalogue_busy"):
        service.create(other, kind, track, uuid4())


class EmptyProvider(InternetMusicProvider):
    def __init__(self, barrier: Barrier | None = None) -> None:
        self.calls = 0
        self.barrier = barrier

    def search(self, query: str) -> list[dict[str, Any]]:
        self.calls += 1
        if self.barrier:
            self.barrier.wait(5)
        return []


def test_empty_snapshot_binds_context_and_absent_null_replay(admission: AdmissionHarness) -> None:
    actor = admission.actor()
    first, other = context(admission, actor), context(admission, actor)
    provider = EmptyProvider()
    service = InternetMusicService(admission.sessions, object(), provider)
    operation = uuid4()
    result = service.search(actor, "  Artist   Song  ", operation, first)
    assert result["candidates"] == []
    assert service.search(actor, "Artist Song", operation, first) == result
    for changed in (other, None):
        with pytest.raises(MusicError, match="music_operation_conflict"):
            service.search(actor, "Artist Song", operation, changed)
    plain = uuid4()
    no_context = service.search(actor, "plain", plain)
    assert service.search(actor, "plain", plain, None) == no_context
    with pytest.raises(MusicError, match="music_operation_conflict"):
        service.search(actor, "plain", plain, first)
    assert provider.calls == 2
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetSearchContextRow)) == 2
        saved = present(session.get(InternetSearchRow, operation))
        assert saved.candidates == [] and saved.snapshot_sha256 == hashlib.sha256(b"[]").digest()


def test_foreign_unknown_and_expired_context_never_call_source(admission: AdmissionHarness) -> None:
    actor, foreign = admission.actor(), admission.actor()
    provider = EmptyProvider()
    service = InternetMusicService(admission.sessions, object(), provider)
    for identity in (context(admission, foreign), uuid4()):
        with pytest.raises(MusicError, match="music_catalogue_context_not_found") as error:
            service.search(actor, "query", uuid4(), identity)
        assert error.value.status_code == 404
    with pytest.raises(MusicError, match="music_catalogue_context_expired"):
        service.search(actor, "query", uuid4(), context(admission, actor, expired=True))
    assert provider.calls == 0


def test_concurrent_empty_results_bind_one_immutable_operation(admission: AdmissionHarness) -> None:
    actor = admission.actor()
    first, other = context(admission, actor), context(admission, actor)
    provider = EmptyProvider(Barrier(2))
    service = InternetMusicService(admission.sessions, object(), provider)
    operation = uuid4()

    def search(identity: UUID) -> object:
        try:
            return service.search(actor, "query", operation, identity)
        except MusicError as error:
            return error.code

    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(search, (first, other)))
    assert sum(isinstance(result, dict) for result in results) == 1
    assert results.count("music_operation_conflict") == 1
    with admission.sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetSearchRow)) == 1
        assert session.scalar(select(func.count()).select_from(InternetSearchContextRow)) == 1


def test_legacy_search_cannot_gain_context_on_replay(admission: AdmissionHarness) -> None:
    actor = admission.actor()
    operation = uuid4()
    with admission.sessions.begin() as session:
        session.add(
            InternetSearchRow(
                search_id=operation,
                user_id=actor.user_id,
                query="legacy",
                candidates=[],
                snapshot_sha256=hashlib.sha256(b"[]").digest(),
                expires_at=datetime.now(UTC) + timedelta(hours=24),
            )
        )
    provider = EmptyProvider()
    service = InternetMusicService(admission.sessions, object(), provider)
    assert service.search(actor, "legacy", operation)["candidates"] == []
    with pytest.raises(MusicError, match="music_operation_conflict"):
        service.search(actor, "legacy", operation, context(admission, actor))
    assert provider.calls == 0


def test_delayed_download_reads_original_context_and_reuse_keeps_old_search(
    admission: AdmissionHarness,
) -> None:
    actor, stranger = admission.actor(), admission.actor()
    old_context, new_context = context(admission, actor), context(admission, actor)
    service = InternetMusicService(admission.sessions, object(), Provider())
    old_search, new_search = uuid4(), uuid4()
    service.search(actor, "old", old_search, old_context)
    original = UUID(service.select(actor, old_search, "candidate00")["acquisition_id"])
    service.search(actor, "new", new_search, new_context)
    reused = UUID(service.select(actor, new_search, "candidate00")["acquisition_id"])
    assert reused == original
    with admission.sessions() as session:
        saved = present(session.get(InternetAcquisitionRow, original))
        assert saved.search_id == old_search
        repository = PostgresCatalogueContextRepository(session)
        assert (
            present(repository.for_acquisition(actor.user_id, original)).context_id == old_context
        )
        assert repository.for_acquisition(stranger.user_id, original) is None
        assert saved.selected_snapshot["candidate_id"] == "candidate00"
    # Admission expiration is independent of an already persisted accepted search.
    expired = context(admission, actor, expired=True)
    expired_search = uuid4()
    with admission.sessions.begin() as session:
        session.add(
            InternetSearchRow(
                search_id=expired_search,
                user_id=actor.user_id,
                query="accepted before expiry",
                candidates=[],
                snapshot_sha256=hashlib.sha256(b"[]").digest(),
                expires_at=datetime.now(UTC) + timedelta(hours=24),
            )
        )
        session.flush()
        repository = PostgresCatalogueContextRepository(session)
        retained = repository.load(actor.user_id, expired, admission=False)
        repository.bind_search(actor.user_id, expired_search, "accepted before expiry", retained)
    assert (
        service.search(actor, "accepted before expiry", expired_search, expired)["candidates"] == []
    )


def test_ready_reuse_keeps_original_context_and_source_snapshot(
    admission: AdmissionHarness,
) -> None:
    actor = admission.actor()
    first, other = context(admission, actor), context(admission, actor)
    service = InternetMusicService(admission.sessions, object(), Provider())
    original_search, other_search = uuid4(), uuid4()
    service.search(actor, "first", original_search, first)
    acquisition = UUID(service.select(actor, original_search, "candidate00")["acquisition_id"])
    variant_id = admission.variant(actor)
    with admission.sessions.begin() as session:
        variant = present(session.get(AudioVariantRow, variant_id))
        variant.validation_status = "VALID"
        session.add(
            RecordingCanonicalVariantRow(
                recording_id=variant.recording_id,
                audio_variant_id=variant_id,
                policy_version="owner-verified-upload-v1",
                reason={"test": "ready"},
            )
        )
        ref = present(
            session.scalar(
                select(UserTrackRefRow).where(
                    UserTrackRefRow.user_id == actor.user_id,
                    UserTrackRefRow.recording_id == variant.recording_id,
                )
            )
        )
        saved = present(session.get(InternetAcquisitionRow, acquisition))
        saved.state, saved.user_track_ref_id, saved.audio_variant_id = (
            "READY",
            ref.user_track_ref_id,
            variant_id,
        )
        snapshot = dict(saved.selected_snapshot)
        session.add(
            ListeningEventRow(
                user_id=actor.user_id,
                device_id=actor.device_id,
                user_track_ref_id=ref.user_track_ref_id,
                recording_id=variant.recording_id,
                started_at=datetime.now(UTC),
                played_ms=1000,
                track_duration_ms=1000,
            )
        )
        session.flush()
        recording_before = session.execute(select(*RecordingRow.__table__.columns)).all()
        listening_before = session.execute(select(*ListeningEventRow.__table__.columns)).all()
    service.search(actor, "second", other_search, other)
    reused = service.select(actor, other_search, "candidate00")
    assert reused["acquisition_id"] == str(acquisition) and reused["state"] == "READY"
    with admission.sessions() as session:
        saved = present(session.get(InternetAcquisitionRow, acquisition))
        assert saved.search_id == original_search and saved.selected_snapshot == snapshot
        assert (
            present(
                PostgresCatalogueContextRepository(session).for_acquisition(
                    actor.user_id, acquisition
                )
            ).context_id
            == first
        )
        assert session.execute(select(*RecordingRow.__table__.columns)).all() == recording_before
        assert (
            session.execute(select(*ListeningEventRow.__table__.columns)).all() == listening_before
        )


def test_cross_owner_fk_and_immutable_guards(admission: AdmissionHarness) -> None:
    actor, other = admission.actor(), admission.actor()
    identity = context(admission, actor)
    service = InternetMusicService(admission.sessions, object(), EmptyProvider())
    search_id = uuid4()
    service.search(actor, "query", search_id, identity)
    for table, key, value in (
        ("internet_catalogue_context", "context_id", identity),
        ("internet_search_context", "search_id", search_id),
    ):
        for mutation in (
            f"DELETE FROM discovery.{table} WHERE {key}=:id",
            f"UPDATE discovery.{table} SET user_id=:owner WHERE {key}=:id",
        ):
            with (
                pytest.raises(DBAPIError, match="catalogue_context_immutable"),
                admission.engine.begin() as conn,
            ):
                conn.execute(text(mutation), {"id": value, "owner": other.user_id})
    other_search = uuid4()
    with pytest.raises(DBAPIError), admission.sessions.begin() as session:
        session.add(
            InternetSearchRow(
                search_id=other_search,
                user_id=other.user_id,
                query="other",
                candidates=[],
                snapshot_sha256=hashlib.sha256(b"[]").digest(),
                expires_at=datetime.now(UTC) + timedelta(hours=24),
            )
        )
        session.flush()
        session.add(
            InternetSearchContextRow(
                search_id=other_search,
                user_id=other.user_id,
                context_id=identity,
                request_sha256=b"h" * 32,
            )
        )
        session.flush()


def test_owner_purge_removes_only_its_context_and_search_bindings(
    pair: PairingHarness,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    sessions = sessionmaker(pair.engine, expire_on_commit=False)
    other = owner(sessions)
    own_context, other_context = uuid4(), uuid4()
    with sessions.begin() as session:
        repo = PostgresCatalogueContextRepository(session)
        repo.create(pair.actor.user_id, own_context, card(), datetime.now(UTC))
        repo.create(other.user_id, other_context, card(), datetime.now(UTC))
    service = InternetMusicService(sessions, object(), EmptyProvider())
    service.search(pair.actor, "private", uuid4(), own_context)
    service.search(pair.actor, "private second", uuid4(), own_context)
    other_search = uuid4()
    service.search(other, "other private", other_search, other_context)
    operation = overdue(pair, monkeypatch)
    with pair.engine.begin() as conn:
        conn.execute(
            text("SELECT account.purge_account(:owner,:operation)"),
            {"owner": pair.actor.user_id, "operation": operation},
        )
        assert conn.scalar(text("SELECT count(*) FROM discovery.internet_catalogue_context")) == 1
        assert conn.scalar(text("SELECT count(*) FROM discovery.internet_search_context")) == 1
    with sessions() as session:
        assert session.get(InternetCatalogueContextRow, own_context) is None
        assert (
            present(session.get(InternetCatalogueContextRow, other_context)).user_id
            == other.user_id
        )
        assert (
            present(session.get(InternetSearchContextRow, other_search)).context_id == other_context
        )


def test_migration_preserves_old_snapshot_and_refuses_receipt_loss(
    database_harness: DatabaseHarness,
    empty_database_name: str,
) -> None:
    database_harness.upgrade(empty_database_name, "0064_metadata_catalog_gate")
    owner, search_id = uuid4(), uuid4()
    with database_harness.connect(empty_database_name) as conn:
        conn.execute(
            "INSERT INTO account.user_account(user_id,display_name,role) VALUES(%s,'Old','USER')",
            (owner,),
        )
        conn.execute(
            "INSERT INTO discovery.internet_search "
            "VALUES(%s,%s,'old','[]',%s,now(),now()+interval '24 hours')",
            (search_id, owner, hashlib.sha256(b"[]").digest()),
        )
        before = conn.execute("SELECT * FROM discovery.internet_search").fetchall()
        conn.commit()
    database_harness.upgrade(empty_database_name)
    with database_harness.connect(empty_database_name) as conn:
        assert conn.execute("SELECT * FROM discovery.internet_search").fetchall() == before
        assert conn.execute(
            "SELECT count(*) FROM discovery.internet_search_context"
        ).fetchone() == (0,)
    database_harness.downgrade(empty_database_name, "0064_metadata_catalog_gate")
    database_harness.upgrade(empty_database_name)
    # Populated receipts must prevent a lossy downgrade; the failed transaction preserves them.
    with database_harness.connect(empty_database_name) as conn:
        conn.execute(
            "INSERT INTO discovery.internet_search_context(search_id,user_id,request_sha256) "
            "VALUES(%s,%s,%s)",
            (search_id, owner, b"r" * 32),
        )
        head_before = conn.execute("SELECT version_num FROM alembic_version").fetchone()
        assert head_before == ("0095_artist_subscription",)
        purge_before = conn.execute(
            "SELECT pg_get_functiondef('account.purge_account(uuid,uuid)'::regprocedure)"
        ).fetchone()
        receipts_before = conn.execute("SELECT * FROM discovery.internet_search_context").fetchall()
        conn.commit()
    with pytest.raises(DBAPIError, match="refusing to discard catalogue context"):
        database_harness.downgrade(empty_database_name, "0064_metadata_catalog_gate")
    with database_harness.connect(empty_database_name) as conn:
        # The 0065 refusal rolls back the preceding empty 0066 downgrade in the same transaction.
        assert conn.execute("SELECT version_num FROM alembic_version").fetchone() == head_before
        assert (
            conn.execute(
                "SELECT pg_get_functiondef('account.purge_account(uuid,uuid)'::regprocedure)"
            ).fetchone()
            == purge_before
        )
        assert (
            conn.execute("SELECT * FROM discovery.internet_search_context").fetchall()
            == receipts_before
        )
        assert conn.execute("SELECT * FROM discovery.internet_search").fetchall() == before
        assert conn.execute(
            "SELECT count(*) FROM discovery.internet_search_context"
        ).fetchone() == (1,)


def test_catalogue_release_order_is_frozen_and_manual_choice_survives(
    admission: AdmissionHarness,
) -> None:
    actor = admission.actor()
    receipt = context(admission, actor)
    provider = Mock(spec_set=InternetMusicProvider)
    source = dict(
        provider="YouTube", title="Song", artist="Artist", duration_ms=180000, _linked=True
    )
    provider.search.return_value = [
        dict(source, candidate_id="candidate00", rank=1, _album="Unknown"),
        dict(source, candidate_id="candidate01", rank=2, _album="Edition"),
    ]
    lookup = Mock(return_value={})
    service = InternetMusicService(admission.sessions, object(), provider, release_lookup=lookup)
    identity = uuid4()
    response = service.search(actor, "Artist Song", identity, receipt)
    rows = response["candidates"]
    assert [(row["candidate_id"], row["rank"]) for row in rows] == [
        ("candidate01", 1),
        ("candidate00", 2),
    ]
    assert all("_album" not in row and "_linked" not in row for row in rows)
    provider.search.return_value = []
    assert service.search(actor, "Artist Song", identity, receipt) == response
    lookup.assert_called_once()
    provider.search.assert_called_once()
    selected = service.select(actor, identity, "candidate00")
    with admission.sessions() as session:
        record = session.get_one(InternetAcquisitionRow, UUID(selected["acquisition_id"]))
        assert record.candidate_id == "candidate00"
        assert "_album" not in record.selected_snapshot
        assert "_linked" not in record.selected_snapshot

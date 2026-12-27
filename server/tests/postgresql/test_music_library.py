"""Real database proof for owner identity preservation and immutable Internet choices."""

import hashlib
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Barrier
from typing import Any
from unittest.mock import Mock, patch
from uuid import UUID, uuid4

import pytest
from autplay.adapters.internet_music import InternetMusicProvider
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    JobRow,
    LibraryEntryRow,
    RecordingRow,
    UserAccountRow,
    UserSessionRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.internet_music import (
    InternetAcquisitionRow,
    InternetSearchRow,
)
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_library import MusicError as ApiError
from autplay.application.music_library import MusicLibraryService
from autplay.application.search_bar import ranked_tracks
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.domain.auth import AccountRole, Principal
from sqlalchemy import create_engine, func, select, text
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import Session, sessionmaker


def owner(sessions: sessionmaker[Session]) -> Principal:
    session_id = uuid4()
    with sessions.begin() as session:
        user = session.scalar(
            text(
                """INSERT INTO account.user_account(display_name,role)
                VALUES ('Music test','USER') RETURNING user_id"""
            )
        )
        device = session.scalar(
            text(
                """INSERT INTO account.device(user_id,device_name,platform,app_version)
                VALUES (:user,'Music test','ANDROID','test') RETURNING device_id"""
            ),
            {"user": user},
        )
        assert isinstance(user, UUID)
        assert isinstance(device, UUID)
        session.add(
            UserSessionRow(
                session_id=session_id,
                user_id=user,
                device_id=device,
                refresh_token_hash=hashlib.sha256(session_id.bytes).digest(),
                issued_at=datetime.now(UTC),
                expires_at=datetime.now(UTC) + timedelta(days=90),
                session_mode="V2",
                family_id=session_id,
                generation=0,
            )
        )
    return Principal(user, device, session_id, AccountRole.USER)


class Provider(InternetMusicProvider):
    calls = 0

    def search(self, query: str) -> list[dict[str, Any]]:
        del query
        self.calls += 1
        return [
            {
                "candidate_id": f"candidate0{i}",
                "provider": "YouTube",
                "title": f"Track {i}",
                "artist": "Artist",
                "duration_ms": 150000,
                "rank": i + 1,
            }
            for i in range(5)
        ]


def test_prepare_preserves_ref_and_library_and_replays(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    principal = owner(sessions)
    with sessions.begin() as session:
        ref = UserTrackRefRow(
            user_id=principal.user_id,
            raw_title="Phone song",
            raw_artist="Phone artist",
            resolution_status="UNRESOLVED",
        )
        session.add(ref)
        session.flush()
        entry = LibraryEntryRow(
            user_id=principal.user_id,
            user_track_ref_id=ref.user_track_ref_id,
            source="IMPORT",
            availability_status="LOCAL",
        )
        session.add(entry)
        session.flush()
        ref_id, entry_id = ref.user_track_ref_id, entry.library_entry_id
    service = MusicLibraryService(sessions, object())
    recording = service.prepare(principal, ref_id)
    assert service.prepare(principal, ref_id) == recording
    with sessions() as session:
        ref_row = session.get(UserTrackRefRow, ref_id)
        entry_row = session.get(LibraryEntryRow, entry_id)
        assert ref_row is not None and ref_row.recording_id == recording
        assert entry_row is not None and entry_row.availability_status == "LOCAL"
        assert session.scalar(select(func.count()).select_from(RecordingRow)) == 1
        assert session.scalar(select(func.count()).select_from(UserTrackRefRow)) == 1
    with pytest.raises(ApiError) as denied:
        service.prepare(owner(sessions), ref_id)
    assert denied.value.status_code == 404
    engine.dispose()


def test_verified_musicbrainz_disc_position_keeps_joint_and_release_credits_separate(
    database_url: str,
) -> None:
    from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
    from autplay.adapters.postgresql.confirmed_edition import project_edition
    from autplay.application.sync import _edition_tracks
    from sqlalchemy import text

    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    principal = owner(sessions)
    service = MusicLibraryService(sessions, object())
    with sessions.begin() as session:
        ref = UserTrackRefRow(
            user_id=principal.user_id,
            raw_title="BASS PESADÃO",
            raw_artist="SVRGN",
            resolution_status="UNRESOLVED",
        )
        session.add(ref)
        session.flush()
        session.add(
            LibraryEntryRow(
                user_id=principal.user_id,
                user_track_ref_id=ref.user_track_ref_id,
                source="IMPORT",
                availability_status="LOCAL",
            )
        )
    service.prepare(principal, ref.user_track_ref_id)
    musicians = [
        {
            "name": name,
            "mbid": str(uuid4()),
            "credited_name": name,
            "join_phrase": join,
            "role": "PRIMARY",
        }
        for name, join in (("SVRGN", " & "), ("RAGETRAIN", ""))
    ]
    release = str(uuid4())
    album_artist = str(uuid4())
    snapshot = {
        "fields": {
            "mb_recording_id": str(uuid4()),
            "mb_release_group_id": str(uuid4()),
            "mb_release_id": release,
            "album": "Joint edition",
            "title": "BASS PESADÃO",
            "disc_number": 1,
            "track_number": 2,
            "release_date": "2026-05",
        },
        "release_track": str(uuid4()),
        "recording_members": musicians,
        "release_members": [
            {**musicians[0], "mbid": album_artist, "name": "Curator", "credited_name": "Curator"}
        ],
        "track_members": musicians,
        "type": "Single",
    }
    with sessions.begin() as session:
        stored = session.get(UserTrackRefRow, ref.user_track_ref_id)
        assert stored is not None
        assert project_edition(session, stored, snapshot)
        assert not project_edition(session, stored, snapshot)
        (row,) = _edition_tracks(session, principal.user_id)
        assert row.payload["release_mbid"] == release
        assert row.payload["release_date"] == "2026-05" and row.payload["sequence_no"] == 2
        assert row.payload["track_artist"] == "SVRGN & RAGETRAIN"
        assert session.scalar(text("SELECT count(*) FROM catalog.release_track")) == 1
    pages = CatalogPageCache(sessions)
    identity = pages.library_artist_id(principal.user_id, UUID(album_artist))
    assert identity and pages.artist_recordings(principal.user_id, UUID(identity)) == (
        album_artist,
        {},
    )
    other = uuid4()
    assert pages.library_artist_id(other, UUID(album_artist)) is None
    assert pages.artist_recordings(other, UUID(identity)) == (None, {})
    engine.dispose()


def test_search_snapshot_membership_replay_expiry_and_owner(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    principal = owner(sessions)
    provider = Provider()
    service = InternetMusicService(sessions, object(), provider)
    identity = uuid4()
    result = service.search(principal, "artist song", identity)
    assert len(result["candidates"]) == 5
    assert service.search(principal, "artist song", identity) == result
    assert provider.calls == 1
    with pytest.raises(ApiError):
        service.search(principal, "different song", identity)
    with pytest.raises(ApiError):
        service.select(principal, identity, "not_selected")
    selected = service.select(principal, identity, "candidate02")
    assert service.select(principal, identity, "candidate02") == selected
    other_search = service.search(principal, "another matching query", uuid4())
    assert service.select(principal, UUID(other_search["search_id"]), "candidate02") == selected
    with pytest.raises(ApiError):
        service.select(owner(sessions), identity, "candidate02")
    with sessions() as session:
        rows = session.scalars(select(InternetAcquisitionRow)).all()
        assert len(rows) == 1
        assert rows[0].selected_snapshot["title"] == "Track 2"
    with pytest.raises(DBAPIError), sessions.begin() as session:
        session.execute(
            text("UPDATE discovery.internet_search SET candidates='[]' WHERE search_id=:id"),
            {"id": identity},
        )
    with pytest.raises(DBAPIError), sessions.begin() as session:
        session.execute(text("UPDATE discovery.internet_acquisition SET candidate_id='changed'"))
    with sessions.begin() as session:
        expired = InternetSearchRow(
            search_id=uuid4(),
            user_id=principal.user_id,
            query="expired",
            candidates=result["candidates"],
            snapshot_sha256=b"0" * 32,
            expires_at=datetime.now(UTC) - timedelta(seconds=1),
        )
        session.add(expired)
    with pytest.raises(ApiError) as expiry:
        service.select(principal, expired.search_id, "candidate02")
    assert expiry.value.code == "music_search_expired"
    with sessions.begin() as session:
        old_search = InternetSearchRow(
            search_id=uuid4(),
            user_id=principal.user_id,
            query="old broad search",
            candidates=result["candidates"],
            snapshot_sha256=b"0" * 32,
            expires_at=datetime.now(UTC) + timedelta(hours=1),
        )
        session.add(old_search)
    assert service.search(principal, "old broad search", old_search.search_id)["candidates"] == []
    with pytest.raises(ApiError) as denied:
        service.select(principal, old_search.search_id, "candidate02")
    assert denied.value.code == "music_search_expired"
    engine.dispose()


@pytest.mark.parametrize("check_binding", [False, True])
def test_search_retry_at_limit_reuses_only_own_matching_preview(
    database_url: str, tmp_path: Path, check_binding: bool
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    actor = replace(owner(sessions), role=AccountRole.OWNER)
    other = owner(sessions)
    control = Mock()
    allowed = ("hitmo",)
    control.catalogue_status.return_value = Mock(
        shared_ready=True, search_bar=True, authorized_sources=allowed
    )
    agent = SharedAcquisition(tmp_path, actor.user_id, sessions, control=control)
    service = InternetMusicService(sessions, object(), Provider(), agent=agent)
    song = {"artist": "Fixture", "title": "Original", "duration_ms": 180000}
    rows = ranked_tracks("Fixture", {"hitmo": [song]}, allowed, for_display=True)
    control.search_sources.return_value = {"hitmo": [song]}
    operation = uuid4()
    try:
        with sessions.begin() as session:
            session.get_one(UserAccountRow, actor.user_id).role = "OWNER"
            for who, used in ((actor, 14), (other, 15)):
                for _ in range(used):
                    session.add(service._snapshot(who, uuid4(), "Earlier", []))
        # The transport ended after two early receipts but before the final write.
        receipt = service.save_search_page(actor, operation, "  Fixture ", 1, rows)
        assert isinstance(receipt, UUID) and receipt != operation
        more = ranked_tracks("Fixture", {"hitmo": [dict(song, title="Two")]}, allowed)
        assert service.save_search_page(actor, operation, "Fixture", 2, more) is not None
        replica = InternetMusicService(sessions, object(), Provider(), agent=agent)
        if check_binding:
            with pytest.raises(ApiError) as foreign:
                replica.search(other, "Fixture", operation, search_bar=True)
            assert foreign.value.status_code == 429
            for key, query, bar in (
                (operation, "Replacement", True),
                (operation, "Fixture", False),
                (receipt, "Fixture", True),
            ):
                with pytest.raises(ApiError) as conflict:
                    replica.search(actor, query, key, search_bar=bar)
                assert conflict.value.code == "music_operation_conflict"
            with pytest.raises(ApiError) as changed:
                replica.save_search_page(actor, operation, "Replacement", 3, more)
            assert changed.value.status_code == 409
            control.search_sources.assert_not_called()
        result = replica.search(actor, "Fixture", operation, search_bar=True)
        assert result["search_id"] == str(operation)
        assert result["candidates"][0]["candidate_id"] == rows[0]["candidate_id"]
        assert service.search(actor, "Fixture", operation, search_bar=True) == result
        with pytest.raises(ApiError) as exhausted:
            replica.search(actor, "Fixture", uuid4(), search_bar=True)
        assert exhausted.value.status_code == 429
        control.search_sources.assert_called_once()
    finally:
        engine.dispose()


@pytest.mark.parametrize("duration", [180000, 182000])
def test_search_retry_pins_available_cut_before_collapsing_editions(
    database_url: str, tmp_path: Path, duration: int
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    actor = replace(owner(sessions), role=AccountRole.OWNER)
    control = Mock()
    allowed = ("hitmo", "jamendo")
    control.catalogue_status.return_value = Mock(
        shared_ready=True, search_bar=True, authorized_sources=allowed
    )
    agent = SharedAcquisition(tmp_path, actor.user_id, sessions, control=control)
    service = InternetMusicService(sessions, object(), Provider(), agent=agent)
    song = {"artist": "Fixture", "title": "Original", "duration_ms": 180000}
    query = "Fixture Original"
    rows = ranked_tracks(query, {"hitmo": [song]}, allowed, for_display=True)
    identity = rows[0]["candidate_id"]
    operation = uuid4()
    try:
        with sessions.begin() as session:
            session.get_one(UserAccountRow, actor.user_id).role = "OWNER"
        receipt = service.save_search_page(actor, operation, query, 1, rows)
        assert receipt is not None
        # New API process, one complete reply, no local progressive history.
        control.search_sources.return_value = {
            "hitmo": [dict(song, duration_ms=duration)],
            "jamendo": [dict(song, duration_ms=458000)],
        }
        replica = InternetMusicService(sessions, object(), Provider(), agent=agent)
        result = replica.search(actor, query, operation, search_bar=True, progress=Mock())
        (chosen,) = result["candidates"]
        assert chosen["candidate_id"] == identity and chosen["duration_ms"] == duration
        assert chosen["provider"] == "Hitmo"
        selected = replica.select(actor, operation, identity)
        assert service.select(actor, receipt, identity) == selected
        # A different operation still ranks by corroboration, without inherited pins.
        fresh = replica.search(actor, query, uuid4(), search_bar=True)
        assert fresh["candidates"][0]["duration_ms"] == 458000
    finally:
        engine.dispose()


@pytest.mark.parametrize("revoked", ["soundcloud", "hitmo"])
def test_stream_only_drops_choices_from_revoked_sources(
    database_url: str, tmp_path: Path, revoked: str
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    actor = replace(owner(sessions), role=AccountRole.OWNER)
    control = Mock()
    allowed = ("hitmo", "jamendo", "soundcloud")
    status = Mock(shared_ready=True, search_bar=True, authorized_sources=allowed)
    control.catalogue_status.return_value = status
    agent = SharedAcquisition(tmp_path, actor.user_id, sessions, control=control)
    service = InternetMusicService(sessions, object(), Provider(), agent=agent)
    song = {"artist": "Fixture", "title": "Original", "duration_ms": 180000}
    query = "Fixture Original"
    operation = uuid4()
    initial = ranked_tracks(query, {"hitmo": [song]}, allowed, for_display=True)
    identity = initial[0]["candidate_id"]

    def lookup(*args: object, progress: Callable[..., None]) -> dict[str, list[dict[str, Any]]]:
        progress({"hitmo": [song]})
        status.authorized_sources = tuple(name for name in allowed if name != revoked)
        return {"hitmo": [song], "jamendo": [dict(song, duration_ms=458000)]}

    def save(rows: list[dict[str, Any]]) -> None:
        assert rows == initial
        assert service.save_search_page(actor, operation, query, 1, rows) is not None

    control.search_sources.side_effect = lookup
    try:
        with sessions.begin() as session:
            session.get_one(UserAccountRow, actor.user_id).role = "OWNER"
        publish = Mock(side_effect=save)
        result = service.search(actor, query, operation, search_bar=True, progress=publish)
        publish.assert_called_once_with(initial)
        (chosen,) = result["candidates"]
        if revoked == "hitmo":
            assert chosen["candidate_id"] != identity
            assert chosen["duration_ms"] == 458000 and chosen["provider"] == "Jamendo"
        else:
            assert chosen["candidate_id"] == identity
            assert chosen["duration_ms"] == 180000 and chosen["provider"] == "Hitmo"
    finally:
        engine.dispose()


def test_early_search_cover_and_selection_survive_final_search(
    database_url: str, tmp_path: Path
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    actor = replace(owner(sessions), role=AccountRole.OWNER)
    with sessions.begin() as session:
        session.get_one(UserAccountRow, actor.user_id).role = "OWNER"
    control = Mock()
    allowed = ("hitmo",)
    control.catalogue_status.return_value = Mock(
        shared_ready=True, search_bar=True, authorized_sources=allowed
    )
    agent = SharedAcquisition(tmp_path, actor.user_id, sessions, control=control)
    service = InternetMusicService(sessions, object(), Provider(), agent=agent)
    operation = uuid4()
    query = "Fixture"
    song = {"artist": query, "title": "Original", "duration_ms": 180000, "cover_ref": "a" * 64}
    rows = ranked_tracks(query, {"hitmo": [song]}, allowed, for_display=True)
    candidate = rows[0]["candidate_id"]
    page = service.save_search_page(actor, operation, query, 1, rows)
    assert page is not None and page != operation
    assert service.save_search_page(actor, operation, query, 1, rows) == page
    assert service.search_cover(actor, operation, candidate) is None

    # A separate API replica can already use the receipt while the search is incomplete.
    reader = InternetMusicService(sessions, object(), Provider(), agent=agent)
    control.search_cover.return_value = b"synthetic-image"
    with patch("autplay.adapters.search_artwork._jpeg", return_value=b"jpeg") as encode:
        assert reader.search_cover(actor, page, candidate) == b"jpeg"
        control.search_cover.assert_called_once_with(actor, "hitmo", song["cover_ref"])
        encode.assert_called_once_with(b"synthetic-image")
    selected = reader.select(actor, page, candidate)
    assert selected["state"] == "QUEUED"
    assert service.select(actor, page, candidate) == selected

    control.search_sources.return_value = {
        "hitmo": [dict(song, artist="FIXTURE", duration_ms=181000), dict(song, title="Another")]
    }
    result = service.search(actor, query, operation, search_bar=True)
    assert result["search_id"] == str(operation)
    assert len(result["candidates"]) == 2
    final = next(row for row in result["candidates"] if row["candidate_id"] == candidate)
    assert final["has_cover"] and "_search_art" not in final
    assert final["duration_ms"] == 181000 and final["artist"] == "FIXTURE"
    assert not any(key.startswith("_") for key in final)
    assert reader.search(actor, query, operation, search_bar=True) == result
    with patch("autplay.adapters.search_artwork._jpeg", return_value=b"jpeg"):
        assert service.search_cover(actor, operation, candidate) == b"jpeg"
        assert service.search_cover(actor, page, candidate) == b"jpeg"
    assert service.save_search_page(actor, operation, query, 1, rows) is None
    assert service.select(actor, operation, candidate) == selected
    assert reader.select(actor, page, candidate) == selected
    with sessions() as session:
        acquisition = session.scalars(select(InternetAcquisitionRow)).one()
        job = session.scalars(
            select(JobRow).where(JobRow.job_type == "music.internet.acquire")
        ).one()
        assert acquisition.search_id == page and acquisition.job_id == job.job_id
        assert acquisition.selected_snapshot["duration_ms"] == 180000
        assert AgentRecording.from_candidate(acquisition.selected_snapshot) is not None
    engine.dispose()


@pytest.mark.parametrize("source", ["import", "legacy_search"])
def test_two_searches_reuse_playable_prior_source(database_url: str, source: str) -> None:
    from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow

    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, principal, ref_id, _ = setup(database_url)
    variant_id = publish_audio(sessions, principal, ref_id)
    service = InternetMusicService(sessions, object(), Provider())
    candidate = Provider().search("one")[0]
    with sessions.begin() as session:
        session.get_one(AudioVariantRow, variant_id).duration_ms = candidate["duration_ms"]
        if source == "import":
            session.add(
                TrackMetadataRow(
                    user_track_ref_id=ref_id,
                    document={
                        "audio_variant_id": str(variant_id),
                        "acquisition_evidence": {"provider": "YOUTUBE", "source_id": "candidate00"},
                    },
                )
            )
        else:
            old_search = InternetSearchRow(
                search_id=uuid4(),
                user_id=principal.user_id,
                query="older search",
                candidates=[candidate],
                snapshot_sha256=b"x" * 32,
                expires_at=datetime.now(UTC) - timedelta(days=1),
            )
            old_job = JobRow(
                job_type="music.internet.acquire",
                schema_version=1,
                user_id=principal.user_id,
                state="COMPLETED",
                completed_at=datetime.now(UTC),
            )
            session.add_all([old_search, old_job])
            session.flush()
            session.add(
                InternetAcquisitionRow(
                    acquisition_id=uuid4(),
                    user_id=principal.user_id,
                    device_id=principal.device_id,
                    search_id=old_search.search_id,
                    candidate_id="candidate00",
                    selected_snapshot=candidate,
                    job_id=old_job.job_id,
                    state="READY",
                    user_track_ref_id=ref_id,
                    audio_variant_id=variant_id,
                )
            )
    searches = [
        UUID(service.search(principal, query, uuid4())["search_id"]) for query in ("one", "two")
    ]
    start = Barrier(2)

    def select_track(search: UUID) -> dict[str, Any]:
        start.wait(timeout=10)
        return service.select(principal, search, "candidate00")

    with ThreadPoolExecutor(max_workers=2) as pool:
        first, second = pool.map(select_track, searches)
    assert first == second == service.status(principal, UUID(first["acquisition_id"]))
    assert (first["state"], first["user_track_ref_id"], first["audio_variant_id"]) == (
        "READY",
        str(ref_id),
        str(variant_id),
    )
    with sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetAcquisitionRow)) == 1
        assert (
            session.scalar(
                select(func.count())
                .select_from(JobRow)
                .where(JobRow.job_type == "music.internet.acquire", JobRow.state != "COMPLETED")
            )
            == 0
        )
        assert session.scalar(select(func.count()).select_from(UserTrackRefRow)) == 1
    other = owner(sessions)
    other_search = UUID(service.search(other, "one", uuid4())["search_id"])
    assert service.select(other, other_search, "candidate00")["state"] == "QUEUED"
    assert service.select(principal, searches[0], "candidate01")["state"] == "QUEUED"
    engine.dispose()


def test_parallel_new_searches_share_one_download_even_after_pause(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    principal = owner(sessions)
    service = InternetMusicService(sessions, object(), Provider())
    searches = [
        UUID(service.search(principal, query, uuid4())["search_id"]) for query in ("a", "b")
    ]
    start = Barrier(2)

    def select_track(search: UUID) -> dict[str, Any]:
        start.wait(timeout=10)
        return service.select(principal, search, "candidate00")

    with ThreadPoolExecutor(max_workers=2) as pool:
        first, second = pool.map(select_track, searches)
    assert first == second and first["state"] == "QUEUED"
    with sessions.begin() as session:
        job = session.scalars(
            select(JobRow).where(JobRow.job_type == "music.internet.acquire")
        ).one()
        job.state = "PAUSED"
    third = UUID(service.search(principal, "c", uuid4())["search_id"])
    assert service.select(principal, third, "candidate00") == first
    engine.dispose()


class AlternateRecordings(Provider):
    def search(self, query: str) -> list[dict[str, Any]]:
        result = super().search(query)[0]
        result.update(candidate_id=query, title=" Original ", artist="ARTIST", duration_ms=182000)
        if query == "long-version":
            result["duration_ms"] = 182001
        if query == "other-artist":
            result["artist"] = "Guest"
        if query == "other-title":
            result["title"] = "Original (Remix)"
        return [result]


def test_metadata_dedup_owned_and_published_vault(database_url: str) -> None:
    from autplay.adapters.postgresql.shared_catalog import enable_bridge_catalog

    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, principal, ref, _ = setup(database_url)
    variant = publish_audio(sessions, principal, ref)  # 180000 ms
    service = InternetMusicService(sessions, object(), AlternateRecordings())

    def choose(actor: Principal, query: str) -> dict[str, Any]:
        search = service.search(actor, query, uuid4())
        return service.select(actor, UUID(search["search_id"]), query)

    saved = choose(principal, "one-id")
    assert saved["state"] == "READY" and saved["user_track_ref_id"] == str(ref)
    assert choose(principal, "different-id")["audio_variant_id"] == str(variant)
    # Only a published variant is reachable from a different listener.
    assert choose(owner(sessions), "private")["state"] == "QUEUED"
    with sessions.begin() as session:
        session.execute(
            text(
                "UPDATE vault.recording_canonical_variant "
                "SET policy_version='acquisition-verified-upload-v1'"
            )
        )
        assert enable_bridge_catalog(session) == 1
    listener = owner(sessions)
    shared = choose(listener, "public-id")
    again = choose(listener, "another-id")
    assert shared["state"] == again["state"] == "READY"
    assert shared["audio_variant_id"] == again["audio_variant_id"] == str(variant)
    assert shared["user_track_ref_id"] == again["user_track_ref_id"] != str(ref)
    with sessions() as session:
        assert (
            session.scalar(
                select(func.count())
                .select_from(LibraryEntryRow)
                .where(LibraryEntryRow.user_id == listener.user_id)
            )
            == 1
        )
        assert session.scalar(select(func.count()).select_from(AudioVariantRow)) == 1
        assert (
            session.scalar(
                select(func.count())
                .select_from(JobRow)
                .where(
                    JobRow.user_id == listener.user_id,
                    JobRow.job_type == "music.internet.acquire",
                    JobRow.state != "COMPLETED",
                )
            )
            == 0
        )
    for different in ("other-artist", "other-title", "long-version"):
        assert choose(listener, different)["state"] == "QUEUED"
    with sessions.begin() as session:
        session.execute(
            text(
                "UPDATE identity.source_provider SET enabled=false "
                "WHERE provider_key='autplay.server-catalog'"
            )
        )
    assert service.status(listener, UUID(shared["acquisition_id"]))["state"] == "FAILED"
    engine.dispose()


def test_different_ids_selected_concurrently_use_one_acquisition(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    principal = owner(sessions)
    service = InternetMusicService(sessions, object(), AlternateRecordings())
    requests = [
        (UUID(service.search(principal, key, uuid4())["search_id"]), key)
        for key in ("first-id", "second-id")
    ]
    start = Barrier(2)

    def choose(request: tuple[UUID, str]) -> dict[str, Any]:
        start.wait(timeout=10)
        return service.select(principal, *request)

    with ThreadPoolExecutor(max_workers=2) as pool:
        first, second = pool.map(choose, requests)
    assert first == second and first["state"] == "QUEUED"
    with sessions() as session:
        assert session.scalar(select(func.count()).select_from(InternetAcquisitionRow)) == 1
    engine.dispose()


def test_worker_fence_and_revocation_prevent_side_effect(database_url: str) -> None:
    from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
    from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
    from autplay.application.internet_music import INTERNET_ACQUIRE_JOB, InternetMusicHandler
    from autplay.application.job_worker import JobExecutionContext, JobLeaseLost

    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    principal = owner(sessions)
    service = InternetMusicService(sessions, object(), Provider())
    search = service.search(principal, "fence proof", uuid4())
    selected = service.select(principal, UUID(search["search_id"]), "candidate00")
    with sessions.begin() as session:
        lease = PostgresJobRepository(session).claim(
            worker_id="music-test",
            supported=(INTERNET_ACQUIRE_JOB,),
            lease_interval=timedelta(seconds=60),
            limit=1,
        )[0]
    context = JobExecutionContext(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(sessions),
        fence=lease.fence,
        lease_interval=timedelta(seconds=60),
    )
    handler = InternetMusicHandler(service)
    calls: list[str] = []
    identity = UUID(selected["acquisition_id"])
    handler._guarded(identity, context, lambda: calls.append("allowed"))
    with sessions.begin() as session:
        session.execute(
            text("UPDATE account.device SET revoked_at=now() WHERE device_id=:id"),
            {"id": principal.device_id},
        )
    with pytest.raises(ApiError):
        handler._guarded(identity, context, lambda: calls.append("revoked"))
    with sessions.begin() as session:
        session.execute(
            text("UPDATE jobs.job SET cancel_requested_at=now() WHERE job_id=:id"),
            {"id": lease.fence.job_id},
        )
    with pytest.raises(JobLeaseLost):
        handler._guarded(identity, context, lambda: calls.append("cancelled"))
    assert calls == ["allowed"]
    engine.dispose()

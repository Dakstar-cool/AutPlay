from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.adapters.postgresql.playback_search import (
    prepare_playback,
    prepare_room_playback,
    search_playback,
    search_playback_page,
)
from autplay.adapters.postgresql.shared_catalog import enable_bridge_catalog
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.vault_uploads import VaultNotFoundError, VaultPrincipal
from autplay.domain.auth import Principal
from autplay.domain.music_search import MusicSearchKind
from sqlalchemy import text

from .test_library_search import _track
from .test_music_library import owner
from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def test_search_collapses_only_playable_owner_aliases_before_paging(database_url: str) -> None:
    engine, sessions, user, track, _ = setup(database_url)
    try:
        publish_audio(sessions, user, track)
        listener = owner(sessions)
        with sessions.begin() as session:
            (hit,) = search_playback(session, user, "Original", 10, MusicSearchKind.ALL)
            session.execute(
                text(
                    "UPDATE library.library_entry SET availability_status='VAULT' "
                    "WHERE user_track_ref_id=:ref"
                ),
                {"ref": track},
            )
            for actor in (user, listener):
                alias, _ = _track(session, actor, title="Original alternate", availability="VAULT")
                session.execute(
                    text(
                        "INSERT INTO playlist.imported_track_reference "
                        "(user_track_ref_id,source_recording_id) VALUES (:ref,:rid)"
                    ),
                    {"ref": alias, "rid": UUID(str(hit["recording_id"]))},
                )
            page, cursor = search_playback_page(session, user, "Original", 1, MusicSearchKind.ALL)
            assert not cursor and [row["user_track_ref_id"] for row in page] == [str(track)]
            (linked,) = search_playback(session, user, "alternate", 10, MusicSearchKind.ALL)
            assert linked["recording_id"] == hit["recording_id"]
            (private,) = search_playback(session, listener, "alternate", 10, MusicSearchKind.ALL)
            assert private["recording_id"] is None
            _track(session, user, title="Original alternate")
            assert len(search_playback(session, user, "alternate", 10, MusicSearchKind.ALL)) == 2
    finally:
        engine.dispose()


def test_private_and_published_search_only_prepares_playback_on_request(database_url: str) -> None:
    engine, sessions, uploader, track, _ = setup(database_url)
    try:
        variant = publish_audio(sessions, uploader, track)
        listener = owner(sessions)
        with sessions.begin() as session:

            def search(actor: Principal) -> list[dict[str, object]]:
                return search_playback(session, actor, "Original", 10, MusicSearchKind.ALL)

            assert search(listener) == []
            owned = search(uploader)[0]
            assert owned["user_track_ref_id"] == str(track)
            recording = UUID(str(owned["recording_id"]))
            runtime = PostgresVaultRuntime(session)
            audience = VaultPrincipal(listener.user_id, listener.device_id)
            with pytest.raises(VaultNotFoundError):
                runtime.resolve_stream_with_recording(audience, variant)
            assert prepare_room_playback(session, listener, recording) is None
            assert prepare_playback(session, listener.user_id, [uuid4()]) == []
            session.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
            assert enable_bridge_catalog(session) == 1
            stream, target = runtime.resolve_stream_with_recording(audience, variant)
            assert target == recording
            assert stream == runtime.resolve_stream(audience, variant)
            assert len(search(uploader)) == 1
            (hit,) = search(listener)
            assert (hit["title"], hit["artist"], hit["duration_ms"]) == (
                "Original",
                "Artist",
                180000,
            )
            assert hit["user_track_ref_id"] != str(track)
            count_ref = text("SELECT count(*) FROM library.user_track_ref WHERE user_id=:owner")
            args = {"owner": listener.user_id}
            assert session.scalar(count_ref, args) == 0
            room_track = prepare_room_playback(session, listener, recording)
            assert room_track is not None
            assert room_track["user_track_ref_id"] == hit["user_track_ref_id"]
            for _ in range(2):
                assert prepare_playback(
                    session, listener.user_id, [UUID(str(hit["catalog_id"]))]
                ) == [hit["user_track_ref_id"]]
            assert session.scalar(count_ref, args) == 1
            assert (
                PostgresVaultRuntime(session).resolve_owner_playback_variant(
                    listener.user_id, UUID(str(hit["user_track_ref_id"])), include_catalog=True
                )
                == variant
            )
            assert (
                session.scalar(
                    text("SELECT count(*) FROM library.library_entry WHERE user_id=:owner"), args
                )
                == 0
            )
            session.execute(
                text(
                    "UPDATE identity.external_reference SET deleted_at=now() "
                    "WHERE external_reference_id=:id"
                ),
                {"id": UUID(str(hit["catalog_id"]))},
            )
            with pytest.raises(VaultNotFoundError):
                runtime.resolve_stream_with_recording(audience, variant)
            assert search(listener) == []
            assert prepare_room_playback(session, listener, recording) is None
            assert prepare_playback(session, listener.user_id, [UUID(str(hit["catalog_id"]))]) == []
    finally:
        engine.dispose()


def test_vault_pages_continue_past_one_hundred_without_overlaps(database_url: str) -> None:
    from datetime import UTC, datetime

    from sqlalchemy.orm import Session

    engine, _sessions, user, _, _ = setup(database_url)
    try:
        with Session(engine) as session:
            when = datetime.now(UTC)
            expected = {
                str(_track(session, user, title=f"Needle {i}", now=when)[1]) for i in range(128)
            }
            session.flush()
            first, cursor = search_playback_page(
                session, user, "Needle", 100, MusicSearchKind.TRACK
            )
            assert len(first) == 100 and cursor
            second, end = search_playback_page(
                session, user, "Needle", 100, MusicSearchKind.TRACK, cursor
            )
            assert len(second) == 28 and end is None
            assert {row["library_entry_id"] for row in first + second} == expected
    finally:
        engine.dispose()


def test_all_matches_effective_pairs_without_broadening_typed_search(database_url: str) -> None:
    engine, sessions, user, _, _ = setup(database_url)
    try:
        other = owner(sessions)
        with sessions.begin() as session:
            ref, entry = _track(session, user, artist="Nebo7", title="Glide", album="Old")
            hidden, _ = _track(session, user, artist="Nebo7", title="Hidden", album="100%_")
            session.add_all(
                [
                    TrackMetadataRow(
                        user_track_ref_id=ref, document={"fields": {"album": "100%_"}}
                    ),
                    TrackMetadataRow(
                        user_track_ref_id=hidden, document={"fields": {"album": None}}
                    ),
                ]
            )
            _track(session, user, artist="Nebo7", title="Wildcard", album="100xyz")
            _track(session, other, artist="Nebo7", title="Glide", album="100%_")
            session.flush()
            for query in (
                "nebo7 Glide",
                "nebo7 + Glide",
                "Glide — NEBO7",
                "nebo7 - 100%_",
                "100%_ nebo7",
                "100%_",
            ):
                (hit,) = search_playback(session, user, query, 10, MusicSearchKind.ALL)
                assert hit["library_entry_id"] == str(entry)
                assert hit["album"] == "100%_"
            assert not search_playback(session, user, "Nebo7 Old", 10, MusicSearchKind.ALL)
            for kind in (MusicSearchKind.ARTIST, MusicSearchKind.ALBUM, MusicSearchKind.TRACK):
                assert not search_playback(session, user, "Nebo7 Glide", 10, kind)
            (song,) = search_playback(session, user, "Glide", 10, MusicSearchKind.TRACK)
            assert "album" not in song
    finally:
        engine.dispose()


def test_all_ranks_exact_fields_before_paging_and_preserves_ambiguity(database_url: str) -> None:
    engine, sessions, user, _, _ = setup(database_url)
    try:
        with sessions.begin() as session:
            _, album = _track(session, user, artist="Nebo7", title="Other", album="Glide")
            _, track = _track(session, user, artist="Nebo7", title="Glide")
            _, live = _track(
                session, user, artist="Nebo7", title="Glide live", availability="VAULT"
            )
            session.flush()
            for query in ("Glide", "Nebo7 Glide"):
                page, cursor = search_playback_page(session, user, query, 2, MusicSearchKind.ALL)
                assert [hit["library_entry_id"] for hit in page] == [str(track), str(album)]
                assert cursor
                rest, end = search_playback_page(
                    session, user, query, 2, MusicSearchKind.ALL, cursor
                )
                assert [hit["library_entry_id"] for hit in rest] == [str(live)]
                assert end is None
    finally:
        engine.dispose()


def test_all_published_hits_use_only_matching_public_releases(database_url: str) -> None:
    engine, sessions, uploader, ref, _ = setup(database_url)
    try:
        publish_audio(sessions, uploader, ref)
        listener = owner(sessions)
        with sessions.begin() as session:
            session.add(
                TrackMetadataRow(user_track_ref_id=ref, document={"fields": {"album": "Private"}})
            )
            session.flush()
            row = session.execute(
                text("""
                SELECT r.recording_id, r.artist_credit_id
                FROM library.user_track_ref u JOIN catalog.recording r USING(recording_id)
                WHERE u.user_track_ref_id=:ref
            """),
                {"ref": ref},
            ).one()
            for title in ("Waves Deluxe", "Waves"):
                session.execute(
                    text("""
                    WITH g AS (INSERT INTO catalog.release_group
                        (artist_credit_id,title,normalized_title,primary_type)
                        VALUES (:artist,:title,lower(:title),'ALBUM') RETURNING release_group_id),
                    rel AS (INSERT INTO catalog.release(release_group_id,artist_credit_id,title)
                        SELECT release_group_id,:artist,:title FROM g RETURNING release_id),
                    m AS (INSERT INTO catalog.medium(release_id,position)
                        SELECT release_id,1 FROM rel RETURNING medium_id)
                    INSERT INTO catalog.release_track
                        (medium_id,recording_id,artist_credit_id,sequence_no,title)
                        SELECT medium_id,:recording,:artist,1,'Original' FROM m
                """),
                    {"artist": row.artist_credit_id, "recording": row.recording_id, "title": title},
                )

            def search(query: str) -> list[dict[str, object]]:
                return search_playback(session, listener, query, 10, MusicSearchKind.ALL)

            assert not search("Waves")
            session.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
            assert enable_bridge_catalog(session) == 1
            assert not search("Private")
            for query in ("Artist — Original", "Original - Artist"):
                (song,) = search(query)
                assert song["title"] == "Original" and "album" not in song
            for query in ("Waves", "Artist Waves", "Waves — Artist", "Artist + Waves"):
                (hit,) = search(query)
                assert hit["album"] == "Waves" and "catalog_id" in hit
            session.execute(text("UPDATE catalog.release SET deleted_at=now()"))
            assert not search("Artist Waves")
    finally:
        engine.dispose()

"""Whole account data transfers through real disposable PostgreSQL domains."""

from __future__ import annotations

from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any, cast
from uuid import UUID, uuid4, uuid5

import pytest
from autplay.adapters.postgresql.models import (
    ListeningEventRow,
    PlaylistEntryRow,
    PlaylistRow,
    PortableAccountRecordRow,
    SyncEventRow,
    UserInteractionEventRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.portable_taste import PortableTasteSignalRow
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.application.portable_account_data import (
    PortableAccountDataService,
    validate_portable_record,
)
from autplay.application.social import SocialService
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.profile_pairing import ProfilePairingError
from cryptography.hazmat.primitives.asymmetric import ec
from sqlalchemy import func, select, text

from .conftest import DatabaseHarness
from .identity_factory import (
    QueryRef,
    append_evaluation,
    append_review,
    force_deferred_constraints,
    insert_release_set,
    make_candidates,
)
from .test_portable_accounts import binding_body, passport, proof, services

EPOCH = datetime(1970, 1, 1, tzinfo=UTC)


def _register(
    database_url: str, key: ec.EllipticCurvePrivateKey, user_id: UUID, tmp_path: Path
) -> tuple[Any, PortableAccountDataService, Principal]:
    engine, account, _ = services(database_url, tmp_path)
    command = binding_body(
        account.challenge("REGISTER", "test-source", document=passport(key, user_id)),
        ec.generate_private_key(ec.SECP256R1()),
    )
    result = account.complete(command, proof(key, command))
    actor = Principal(
        user_id, UUID(str(result["device_id"])), UUID(str(result["session_id"])), AccountRole.USER
    )
    return engine, PortableAccountDataService(account.sessions), actor


def _listening(
    event: UUID, track: UUID, now: datetime, aliases: list[UUID] | None = None
) -> dict[str, Any]:
    return {
        "record_id": str(event),
        "kind": "LISTENING",
        "document": {
            "version": 1,
            "updated_at_ms": int(now.timestamp() * 1000),
            "event_ids": [str(v) for v in (aliases or [event])],
            "track_key": str(track),
            "title": "Portable title",
            "artist": "Portable artist",
            "genres": ["Rock"],
            "started_at_ms": int(now.timestamp() * 1000),
            "played_ms": 45000,
            "duration_ms": 180000,
            "excluded_from_taste": False,
            "event_origin": "ORGANIC",
            "context": "GENERAL",
        },
    }


def test_portable_taste_requires_a_rating_not_a_card_action(
    database_url: str, tmp_path: Path
) -> None:
    owner, track, recording = uuid4(), uuid4(), uuid4()
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), owner, tmp_path
    )
    now = datetime.now(UTC) - timedelta(days=1)
    ratings = {uuid4(): ("LIKE", 1000), uuid4(): ("DISLIKE", -1000)}
    legacy = {
        "record_id": str(uuid4()),
        "kind": "TASTE",
        "document": {
            "version": 1,
            "updated_at_ms": int(now.timestamp() * 1000),
            "track_key": str(recording),
            "interaction": "LIKE",
            "weight": 1000,
        },
    }
    try:
        with data.sessions.begin() as session:
            session.add(UserTrackRefRow(user_track_ref_id=track, user_id=owner))
            session.flush()
            session.add(
                UserTrackPreferenceRow(user_track_ref_id=track, preference="LIKED", updated_at=now)
            )
            for feedback in ("SELECTED", "DISMISSED"):
                session.add(
                    UserInteractionEventRow(
                        interaction_id=uuid4(),
                        user_id=owner,
                        device_id=actor.device_id,
                        event_type="RECOMMENDATION_FEEDBACK_RECORDED",
                        recording_id=recording,
                        payload={"feedback_type": feedback},
                        created_at=now,
                    )
                )
            for event, (rating, _) in ratings.items():
                session.add(
                    ListeningEventRow(
                        listening_event_id=event,
                        user_id=owner,
                        device_id=actor.device_id,
                        user_track_ref_id=track,
                        started_at=now,
                        created_at=now,
                        played_ms=45000,
                        explicit_feedback=rating,
                    )
                )
        page = data.get(actor, "tastes", EPOCH, UUID(int=0))
        items = cast(list[dict[str, Any]], page["records"])
        rows = [validate_portable_record(item) for item in items]
        assert len(rows) == 2
        assert {key: (doc["interaction"], doc["weight"]) for key, _, doc, _ in rows} == {
            uuid5(event, "autplay:portable-taste:v1:" + rating): (rating, weight)
            for event, (rating, weight) in ratings.items()
        }
        # A previous v1 transfer lacks provenance even when the same recording
        # also appears in the recommendation history.
        for _ in range(2):
            data.put(actor, {"account_id": str(owner), "records": [legacy]})
        assert data.get(actor, "records", EPOCH, UUID(int=0))["records"] == [legacy]
        merged = cast(list[Any], data.get(actor, "tastes", EPOCH, UUID(int=0))["records"])
        assert len(merged) == 3
        assert legacy in merged
        preferences = cast(
            list[dict[str, Any]], data.get(actor, "preferences", EPOCH, UUID(int=0))["records"]
        )
        assert len(preferences) == 1
        assert preferences[0]["document"]["preference"] == "LIKED"
        with data.sessions() as session:
            assert session.scalar(select(func.count()).select_from(UserInteractionEventRow)) == 2
    finally:
        engine.dispose()


def test_two_signed_in_devices_share_one_portable_preference(
    database_url: str, tmp_path: Path
) -> None:
    root, owner, track, distinct_track = (
        ec.generate_private_key(ec.SECP256R1()),
        uuid4(),
        uuid4(),
        uuid4(),
    )
    engine, account, _ = services(database_url, tmp_path)

    def bind(purpose: str, device_key: ec.EllipticCurvePrivateKey, **credentials: Any) -> Principal:
        command = binding_body(
            account.challenge(purpose, "test-source", **credentials),
            device_key,
        )
        result = account.complete(command, proof(root, command))
        return Principal(
            owner, UUID(str(result["device_id"])), UUID(str(result["session_id"])), AccountRole.USER
        )

    def preference(key: UUID, updated: datetime, value: str) -> dict[str, Any]:
        return {
            "record_id": str(uuid5(owner, f"autplay:portable-preference:v1:{key}")),
            "kind": "PREFERENCE",
            "document": {
                "version": 1,
                "updated_at_ms": int(updated.timestamp() * 1000),
                "track_key": str(key),
                "title": "Adieu",
                "artist": "Rammstein",
                "preference": value,
                "rating": None,
                "excluded_from_taste": False,
            },
        }

    try:
        first_key = ec.generate_private_key(ec.SECP256R1())
        first = bind("REGISTER", first_key, document=passport(root, owner))
        second = bind("LOGIN", ec.generate_private_key(ec.SECP256R1()), login="portable_test")
        assert first.device_id != second.device_id
        data = PortableAccountDataService(account.sessions)
        original_time = datetime.now(UTC) - timedelta(minutes=5)
        original = preference(track, original_time, "LIKED")
        original["document"]["liked_at_ms"] = 1_577_836_800_000
        independent = preference(distinct_track, original_time, "LIKED")
        data.put(first, {"account_id": str(owner), "records": [original, independent]})
        baseline = data.get(second, "records", EPOCH, UUID(int=0))
        assert baseline["records"] == [original, independent]

        projected = uuid5(owner, f"autplay:portable-track:v1:{track}")
        with data.sessions() as session:
            liked = session.get(UserTrackPreferenceRow, projected)
            assert liked is not None and liked.liked_at_ms == 1_577_836_800_000
            event = session.scalar(
                select(SyncEventRow).where(SyncEventRow.aggregate_id == projected)
            )
            assert event is not None and isinstance(event.payload, dict)
            assert event.payload["liked_at_ms"] == liked.liked_at_ms
        alias = preference(projected, original_time, "LIKED")
        batch = {"account_id": str(owner), "records": [alias]}
        assert data.put(second, batch)["accepted"] == [original["record_id"]]
        assert data.get(first, "records", EPOCH, UUID(int=0)) == baseline

        unlike_time = original_time + timedelta(minutes=1)
        unlike = preference(projected, unlike_time, "NEUTRAL")
        data.put(second, {"account_id": str(owner), "records": [unlike]})
        data.put(first, {"account_id": str(owner), "records": [original]})
        data.put(second, batch)
        page = data.get(first, "records", EPOCH, UUID(int=0))
        assert page["records"] == [independent, preference(track, unlike_time, "NEUTRAL")]
        with data.sessions() as session:
            assert session.scalar(select(func.count()).select_from(UserTrackRefRow)) == 2
            changed = session.get(UserTrackPreferenceRow, projected)
            assert changed is not None and changed.preference == "NEUTRAL"
            assert changed.liked_at_ms is None
            assert session.scalar(select(func.count()).select_from(SyncEventRow)) == 3

        signed_in_again = bind("LOGIN", first_key, login="portable_test")
        assert signed_in_again.device_id == first.device_id
        assert signed_in_again.session_id != first.session_id
        assert data.get(signed_in_again, "records", EPOCH, UUID(int=0)) == page

        artist_key = "mb:b2d122f9-eadb-4930-a196-8f221eeb0c66"
        artist_id = str(uuid5(owner, f"autplay:portable-artist-preference:v1:{artist_key}"))
        artist_document = {
            "version": 1,
            "updated_at_ms": 0,
            "artist_key": artist_key,
            "name": "Rammstein",
            "liked": True,
            "artist_aliases": [f"{UUID(int=1)}/{UUID(int=2)}"],
        }
        artist_heart = {
            "record_id": artist_id,
            "kind": "ARTIST_PREFERENCE",
            "document": artist_document,
        }
        heart_batch = {"account_id": str(owner), "records": [artist_heart]}
        data.put(signed_in_again, heart_batch)
        received = data.get(second, "artist_preferences", EPOCH, UUID(int=0))
        assert received["records"] == [artist_heart]
        assert data.get(second, "records", EPOCH, UUID(int=0)) == page

        unlike_document = dict(
            artist_document,
            updated_at_ms=2,
            liked=False,
            artist_aliases=[f"{UUID(int=3)}/{UUID(int=4)}"],
        )
        unlike_artist = dict(artist_heart, document=unlike_document)
        data.put(second, {"account_id": str(owner), "records": [unlike_artist]})
        data.put(signed_in_again, heart_batch)
        cursor = cast(dict[str, str], received["cursor"])
        assert data.get(
            signed_in_again,
            "artist_preferences",
            datetime.fromisoformat(cursor["time"]),
            UUID(cursor["id"]),
        )["records"] == [
            dict(
                unlike_artist,
                document=dict(
                    unlike_document,
                    artist_aliases=[f"{UUID(int=1)}/{UUID(int=2)}", f"{UUID(int=3)}/{UUID(int=4)}"],
                ),
            )
        ]
    finally:
        engine.dispose()


def test_legacy_account_moves_between_servers_with_stable_domain_copies(
    database_harness: DatabaseHarness,
    migrated_template_database: str,
    database_url: str,
    tmp_path: Path,
) -> None:
    target_name = database_harness.create_database(template=migrated_template_database)
    root, owner = ec.generate_private_key(ec.SECP256R1()), uuid4()
    source_engine, source, actor = _register(database_url, root, owner, tmp_path)
    target_engine = None
    try:
        target_engine, target, target_actor = _register(
            database_harness.database_url(target_name), root, owner, tmp_path
        )
        now = datetime.now(UTC) - timedelta(days=1)
        track, event, playlist, entry, taste = (uuid4() for _ in range(5))
        with source.sessions.begin() as session:
            session.add(
                UserTrackRefRow(
                    user_track_ref_id=track,
                    user_id=owner,
                    raw_title="Legacy title",
                    raw_artist="Legacy artist",
                )
            )
            session.add(
                PlaylistRow(
                    playlist_id=playlist,
                    owner_user_id=owner,
                    name="Legacy list",
                    visibility="PUBLIC",
                    updated_at=now,
                )
            )
            session.flush()
            session.add_all(
                [
                    TrackMetadataRow(
                        user_track_ref_id=track,
                        state="READY",
                        document={
                            "fields": {
                                "title": "Metadata title",
                                "artist": "Metadata artist",
                                "genres": ["Rock"],
                            },
                            "raw_source": {"private_authority": "omitted"},
                        },
                    ),
                    ListeningEventRow(
                        listening_event_id=event,
                        user_id=owner,
                        device_id=actor.device_id,
                        user_track_ref_id=track,
                        started_at=now,
                        created_at=now,
                        played_ms=45000,
                    ),
                    UserTrackPreferenceRow(
                        user_track_ref_id=track, preference="LIKED", rating=5, updated_at=now
                    ),
                    PlaylistEntryRow(
                        playlist_entry_id=entry,
                        playlist_id=playlist,
                        user_track_ref_id=track,
                        added_by_user_id=owner,
                        position_key="A",
                        updated_at=now,
                    ),
                    PortableTasteSignalRow(
                        user_id=owner,
                        record_id=taste,
                        user_track_ref_id=track,
                        interaction="SKIP",
                        weight=-500,
                        occurred_at_ms=int(now.timestamp() * 1000),
                        updated_at=now,
                    ),
                ]
            )
        exports: list[dict[str, Any]] = []
        for name in ("history", "preferences", "playlists", "playlist_entries", "tastes"):
            page = source.get(actor, name, EPOCH, UUID(int=0))
            items = cast(list[dict[str, Any]], page["records"])
            assert len(items) == 1
            for record in items:
                validate_portable_record(record)
                exports.append(record)
        # Import the entry first: no dependency on batching or source download order.
        target.put(target_actor, {"account_id": str(owner), "records": list(reversed(exports))})
        before = target.get(target_actor, "records", EPOCH, UUID(int=0))
        target.put(target_actor, {"account_id": str(owner), "records": exports})
        assert target.get(target_actor, "records", EPOCH, UUID(int=0)) == before
        with target.sessions() as session:
            assert session.scalar(select(func.count()).select_from(ListeningEventRow)) == 1
            assert session.scalar(select(func.count()).select_from(UserTrackPreferenceRow)) == 1
            assert session.scalar(select(func.count()).select_from(PortableTasteSignalRow)) == 1
            applied_playlist = session.get(PlaylistRow, playlist)
            applied_entry = session.get(PlaylistEntryRow, entry)
            assert applied_playlist is not None and applied_playlist.name == "Legacy list"
            assert applied_playlist.visibility == "PRIVATE"
            assert applied_entry is not None and applied_entry.removed_at is None
            applied_track = session.get(UserTrackRefRow, applied_entry.user_track_ref_id)
            assert applied_track is not None and applied_track.recording_id is None
            assert applied_track.resolution_status == "UNRESOLVED"
            update = session.scalars(
                select(SyncEventRow).where(
                    SyncEventRow.user_id == owner,
                    SyncEventRow.event_type == "PORTABLE_TRACK_PREFERENCE_PROJECTED",
                )
            ).one()
            assert isinstance(update.payload, dict)
            assert update.payload["server_user_track_ref_id"] == str(
                applied_track.user_track_ref_id
            )
            assert update.payload["preference"] == "LIKED"
            assert session.scalar(text("SELECT count(*) FROM vault.acquisition_record")) == 0
        for name in ("history", "preferences", "playlists", "playlist_entries", "tastes"):
            moved = cast(
                list[dict[str, Any]], target.get(target_actor, name, EPOCH, UUID(int=0))["records"]
            )
            original = cast(
                list[dict[str, Any]], source.get(actor, name, EPOCH, UUID(int=0))["records"]
            )
            assert moved == original
        summary = SocialService(target.sessions, None).owner_profile_statistics(
            target_actor, datetime.now(UTC)
        )
        assert summary["listened_ms"] == 45000
        assert summary["top_genres"] == [{"genre": "Rock", "listened_ms": 45000}]
    finally:
        source_engine.dispose()
        if target_engine is not None:
            target_engine.dispose()
        database_harness.drop_database(target_name)


def test_alias_bridge_and_clock_rollback_do_not_lose_or_double_count_records(
    database_url: str,
    tmp_path: Path,
) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    now = datetime.now(UTC) - timedelta(days=1)
    high, low, track = UUID(int=400), UUID(int=100), uuid4()
    try:
        data.put(
            actor, {"account_id": str(actor.user_id), "records": [_listening(high, track, now)]}
        )
        data.put(
            actor, {"account_id": str(actor.user_id), "records": [_listening(low, track, now)]}
        )
        with data.sessions.begin() as session:
            future_clock = datetime.now(UTC) + timedelta(days=1)
            session.execute(
                text("UPDATE account.portable_record SET updated_at=:time"), {"time": future_clock}
            )
        bridge = _listening(high, track, now, [high, low])
        accepted = data.put(actor, {"account_id": str(actor.user_id), "records": [bridge]})
        assert accepted["accepted"] == [str(low)]
        page = data.get(actor, "records", future_clock, high)
        records = cast(list[dict[str, Any]], page["records"])
        assert len(records) == 1 and records[0]["record_id"] == str(low)
        before = data.get(actor, "records", EPOCH, UUID(int=0))
        data.put(actor, {"account_id": str(actor.user_id), "records": [bridge]})
        assert data.get(actor, "records", EPOCH, UUID(int=0)) == before
        variant = _listening(low, track, now, [low, high])
        variant["document"].update(artist="Z artist", context="CYCLING", event_origin="PLAYLIST")
        data.put(actor, {"account_id": str(actor.user_id), "records": [variant]})
        converged = data.get(actor, "records", EPOCH, UUID(int=0))
        data.put(actor, {"account_id": str(actor.user_id), "records": [bridge]})
        data.put(actor, {"account_id": str(actor.user_id), "records": [variant]})
        assert data.get(actor, "records", EPOCH, UUID(int=0)) == converged
        merged = cast(list[dict[str, Any]], converged["records"])[0]["document"]
        assert merged["context"] == "CYCLING" and merged["event_origin"] == "ORGANIC"
        with data.sessions() as session:
            assert session.scalar(select(func.count()).select_from(ListeningEventRow)) == 2
            assert session.scalar(select(func.count()).select_from(PortableAccountRecordRow)) == 1
        summary = SocialService(data.sessions, None).owner_profile_statistics(
            actor, datetime.now(UTC)
        )
        assert summary["listened_ms"] == 45000
        assert cast(list[dict[str, Any]], summary["top_tracks"])[0]["play_session_count"] == 1
        bad = _listening(high, track, now, [high, low])
        bad["document"]["played_ms"] = 45001
        with pytest.raises(ProfilePairingError, match="account_record_identity_conflict"):
            data.put(actor, {"account_id": str(actor.user_id), "records": [bad]})
        with pytest.raises(ProfilePairingError, match="account_identity_conflict"):
            data.put(actor, {"account_id": str(uuid4()), "records": [bridge]})
    finally:
        engine.dispose()


def test_portable_taste_enters_recommendations_only_after_owner_identity_and_availability(
    database_harness: DatabaseHarness,
    database_name: str,
    database_url: str,
    tmp_path: Path,
) -> None:
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), uuid4(), tmp_path
    )
    now = datetime.now(UTC) - timedelta(days=1)
    track_key, taste_id = uuid4(), uuid4()
    record: dict[str, Any] = {
        "record_id": str(taste_id),
        "kind": "TASTE",
        "document": {
            "version": 1,
            "updated_at_ms": int(now.timestamp() * 1000),
            "track_key": str(track_key),
            "interaction": "LIKE",
            "weight": 1000,
        },
    }
    try:
        data.put(actor, {"account_id": str(actor.user_id), "records": [record]})
        runtime = SqlAlchemyRecommendationRuntime(data.sessions)
        assert (
            runtime.capture(
                actor.user_id, retained_until=datetime.now(UTC) + timedelta(days=1)
            ).tracks
            == ()
        )
        track_id = uuid5(actor.user_id, "autplay:portable-track:v1:" + str(track_key))
        with database_harness.connect(database_name) as connection:
            releases = insert_release_set(connection)
            candidates = make_candidates(connection, releases, 1)
            recording = candidates[0].recording_id
            predecessor = append_evaluation(
                connection,
                QueryRef("USER_TRACK_REF", "user_track_ref_id", track_id, actor.user_id),
                releases,
                candidates,
                state="REVIEW_REQUIRED",
            )
            append_review(
                connection,
                predecessor,
                action="ACCEPT",
                actor_user_id=actor.user_id,
                project=True,
            )
            force_deferred_constraints(connection)
            connection.execute(
                """INSERT INTO library.library_entry
                (user_id,user_track_ref_id,source,availability_status)
                VALUES (%s,%s,'LOCAL','LOCAL')""",
                (actor.user_id, track_id),
            )
            connection.commit()
        snapshot = runtime.capture(
            actor.user_id, retained_until=datetime.now(UTC) + timedelta(days=1)
        )
        assert len(snapshot.tracks) == 1
        assert snapshot.tracks[0].recording_id == recording
        assert snapshot.tracks[0].preference == "LIKED"
        assert snapshot.tracks[0].organic_play_count == 0  # Taste is never fake history.
        assert snapshot.tracks[0].authorized is True
        newer = {
            **record,
            "document": {
                **record["document"],
                "updated_at_ms": int((now + timedelta(hours=1)).timestamp() * 1000),
                "interaction": "EXCLUDE",
                "weight": 0,
            },
        }
        data.put(actor, {"account_id": str(actor.user_id), "records": [newer]})
        assert (
            runtime.capture(actor.user_id, retained_until=datetime.now(UTC) + timedelta(days=1))
            .tracks[0]
            .excluded
        )
    finally:
        engine.dispose()

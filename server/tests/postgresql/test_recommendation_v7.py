"""V7 distinguishes historical playback evidence from the owner's actual ratings."""

from dataclasses import replace
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID, uuid4, uuid7

import pytest
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.domain.recommendations import RecommendationQuery, RecommendationSurface
from autplay.entrypoints.composition import build_recommendation_service
from psycopg import Connection
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from .test_core_invariants import (
    _append_applied_auto_match,
    _insert_device,
    _insert_recording,
    _insert_user,
    _insert_user_track_ref,
    _prepare_active_policy,
)


def _library(db: Connection[Any], *names: str) -> tuple[UUID, dict[str, UUID], dict[str, UUID]]:
    owner = _insert_user(db, role="OWNER")
    matcher, calibrator, threshold = _prepare_active_policy(db, owner)
    alternative = _insert_recording(db, "alternative")
    tracks = {name: _insert_recording(db, name) for name in names}
    refs = {name: _insert_user_track_ref(db, owner) for name in names}
    for name in names:
        _append_applied_auto_match(
            db,
            user_id=owner,
            user_track_ref_id=refs[name],
            selected_recording_id=tracks[name],
            second_recording_id=alternative,
            matcher=matcher,
            calibrator=calibrator,
            threshold=threshold,
        )
        db.execute(
            "INSERT INTO library.library_entry "
            "(user_id,user_track_ref_id,source,availability_status) VALUES (%s,%s,'LOCAL','LOCAL')",
            (owner, refs[name]),
        )
    db.execute(
        "UPDATE catalog.recording SET identity_status='ACTIVE' WHERE recording_id=ANY(%s)",
        (list(tracks.values()),),
    )
    return owner, tracks, refs


def test_v7_ignores_implicit_ratings_before_picking_latest_explicit_signal_and_replays_v6(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner, tracks, refs = _library(
        db, "complete", "skip", "liked", "disliked", "excluded", "like", "dislike", "exclude"
    )
    now = datetime.now(UTC)
    for name, preference in (("liked", "LIKED"), ("disliked", "DISLIKED"), ("excluded", "NEUTRAL")):
        db.execute(
            "INSERT INTO library.user_track_preference "
            "(user_track_ref_id,preference,excluded_from_taste,updated_at) VALUES (%s,%s,%s,%s)",
            (refs[name], preference, name == "excluded", now - timedelta(days=3)),
        )

    def signal(name: str, action: str, weight: int, days: int) -> None:
        when = now - timedelta(days=days)
        db.execute(
            "INSERT INTO library.portable_taste_signal "
            "(user_id,record_id,user_track_ref_id,interaction,weight,occurred_at_ms,updated_at) "
            "VALUES (%s,%s,%s,%s,%s,%s,%s)",
            (owner, uuid4(), refs[name], action, weight, int(when.timestamp() * 1000), when),
        )

    signal("like", "LIKE", 1000, 2)
    signal("dislike", "DISLIKE", -1000, 2)
    signal("exclude", "EXCLUDE", 0, 2)
    for name in ("complete", "dislike", "disliked", "exclude", "excluded"):
        signal(name, "COMPLETE", 1000, 1)
    for name in ("skip", "liked", "like"):
        signal(name, "SKIP", -500, 1)
    db.commit()
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine)
        legacy = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="6")
        previous = RecommendationService(
            snapshots=legacy,
            traces=legacy,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("5")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        )
        query = RecommendationQuery(owner, RecommendationSurface.RECOMMENDATIONS, seed=19)
        old = previous.recommend(query)
        assert {item.recording_id for item in old.items} == {
            tracks[k] for k in ("complete", "dislike", "disliked", "exclude", "excluded")
        }
        service = build_recommendation_service(engine)
        new = service.recommend(query)
        snapshot = legacy.load(owner, new.request.snapshot.snapshot_id)
        assert snapshot is not None and snapshot.policy_version == "11"
        expected = {
            tracks["complete"]: "NEUTRAL",
            tracks["skip"]: "NEUTRAL",
            tracks["liked"]: "LIKED",
            tracks["like"]: "LIKED",
        }
        assert {t.recording_id: t.preference for t in snapshot.tracks} == expected
        assert {item.recording_id for item in new.items} == set(expected)
        continued = service.recommend(replace(query, excluded_recording_ids=(tracks["like"],)))
        context = legacy.load(owner, continued.request.snapshot.snapshot_id)
        assert context is not None
        assert {t.recording_id: t.preference for t in context.tracks} == expected
        assert {i.recording_id for i in continued.items} == set(expected) - {tracks["like"]}
        # A later skip cannot undo either kind of veto. A new explicit decision applies.
        for name in ("dislike", "disliked", "exclude", "excluded"):
            signal(name, "SKIP", -500, 0)
        signal("complete", "DISLIKE", -1000, 0)
        db.commit()
        assert {item.recording_id for item in service.recommend(query).items} == (
            set(expected) - {tracks["complete"]}
        )
        for response in (old, new):
            request_id = response.request.recommendation_request_id
            assert service.exact_replay(owner, request_id) == response
            assert service.algorithmic_replay(owner, request_id) == response
    finally:
        engine.dispose()


def test_v7_wave_plays_and_brief_direct_starts_do_not_grant_artist_affinity(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner, tracks, refs = _library(db, "wave", "short", "full", "direct")
    device = _insert_device(db, owner)
    for name, origin, played, duration in (
        ("wave", "WAVE", 2000, 180000),
        ("wave", "WAVE", 180000, 180000),
        ("short", "ORGANIC", 29999, 180000),
        ("full", "ORGANIC", 18000, 20000),
        ("direct", "SEARCH", 30000, 180000),
    ):
        db.execute(
            "INSERT INTO library.listening_event "
            "(user_id,device_id,user_track_ref_id,recording_id,event_origin,started_at,"
            "played_ms,track_duration_ms,completion_ratio) VALUES (%s,%s,%s,%s,%s,now(),%s,%s,%s)",
            (owner, device, refs[name], tracks[name], origin, played, duration, played / duration),
        )
        if origin == "ORGANIC":
            db.execute(
                "INSERT INTO sync.sync_event (event_id,user_id,event_type,schema_version,"
                "aggregate_type,aggregate_id,payload) SELECT listening_event_id,user_id,"
                "'LISTENING_EVENT_RECORDED',1,'LISTENING_EVENT',listening_event_id,"
                '\'{"playback_source":"FAVORITES_MANUAL"}\'::jsonb FROM library.listening_event '
                "WHERE user_id=%s AND user_track_ref_id=%s",
                (owner, refs[name]),
            )
    db.commit()
    engine = create_engine(database_url)
    try:
        runtime = SqlAlchemyRecommendationRuntime(sessionmaker(engine), snapshot_policy_version="7")
        snap = runtime.capture(
            owner,
            retained_until=datetime.now(UTC) + timedelta(days=1),
            include_short_term_interest=True,
        )
        assert snap.owner_organic_play_count == 2
        assert {t.recording_id for t in snap.tracks if t.favorites_play_age_ms is not None} == {
            tracks["full"]
        }
        assert {
            t.recording_id: (t.play_count, t.organic_play_count, t.recommended_play_count)
            for t in snap.tracks
        } == {
            tracks["wave"]: (2, 0, 2),
            tracks["short"]: (1, 0, 0),
            tracks["full"]: (1, 1, 0),
            tracks["direct"]: (1, 1, 0),
        }
    finally:
        engine.dispose()


def test_account_history_survives_rotation_and_replay_without_cross_owner_leakage(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner, tracks, refs = _library(db, "hidden", "available")
    device = _insert_device(db, owner)
    other = _insert_user(db, role="USER")
    db.execute(
        "UPDATE library.library_entry SET availability_status='PENDING' WHERE user_track_ref_id=%s",
        (refs["hidden"],),
    )

    def listen(excluded: bool) -> None:
        db.execute(
            "INSERT INTO library.listening_event "
            "(user_id,device_id,user_track_ref_id,recording_id,event_origin,started_at,"
            "played_ms,track_duration_ms,completion_ratio,excluded_from_taste) "
            "VALUES (%s,%s,%s,%s,'ORGANIC',now(),60000,120000,0.5,%s)",
            (owner, device, refs["hidden"], tracks["hidden"], excluded),
        )

    listen(True)
    listen(False)
    db.commit()
    engine = create_engine(database_url)
    try:
        service = build_recommendation_service(engine)
        runtime = SqlAlchemyRecommendationRuntime(sessionmaker(engine), snapshot_policy_version="7")
        query = RecommendationQuery(owner, RecommendationSurface.RECOMMENDATIONS)
        result = service.recommend(query)
        snap = runtime.load(owner, result.request.snapshot.snapshot_id)
        assert snap is not None and snap.owner_organic_play_count == 1
        assert all(t.organic_play_count == 0 for t in snap.tracks)
        assert [i.recording_id for i in result.items] == [tracks["available"]]
        assert (
            runtime.capture(
                other, retained_until=datetime.now(UTC) + timedelta(days=1)
            ).owner_organic_play_count
            == 0
        )
        listen(False)
        db.commit()
        updated = service.recommend(query)
        later = runtime.load(owner, updated.request.snapshot.snapshot_id)
        assert later is not None and later.owner_organic_play_count == 2
        assert later.tracks == snap.tracks
        assert later.reference.input_snapshot_sha256 != snap.reference.input_snapshot_sha256
        assert runtime.load(owner, result.request.snapshot.snapshot_id) == snap
        assert service.algorithmic_replay(owner, result.request.recommendation_request_id) == result
    finally:
        engine.dispose()


@pytest.mark.parametrize("policy", ["7", "8", "9"])
def test_pending_likes_cannot_take_the_shortlist_from_playable_songs(
    database_connection: Connection[Any], database_url: str, policy: str
) -> None:
    db = database_connection
    waiting = [f"pending-{i}" for i in range(10)]
    ready = ["one", "two", "three", "four"]
    owner, tracks, refs = _library(db, *ready, *waiting)
    db.execute(
        "UPDATE library.library_entry SET availability_status='PENDING' "
        "WHERE user_track_ref_id=ANY(%s)",
        ([refs[name] for name in waiting],),
    )
    db.execute(
        "INSERT INTO library.user_track_preference (user_track_ref_id,preference) "
        "SELECT user_track_ref_id,'LIKED' FROM library.library_entry "
        "WHERE user_id=%s AND availability_status='PENDING'",
        (owner,),
    )
    db.commit()
    engine = create_engine(database_url)
    try:
        runtime = SqlAlchemyRecommendationRuntime(
            sessionmaker(engine), snapshot_policy_version=policy
        )
        # Make the pending items outnumber both the capture and its 2x SQL shortlist.
        runtime._snapshot_limit = len(ready)
        snap = runtime.capture(owner, retained_until=datetime.now(UTC) + timedelta(days=1))
        assert {t.recording_id for t in snap.tracks} == {tracks[name] for name in ready}
        # With unverified VAULT tracks the bounded audio probe is exhausted.
        # All playable LOCAL tracks must still survive the offline selection.
        db.execute(
            "UPDATE library.library_entry SET availability_status='VAULT' "
            "WHERE user_track_ref_id=ANY(%s)",
            ([refs[name] for name in waiting],),
        )
        db.execute(
            "UPDATE library.user_track_preference SET preference='NEUTRAL' "
            "WHERE user_track_ref_id=ANY(%s)",
            ([refs[name] for name in waiting],),
        )
        db.execute(
            "INSERT INTO library.user_track_preference (user_track_ref_id,preference) "
            "SELECT user_track_ref_id,'LIKED' FROM library.library_entry "
            "WHERE user_id=%s AND availability_status='LOCAL'",
            (owner,),
        )
        db.commit()
        offline = runtime.capture(
            owner, retained_until=datetime.now(UTC) + timedelta(days=1), offline_pack=True
        )
        assert {t.recording_id for t in offline.tracks} == {tracks[name] for name in ready}
    finally:
        engine.dispose()

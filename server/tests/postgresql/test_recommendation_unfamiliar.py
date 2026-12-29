"""The discovery chip samples unheard owner audio before either SQL limit."""

from collections.abc import Iterator
from dataclasses import replace
from datetime import UTC, datetime
from uuid import UUID, uuid7

import pytest
from autplay.adapters.postgresql.models import (
    ImportedTrackReferenceRow,
    ListeningEventRow,
    PortableTasteSignalRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.qa167_vectors import MODEL, install, publish_vectors
from autplay.adapters.postgresql.recommendations import (
    _UNFAMILIAR_QUERIES,
    SqlAlchemyRecommendationRuntime,
)
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.domain.recommendations import RecommendationQuery, RecommendationSurface
from autplay.entrypoints.composition import build_recommendation_service
from sqlalchemy import Engine, create_engine, text
from sqlalchemy.orm import sessionmaker

from .test_music_library import owner
from .test_qa167_vectors import _audio


@pytest.fixture
def engine(database_url: str) -> Iterator[Engine]:
    db = create_engine(database_url)
    try:
        yield db
    finally:
        db.dispose()


def test_unfamiliar_requires_live_vectors_and_keeps_owner_evidence_on_replay(
    engine: Engine,
) -> None:
    sessions = sessionmaker(engine)
    user = owner(sessions)
    uid = user.user_id
    vectors: tuple[list[float], ...] = ([1, 0], [0, 1], [1, 0], [0, 1], [-1, 0])
    rows = [_audio(sessions, user, v) for v in vectors]
    liked, played, a, b, opposite = (UUID(row["recording_id"]) for row in rows)
    service = build_recommendation_service(engine)
    query = RecommendationQuery(uid, RecommendationSurface.RECOMMENDATIONS, unfamiliar_only=True)
    assert not service.recommend(query).items
    with sessions.begin() as s:
        assert s.scalar(text("SELECT to_regclass('ml.qa167_vector')")) is None
        install(s)
        assert publish_vectors(s, uid, rows, apply=True)["applied"] == len(rows)
    assert not service.recommend(query).items  # No owner evidence yet.
    with sessions.begin() as s:
        s.execute(
            text("""
                INSERT INTO library.user_track_preference
                    (user_track_ref_id, preference, excluded_from_taste, updated_at)
                SELECT user_track_ref_id, 'LIKED', false, now() FROM library.user_track_ref
                WHERE user_id=:owner AND recording_id=:liked
            """),
            {"owner": uid, "liked": liked},
        )
        s.execute(
            text("""
                INSERT INTO library.listening_event
                    (user_id,device_id,user_track_ref_id,recording_id,event_origin,started_at,
                     played_ms,track_duration_ms)
                SELECT user_id,:device,user_track_ref_id,recording_id,'ORGANIC',now(),35000,60000
                FROM library.user_track_ref WHERE user_id=:owner AND recording_id=:played
            """),
            {"device": user.device_id, "owner": uid, "played": played},
        )
    result = service.recommend(query)
    assert {item.recording_id for item in result.items} == {a, b}
    assert all("AUDIO_SIMILARITY" in item.reason_codes for item in result.items)
    runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="11")
    snapshot = runtime.load(uid, result.request.snapshot.snapshot_id)
    assert snapshot is not None
    assert {t.recording_id: t.audio_similarity_ppm for t in snapshot.tracks} == {
        a: 650_000,
        b: 350_000,
        opposite: -650_000,
    }
    atomic = RecommendationService(
        snapshots=runtime,
        traces=runtime,
        registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("10")),
        ids=uuid7,
        clock=lambda: datetime.now(UTC),
        atomic_writer=runtime,
    )
    continued = atomic.recommend(replace(query, excluded_recording_ids=(a,)))
    assert [item.recording_id for item in continued.items] == [b]
    with sessions.begin() as s:
        s.execute(text("DELETE FROM ml.qa167_vector WHERE user_id=:owner"), {"owner": uid})
    assert not service.recommend(query).items
    assert service.recommend(replace(query, unfamiliar_only=False)).items
    for response in (result, continued):
        request = response.request.recommendation_request_id
        assert service.exact_replay(uid, request) == response
        assert service.algorithmic_replay(uid, request) == response


def test_both_probes_skip_special_wave_portable_and_unindexed_tracks(engine: Engine) -> None:
    sessions = sessionmaker(engine)
    user = owner(sessions)
    uid = user.user_id
    rows = [_audio(sessions, user, [1, 0]) for _ in range(7)]
    wave, portable, skip, complete, a, b, _ = (UUID(row["recording_id"]) for row in rows)
    with sessions.begin() as s:
        install(s)
        assert publish_vectors(s, uid, rows[:-1], apply=True)["applied"] == 6
        s.execute(
            text("""
                INSERT INTO library.listening_event
                    (user_id,device_id,user_track_ref_id,recording_id,event_origin,started_at,
                     played_ms,track_duration_ms)
                SELECT user_id,:device,user_track_ref_id,nullif(recording_id,:portable),
                       'WAVE',now(),2000,60000
                FROM library.user_track_ref
                WHERE user_id=:owner AND recording_id IN (:wave,:portable)
            """),
            {"device": user.device_id, "owner": uid, "wave": wave, "portable": portable},
        )
        s.execute(
            text("""
                INSERT INTO sync.sync_event
                    (event_id,user_id,event_type,schema_version,aggregate_type,aggregate_id,payload)
                SELECT listening_event_id,user_id,'LISTENING_EVENT_RECORDED',1,
                       'LISTENING_EVENT',listening_event_id,'{"wave_activity":{"id":"work"}}'
                FROM library.listening_event WHERE user_id=:owner AND recording_id=:wave
            """),
            {"owner": uid, "wave": wave},
        )
        s.execute(
            text("""
                INSERT INTO library.portable_taste_signal
                    (user_id,record_id,user_track_ref_id,interaction,weight,occurred_at_ms,updated_at)
                SELECT user_id,uuidv7(),user_track_ref_id,
                       CASE WHEN recording_id=:skip THEN 'SKIP' ELSE 'COMPLETE' END,
                       CASE WHEN recording_id=:skip THEN -500 ELSE 1000 END,1,now()
                FROM library.user_track_ref WHERE user_id=:owner AND recording_id IN (:skip,:play)
            """),
            {"owner": uid, "skip": skip, "play": complete},
        )
        for sql in _UNFAMILIAR_QUERIES:
            ids = s.scalars(
                text(sql),
                dict(
                    user_id=uid,
                    owner=uid,
                    model=MODEL,
                    seed=5,
                    limit=1,
                    offline_pack=False,
                    queued=[],
                    expiry_ms=0,
                    favorites_source="FAVORITES_MANUAL",
                ),
            )
            assert set(ids) == {a, b}


def test_import_aliases_count_only_for_the_owner_and_yield_to_actual_recordings(
    engine: Engine,
) -> None:
    sessions = sessionmaker(engine)
    user, other = owner(sessions), owner(sessions)
    uid = user.user_id
    rows = [_audio(sessions, user, [1, 0]) for _ in range(9)]
    ids = [UUID(row["recording_id"]) for row in rows]
    seed, heard, actual, liked, rated, blocked, skipped, portable_like, fresh = ids
    now = datetime.now(UTC)
    with sessions.begin() as s:
        install(s)
        assert publish_vectors(s, uid, rows, apply=True)["applied"] == len(rows)

        def alias(recording: UUID, account: UUID = uid) -> UUID:
            ref = UserTrackRefRow(user_id=account, raw_title="Imported")
            s.add(ref)
            s.flush()
            s.add(
                ImportedTrackReferenceRow(
                    user_track_ref_id=ref.user_track_ref_id, source_recording_id=recording
                )
            )
            return ref.user_track_ref_id

        primary = s.scalar(
            text("""
                SELECT user_track_ref_id FROM library.user_track_ref
                WHERE user_id=:owner AND recording_id=:seed
            """),
            {"owner": uid, "seed": seed},
        )
        # A stale link on the resolved seed must not mark the fresh song as liked.
        s.add(ImportedTrackReferenceRow(user_track_ref_id=primary, source_recording_id=fresh))
        s.add(UserTrackPreferenceRow(user_track_ref_id=primary, preference="LIKED"))
        s.add(UserTrackPreferenceRow(user_track_ref_id=alias(liked), preference="LIKED"))
        s.add(UserTrackPreferenceRow(user_track_ref_id=alias(rated), rating=4))
        s.add(UserTrackPreferenceRow(user_track_ref_id=alias(blocked), excluded_from_taste=True))
        # A vote without any recording must not exclude the whole live profile.
        unresolved = UserTrackRefRow(user_id=uid, raw_title="Unresolved")
        s.add(unresolved)
        s.flush()
        s.add(UserTrackPreferenceRow(user_track_ref_id=unresolved.user_track_ref_id, rating=4))
        foreign = alias(fresh, other.user_id)
        s.add(UserTrackPreferenceRow(user_track_ref_id=foreign, preference="DISLIKED"))
        for ref_id, recording in ((alias(heard), None), (alias(fresh), actual)):
            s.add(
                ListeningEventRow(
                    user_id=uid,
                    device_id=user.device_id,
                    user_track_ref_id=ref_id,
                    recording_id=recording,
                    started_at=now,
                    played_ms=2000,
                )
            )
        for track, interaction, weight in ((skipped, "SKIP", -500), (portable_like, "LIKE", 1000)):
            s.add(
                PortableTasteSignalRow(
                    user_id=uid,
                    record_id=uuid7(),
                    user_track_ref_id=alias(track),
                    interaction=interaction,
                    weight=weight,
                    occurred_at_ms=1,
                    updated_at=now,
                )
            )
    service = build_recommendation_service(engine)
    query = RecommendationQuery(uid, RecommendationSurface.RECOMMENDATIONS, unfamiliar_only=True)
    result = service.recommend(query)
    assert [item.recording_id for item in result.items] == [fresh]
    regular = service.recommend(replace(query, unfamiliar_only=False))
    runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="11")
    snapshot = runtime.load(uid, regular.request.snapshot.snapshot_id)
    assert snapshot is not None
    assert {t.recording_id for t in snapshot.tracks} == set(ids)

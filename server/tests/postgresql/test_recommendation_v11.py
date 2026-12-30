"""QA167 affinity for snapshot 11 uses only currently visible owner audio."""

from collections.abc import Iterator
from uuid import UUID

import pytest
from autplay.adapters.postgresql import recommendations as queries
from autplay.adapters.postgresql.qa167_vectors import install, publish_vectors
from autplay.adapters.postgresql.recommendation_audio import audio_scores
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.domain.recommendations import (
    FAVORITES_PLAYBACK_SOURCE,
    SHORT_TERM_EXPIRY_MS,
    RecommendationQuery,
    RecommendationSurface,
)
from autplay.entrypoints.composition import build_recommendation_service
from sqlalchemy import Engine, create_engine, text
from sqlalchemy.orm import Session, sessionmaker

from .test_music_library import owner
from .test_qa167_vectors import OTHER, PROFILE, _audio


@pytest.fixture
def engine(database_url: str) -> Iterator[Engine]:
    db = create_engine(database_url)
    try:
        yield db
    finally:
        db.dispose()


@pytest.fixture
def sessions(engine: Engine) -> sessionmaker[Session]:
    return sessionmaker(engine)


@pytest.mark.parametrize("offline", [False, True])
def test_shared_inputs_match_separate_page_and_owner_evidence(
    sessions: sessionmaker[Session], offline: bool
) -> None:
    user = owner(sessions)
    tracks = [_audio(sessions, user, [1, 0]) for _ in range(5)]
    recordings = [UUID(t["recording_id"]) for t in tracks]
    with sessions.begin() as s:
        s.execute(
            text("""
                INSERT INTO library.user_track_preference
                    (user_track_ref_id, preference, excluded_from_taste, updated_at)
                SELECT user_track_ref_id, 'LIKED', false, now() FROM library.user_track_ref
                WHERE user_id=:owner AND recording_id=ANY(CAST(:ids AS uuid[]))
            """),
            {"owner": user.user_id, "ids": recordings[:3]},
        )
        s.execute(
            text("""
                UPDATE library.library_entry entry SET availability_status='EXTERNAL'
                FROM library.user_track_ref ref
                WHERE ref.user_track_ref_id=entry.user_track_ref_id
                  AND ref.user_id=:owner AND ref.recording_id=:external
            """),
            {"owner": user.user_id, "external": recordings[0]},
        )
        # A two-track probe cannot contain all the likes. The offline filter and
        # queue belong to the page and must never restrict the owner's signals.
        params = dict(
            user_id=user.user_id,
            limit=1,
            seed=-5,
            queued=recordings[:2],
            offline_pack=offline,
            favorites_source=FAVORITES_PLAYBACK_SOURCE,
            expiry_ms=SHORT_TERM_EXPIRY_MS,
        )
        page = s.execute(text(queries._BALANCED_QUERIES["11"][0]), params).all()
        evidence = s.execute(
            text(queries._OWNER_SIGNALS_SQL),
            dict(params, queued=[], offline_pack=False, expiry_ms=0),
        ).all()
        merged = s.execute(text(queries._PAGE_AND_SIGNALS_SQL), params).all()
        assert len(page) == 2 and len(evidence) == 3
        assert recordings[0] in {row.signal_id for row in merged}
        if offline:
            assert recordings[0] not in {row.recording_id for row in merged}
        assert [row[:-5] for row in merged if row.recording_id] == page
        assert sorted(tuple(row[-5:]) for row in merged if row.signal_id) == sorted(
            tuple(row) for row in evidence
        )


def test_audio_snapshot_replays_after_vector_removal(
    engine: Engine, sessions: sessionmaker[Session]
) -> None:
    user = owner(sessions)
    uid = user.user_id
    liked = _audio(sessions, user, [1, 0])
    similar = _audio(sessions, user, [4, 3])
    seed = UUID(liked["recording_id"])
    target = UUID(similar["recording_id"])
    with sessions.begin() as s:
        install(s)
        assert publish_vectors(s, uid, [liked, similar], apply=True)["applied"] == 2
        s.execute(
            text("""
                INSERT INTO library.user_track_preference
                    (user_track_ref_id, preference, excluded_from_taste, updated_at)
                SELECT user_track_ref_id, 'LIKED', false, now() FROM library.user_track_ref
                WHERE user_id=:owner AND recording_id=:seed
            """),
            {"owner": uid, "seed": seed},
        )

    service = build_recommendation_service(engine)
    runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="11")
    query = RecommendationQuery(uid, RecommendationSurface.RECOMMENDATIONS, seed=7, exploration=0.0)
    previous = service.recommend(query, pipeline_version="9")
    before = service.recommend(query)
    assert previous.items == before.items
    for result, version, ranker in ((previous, "9", "3"), (before, "10", "4")):
        pipeline = result.request.pipeline
        assert (pipeline.pipeline_key, pipeline.version) == ("cpu-baseline", version)
        components = {component.kind: component.version for component in pipeline.components}
        assert components["ranker"] == ranker
        assert components["reranker"] == "5"
    snapshot = runtime.load(uid, before.request.snapshot.snapshot_id)
    assert snapshot is not None and snapshot.policy_version == "11"
    tracks = {track.recording_id: track for track in snapshot.tracks}
    assert tracks[seed].preference == "LIKED"
    assert tracks[seed].audio_similarity_ppm is None
    assert tracks[target].audio_similarity_ppm == 800_000
    assert tracks[target].audio_profile == PROFILE
    item = next(i for i in before.items if i.recording_id == target)
    assert "AUDIO_SIMILARITY" in item.reason_codes
    assert [c.raw_score for c in item.contributions if c.source_key == "audio_similarity"] == [0.8]

    # Keep both recordings and the explicit like. Remove only the seed's embedding.
    with sessions.begin() as s:
        s.execute(
            text("DELETE FROM ml.qa167_vector WHERE user_id=:owner AND recording_id=:seed"),
            {"owner": uid, "seed": seed},
        )
    for result in (previous, before):
        request_id = result.request.recommendation_request_id
        assert service.exact_replay(uid, request_id) == result
        assert service.algorithmic_replay(uid, request_id) == result

    after = service.recommend(query)
    fresh = runtime.load(uid, after.request.snapshot.snapshot_id)
    assert fresh is not None and fresh.reference != snapshot.reference
    assert all(t.audio_similarity_ppm is None and t.audio_profile is None for t in fresh.tracks)
    current = next(i for i in after.items if i.recording_id == target)
    assert "AUDIO_SIMILARITY" not in current.reason_codes
    assert all(c.source_key != "audio_similarity" for c in current.contributions)
    assert item.score - current.score == pytest.approx(0.20 * 0.8)


def test_audio_optional_and_leave_one_out(sessions: sessionmaker[Session]) -> None:
    user = owner(sessions)
    uid = user.user_id
    vectors: tuple[list[float], ...] = ([8, 0], [-2, 0], [0, 3], [1, 1])
    rows = [_audio(sessions, user, v) for v in vectors]
    a, b, c, missing = (UUID(row["recording_id"]) for row in rows)
    with sessions.begin() as s:
        assert audio_scores(s, uid, {b}, {a}, set()) == {}
        assert s.scalar(text("SELECT to_regclass('ml.qa167_vector')")) is None
        install(s)
        assert publish_vectors(s, uid, rows[:3], apply=True)["applied"] == 3
        assert audio_scores(s, uid, set(), {a}, {b}) == {}
        assert audio_scores(s, uid, {a}, set(), set()) == {}
        assert audio_scores(s, uid, {a}, {missing}, set()) == {}
        assert audio_scores(s, uid, {a}, {a}, {a}) == {}
        assert audio_scores(s, uid, {a, missing}, {a}, {a, b}) == {a: (-1_000_000, PROFILE)}
        assert audio_scores(s, uid, {a}, {a, b}, {a}) == {a: (-1_000_000, PROFILE)}
        assert audio_scores(s, uid, {a}, {a, c}, {a, b}) == {a: (-350_000, PROFILE)}
        # Opposite unit vectors cancel. A missing centre is not a zero similarity.
        assert audio_scores(s, uid, {c}, {a, b}, set()) == {}
        assert audio_scores(s, uid, {c}, {a}, set()) == {c: (0, PROFILE)}


def test_audio_normalizes_each_seed_before_weighting_centres(
    sessions: sessionmaker[Session],
) -> None:
    user = owner(sessions)
    uid = user.user_id
    # The two centroids point along orthogonal diagonals despite unequal input norms.
    vectors: tuple[list[float], ...] = ([20, 0], [0, 2], [1, 0], [0, -50], [3, 3], [5, -5])
    rows = [_audio(sessions, user, v) for v in vectors]
    a, b, c, d, x, y = (UUID(row["recording_id"]) for row in rows)
    with sessions.begin() as s:
        install(s)
        assert publish_vectors(s, uid, rows, apply=True)["applied"] == len(rows)
        assert audio_scores(s, uid, {x, y}, {a, b}, {c, d}) == {
            x: (650_000, PROFILE),
            y: (350_000, PROFILE),
        }
        assert audio_scores(s, uid, {x}, {a, b}, set()) == {x: (1_000_000, PROFILE)}
        assert audio_scores(s, uid, {y}, set(), {c, d}) == {y: (1_000_000, PROFILE)}


def test_audio_uses_global_coverage_before_scoring_overlapping_cohorts(
    sessions: sessionmaker[Session],
) -> None:
    user = owner(sessions)
    uid = user.user_id
    records = [_audio(sessions, user, [1, 0]) for _ in range(4)]
    a, b, target, _ = (UUID(row["recording_id"]) for row in records)
    # Only an unrequested recording makes OTHER the wider live profile.
    # Use large embeddings to exercise both ordered sums and leave-one-out.
    wide = [
        {**row, "profile_sha256": OTHER, "vector": [x] + [0.0] * 2046 + [y]}
        for row, (x, y) in zip(records, [(2, 0), (0, 5), (3, 4), (1, 1)], strict=True)
    ]
    with sessions.begin() as s:
        install(s)
        assert publish_vectors(s, uid, records[:3], apply=True)["applied"] == 3
        assert publish_vectors(s, uid, wide, apply=True)["applied"] == 4
        s.execute(text("SET LOCAL plan_cache_mode = force_generic_plan"))
        assert audio_scores(s, uid, {target}, {a, target}, {b, target}) == {
            target: (670_000, OTHER)
        }
        # Once the coverage is tied, the lexically smaller profile wins.
        assert publish_vectors(s, uid, records[3:], apply=True)["applied"] == 1
        assert audio_scores(s, uid, {target}, {a, target}, {b, target}) == {
            target: (1_000_000, PROFILE)
        }


def test_audio_chooses_one_owner_profile_and_rechecks_access(
    sessions: sessionmaker[Session],
) -> None:
    user, stranger = owner(sessions), owner(sessions)
    uid = user.user_id
    vectors: tuple[list[float], ...] = ([1, 0], [4, 3], [0, 1])
    rows = [_audio(sessions, user, v) for v in vectors]
    a, b, c = (UUID(row["recording_id"]) for row in rows)
    foreign = _audio(sessions, stranger, [1, 0])
    other = UUID(foreign["recording_id"])
    with sessions.begin() as s:
        install(s)
        assert publish_vectors(s, stranger.user_id, [foreign], apply=True)["applied"] == 1
        assert publish_vectors(s, uid, rows[:2], apply=True)["applied"] == 2
        # The owner's most complete space has a different dimension and opposite score.
        wide = [{**row, "profile_sha256": OTHER, "vector": [1]} for row in rows]
        wide[1]["vector"] = [-1]
        assert publish_vectors(s, uid, wide, apply=True)["applied"] == 3
        assert audio_scores(s, uid, {b, other}, {a}, {other}) == {b: (-1_000_000, OTHER)}
        assert audio_scores(s, uid, {b}, {other}, set()) == {}
        assert audio_scores(s, stranger.user_id, {b}, {a}, set()) == {}
        # A non-QA167 profile can exist in storage but must not win on coverage.
        s.execute(
            text("""
                INSERT INTO ml.qa167_profile(profile_sha256, model_sha256, dimensions)
                VALUES (repeat('0',64), repeat('f',64), 1)
            """)
        )
        s.execute(
            text("""
                UPDATE ml.qa167_vector
                SET profile_sha256=repeat('0',64), model_sha256=repeat('f',64)
                WHERE profile_sha256=:profile
            """),
            {"profile": OTHER},
        )
        assert audio_scores(s, uid, {b, c}, {a}, set()) == {b: (800_000, PROFILE)}
        with s.begin_nested() as sp:
            s.execute(
                text("""
                    INSERT INTO library.track_metadata(user_track_ref_id, document)
                    SELECT user_track_ref_id, '{"qa167_withdrawn": true}'
                    FROM library.user_track_ref
                    WHERE user_id=:owner AND recording_id=:recording
                """),
                {"owner": uid, "recording": a},
            )
            assert audio_scores(s, uid, {b}, {a}, set()) == {}
            assert audio_scores(s, uid, {a}, set(), {b}) == {}
            sp.rollback()
        assert audio_scores(s, uid, {b}, {a}, set()) == {b: (800_000, PROFILE)}
        with s.begin_nested() as sp:
            s.execute(
                text("""
                    UPDATE vault.vault_replica SET replica_status='MISSING'
                    WHERE vault_object_id=(SELECT vault_object_id FROM vault.audio_variant
                                           WHERE audio_variant_id=:variant)
                """),
                {"variant": UUID(rows[1]["variant_id"])},
            )
            assert audio_scores(s, uid, {b}, {a}, set()) == {}
            sp.rollback()
        assert audio_scores(s, uid, {b}, {a}, set()) == {b: (800_000, PROFILE)}
        s.execute(
            text("""
                UPDATE ml.qa167_vector SET input_sha256=sha256('stale'::bytea)
                WHERE recording_id=:b
            """),
            {"b": b},
        )
        assert audio_scores(s, uid, {b}, {a}, set()) == {}

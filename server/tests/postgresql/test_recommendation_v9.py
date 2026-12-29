"""Verify that related likes are frozen before the CPU page is sampled."""

from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import uuid4, uuid7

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

from .test_recommendation_v7 import _library
from .test_recommendation_v8 import _order


def test_v9_cross_credit_and_edition_interest_is_frozen_for_replay(
    database_connection: Connection[Any],
    database_url: str,
) -> None:
    db = database_connection
    names = (
        "liked",
        "sibling",
        "compilation",
        "same",
        "excluded",
        "pending",
        "provisional",
        "unrelated",
    )
    owner, tracks, refs = _library(db, *names)
    db.execute(
        "UPDATE catalog.artist_credit SET display_name='Shared' WHERE artist_credit_id IN "
        "(SELECT artist_credit_id FROM catalog.recording WHERE recording_id=ANY(%s))",
        ([tracks[k] for k in names if k not in {"compilation", "unrelated"}],),
    )
    _order(
        db,
        owner,
        uuid4(),
        refs["liked"],
        refs["sibling"],
        refs["compilation"],
        refs["excluded"],
        refs["pending"],
        refs["provisional"],
    )
    db.execute(
        "UPDATE library.library_entry SET availability_status='PENDING' WHERE user_track_ref_id=%s",
        (refs["pending"],),
    )
    db.execute(
        "UPDATE catalog.recording SET identity_status='PROVISIONAL' WHERE recording_id=%s",
        (tracks["provisional"],),
    )
    for key in ("liked", "pending", "excluded", "provisional"):
        db.execute(
            "INSERT INTO library.user_track_preference"
            "(user_track_ref_id,preference,excluded_from_taste) VALUES (%s,'LIKED',%s)",
            (refs[key], key == "excluded"),
        )
    db.commit()
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine)
        legacy = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="8")
        previous = RecommendationService(
            snapshots=legacy,
            traces=legacy,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("7")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        )
        service = build_recommendation_service(engine)
        query = RecommendationQuery(
            owner,
            RecommendationSurface.RECOMMENDATIONS,
            seed=77,
            excluded_recording_ids=(tracks["liked"],),
        )
        old = previous.recommend(query)
        archive = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="9")
        before = RecommendationService(
            snapshots=archive,
            traces=archive,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("8")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        ).recommend(query)
        v10 = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="10")
        last = RecommendationService(
            snapshots=v10,
            traces=v10,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("8")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        ).recommend(query)
        cpu9 = service.recommend(query, pipeline_version="9")
        current = service.recommend(query)
        assert before.request.pipeline == last.request.pipeline
        assert before.items == last.items
        assert cpu9.request.pipeline == baseline_pipeline_definition("9")
        assert current.request.pipeline == baseline_pipeline_definition("10")
        assert cpu9.request.snapshot.input_snapshot_sha256 == (
            current.request.snapshot.input_snapshot_sha256
        )
        assert (
            before.request.snapshot.input_snapshot_sha256
            != last.request.snapshot.input_snapshot_sha256
        )
        frozen = legacy.load(owner, current.request.snapshot.snapshot_id)
        assert frozen and frozen.policy_version == "11"
        by_id = {
            s.recording_id: (s.other_artist_likes, s.other_release_likes) for s in frozen.tracks
        }
        assert by_id == {
            tracks["liked"]: (0, 0),
            tracks["sibling"]: (1, 1),
            tracks["same"]: (1, 0),
            tracks["compilation"]: (0, 1),
            tracks["unrelated"]: (0, 0),
        }
        assert not any(i.recording_id == tracks["liked"] for i in current.items)
        assert not any(c.source_key == "related_likes" for i in old.items for c in i.contributions)
        db.execute(
            "UPDATE library.user_track_preference SET preference='NEUTRAL' "
            "WHERE user_track_ref_id=%s",
            (refs["liked"],),
        )
        db.commit()
        new = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="9").capture(
            owner,
            retained_until=datetime.now(UTC) + timedelta(days=1),
        )
        assert all(t.other_artist_likes == t.other_release_likes == 0 for t in new.tracks)
        for result in (old, before, last, cpu9, current):
            rid = result.request.recommendation_request_id
            assert service.exact_replay(owner, rid) == result
            assert service.algorithmic_replay(owner, rid) == result
    finally:
        engine.dispose()

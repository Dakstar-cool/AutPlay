"""V8 release identity, seeded SQL rotation and historical replay."""

from datetime import UTC, datetime, timedelta
from typing import Any
from unittest.mock import patch
from uuid import UUID, uuid4, uuid7

from autplay.adapters.postgresql import recommendations as pg
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.application.recommendation_selection import balanced_library
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.domain.recommendations import RecommendationQuery, RecommendationSurface
from autplay.entrypoints.composition import build_recommendation_service
from psycopg import Connection
from psycopg.types.json import Jsonb
from sqlalchemy import create_engine
from sqlalchemy.orm import sessionmaker

from .test_core_invariants import _insert_user
from .test_recommendation_v7 import _library


def _order(db: Connection[Any], owner: UUID, release: UUID, *refs: UUID) -> None:
    db.execute(
        "INSERT INTO discovery.catalog_download(operation_id,user_id,document) VALUES(%s,%s,%s)",
        (
            uuid4(),
            owner,
            Jsonb(
                {
                    "scope": {"kind": "release", "id": str(release)},
                    "recordings": {
                        str(uuid4()): {"state": "vault", "operator_ref": str(ref)} for ref in refs
                    },
                }
            ),
        ),
    )


def test_v8_owner_membership_reranking_and_v7_replay(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner, tracks, refs = _library(db, "a", "b", "c", "foreign", "conflict", "cleared")
    release = uuid4()
    _order(db, owner, release, refs["a"], refs["b"], refs["conflict"], refs["cleared"])
    _order(db, owner, uuid4(), refs["conflict"])
    _order(db, _insert_user(db), release, refs["foreign"])
    db.execute(
        "INSERT INTO library.track_metadata(user_track_ref_id,document) VALUES (%s,%s),(%s,%s)",
        (
            refs["c"],
            Jsonb({"fields": {"mb_release_id": str(release)}}),
            refs["cleared"],
            Jsonb({"provenance": {"album": {"source": "USER"}}}),
        ),
    )
    db.commit()
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine)
        legacy = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="7")
        previous = RecommendationService(
            snapshots=legacy,
            traces=legacy,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("6")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        )
        query = RecommendationQuery(owner, RecommendationSurface.RECOMMENDATIONS, seed=-2147483648)
        old = previous.recommend(query)
        service = build_recommendation_service(engine)
        current = service.recommend(query)
        snap = legacy.load(owner, current.request.snapshot.snapshot_id)
        assert snap is not None and snap.policy_version == "11"
        assert snap.owner_organic_play_count == 0
        assert {t.recording_id: t.release_key for t in snap.tracks} == {
            track: f"mb:{release}" if key in {"a", "b", "c"} else None
            for key, track in tracks.items()
        }
        assert len(old.items) == 6 and len(current.items) == 4
        db.execute("DELETE FROM discovery.catalog_download WHERE user_id=%s", (owner,))
        db.commit()
        for result in (old, current):
            rid = result.request.recommendation_request_id
            assert service.exact_replay(owner, rid) == result
            assert service.algorithmic_replay(owner, rid) == result
    finally:
        engine.dispose()


def test_edition_lookup_keeps_ties_and_direct_downloads_scoped_to_each_track(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner, tracks, refs = _library(db, "catalogue", "download", "unknown")
    direct = uuid4()
    _order(db, owner, direct, refs["catalogue"], refs["download"])
    first, second = sorted((uuid4(), uuid4()))
    db.execute(
        """
        WITH album AS (
            INSERT INTO catalog.release_group
                (artist_credit_id, title, normalized_title, primary_type)
            SELECT artist_credit_id, 'Album', 'album', 'ALBUM' FROM catalog.recording
            WHERE recording_id=%s RETURNING release_group_id, artist_credit_id
        ), editions AS (
            INSERT INTO catalog.release (release_id, release_group_id, artist_credit_id,
                                         title, release_date, date_precision)
            SELECT id, release_group_id, artist_credit_id, 'Album', released, 'DAY'
            FROM album CROSS JOIN (VALUES (%s, DATE '2024-01-01'), (%s, DATE '2024-01-01'),
                                          (uuidv7(), DATE '2020-01-01')) v(id, released)
            RETURNING release_id, artist_credit_id
        ), media AS (
            INSERT INTO catalog.medium (release_id, position)
            SELECT release_id, 1 FROM editions RETURNING release_id, medium_id
        )
        INSERT INTO catalog.release_track
            (medium_id, recording_id, artist_credit_id, sequence_no, title)
        SELECT medium_id, %s, artist_credit_id, 1, 'Track'
        FROM media JOIN editions USING (release_id)
        """,
        (tracks["catalogue"], second, first, tracks["catalogue"]),
    )
    db.commit()
    engine = create_engine(database_url)
    try:
        runtime = SqlAlchemyRecommendationRuntime(
            sessionmaker(engine), snapshot_policy_version="11"
        )
        snapshot = runtime.capture(owner, retained_until=datetime.now(UTC) + timedelta(days=1))
        assert {t.recording_id: t.release_key for t in snapshot.tracks} == {
            tracks["catalogue"]: str(first),
            tracks["download"]: f"mb:{direct}",
            tracks["unknown"]: None,
        }
    finally:
        engine.dispose()


def test_v8_seed_changes_first_probe_and_rotates_releases_before_second_cut(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner, tracks, refs = _library(db, "one", "two", "three", "four", "five")
    db.execute(
        "UPDATE catalog.artist_credit SET display_name='Shared' WHERE artist_credit_id IN "
        "(SELECT artist_credit_id FROM catalog.recording WHERE recording_id=ANY(%s))",
        (list(tracks.values()),),
    )
    first, second = uuid4(), uuid4()
    _order(db, owner, first, refs["one"], refs["two"], refs["three"], refs["four"])
    _order(db, owner, second, refs["five"])
    db.commit()
    engine = create_engine(database_url)
    try:
        runtime = SqlAlchemyRecommendationRuntime(sessionmaker(engine), snapshot_policy_version="8")
        runtime._snapshot_limit = 1
        shortlists = set()
        for seed in range(-8, 8):
            when = datetime.now(UTC) + timedelta(days=1)
            with patch.object(pg, "balanced_library", wraps=balanced_library) as select:
                a = runtime.capture(owner, retained_until=when, seed=seed, page_size=1)
            probe = select.call_args.args[0]
            assert len(probe) == 2
            assert {t.release_key for t in probe} == {f"mb:{first}", f"mb:{second}"}
            shortlists.add(frozenset(t.recording_id for t in probe))
            b = runtime.capture(owner, retained_until=when, seed=seed, page_size=1)
            assert a.tracks == b.tracks and len(a.tracks) == 1
        assert len(shortlists) > 1
    finally:
        engine.dispose()

"""Real PostgreSQL P11 snapshot, atomic trace, replay and pack evidence."""

from __future__ import annotations

from dataclasses import replace
from datetime import UTC, datetime, timedelta
from time import perf_counter, sleep
from typing import Any
from uuid import UUID, uuid4, uuid7

import pytest
from autplay.adapters.postgresql.models import (
    ArtistRow,
    DeviceRow,
    OfflineRecommendationPackRow,
    RecommendationInputSnapshotRow,
    RecommendationItemRow,
    RecommendationPipelineVersionRow,
    RecommendationRequestRow,
    ReleaseGroupRow,
    UserAccountRow,
)
from autplay.adapters.postgresql.recommendations import (
    SqlAlchemyOfflinePackRepository,
    SqlAlchemyRecommendationRuntime,
)
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.recommendations import (
    RecommendationQuery,
    RecommendationSurface,
    ReplayInputUnavailable,
)
from autplay.entrypoints.composition import build_recommendation_service
from psycopg import Connection
from psycopg import Error as PsycopgError
from sqlalchemy import create_engine, select, text, update
from sqlalchemy import event as sa_event
from sqlalchemy.exc import DBAPIError, IntegrityError
from sqlalchemy.orm import Session, sessionmaker

from .test_core_invariants import (
    _append_applied_auto_match,
    _insert_recording,
    _insert_user,
    _insert_user_track_ref,
    _prepare_active_policy,
)
from .test_recommendation_credits import _credit, _recording


def _principal(session: Session, name: str) -> Principal:
    user_id, device_id = uuid4(), uuid4()
    session.add(UserAccountRow(user_id=user_id, display_name=name, role="USER", status="ACTIVE"))
    session.flush()
    session.add(
        DeviceRow(
            device_id=device_id,
            user_id=user_id,
            device_name=name,
            platform="ANDROID",
            app_version="p11",
        )
    )
    session.flush()
    return Principal(user_id, device_id, uuid4(), AccountRole.USER)


def _vault_recording(session: Session, user_id: UUID, *, index: int, provider_id: UUID) -> UUID:
    credit_id, recording_id, object_id, variant_id = uuid4(), uuid4(), uuid4(), uuid4()
    session.execute(
        text(
            "INSERT INTO catalog.artist_credit (artist_credit_id, display_name, normalized_name) "
            "VALUES (:id, :name, :name)"
        ),
        {"id": credit_id, "name": f"artist-{index}"},
    )
    session.execute(
        text(
            "INSERT INTO catalog.recording "
            "(recording_id, artist_credit_id, title, normalized_title, duration_ms, "
            "identity_status) VALUES (:id, :credit, :title, :title, 180000, 'ACTIVE')"
        ),
        {"id": recording_id, "credit": credit_id, "title": f"recording-{index}"},
    )
    session.execute(
        text(
            "INSERT INTO vault.vault_object "
            "(vault_object_id, sha256, byte_size, detected_mime_type, commit_status, "
            "committed_at) VALUES (:id, :digest, 1024, 'audio/flac', 'COMMITTED', now())"
        ),
        {"id": object_id, "digest": bytes([index + 1]) * 32},
    )
    session.execute(
        text(
            "INSERT INTO vault.vault_replica "
            "(vault_object_id, storage_backend, storage_key, replica_status, verified_at) "
            "VALUES (:object, 'FILESYSTEM', :key, 'AVAILABLE', now())"
        ),
        {"object": object_id, "key": f"p11/{index}"},
    )
    session.execute(
        text(
            "INSERT INTO vault.audio_variant "
            "(audio_variant_id, recording_id, vault_object_id, codec, container, "
            "sample_rate_hz, channels, duration_ms, validation_status) "
            "VALUES (:id, :recording, :object, 'flac', 'flac', 44100, 2, 180000, 'VALID')"
        ),
        {"id": variant_id, "recording": recording_id, "object": object_id},
    )
    session.execute(
        text(
            "INSERT INTO vault.acquisition_record "
            "(audio_variant_id, provider_id, authorized_by_user_id, rights_capability) "
            "VALUES (:variant, :provider, :user, 'USER_UPLOAD')"
        ),
        {"variant": variant_id, "provider": provider_id, "user": user_id},
    )
    return recording_id


def test_recording_veto_is_owner_scoped_for_online_and_pack_rankings(
    database_connection: Connection[Any], database_url: str
) -> None:
    db = database_connection
    owner = _insert_user(db, role="OWNER")
    other = _insert_user(db)
    recording = _insert_recording(db, "Home")
    namesake = _insert_recording(db, "Home")
    matcher, calibrator, threshold = _prepare_active_policy(db, owner)

    def attach(user: UUID, selected: UUID, alternative: UUID) -> UUID:
        ref = _insert_user_track_ref(db, user)
        _append_applied_auto_match(
            db,
            user_id=user,
            user_track_ref_id=ref,
            selected_recording_id=selected,
            second_recording_id=alternative,
            matcher=matcher,
            calibrator=calibrator,
            threshold=threshold,
        )
        db.execute(
            "INSERT INTO library.library_entry "
            "(user_id, user_track_ref_id, source, availability_status) "
            "VALUES (%s, %s, 'LOCAL', 'LOCAL')",
            (user, ref),
        )
        return ref

    target = attach(owner, recording, namesake)
    attach(owner, namesake, recording)
    attach(other, recording, namesake)
    db.execute(
        "UPDATE catalog.recording SET identity_status='ACTIVE' WHERE recording_id IN (%s, %s)",
        (recording, namesake),
    )
    db.commit()
    engine = create_engine(database_url)
    try:
        service = build_recommendation_service(engine)
        for preference, excluded in (("DISLIKED", False), ("NEUTRAL", True), ("NEUTRAL", False)):
            db.execute(
                "INSERT INTO library.user_track_preference "
                "(user_track_ref_id, preference, excluded_from_taste) VALUES (%s, %s, %s) "
                "ON CONFLICT (user_track_ref_id) DO UPDATE SET preference=EXCLUDED.preference, "
                "excluded_from_taste=EXCLUDED.excluded_from_taste",
                (target, preference, excluded),
            )
            db.commit()
            expected = {namesake} if preference == "DISLIKED" or excluded else {namesake, recording}
            for surface in (
                RecommendationSurface.RECOMMENDATIONS,
                RecommendationSurface.OFFLINE_PACK,
            ):
                for user, allowed in ((owner, expected), (other, {recording})):
                    result = service.recommend(RecommendationQuery(user, surface, seed=19))
                    assert {item.recording_id for item in result.items} == allowed
    finally:
        engine.dispose()


@pytest.mark.parametrize("seed", [19, -2040805797, (1 << 53) - 1])
def test_owner_snapshot_atomic_trace_replay_pack_and_latency(database_url: str, seed: int) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions() as session:
            owner, other = _principal(session, "p11-owner"), _principal(session, "p11-other")
            provider_id = uuid4()
            session.execute(
                text(
                    "INSERT INTO identity.source_provider "
                    "(provider_id, provider_key, display_name, adapter_id, adapter_version) "
                    "VALUES (:id, 'p11.fixture', 'P11 fixture', 'fixture', '1')"
                ),
                {"id": provider_id},
            )
            owner_recordings = {
                _vault_recording(session, owner.user_id, index=index, provider_id=provider_id)
                for index in range(4)
            }
            foreign_recording = _vault_recording(
                session, other.user_id, index=10, provider_id=provider_id
            )
            session.commit()

        runtime = SqlAlchemyRecommendationRuntime(sessions)
        service = RecommendationService(
            snapshots=runtime,
            traces=runtime,
            registry=StaticRecommendationVersionRegistry(),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
            packs=SqlAlchemyOfflinePackRepository(runtime),
        )
        started = perf_counter()
        response = service.recommend(
            RecommendationQuery(
                owner.user_id,
                RecommendationSurface.RECOMMENDATIONS,
                limit=4,
                seed=seed,
            )
        )
        latency_ms = (perf_counter() - started) * 1000

        assert {item.recording_id for item in response.items} == owner_recordings
        assert foreign_recording not in {item.recording_id for item in response.items}
        assert latency_ms < 2_000
        exact = service.exact_replay(owner.user_id, response.request.recommendation_request_id)
        replayed = service.algorithmic_replay(
            owner.user_id, response.request.recommendation_request_id
        )
        assert exact.request.query.seed == replayed.request.query.seed == seed
        assert exact.items == response.items == replayed.items
        assert exact.request.request_sha256 == replayed.request.request_sha256
        assert "exclude_recording_ids" not in response.request.canonical_request

        heard, queued = (item.recording_id for item in response.items[:2])
        continuation = service.recommend(
            replace(response.request.query, excluded_recording_ids=(queued, heard))
        )
        assert continuation.request.query.seed == seed
        continuation_id = continuation.request.recommendation_request_id
        assert {item.recording_id for item in continuation.items} == owner_recordings - {
            heard,
            queued,
        }
        assert service.exact_replay(owner.user_id, continuation_id) == continuation
        assert service.algorithmic_replay(owner.user_id, continuation_id) == continuation

        pack = service.offline_pack(
            RecommendationQuery(
                owner.user_id,
                RecommendationSurface.OFFLINE_PACK,
                limit=4,
                seed=seed,
            ),
            device_id=owner.device_id,
            ttl=timedelta(days=7),
        )
        assert pack.payload_encoding == "RAW_JSON"
        with sessions() as session:
            request = session.get(
                RecommendationRequestRow, response.request.recommendation_request_id
            )
            items = list(
                session.scalars(
                    select(RecommendationItemRow).where(
                        RecommendationItemRow.recommendation_request_id
                        == response.request.recommendation_request_id
                    )
                )
            )
            stored_pack = session.get(OfflineRecommendationPackRow, pack.offline_pack_id)
            assert request is not None and request.request_sha256 is not None
            assert request.seed == seed
            assert len(items) == len(response.items)
            assert all(item.contributions for item in items)
            assert stored_pack is not None
            assert stored_pack.recommendation_request_id == pack.recommendation_request_id
            assert runtime.exact(other.user_id, response.request.recommendation_request_id) is None
            with pytest.raises(IntegrityError) as owner_mismatch:
                session.execute(
                    update(OfflineRecommendationPackRow)
                    .where(OfflineRecommendationPackRow.offline_pack_id == pack.offline_pack_id)
                    .values(user_id=other.user_id, device_id=other.device_id)
                )
                session.flush()
            assert isinstance(owner_mismatch.value.orig, PsycopgError)
            assert owner_mismatch.value.orig.diag.constraint_name == "fk_offline_pack_request_owner"
            session.rollback()
    finally:
        engine.dispose()


def test_manifest_immutability_atomic_failure_and_snapshot_owner(database_url: str) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions() as session:
            owner, other = _principal(session, "atomic-owner"), _principal(session, "atomic-other")
            provider_id = uuid4()
            session.execute(
                text(
                    "INSERT INTO identity.source_provider "
                    "(provider_id, provider_key, display_name, adapter_id, adapter_version) "
                    "VALUES (:id, 'p11.atomic', 'P11 atomic', 'fixture', '1')"
                ),
                {"id": provider_id},
            )
            recording_id = _vault_recording(
                session, owner.user_id, index=20, provider_id=provider_id
            )
            session.commit()
        runtime = SqlAlchemyRecommendationRuntime(sessions)
        service = RecommendationService(
            snapshots=runtime,
            traces=runtime,
            registry=StaticRecommendationVersionRegistry(),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        )
        response = service.recommend(
            RecommendationQuery(owner.user_id, RecommendationSurface.RECOMMENDATIONS)
        )
        assert runtime.load(other.user_id, response.request.snapshot.snapshot_id) is None

        bad_request_id = uuid7()
        bad = replace(
            response,
            request=replace(response.request, recommendation_request_id=bad_request_id),
            items=(replace(response.items[0], recording_id=uuid4()),),
        )
        with pytest.raises(IntegrityError):
            runtime.save(bad)
        with sessions() as session:
            assert session.get(RecommendationRequestRow, bad_request_id) is None
            with pytest.raises(DBAPIError, match="immutable"):
                session.execute(
                    update(RecommendationPipelineVersionRow)
                    .where(
                        RecommendationPipelineVersionRow.pipeline_key == "cpu-baseline",
                        RecommendationPipelineVersionRow.version == "1",
                    )
                    .values(manifest={"tampered": True})
                )
                session.flush()
            session.rollback()
            snapshot = session.get(
                RecommendationInputSnapshotRow, response.request.snapshot.snapshot_id
            )
            assert snapshot is not None
            loaded = runtime.load(owner.user_id, snapshot.recommendation_input_snapshot_id)
            assert loaded is not None
            assert recording_id in {track.recording_id for track in loaded.tracks}
    finally:
        engine.dispose()


def test_expired_snapshot_is_purged_without_losing_exact_replay(database_url: str) -> None:
    """Bounded cleanup removes personal inputs while retaining response-only replay."""
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions() as session:
            owner = _principal(session, "retention-owner")
            provider_id = uuid4()
            session.execute(
                text(
                    "INSERT INTO identity.source_provider "
                    "(provider_id, provider_key, display_name, adapter_id, adapter_version) "
                    "VALUES (:id, 'p11.retention', 'P11 retention', 'fixture', '1')"
                ),
                {"id": provider_id},
            )
            _vault_recording(session, owner.user_id, index=30, provider_id=provider_id)
            session.commit()
        runtime = SqlAlchemyRecommendationRuntime(sessions)
        service = RecommendationService(
            snapshots=runtime,
            traces=runtime,
            registry=StaticRecommendationVersionRegistry(),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
            snapshot_retention=timedelta(seconds=1),
        )
        first = service.recommend(
            RecommendationQuery(owner.user_id, RecommendationSurface.RECOMMENDATIONS)
        )
        sleep(1.1)
        service.recommend(RecommendationQuery(owner.user_id, RecommendationSurface.RECOMMENDATIONS))

        exact = service.exact_replay(owner.user_id, first.request.recommendation_request_id)
        assert exact.items == first.items
        with pytest.raises(ReplayInputUnavailable):
            service.algorithmic_replay(owner.user_id, first.request.recommendation_request_id)
        with sessions() as session:
            assert (
                session.get(RecommendationInputSnapshotRow, first.request.snapshot.snapshot_id)
                is None
            )
            request = session.get(RecommendationRequestRow, first.request.recommendation_request_id)
            assert request is not None
            assert request.recommendation_input_snapshot_id is None
            assert request.input_snapshot_sha256 is not None
    finally:
        engine.dispose()


def _seed_many_candidates(session: Session, owner: Principal, count: int = 5001) -> UUID:
    assert 1 <= count <= 20_000
    provider_id, credit_id = uuid4(), uuid4()
    session.execute(
        text(
            "INSERT INTO identity.source_provider "
            "(provider_id, provider_key, display_name, adapter_id, adapter_version) "
            "VALUES (:id, 'p11.limit', 'P11 limit', 'fixture', '1')"
        ),
        {"id": provider_id},
    )
    session.execute(
        text(
            "INSERT INTO catalog.artist_credit "
            "(artist_credit_id, display_name, normalized_name) "
            "VALUES (:id, 'Limit artist', 'limit artist')"
        ),
        {"id": credit_id},
    )
    session.execute(
        text(
            "CREATE TEMP TABLE p11_candidates ON COMMIT DROP AS "
            "SELECT n, uuidv7() recording_id, uuidv7() object_id, uuidv7() variant_id "
            f"FROM generate_series(1, {count}) AS value(n)"
        )
    )
    session.execute(
        text(
            "INSERT INTO catalog.recording "
            "(recording_id, artist_credit_id, title, normalized_title, duration_ms, "
            "identity_status) SELECT recording_id, :credit, 'track-' || n, "
            "'track-' || n, 180000, 'ACTIVE' FROM p11_candidates"
        ),
        {"credit": credit_id},
    )
    session.execute(
        text(
            "INSERT INTO vault.vault_object "
            "(vault_object_id, sha256, byte_size, detected_mime_type, commit_status, "
            "committed_at) SELECT object_id, decode(lpad(to_hex(n), 64, '0'), 'hex'), "
            "1024, 'audio/flac', 'COMMITTED', now() FROM p11_candidates"
        )
    )
    session.execute(
        text(
            "INSERT INTO vault.vault_replica "
            "(vault_object_id, storage_backend, storage_key, replica_status, verified_at) "
            "SELECT object_id, 'FILESYSTEM', 'p11/limit/' || n, 'AVAILABLE', now() "
            "FROM p11_candidates"
        )
    )
    session.execute(
        text(
            "INSERT INTO vault.audio_variant "
            "(audio_variant_id, recording_id, vault_object_id, codec, container, "
            "sample_rate_hz, channels, duration_ms, validation_status, created_at) "
            "SELECT variant_id, recording_id, object_id, 'flac', 'flac', 44100, 2, "
            f"180000, 'VALID', now() - make_interval(secs => {count} - n) "
            "FROM p11_candidates"
        )
    )
    session.execute(
        text(
            "INSERT INTO vault.acquisition_record "
            "(audio_variant_id, provider_id, authorized_by_user_id, rights_capability) "
            "SELECT variant_id, :provider, :owner, 'USER_UPLOAD' FROM p11_candidates"
        ),
        {"provider": provider_id, "owner": owner.user_id},
    )
    oldest = session.scalar(text("SELECT recording_id FROM p11_candidates WHERE n = 1"))
    assert isinstance(oldest, UUID)
    return oldest


def test_vault_page_retains_owner_history_preference_and_latest_release(
    database_connection: Connection[Any], database_url: str
) -> None:
    """The owner can have a live reference but no library entry for a Vault recording."""
    db = database_connection
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions.begin() as session:
            owner = _principal(session, "page-owner")
            other = _principal(session, "page-other")
            recording = _seed_many_candidates(session, owner, count=2)
        alternate = _insert_recording(db, "Alternative")
        matcher, calibrator, threshold = _prepare_active_policy(db, _insert_user(db, role="OWNER"))
        ref = _insert_user_track_ref(db, owner.user_id)
        for actor, reference in ((owner, ref), (other, _insert_user_track_ref(db, other.user_id))):
            _append_applied_auto_match(
                db,
                user_id=actor.user_id,
                user_track_ref_id=reference,
                selected_recording_id=recording,
                second_recording_id=alternate,
                matcher=matcher,
                calibrator=calibrator,
                threshold=threshold,
            )
            db.execute(
                "INSERT INTO library.user_track_preference (user_track_ref_id, preference) "
                "VALUES (%s, %s)",
                (reference, "LIKED" if actor == owner else "DISLIKED"),
            )
            db.execute(
                "INSERT INTO library.listening_event "
                "(user_id, device_id, user_track_ref_id, recording_id, started_at) "
                "VALUES (%s, %s, %s, %s, now())",
                (actor.user_id, actor.device_id, reference, recording),
            )
        newest = uuid4()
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
                FROM album CROSS JOIN (VALUES (uuidv7(), DATE '2020-01-01'),
                                              (%s, DATE '2024-01-01')) v(id, released)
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
            (recording, newest, recording),
        )
        db.commit()
        for policy, favorites, pack in (
            ("1", False, False),
            ("6", True, False),
            ("6", False, True),
            ("8", True, False),
        ):
            runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version=policy)
            snapshot = runtime.capture(
                owner.user_id,
                retained_until=datetime.now(UTC) + timedelta(days=1),
                include_short_term_interest=favorites,
                offline_pack=pack,
            )
            assert len(snapshot.tracks) == 2
            track = next(t for t in snapshot.tracks if t.recording_id == recording)
            assert track.user_track_ref_id == ref and track.availability == "VAULT"
            assert track.preference == "LIKED"
            assert track.play_count == 1
            # The fixture has no played duration. V8 retains the event for repeat
            # suppression but it cannot count as deliberate listening.
            assert track.organic_play_count == (0 if policy == "8" else 1)
            assert track.release_key == str(newest)
            assert track.release_date_ordinal == datetime(2024, 1, 1, tzinfo=UTC).toordinal()
    finally:
        engine.dispose()


def test_snapshot_limit_selects_the_same_recent_5000_recordings(database_url: str) -> None:
    """Bounded snapshot truncation has a stable, recorded global selection policy."""
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions() as session:
            owner = _principal(session, "snapshot-limit")
            oldest = _seed_many_candidates(session, owner)
            session.commit()

        runtime = SqlAlchemyRecommendationRuntime(sessions)
        first = runtime.capture(owner.user_id, retained_until=datetime.now(UTC) + timedelta(days=1))
        second = runtime.capture(
            owner.user_id, retained_until=datetime.now(UTC) + timedelta(days=1)
        )

        assert len(first.tracks) == len(second.tracks) == 5_000
        assert first.reference.input_snapshot_sha256 == second.reference.input_snapshot_sha256
        assert tuple(track.recording_id for track in first.tracks) == tuple(
            track.recording_id for track in second.tracks
        )
        assert oldest not in {track.recording_id for track in first.tracks}
        with sessions() as session:
            row = session.get(RecommendationInputSnapshotRow, first.reference.snapshot_id)
            assert row is not None
            document = row.snapshot_document
            assert isinstance(document, dict)
            assert document["selection_policy"] == "most_recent_added_then_recording_id_v1"
    finally:
        engine.dispose()


def test_v6_continuation_replenishes_the_reserve_after_a_full_page(
    database_url: str,
) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, expire_on_commit=False)
        with sessions.begin() as session:
            owner = _principal(session, "bulk-continuation")
            _seed_many_candidates(session, owner, count=1224)
            session.execute(
                text(
                    "INSERT INTO catalog.artist_credit "
                    "(artist_credit_id, display_name, normalized_name) "
                    "SELECT uuidv7(), 'older-' || n, 'older-' || n "
                    "FROM p11_candidates WHERE n <= 200"
                )
            )
            session.execute(
                text(
                    "UPDATE catalog.recording r SET artist_credit_id = a.artist_credit_id "
                    "FROM p11_candidates p JOIN catalog.artist_credit a "
                    "ON a.normalized_name = 'older-' || p.n "
                    "WHERE r.recording_id = p.recording_id AND p.n <= 200"
                )
            )
        service = build_recommendation_service(engine)
        query = RecommendationQuery(
            owner.user_id, RecommendationSurface.RECOMMENDATIONS, limit=100, seed=19
        )
        first = service.recommend(query)
        queued = tuple(item.recording_id for item in first.items)
        assert len(set(queued)) == query.limit
        continuation = service.recommend(replace(query, excluded_recording_ids=queued))
        following = {item.recording_id for item in continuation.items}
        assert len(following) == query.limit
        assert following.isdisjoint(queued)
        request_id = continuation.request.recommendation_request_id
        assert service.exact_replay(owner.user_id, request_id) == continuation
        assert service.algorithmic_replay(owner.user_id, request_id) == continuation
    finally:
        engine.dispose()


def test_v6_reserves_one_place_for_both_orders_of_an_exclusive_duo(database_url: str) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine)
        a, b = sorted((uuid4(), uuid4()))
        with sessions.begin() as session:
            owner = _principal(session, "duo-reserve")
            oldest = _seed_many_candidates(session, owner, count=1024 + 99)
            for artist, label in ((a, "A"), (b, "B")):
                session.add(
                    ArtistRow(
                        artist_id=artist,
                        name=label,
                        normalized_name=label.lower(),
                        sort_name=label,
                        identity_status="ACTIVE",
                    )
                )
            session.flush()
            ab = _credit(session, (a, "PRIMARY"), (b, "PRIMARY"))
            ba = _credit(session, (b, "PRIMARY"), (a, "PRIMARY"))
            for credit, title in ((ab, "First"), (ba, "Second")):
                session.add(
                    ReleaseGroupRow(
                        artist_credit_id=credit,
                        title=title,
                        normalized_title=title.lower(),
                        primary_type="EP",
                    )
                )
            session.execute(
                text(
                    "UPDATE catalog.recording r SET artist_credit_id = "
                    "CASE WHEN p.n % 2 = 0 THEN :ab ELSE :ba END "
                    "FROM p11_candidates p WHERE r.recording_id = p.recording_id AND p.n > 99"
                ),
                {"ab": ab, "ba": ba},
            )
            split = text(
                "WITH older AS (INSERT INTO catalog.artist_credit "
                "(artist_credit_id, display_name, normalized_name) "
                "SELECT uuidv7(), 'older-' || n, 'older-' || n FROM p11_candidates WHERE n <= 99 "
                "RETURNING artist_credit_id, normalized_name) "
                "UPDATE catalog.recording r SET artist_credit_id = o.artist_credit_id "
                "FROM p11_candidates p JOIN older o ON o.normalized_name = 'older-' || p.n "
                "WHERE r.recording_id = p.recording_id RETURNING r.recording_id"
            )
            alternatives = set(session.scalars(split))
            assert len(alternatives) == 99 and oldest in alternatives

        runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="6")
        until = datetime.now(UTC) + timedelta(days=1)

        def check_reserve(expected: set[UUID], acts: set[str]) -> None:
            plain = runtime.capture(owner.user_id, retained_until=until)
            favorites = runtime.capture(
                owner.user_id, retained_until=until, include_short_term_interest=True
            )
            assert plain.tracks == favorites.tracks
            assert len({t.recording_id for t in plain.tracks}) == 1024
            recent = [t for t in plain.tracks if t.recording_id not in alternatives]
            assert {t.artist_key for t in recent} == {str(ab), str(ba)}
            assert {t.diversity_artist_key for t in recent} == acts
            assert alternatives.intersection(t.recording_id for t in plain.tracks) == expected

        check_reserve(alternatives, {f"duo:{a}:{b}"})
        # A solo credit outside this library breaks exclusivity across the catalog.
        with sessions.begin() as session:
            _recording(session, _credit(session, (a, "PRIMARY")))
        check_reserve(alternatives - {oldest}, {str(a), str(b)})
    finally:
        engine.dispose()


def test_v6_keeps_solo_credit_when_a_guest_is_provisional(database_url: str) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine)
        lead, guest = uuid4(), uuid4()
        with sessions.begin() as session:
            owner = _principal(session, "guest-reserve")
            oldest = _seed_many_candidates(session, owner, count=1025)
            for artist, status in ((lead, "ACTIVE"), (guest, "PROVISIONAL")):
                session.add(
                    ArtistRow(
                        artist_id=artist,
                        name="Artist",
                        normalized_name="artist",
                        sort_name="Artist",
                        identity_status=status,
                    )
                )
            session.flush()
            solo = _credit(session, (lead, "PRIMARY"))
            shared = _credit(session, (lead, "PRIMARY"), (guest, "FEATURED"))
            session.execute(
                text(
                    "UPDATE catalog.recording r SET artist_credit_id = "
                    "CASE WHEN p.n = 1 THEN :solo ELSE :shared END "
                    "FROM p11_candidates p WHERE r.recording_id = p.recording_id"
                ),
                {"solo": solo, "shared": shared},
            )

        runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="6")
        until = datetime.now(UTC) + timedelta(days=1)

        def capture() -> dict[UUID, str]:
            plain = runtime.capture(owner.user_id, retained_until=until)
            favorites = runtime.capture(
                owner.user_id, retained_until=until, include_short_term_interest=True
            )
            assert plain.tracks == favorites.tracks
            keys = {t.recording_id: t.diversity_artist_key or t.artist_key for t in plain.tracks}
            assert len(keys) == 1024
            return keys

        # Incomplete credits fall back to their own ID, not to the first member.
        pending = capture()
        assert pending.get(oldest) == str(lead)
        assert set(pending.values()) == {str(lead), str(shared)}

        with sessions.begin() as session:
            row = session.get(ArtistRow, guest)
            assert row is not None
            row.identity_status = "ACTIVE"
        # Both credits now rank under the same lead. The 1024 newest tracks win.
        confirmed = capture()
        assert oldest not in confirmed
        assert set(confirmed.values()) == {str(lead)}
    finally:
        engine.dispose()


def test_current_snapshot_keeps_older_artists_and_replays_v5_after_bulk_import(
    database_url: str,
) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions.begin() as session:
            owner = _principal(session, "bulk-import")
            _seed_many_candidates(session, owner, count=1084)
            # The 60 oldest recordings predate a single artist's 1024-track import.
            session.execute(
                text(
                    "INSERT INTO catalog.artist_credit "
                    "(artist_credit_id, display_name, normalized_name) "
                    "SELECT uuidv7(), 'other-' || n, 'other-' || n "
                    "FROM p11_candidates WHERE n <= 60"
                )
            )
            split = text(
                "UPDATE catalog.recording r SET artist_credit_id = a.artist_credit_id "
                "FROM p11_candidates p JOIN catalog.artist_credit a "
                "ON a.normalized_name = 'other-' || p.n "
                "WHERE r.recording_id = p.recording_id AND p.n <= 60 RETURNING r.recording_id"
            )
            alternatives = set(session.scalars(split))
            assert len(alternatives) == 60

        uid = owner.user_id
        query = RecommendationQuery(uid, RecommendationSurface.RECOMMENDATIONS, limit=50, seed=19)
        legacy = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="5")
        previous = RecommendationService(
            snapshots=legacy,
            traces=legacy,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("5")),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
            atomic_writer=legacy,
        ).recommend(query)
        old_id = previous.request.snapshot.snapshot_id
        original = legacy.load(uid, old_id)
        assert original is not None and original.policy_version == "5"
        assert len(original.tracks) == 1024
        assert alternatives.isdisjoint(track.recording_id for track in original.tracks)
        assert len(previous.items) == 2

        service = build_recommendation_service(engine)
        runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="11")
        first = service.recommend(query)
        assert first.request.pipeline == baseline_pipeline_definition("10")
        assert previous.request.pipeline == baseline_pipeline_definition("5")
        online = runtime.load(uid, first.request.snapshot.snapshot_id)
        assert online is not None and online.policy_version == "11"
        assert len(online.tracks) == 1024
        assert alternatives <= {track.recording_id for track in online.tracks}
        # With the same seed and no Favorites, turning off short-term interest is a no-op.
        offline = runtime.capture(
            uid,
            retained_until=datetime.now(UTC) + timedelta(days=1),
            include_short_term_interest=False,
            seed=query.seed,
            page_size=query.limit,
        )
        assert offline.policy_version == "11"
        assert offline.tracks == online.tracks
        repeated = service.recommend(query)
        assert repeated.items == first.items
        digest = online.reference.input_snapshot_sha256
        assert repeated.request.snapshot.input_snapshot_sha256 == digest

        queued = tuple(item.recording_id for item in first.items)
        assert len(queued) == len(set(queued)) == query.limit
        assert len(set(queued) - alternatives) <= 2
        continuation = service.recommend(replace(query, excluded_recording_ids=queued))
        remaining = {item.recording_id for item in continuation.items}
        assert len(remaining) == len(continuation.items)
        assert remaining.isdisjoint(queued)
        assert alternatives <= set(queued) | remaining
        assert len(remaining - alternatives) <= 2
        continuation_id = continuation.request.recommendation_request_id
        assert service.algorithmic_replay(uid, continuation_id) == continuation

        request_id = previous.request.recommendation_request_id
        assert runtime.load(uid, old_id) == original
        assert service.exact_replay(uid, request_id) == previous
        assert service.algorithmic_replay(uid, request_id) == previous
    finally:
        engine.dispose()


def test_snapshot_watermark_uses_the_same_repeatable_read_view(database_url: str) -> None:
    """An interaction committed between snapshot statements is not falsely watermarked."""
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
        with sessions() as session:
            owner = _principal(session, "snapshot-mvcc")
            session.commit()
        injected = False

        def inject_interaction(
            connection: object,
            cursor: object,
            statement: str,
            parameters: object,
            context: object,
            executemany: bool,
        ) -> None:
            del connection, cursor, parameters, context, executemany
            nonlocal injected
            if injected or "COALESCE(max(server_sequence), 0)" not in statement:
                return
            injected = True
            with engine.begin() as concurrent:
                concurrent.execute(
                    text(
                        "INSERT INTO sync.sync_event "
                        "(event_id, user_id, event_type, schema_version, aggregate_type, "
                        "aggregate_id) VALUES (:event, :owner, 'LISTENING_EVENT_RECORDED', "
                        "1, 'LISTENING_EVENT', :aggregate)"
                    ),
                    {"event": uuid4(), "owner": owner.user_id, "aggregate": uuid4()},
                )

        sa_event.listen(engine, "before_cursor_execute", inject_interaction)
        try:
            runtime = SqlAlchemyRecommendationRuntime(sessions)
            snapshot = runtime.capture(
                owner.user_id, retained_until=datetime.now(UTC) + timedelta(days=1)
            )
        finally:
            sa_event.remove(engine, "before_cursor_execute", inject_interaction)

        assert injected
        assert snapshot.reference.interaction_watermark == 0
        with sessions() as session:
            assert (
                session.scalar(
                    text("SELECT max(server_sequence) FROM sync.sync_event WHERE user_id = :owner"),
                    {"owner": owner.user_id},
                )
                == 1
            )
    finally:
        engine.dispose()

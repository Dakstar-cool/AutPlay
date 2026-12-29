"""V2 uses the real ingest identity and playback ACL, retaining replay evidence."""

from datetime import UTC, datetime, timedelta
from uuid import uuid4, uuid7

import pytest
from autplay.adapters.postgresql.models import LibraryEntryRow, UserAccountRow, UserTrackRefRow
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.music_library import MusicLibraryService
from autplay.application.recommendations import (
    RecommendationPipelineRunner,
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.recommendations import RecommendationQuery, RecommendationSurface
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker

from .test_recommendation_runtime import _seed_many_candidates


@pytest.mark.parametrize(
    ("policy", "pipeline", "same_artist"),
    [("2", "2", False), ("6", "5", False), ("6", "5", True), ("7", "5", False), ("7", "5", True)],
)
def test_owner_review_verified_audio_serving_and_frozen_replay(
    database_url: str, policy: str, pipeline: str, same_artist: bool
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    owner, other, ref_id, object_id, variant_id = (uuid4() for _ in range(5))
    try:
        with sessions.begin() as session:
            for user in (owner, other):
                session.add(
                    UserAccountRow(user_id=user, display_name="Policy fixture", role="USER")
                )
            session.flush()
            session.add(
                UserTrackRefRow(
                    user_track_ref_id=ref_id,
                    user_id=owner,
                    raw_title="Verified upload",
                    raw_artist="Fixture",
                )
            )
            session.flush()
            session.add(
                LibraryEntryRow(
                    user_id=owner,
                    user_track_ref_id=ref_id,
                    source="SEARCH",
                    availability_status="VAULT",
                )
            )
            session.flush()
            recording = MusicLibraryService.prepare_in_transaction(session, owner, ref_id)
            values = {"recording": recording, "object": object_id, "variant": variant_id}
            session.execute(
                text("""
                INSERT INTO vault.vault_object(vault_object_id,sha256,byte_size,
                    detected_mime_type,commit_status,committed_at)
                VALUES (:object,decode(repeat('ab',32),'hex'),1024,'audio/flac','COMMITTED',now())
            """),
                values,
            )
            session.execute(
                text("""
                INSERT INTO vault.audio_variant(audio_variant_id,recording_id,vault_object_id,
                    codec,container,sample_rate_hz,channels,duration_ms,validation_status)
                VALUES (:variant,:recording,:object,'flac','flac',48000,2,180000,'VALID')
            """),
                values,
            )
            session.execute(
                text("""
                INSERT INTO vault.recording_canonical_variant(recording_id,audio_variant_id,
                    policy_version) VALUES (:recording,:variant,'owner-verified-upload-v1')
            """),
                values,
            )
            session.execute(
                text("""
                INSERT INTO vault.vault_replica(vault_object_id,storage_backend,storage_key,
                    replica_status,verified_at)
                VALUES (:object,'LOCAL_FILESYSTEM','synthetic-policy-fixture','AVAILABLE',now())
            """),
                values,
            )
            assert PostgresVaultRuntime(session).resolve_owner_playback_variant(owner, ref_id) == (
                variant_id
            )
            if policy in {"6", "7"}:
                # The owner's only verified offline recording predates a bulk import.
                session.execute(
                    text(
                        "UPDATE library.library_entry SET added_at=now()-interval '1 day' "
                        "WHERE user_track_ref_id=:ref"
                    ),
                    {"ref": ref_id},
                )
                principal = Principal(owner, uuid4(), uuid4(), AccountRole.USER)
                _seed_many_candidates(session, principal, count=1024)
                if same_artist:
                    # The verified recording is the last ordinary slot. The oldest
                    # import belongs to another artist but cannot play offline.
                    session.execute(
                        text(
                            "UPDATE library.library_entry "
                            "SET added_at=now()-interval '1022.5 seconds' "
                            "WHERE user_track_ref_id=:ref"
                        ),
                        {"ref": ref_id},
                    )
                    session.execute(
                        text(
                            "UPDATE catalog.recording r "
                            "SET artist_credit_id=verified.artist_credit_id "
                            "FROM p11_candidates p, catalog.recording verified "
                            "WHERE verified.recording_id=:verified AND p.n>1 "
                            "AND r.recording_id=p.recording_id"
                        ),
                        {"verified": recording},
                    )
        runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version=policy)
        service = RecommendationService(
            snapshots=runtime,
            traces=runtime,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition(pipeline)),
            ids=uuid7,
            clock=lambda: datetime.now(UTC),
        )
        query = RecommendationQuery(owner, RecommendationSurface.OFFLINE_PACK)
        response = service.recommend(query)
        assert [item.recording_id for item in response.items] == [recording]
        snapshot = runtime.load(owner, response.request.snapshot.snapshot_id)
        assert snapshot is not None and snapshot.policy_version == policy
        assert len(snapshot.tracks) == (1024 if policy == "6" else 1)
        owned = next(track for track in snapshot.tracks if track.recording_id == recording)
        assert owned.identity_status == "PROVISIONAL"
        assert owned.owner_identity_decision_id is not None
        assert owned.verified_audio_variant_id == variant_id
        assert (
            RecommendationPipelineRunner().run(query, snapshot, baseline_pipeline_definition())
            == ()
        )
        assert (
            service.recommend(RecommendationQuery(other, RecommendationSurface.OFFLINE_PACK)).items
            == ()
        )
        with sessions.begin() as session:
            session.execute(
                text("UPDATE vault.vault_replica SET verified_at=NULL WHERE vault_object_id=:id"),
                {"id": object_id},
            )
        assert service.recommend(query).items == ()
        replay = service.algorithmic_replay(owner, response.request.recommendation_request_id)
        assert replay.items == response.items
        loaded = runtime.load(owner, snapshot.reference.snapshot_id)
        assert loaded == snapshot
        with sessions.begin() as session:
            session.execute(
                text("UPDATE vault.vault_replica SET verified_at=now() WHERE vault_object_id=:id"),
                {"id": object_id},
            )
            session.execute(
                text(
                    "UPDATE library.library_entry SET removed_at=now() WHERE user_track_ref_id=:id"
                ),
                {"id": ref_id},
            )
        remaining = runtime.capture(owner, retained_until=datetime.now(UTC) + timedelta(days=1))
        # Both large fixtures have 1,024 other active online candidates.
        assert len(remaining.tracks) == (1024 if policy in {"6", "7"} else 0)
        assert all(track.recording_id != recording for track in remaining.tracks)
        if policy == "7":
            offline = runtime.capture(
                owner, retained_until=datetime.now(UTC) + timedelta(days=1), offline_pack=True
            )
            assert offline.tracks == ()
    finally:
        engine.dispose()

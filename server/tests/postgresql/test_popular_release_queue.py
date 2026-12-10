"""Real PostgreSQL serialization and replay protection for concurrent release scans."""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import UTC, datetime
from uuid import uuid4

from autplay.adapters.postgresql.confirmed_edition import musicbrainz_reference
from autplay.adapters.postgresql.models import AudioVariantRow, JobRow, UserAccountRow
from autplay.adapters.postgresql.popular_releases import PostgresPopularReleaseQueue
from autplay.adapters.postgresql.shared_catalog import enable_bridge_catalog
from autplay.application.popular_releases import POPULAR_RELEASE_JOB
from autplay.domain.popular_releases import ReleasePolicy, ReleaseSignal, ReleaseTrack
from sqlalchemy import create_engine, event, func, select, text
from sqlalchemy.orm import sessionmaker

from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def test_parallel_scans_share_one_budget_and_replay_after_enrichment(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    owner = uuid4()
    now = datetime.now(UTC)
    try:
        with sessions.begin() as session:
            session.add(UserAccountRow(user_id=owner, display_name="Release owner", role="OWNER"))
        queue = PostgresPopularReleaseQueue(sessions, owner)
        policy = ReleasePolicy(daily_limit=1)
        track = ReleaseTrack(
            "Fixture Artist",
            "Fixture Song",
            "apple:1",
            (ReleaseSignal("apple", "apple", rank=1),),
            first_released_on=now.date(),
            duration_ms=180000,
            recording_mbid=str(uuid4()),
            verified_youtube_ids=("123456789ab",),
        )
        other = replace(track, title="Another Song", recording_mbid=str(uuid4()))
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: queue.enqueue([track, other], policy, now), range(2)))
        assert sum(result == "queued" for values in results for result in values.values()) == 1
        with sessions() as session:
            [job] = session.scalars(
                select(JobRow).where(JobRow.job_type == POPULAR_RELEASE_JOB.job_type)
            ).all()
            assert isinstance(job.payload, dict) and isinstance(job.payload["track"], dict)
            scheduled = ReleaseTrack.parse(job.payload["track"])
        enriched = replace(scheduled, isrcs=("USAAA2600001",))
        assert queue.enqueue([enriched], policy, now) == {enriched.key: "already_scheduled"}
        with sessions() as session:
            assert (
                session.scalar(
                    select(func.count())
                    .select_from(JobRow)
                    .where(JobRow.job_type == POPULAR_RELEASE_JOB.job_type)
                )
                == 1
            )
    finally:
        engine.dispose()


def test_published_title_match_does_not_hide_another_musicbrainz_recording(
    database_url: str,
) -> None:
    engine, sessions, principal, ref, _ = setup(database_url)
    try:
        variant_id = publish_audio(sessions, principal, ref)
        mbid = str(uuid4())
        operator = uuid4()
        with sessions.begin() as session:
            session.add(
                UserAccountRow(user_id=operator, display_name="Release owner", role="OWNER")
            )
            variant = session.get_one(AudioVariantRow, variant_id)
            musicbrainz_reference(session, "RECORDING", mbid).recording_id = variant.recording_id
            session.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1'"
                )
            )
            assert enable_bridge_catalog(session) == 1
        now = datetime.now(UTC)
        track = ReleaseTrack(
            "Artist",
            "Original",
            "apple:fixture",
            (ReleaseSignal("apple", "apple", rank=1),),
            first_released_on=now.date(),
            duration_ms=180000,
            recording_mbid=mbid,
            verified_youtube_ids=("123456789ab",),
        )
        other = replace(track, recording_mbid=str(uuid4()), verified_youtube_ids=("123456789ac",))
        queue = PostgresPopularReleaseQueue(sessions, operator)
        assert queue.present(track)
        assert not queue.present(other)
        lookups: list[str] = []

        @event.listens_for(engine, "before_cursor_execute")
        def observe_sql(
            conn: object,
            cursor: object,
            statement: str,
            parameters: object,
            context: object,
            executemany: bool,
        ) -> None:
            if "ref.external_entity_type='RECORDING'" in statement:
                lookups.append(statement)

        assert queue.enqueue([track, other], ReleasePolicy(), now) == {
            track.key: "already_in_vault",
            other.key: "queued",
        }
        assert len(lookups) == 1
    finally:
        engine.dispose()

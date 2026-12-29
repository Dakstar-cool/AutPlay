"""Owner-scoped release budget and replay protection in the existing durable jobs table."""

from __future__ import annotations

import hashlib
from datetime import UTC, datetime, timedelta
from uuid import UUID

from sqlalchemy import func, select, text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import JobRow, UserAccountRow
from autplay.adapters.postgresql.personal_release_queue import blocked_recordings
from autplay.adapters.postgresql.shared_catalog import PUBLISHED_AUDIO
from autplay.application.popular_releases import POPULAR_RELEASE_JOB
from autplay.domain.popular_releases import ReleasePolicy, ReleaseTrack, same_recording
from autplay.ports.jobs import EnqueueJob


def _published_recordings(session: Session, mbids: set[str]) -> dict[str, UUID]:
    if not mbids:
        return {}
    rows = session.execute(
        text(f"""
            SELECT ref.external_id, (array_agg(DISTINCT audio.recording_id))[1]
            FROM ({PUBLISHED_AUDIO}) audio
            JOIN identity.external_reference ref ON ref.recording_id=audio.recording_id
            JOIN identity.source_provider provider USING(provider_id)
            WHERE provider.provider_key='musicbrainz' AND provider.deleted_at IS NULL
              AND ref.external_entity_type='RECORDING' AND ref.market_scope='GLOBAL'
              AND ref.external_id = ANY(:mbids) AND ref.deleted_at IS NULL
            GROUP BY ref.external_id HAVING count(DISTINCT audio.recording_id) = 1
        """),
        {"mbids": sorted(mbids)},
    )
    return {mbid: recording for mbid, recording in rows}


def published_release_recording(session: Session, mbid: str | None) -> UUID | None:
    return _published_recordings(session, {mbid}).get(mbid) if mbid else None


class PostgresPopularReleaseQueue:
    def __init__(self, sessions: sessionmaker[Session], owner: UUID) -> None:
        self.sessions, self.owner = sessions, owner

    def present(self, track: ReleaseTrack) -> bool:
        with self.sessions() as session:
            return published_release_recording(session, track.recording_mbid) is not None

    def enqueue(
        self, tracks: list[ReleaseTrack], policy: ReleasePolicy, now: datetime
    ) -> dict[str, str]:
        if now.tzinfo is None or now.utcoffset() is None:
            raise ValueError("release_clock_invalid")
        now = now.astimezone(UTC)
        decisions: dict[str, str] = {}
        lock_key = int.from_bytes(
            hashlib.sha256(f"popular-releases:{self.owner}".encode()).digest()[:8], signed=True
        )
        with self.sessions.begin() as session:
            owner = session.get(UserAccountRow, self.owner, with_for_update=True)
            if (
                owner is None
                or owner.role != "OWNER"
                or owner.status != "ACTIVE"
                or owner.deleted_at
            ):
                raise ValueError("popular_release_owner_inactive")
            session.execute(text("SELECT pg_advisory_xact_lock(:key)"), {"key": lock_key})
            budget_start = now.replace(hour=0, minute=0, second=0, microsecond=0)
            used = (
                session.scalar(
                    select(func.count())
                    .select_from(JobRow)
                    .where(
                        JobRow.user_id == self.owner,
                        JobRow.job_type == POPULAR_RELEASE_JOB.job_type,
                        JobRow.created_at >= budget_start,
                    )
                )
                or 0
            )
            history = session.scalars(
                select(JobRow).where(
                    JobRow.user_id == self.owner,
                    JobRow.job_type == POPULAR_RELEASE_JOB.job_type,
                    JobRow.created_at >= now - timedelta(days=180),
                )
            ).all()
            previous = []
            for job in history:
                if isinstance(job.payload, dict) and isinstance(job.payload.get("track"), dict):
                    raw = job.payload["track"]
                    assert isinstance(raw, dict)
                    old = ReleaseTrack.parse(raw)
                    if old.verified_youtube_ids or old.agent_route:
                        previous.append(old)
            repository = PostgresJobRepository(session)
            incoming = [t.recording_mbid for t in tracks if t.recording_mbid]
            pending = blocked_recordings(session, self.owner, incoming, now) if incoming else set()
            candidates = [
                (track, policy.queue_reason(track, now.date()))
                for track in sorted(tracks, key=lambda item: (-item.score, item.key))
            ]
            published = _published_recordings(
                session,
                {
                    track.recording_mbid
                    for track, reason in candidates
                    if reason == "eligible" and track.recording_mbid is not None
                },
            )
            for track, reason in candidates:
                if reason != "eligible":
                    decisions[track.key] = reason
                elif track.recording_mbid in pending or any(
                    same_recording(track, old) for old in previous
                ):
                    decisions[track.key] = "already_scheduled"
                elif track.recording_mbid is not None and track.recording_mbid in published:
                    decisions[track.key] = "already_in_vault"
                elif used >= policy.daily_limit:
                    decisions[track.key] = "daily_limit"
                else:
                    enqueued = repository.enqueue(
                        EnqueueJob(
                            key=POPULAR_RELEASE_JOB,
                            user_id=self.owner,
                            priority=4,
                            payload={"track": track.document()},
                            idempotency_scope=f"popular-releases:v2:{self.owner}",
                            idempotency_key=track.key,
                        )
                    )
                    decisions[track.key] = "already_scheduled" if enqueued.replayed else "queued"
                    previous.append(track)
                    used += int(not enqueued.replayed)
        return decisions

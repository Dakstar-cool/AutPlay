"""Persist one pending pass per owner and recording, across releases and restarts."""

from datetime import UTC, datetime, timedelta
from uuid import UUID

from sqlalchemy import select, text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import (
    InternetCatalogueContextRow,
    InternetSearchContextRow,
    JobRow,
    UserAccountRow,
)
from autplay.adapters.postgresql.models.internet_music import InternetAcquisitionRow
from autplay.adapters.postgresql.resource_authority import ResourceAuthorityGate
from autplay.application.personal_release_audience import (
    ReleaseAudienceMember,
    personal_release_audience,
    release_audience_member,
)
from autplay.application.personal_releases import INTERVAL, PERSONAL_RELEASE_JOB, PersonalTrack
from autplay.application.popular_releases import POPULAR_RELEASE_JOB
from autplay.domain.auth import Principal
from autplay.domain.resource_admission import LocalBridgeClaim
from autplay.ports.jobs import EnqueueJob

_PENDING = ("QUEUED", "RUNNING", "RETRY_WAIT", "PAUSED")
_PERSONAL = PERSONAL_RELEASE_JOB.job_type
_POPULAR = POPULAR_RELEASE_JOB.job_type


def pending_internet(session: Session, owner: UUID, ids: list[str]) -> set[str]:
    # Legacy subscription and manual searches store the MBID in the original
    # selection context, not in their job payload.
    card, link, transfer = (
        InternetCatalogueContextRow,
        InternetSearchContextRow,
        InternetAcquisitionRow,
    )
    mbid = card.card["recording_mbid"].astext
    return set(
        session.scalars(
            select(mbid)
            .select_from(transfer)
            .join(link, link.search_id == transfer.search_id)
            .join(card, card.context_id == link.context_id)
            .join(JobRow, JobRow.job_id == transfer.job_id)
            .where(
                transfer.user_id == owner,
                link.user_id == owner,
                card.user_id == owner,
                JobRow.user_id == owner,
                JobRow.state.in_((*_PENDING, "COMPLETED")),
                transfer.state.not_in(("READY", "FAILED")),
                mbid.in_(ids),
            )
        )
    )


def blocked_recordings(session: Session, owner: UUID, ids: list[str], now: datetime) -> set[str]:
    mbid = JobRow.payload["track"]["recording_mbid"].astext
    # Cancelled jobs were stopped deliberately. Unavailable audio, on the other
    # hand, can become available after the next catalogue refresh.
    return pending_internet(session, owner, ids) | set(
        session.scalars(
            select(mbid).where(
                JobRow.user_id == owner,
                JobRow.job_type.in_((_POPULAR, _PERSONAL)),
                mbid.in_(ids),
                JobRow.state.in_(_PENDING)
                | ((JobRow.job_type == _PERSONAL) & (JobRow.state == "CANCELLED"))
                | (
                    JobRow.created_at
                    >= datetime.fromtimestamp(
                        (now.timestamp() // INTERVAL.total_seconds()) * INTERVAL.total_seconds(),
                        UTC,
                    )
                )
                | (
                    (JobRow.state == "COMPLETED")
                    & (JobRow.checkpoint["result"].astext == "PUBLISHED")
                    & (JobRow.completed_at >= now - timedelta(days=7))
                ),
            )
        )
    )


class PersonalReleaseQueue:
    def __init__(self, sessions: sessionmaker[Session], owner: UUID) -> None:
        self.sessions, self.owner = sessions, owner
        self.cache = CatalogPageCache(sessions)

    def audience(self, now: datetime) -> tuple[ReleaseAudienceMember, ...]:
        with self.sessions() as session:
            return personal_release_audience(session, self.owner, now)

    def authorize(self, actor: Principal, now: datetime) -> None:
        with self.sessions() as session:
            ResourceAuthorityGate(session, automatic_acquisition_enabled=False).authenticate_bridge(
                LocalBridgeClaim(self.owner, actor.device_id), now, lock_rows=False
            )

    def catalog_enabled(self) -> bool:
        with self.sessions() as session:
            return bool(
                session.scalar(
                    text("""
                SELECT EXISTS(SELECT FROM identity.source_provider
                WHERE provider_key='autplay.server-catalog' AND enabled AND deleted_at IS NULL
                AND 'STREAM'=ANY(capabilities))
            """)
                )
            )

    def member(self, artist: UUID, now: datetime) -> ReleaseAudienceMember | None:
        with self.sessions() as session:
            return release_audience_member(session, self.owner, artist, now)

    def present(self, recording: UUID) -> bool:
        ids = [str(recording)]
        if self.cache.available_recordings(self.owner, ids):
            return True
        with self.sessions() as session:
            return bool(pending_internet(session, self.owner, ids))

    def enqueue(self, tracks: list[PersonalTrack], now: datetime) -> int:
        if now.tzinfo is None:
            raise ValueError("personal_release_clock_invalid")
        now = now.astimezone(UTC)
        ids = [str(t.item.request_id) for t in tracks]
        present = self.cache.available_recordings(self.owner, ids)
        queued = 0
        with self.sessions.begin() as session:
            # Serialize with the chart watcher, which locks the same owner first.
            account = session.get(UserAccountRow, self.owner, with_for_update=True)
            if (
                not account
                or account.deleted_at
                or account.status != "ACTIVE"
                or account.role != "OWNER"
            ):
                raise ValueError("personal_release_owner_inactive")
            blocked = blocked_recordings(session, self.owner, ids, now)
            jobs = PostgresJobRepository(session)
            slot = int(now.timestamp() // INTERVAL.total_seconds())
            for track in tracks:
                mbid = str(track.item.request_id)
                if track.item.recording_mbid is None or mbid in present or mbid in blocked:
                    continue
                request = jobs.enqueue(
                    EnqueueJob(
                        key=PERSONAL_RELEASE_JOB,
                        user_id=self.owner,
                        priority=3,
                        idempotency_scope=f"personal-release:v1:{self.owner}",
                        idempotency_key=f"{mbid}:{slot}",
                        payload={
                            "artist_mbid": str(track.artist),
                            "subscription": str(track.subscription),
                            "release_mbid": str(track.release),
                            "day": track.day.isoformat(),
                            "track": track.item.model_dump(mode="json"),
                        },
                    )
                )
                blocked.add(mbid)
                queued += int(not request.replayed)
        return queued

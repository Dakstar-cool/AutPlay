"""Server-only input from a rights-aware release source. No HTTP request grants it."""

from dataclasses import dataclass
from datetime import datetime, timedelta
from uuid import UUID

from sqlalchemy.orm import Session

from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.dispatch_limits import background_allowed
from autplay.adapters.postgresql.models.catalogue_context import (
    ArtistSubscriptionRow,
    CatalogBrowsePageRow,
    InternetSearchContextRow,
)
from autplay.adapters.postgresql.models.internet_music import InternetSearchRow
from autplay.application.follow_policy import load_policy
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal
from autplay.domain.music_search import SEARCH_POLICY


def follow_consumer(identity: UUID) -> str:
    # Catalogue operation UUIDs can be supplied by clients. Keep the namespaces disjoint.
    return f"follow:{identity}"


def recent_release(
    page: CatalogBrowsePageRow | None, follows: ArtistSubscriptionRow, release: UUID, now: datetime
) -> str | None:
    if (
        page is None
        or not timedelta(0) <= now - page.observed_at <= timedelta(hours=12)
        or "retry_at" in page.document
    ):
        return None
    latest = page.document.get("latest")
    if not isinstance(latest, list):
        return None
    today = now.date()
    days = {
        (today - timedelta(days=i)).isoformat()
        for i in range(7)
        if (today - timedelta(days=i)) >= follows.subscribed_at.date()
    }
    for row in latest:
        if isinstance(row, dict) and row.get("release_id") == str(release):
            day = row.get("release_date")
            if isinstance(day, str) and day in days:
                return day
    return None


@dataclass(frozen=True, slots=True)
class ApprovedReleaseTrack:
    """A specific permitted selection, never inferred from an artist name, a play or a like."""

    owner: UUID
    subscription: UUID
    artist: UUID
    release: UUID
    recording: UUID
    provider: str
    candidate: str
    search: UUID
    expires_at: datetime
    policy_revision: int
    guest: bool
    reissue: bool

    def validate(
        self, session: Session, actor: Principal, search: InternetSearchRow, now: datetime
    ) -> str:
        # Resource admission and owner publication are already locked. Never call a provider here.
        denied = MusicError("release_not_authorized", "Release unavailable.", 403)
        if (
            self.owner != actor.user_id
            or self.expires_at <= now
            or search.search_id != self.search
            or search.user_id != actor.user_id
            or search.expires_at <= now
        ):
            raise denied
        policy = load_policy(session, actor.user_id)
        if (
            not policy.enabled
            or not background_allowed(session, 3)
            or self.policy_revision != policy.revision
            or self.provider != policy.provider
            or (self.guest and not policy.include_guests)
            or (self.reissue and not policy.include_reissues)
        ):
            raise denied
        follows = session.get(ArtistSubscriptionRow, (actor.user_id, self.artist))
        if follows is None or follows.subscription_id != self.subscription:
            raise denied
        link = session.get(InternetSearchContextRow, self.search)
        if link is None or link.user_id != actor.user_id or link.context_id is None:
            raise denied
        repository = PostgresCatalogueContextRepository(session)
        repository.replay(actor.user_id, self.search, search.query, link.context_id)
        card = repository.load(actor.user_id, link.context_id, admission=True, now=now).card
        if card.release_mbid != self.release or card.recording_mbid != self.recording:
            raise denied
        page = session.get(CatalogBrowsePageRow, f"musicbrainz:artist-overview-v1:{self.artist}")
        day = recent_release(page, follows, self.release, now)
        if not day or day != card.release_date:
            raise denied
        candidate = next(
            (row for row in search.candidates if row.get("candidate_id") == self.candidate), None
        )
        if (
            candidate is None
            or candidate.get("policy") != SEARCH_POLICY
            or candidate.get("provider") != self.provider
            or not card.corroborates(
                title=candidate["title"],
                artist=candidate["artist"],
                measured_duration_ms=candidate["duration_ms"],
            )
        ):
            raise denied
        return follow_consumer(self.subscription)

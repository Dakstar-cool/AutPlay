"""Server-only input from a rights-aware release source. No HTTP request grants it."""

from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid5

from sqlalchemy.orm import Session

from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.dispatch_limits import background_allowed
from autplay.adapters.postgresql.metadata_cancellation import cancel_removed_metadata
from autplay.adapters.postgresql.models import LibraryEntryRow, SyncEventRow, TombstoneRow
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


def follow_entry_id(ref_id: UUID) -> UUID:
    # Distinguish the worker's provisional entry from a later personal save of the same ref.
    return uuid5(ref_id, "autplay:follow-release-entry:v1")


def withdraw_pending_follow(session: Session, owner: UUID, ref_id: UUID) -> None:
    """Last follow withdrawn under admission and owner locks, before Vault publication."""
    entry = session.get(LibraryEntryRow, follow_entry_id(ref_id), with_for_update=True)
    if (
        entry is None
        or entry.user_id != owner
        or entry.user_track_ref_id != ref_id
        or entry.source != "SEARCH"
        or entry.availability_status != "PENDING"
        or entry.removed_at is not None
        or entry.row_version != 1
    ):
        return
    # A second device may already have bootstrapped this pending entry. Publish
    # its normal deletion while retaining the reference and the acquisition receipt.
    now = datetime.now(UTC)
    entry.removed_at = entry.updated_at = now
    entry.row_version += 1
    session.flush()
    cancel_removed_metadata(session, owner, ref_id)
    event = SyncEventRow(
        user_id=owner,
        event_type="AGGREGATE_DELETED",
        schema_version=1,
        aggregate_type="LIBRARY_ENTRY",
        aggregate_id=entry.library_entry_id,
        operation="DELETE",
        payload={},
        server_row_version=entry.row_version,
    )
    session.add(event)
    session.flush()
    session.add(
        TombstoneRow(
            user_id=owner,
            aggregate_type=event.aggregate_type,
            aggregate_id=event.aggregate_id,
            deleted_by_event_id=event.event_id,
            deleted_at=now,
            retain_until=now + timedelta(days=30),
        )
    )


def recent_release(
    page: CatalogBrowsePageRow | None, follows: ArtistSubscriptionRow, release: UUID, now: datetime
) -> str | None:
    if (
        page is None
        or not timedelta(0) <= now - page.observed_at <= timedelta(hours=12)
        or "retry_at" in page.document
    ):
        return None
    # D01 uses UTC days. Database timestamps may be returned in the session's time zone.
    today = now.astimezone(UTC).date()
    subscribed = follows.subscribed_at.astimezone(UTC).date()
    days = {
        (today - timedelta(days=i)).isoformat()
        for i in range(7)
        if (today - timedelta(days=i)) >= subscribed
    }
    # D01 groups the public preview by album. The grant is for a specific
    # edition, which may have lost the tie-break to a different edition.
    if "recent_editions" in page.document:
        editions = page.document["recent_editions"]
        day = editions.get(str(release)) if isinstance(editions, dict) else None
        return day if isinstance(day, str) and day in days else None
    # A cached pre-upgrade overview can only attest to the editions it shows.
    latest = page.document.get("latest")
    if not isinstance(latest, list):
        return None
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

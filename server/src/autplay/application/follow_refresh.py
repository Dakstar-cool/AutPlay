"""A subscription poll can offer fresh, explicitly approved recordings to the P3 queue."""

import logging
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import UTC, datetime
from pathlib import Path
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import func, select
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.dispatch_limits import background_allowed
from autplay.adapters.postgresql.models import (
    ArtistSubscriptionRow,
    CatalogBrowsePageRow,
    InternetCatalogueContextRow,
)
from autplay.adapters.postgresql.resource_authority import ResourceAuthorityGate
from autplay.application.catalog_downloads import _BULK_LOCK_NAMESPACE
from autplay.application.catalogue_context import check_catalogue_selection_rate
from autplay.application.follow_policy import load_policy
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.application.release_approvals import ReleaseGrant, release_grants
from autplay.application.subscription_release import ApprovedReleaseTrack, recent_release
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.domain.auth import Principal
from autplay.domain.catalogue_context import CatalogueContextEntity, CatalogueTrackCard
from autplay.domain.music_discovery import MAX_RELEASE_TRACKS
from autplay.domain.resource_admission import ResourceAdmissionError

_LOG = logging.getLogger(__name__)


def _observe(outcome: str) -> None:
    _LOG.info("follow_release_check", extra={"reason_code": outcome})


@contextmanager
def _catalog_turn(session: Session, slots: int) -> Iterator[bool]:
    # Share the fixed catalogue slots with manual imports. Never hold an admission
    # transaction across a provider call. Release session locks before pool return.
    with session.get_bind().engine.connect() as conn:
        conn = conn.execution_options(isolation_level="AUTOCOMMIT")
        for slot in range(slots):
            if conn.scalar(select(func.pg_try_advisory_lock(_BULK_LOCK_NAMESPACE, slot))):
                try:
                    yield True
                finally:
                    try:
                        conn.scalar(select(func.pg_advisory_unlock(_BULK_LOCK_NAMESPACE, slot)))
                    except SQLAlchemyError:
                        conn.invalidate()
                        raise
                return
    yield False


class FollowReleaseRefresh:
    """Invoked after D01 refresh, with the original authenticated device principal."""

    def __init__(
        self,
        discovery: MusicDiscoveryService,
        sources: InternetMusicService,
        approvals: Path,
        *,
        bulk_slots: int,
    ) -> None:
        self.discovery = discovery
        self.sources = sources
        self.approvals = approvals
        self.bulk_slots = bulk_slots

    def __call__(self, actor: Principal, artist: UUID) -> None:
        try:
            self._poll(actor, artist)
        except OSError, RecursionError, ValueError, TypeError, KeyError:
            _observe("invalid_release_data")
        except ResourceAdmissionError:
            _observe("authority_unavailable")
        except SQLAlchemyError:
            _observe("storage_unavailable")
        except MusicError:
            _observe("catalogue_unavailable")

    def _poll(self, actor: Principal, artist: UUID) -> None:
        owner = actor.user_id
        with self.sources.sessions() as session:
            subscription = session.get(ArtistSubscriptionRow, (owner, artist))
            if subscription is None:
                return
            policy = load_policy(session, owner)
            if not policy.enabled:
                return
            subscription_id = subscription.subscription_id

        grants = release_grants(self.approvals, owner, artist)
        if not grants:
            _observe("approval_missing")
            return

        for grant in grants:
            try:
                outcome = self._offer(actor, subscription_id, policy.revision, grant)
            except MusicError as exc:
                if exc.retryable or exc.status_code == 429:
                    _observe("retry_on_next_refresh")
                    return
                outcome = "selection_rejected"
            _observe(outcome)
            if outcome in {"policy_changed", "busy"}:
                return

    def _offer(
        self, actor: Principal, subscription_id: UUID, revision: int, grant: ReleaseGrant
    ) -> str:
        with self.sources.sessions() as session:
            now = datetime.now(UTC)
            if grant.expires_at <= now:
                return "approval_expired"
            policy = load_policy(session, actor.user_id)
            if (
                not policy.enabled
                or policy.revision != revision
                or policy.provider != grant.provider
            ):
                return "policy_changed"
            if (grant.guest and not policy.include_guests) or (
                grant.reissue and not policy.include_reissues
            ):
                return "edition_excluded"
            follows = session.get(ArtistSubscriptionRow, (actor.user_id, grant.artist))
            if follows is None or follows.subscription_id != subscription_id:
                return "policy_changed"
            page = session.get(
                CatalogBrowsePageRow, f"musicbrainz:artist-overview-v1:{grant.artist}"
            )
            day = recent_release(page, follows, grant.release, now)
            if not day:
                return "release_not_current"
            if not background_allowed(session, 3):
                return "busy"
            ResourceAuthorityGate(session, automatic_acquisition_enabled=False).authenticate(
                actor, now, lock_rows=False
            )

        with self.sources.sessions() as lease, _catalog_turn(lease, self.bulk_slots) as acquired:
            if not acquired:
                return "busy"
            match = self._edition(actor, grant)
            if not match:
                return "recording_unavailable"
            item, album = match
            if item.get("vault_available"):
                return "already_available"
            credits = item.get("artist_members")
            if not isinstance(credits, list) or not any(
                isinstance(member, dict) and member.get("mbid") == str(grant.artist)
                for member in credits
            ):
                return "artist_not_credited"
            if str(grant.artist) in item.get("guest_artist_ids", []) and not policy.include_guests:
                return "edition_excluded"
            query = item.get("download_search_query")
            if (
                not query
                or item.get("release_date") != day
                or item.get("release_id") != str(grant.release)
                or item.get("entity_type") != "release_track"
                or not item.get("duration_ms")
                or not item.get("artist")
            ):
                return "insufficient_evidence"
            card = CatalogueTrackCard(
                CatalogueContextEntity.RELEASE_TRACK,
                UUID(item["entity_id"]),
                grant.recording,
                item["title"],
                item["artist"],
                grant.release,
                album,
                release_date=day,
                duration_ms=item["duration_ms"],
                disc_number=item.get("disc_number"),
                track_number=item.get("track_number"),
                recording_title=item.get("recording_title"),
                disambiguation=item.get("disambiguation"),
            )
            # One immutable search per selection in this six-hour refresh period.
            key = uuid5(
                subscription_id,
                f"{grant.release}:{grant.recording}:{grant.candidate}:"
                f"{revision}:{int(now.timestamp()) // 21600}",
            )
            if grant.expires_at <= datetime.now(UTC):
                return "approval_expired"
            # The edition lookup can span multiple pages. Do not start a source
            # search if the operator withdrew this grant during that lookup.
            if grant not in release_grants(self.approvals, actor.user_id, grant.artist):
                return "approval_removed"
            result = self._search(actor, key, card, query, grant, subscription_id, revision)
            if not any(
                candidate.get("provider") == grant.provider
                and candidate.get("candidate_id") == grant.candidate
                for candidate in result["candidates"]
            ):
                return "source_unavailable"
            # The operator may have replaced the manifest while provider I/O was in progress.
            if grant not in release_grants(self.approvals, actor.user_id, grant.artist):
                return "approval_removed"
            status = self.sources.select_followed(
                actor,
                ApprovedReleaseTrack(
                    actor.user_id,
                    subscription_id,
                    grant.artist,
                    grant.release,
                    grant.recording,
                    grant.provider,
                    grant.candidate,
                    UUID(result["search_id"]),
                    grant.expires_at,
                    revision,
                    grant.guest,
                    grant.reissue,
                ),
            )
            return "acquisition_failed" if status["state"] == "FAILED" else "selection_confirmed"

    def _edition(self, actor: Principal, grant: ReleaseGrant) -> tuple[dict[str, Any], str] | None:
        offset = 0
        while offset < MAX_RELEASE_TRACKS:
            page = self.discovery.release_tracks(actor, grant.release, limit=50, offset=offset)
            album = page.get("edition_title")
            if not isinstance(album, str) or not album:
                return None
            rows = page.get("items")
            if not isinstance(rows, list):
                return None
            for row in rows:
                if isinstance(row, dict) and row.get("recording_id") == str(grant.recording):
                    return row, album
            following = page.get("next_offset")
            if not isinstance(following, int) or following <= offset:
                break
            offset = following
        return None

    def _search(
        self,
        actor: Principal,
        key: UUID,
        card: CatalogueTrackCard,
        query: str,
        grant: ReleaseGrant,
        subscription: UUID,
        revision: int,
    ) -> dict[str, Any]:
        context = uuid5(key, "context")
        with self.sources.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, actor.user_id)
            follows = session.get(ArtistSubscriptionRow, (actor.user_id, grant.artist))
            policy = load_policy(session, actor.user_id)
            if (
                follows is None
                or follows.subscription_id != subscription
                or policy.revision != revision
                or not policy.enabled
                or not background_allowed(session, 3)
            ):
                raise MusicError("release_not_authorized", "Release unavailable.", 403)
            if session.get(InternetCatalogueContextRow, context) is None:
                now = datetime.now(UTC)
                check_catalogue_selection_rate(session, actor.user_id, now, bulk=True)
                PostgresCatalogueContextRepository(session).create(
                    actor.user_id, context, card, now
                )
        return self.sources.search(actor, query, key, context)

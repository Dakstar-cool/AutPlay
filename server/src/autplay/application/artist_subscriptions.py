"""Explicit follows live on the account. Neither plays nor artist hearts write them."""

from bisect import bisect_right
from datetime import UTC, datetime
from uuid import UUID

from sqlalchemy import select
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import ArtistSubscriptionRow, DeviceRow, UserAccountRow
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.application.acquisition_progress import cancel_consumers
from autplay.application.music_library import MusicError
from autplay.application.personal_release_audience import personal_release_audience
from autplay.application.subscription_release import follow_consumer
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.domain.auth import Principal


class ArtistSubscriptions:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    @staticmethod
    def _authorize(session: Session, actor: Principal, *, write: bool = False) -> None:
        if write:
            _acquire_sync_owner_publish_lock(session, actor.user_id)
        account, device = UserAccountRow, DeviceRow
        statement = (
            select(account.user_id)
            .join(device, device.user_id == account.user_id)
            .where(
                account.user_id == actor.user_id,
                account.status == "ACTIVE",
                account.deleted_at.is_(None),
                account.music_reset_id == actor.music_reset_id,
                device.device_id == actor.device_id,
                device.revoked_at.is_(None),
                device.music_reset_id == actor.music_reset_id,
            )
        )
        if session.scalar(statement.with_for_update() if write else statement) is None:
            raise MusicError("music_account_unavailable", "Account unavailable.", 403)

    def page(self, actor: Principal, after: UUID | None) -> dict[str, object]:
        row = ArtistSubscriptionRow
        with self.sessions() as session:
            self._authorize(session, actor)
            statement = select(row.artist_mbid).where(row.user_id == actor.user_id)
            if after is not None:
                statement = statement.where(row.artist_mbid > after)
            ids = session.scalars(statement.order_by(row.artist_mbid).limit(101)).all()
            return {
                "artists": [str(item) for item in ids[:100]],
                "next": str(ids[99]) if len(ids) > 100 else None,
            }

    def release_audience(self, actor: Principal, after: UUID | None) -> dict[str, object]:
        """Page the same ordered artist set as the watcher without exposing listening history."""
        with self.sessions() as session:
            self._authorize(session, actor)
            members = personal_release_audience(session, actor.user_id, datetime.now(UTC))
        start = (
            0 if after is None else bisect_right(members, after, key=lambda row: row.artist_mbid)
        )
        page = members[start : start + 100]
        return {
            "artists": [
                {"artist_mbid": str(row.artist_mbid), "subscribed": row.explicit} for row in page
            ],
            "next": str(page[-1].artist_mbid) if start + len(page) < len(members) else None,
        }

    def state(
        self,
        actor: Principal,
        artist: UUID,
        *,
        subscribe: bool | None = None,
        expected: UUID | None = None,
    ) -> dict[str, object]:
        if not artist.int:
            raise MusicError("invalid_artist", "Missing artist ID.", 422)
        with self.sessions.begin() as session:
            if subscribe is False:
                lock_resource_admission(session)
            self._authorize(session, actor, write=subscribe is not None)
            current = session.get(ArtistSubscriptionRow, (actor.user_id, artist))
            if subscribe is True and current is None:
                current = ArtistSubscriptionRow(user_id=actor.user_id, artist_mbid=artist)
                session.add(current)
                session.flush()
            elif subscribe is False and current is not None:
                if current.subscription_id != expected:
                    raise MusicError("subscription_changed", "Reload the artist.", 409)
                cancel_consumers(
                    session, actor.user_id, follow_consumer(current.subscription_id), set()
                )
                session.delete(current)
                current = None
            return {
                "artist_mbid": str(artist),
                "subscription_id": str(current.subscription_id) if current else None,
            }

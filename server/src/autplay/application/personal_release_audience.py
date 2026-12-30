"""Read-only release checks. Favorites and listening never create subscriptions."""

from collections import defaultdict
from dataclasses import dataclass, replace
from datetime import UTC, datetime, timedelta
from itertools import batched
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import JSON, BigInteger, DateTime, Text, Uuid, bindparam, func, or_, select, text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.confirmed_edition import current_snapshot
from autplay.adapters.postgresql.models import (
    ArtistSubscriptionRow,
    CatalogBrowsePageRow,
    ListeningEventRow,
    PortableAccountRecordRow,
    TrackMetadataRow,
    UserTrackRefRow,
)
from autplay.application.favorite_release_artists import favorite_release_artists
from autplay.application.release_credit_evidence import catalog_artist_evidence
from autplay.application.release_track_credits import canonical_mbid, edition_credits

_HOUR_MS = 3_600_000
_MS = timedelta(milliseconds=1)
_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
_EDITION = "musicbrainz:album-edition-v3:"


@dataclass(frozen=True, slots=True)
class ReleaseAudienceMember:
    artist_mbid: UUID
    subscription_id: UUID
    subscribed_at: datetime
    explicit: bool
    favorite: bool = False


def listening_audience_id(owner: UUID, artist: UUID) -> UUID:
    """Stable consumer ID even after the evidence has been removed."""
    return uuid5(owner, f"autplay:listening-release:v1:{artist}")


# A portable PREFERENCE is projected into user_track_preference on import.
# Unlike past plays, a favorite must still be a member of this owner's library.
# Group the two signals before resolving credits, never one query per play.
_CREDITS = (
    text("""
    WITH signals AS (
        SELECT e.user_track_ref_id, 1 AS heard, 0 AS favorite FROM library.listening_event e
        WHERE e.user_id=:owner AND e.started_at<=:now AND e.played_ms>0
          AND NOT e.excluded_from_taste
        UNION ALL
        SELECT l.user_track_ref_id, 0, 1 FROM library.library_entry l
        JOIN library.user_track_preference pref USING(user_track_ref_id)
        WHERE l.user_id=:owner AND l.removed_at IS NULL AND pref.preference='LIKED'
    ), refs AS (
        SELECT user_track_ref_id, max(heard) AS heard, max(favorite) AS favorite
        FROM signals GROUP BY user_track_ref_id
    ), owned AS (
        SELECT u.user_track_ref_id, r.artist_credit_id, r.recording_id, h.heard,
               CASE WHEN h.favorite=1 THEN pref.liked_at_ms END AS liked_at_ms,
               CASE WHEN h.favorite=1 THEN pref.updated_at END AS updated_at
        FROM refs h JOIN library.user_track_ref u USING(user_track_ref_id)
        LEFT JOIN catalog.recording r ON r.recording_id=u.recording_id
        LEFT JOIN library.user_track_preference pref USING(user_track_ref_id)
        WHERE u.user_id=:owner AND u.deleted_at IS NULL
          AND NOT coalesce(pref.excluded_from_taste, false)
          AND coalesce(pref.preference,'NEUTRAL') <> 'DISLIKED'
          AND NOT EXISTS (
              SELECT 1 FROM library.portable_taste_signal s WHERE s.user_id=:owner
                AND s.user_track_ref_id=u.user_track_ref_id
                AND (s.interaction='EXCLUDE' OR (s.interaction='DISLIKE' AND s.weight<0))
          )
          AND (u.resolution_status='UNRESOLVED' OR
              (u.resolution_status='RESOLVED' AND r.deleted_at IS NULL
               AND r.identity_status IN ('ACTIVE','PROVISIONAL')))
    ), links AS (
        SELECT o.user_track_ref_id, a.artist_id,
               CASE WHEN count(DISTINCT x.external_id)=1 THEN min(x.external_id) END AS mbid
        FROM owned o JOIN catalog.artist_credit c USING(artist_credit_id)
        JOIN catalog.artist_credit_name n USING(artist_credit_id)
        JOIN catalog.artist a USING(artist_id)
        JOIN identity.external_reference x ON x.artist_id=a.artist_id
        JOIN identity.source_provider p USING(provider_id)
        WHERE c.deleted_at IS NULL AND a.deleted_at IS NULL
          AND a.identity_status IN ('ACTIVE','PROVISIONAL')
          AND x.external_entity_type='ARTIST' AND x.market_scope='GLOBAL'
          AND p.provider_key='musicbrainz' AND p.deleted_at IS NULL AND x.deleted_at IS NULL
        GROUP BY o.user_track_ref_id, a.artist_id
    )
    SELECT o.user_track_ref_id, l.mbid, md.document, o.recording_id, o.heard,
           o.liked_at_ms, o.updated_at
    FROM owned o LEFT JOIN links l USING(user_track_ref_id)
    LEFT JOIN library.track_metadata md ON l.artist_id IS NULL
      AND md.user_track_ref_id=o.user_track_ref_id AND md.state='READY'
    WHERE l.mbid=coalesce(:target,l.mbid) OR l.artist_id IS NULL
    """)
    .bindparams(
        bindparam("owner", type_=Uuid()),
        bindparam("now", type_=DateTime(timezone=True)),
        bindparam("target", type_=Text()),
    )
    .columns(
        user_track_ref_id=Uuid(),
        mbid=Text(),
        document=JSON(),
        recording_id=Uuid(),
        liked_at_ms=BigInteger(),
        updated_at=DateTime(timezone=True),
    )
    .execution_options(yield_per=256)
)


def _members(rows: object) -> set[UUID]:
    if not isinstance(rows, list):
        return set()
    result: set[UUID] = set()
    for row in rows:
        if not isinstance(row, dict) or (identity := canonical_mbid(row.get("mbid"))) is None:
            return set()
        result.add(identity)
    return result


def _metadata_credit(document: dict[str, Any]) -> set[UUID] | tuple[str, str]:
    """Use a coherent recording credit or request an exact cached release/recording pair."""
    fields = document.get("fields")
    if not isinstance(fields, dict):
        return set()
    recording = canonical_mbid(fields.get("mb_recording_id"))
    release = canonical_mbid(fields.get("mb_release_id"))
    if not recording or not release:
        return set()
    if "catalog_identity_v1" in document:
        try:
            snapshot = current_snapshot(TrackMetadataRow(document=document))
        except AttributeError, KeyError, TypeError, ValueError:
            return set()
        return _members(snapshot.get("recording_members")) if snapshot else set()
    # Older projections can have the verified pair but no catalog_identity_v1.
    provenance = document.get("provenance")
    if isinstance(provenance, dict):
        proof = provenance.get("mb_recording_id")
        if (
            isinstance(proof, dict)
            and proof.get("source") == "MUSICBRAINZ"
            and proof.get("source_id") == f"musicbrainz:release:{release}"
        ):
            return str(release), str(recording)
    return set()


def _cached_credits(
    session: Session, pending: dict[tuple[str, str], list[UUID]]
) -> dict[UUID, set[UUID]]:
    result: dict[UUID, set[UUID]] = {}
    page = CatalogBrowsePageRow
    for keys in batched({_EDITION + release for release, _ in pending}, 128, strict=False):
        for key, document in session.execute(
            select(page.page_key, page.document).where(page.page_key.in_(keys))
        ):
            items = document.get("items")
            if not isinstance(items, list):
                continue
            release = key.removeprefix(_EDITION)
            matches: dict[str, list[set[UUID]]] = defaultdict(list)
            for item in items:
                if (
                    isinstance(item, dict)
                    and item.get("entity_type") == "release_track"
                    and item.get("release_id") == release
                    and isinstance(recording := item.get("recording_id"), str)
                ):
                    matches[recording].append(_members(item.get("artist_members")))
            for recording, credits in matches.items():
                agreed = credits[0] if all(c == credits[0] for c in credits) else set()
                for ref in pending.get((release, recording), []):
                    result[ref] = agreed
    return result


def _liked_at(ms: int | None, updated: datetime | None, now: datetime) -> datetime | None:
    if ms is not None:
        # Portable dates can exceed datetime.max. Never substitute a sync time for
        # a known, future-dated like.
        return _EPOCH + ms * _MS if 0 <= ms <= (now - _EPOCH) // _MS else None
    if updated is not None and updated.utcoffset() is not None and updated <= now:
        return updated.astimezone(UTC)
    return None


def _credits(
    session: Session, owner: UUID, now: datetime, artist: UUID | None
) -> tuple[dict[UUID, set[UUID]], dict[UUID, datetime]]:
    artists: dict[UUID, set[UUID]] = defaultdict(set)
    pending: dict[tuple[str, str], list[UUID]] = defaultdict(list)
    recordings: dict[UUID, dict[UUID, tuple[str, str] | None]] = defaultdict(dict)
    heard: set[UUID] = set()
    favorites: dict[UUID, datetime] = {}
    params = {"owner": owner, "now": now, "target": str(artist) if artist else None}
    for row in session.execute(_CREDITS, params):
        ref = row.user_track_ref_id
        if row.heard:
            heard.add(ref)
        if liked := _liked_at(row.liked_at_ms, row.updated_at, now):
            favorites[ref] = liked
        elif not row.heard:
            continue
        if row.mbid is not None:
            if identity := canonical_mbid(row.mbid):
                artists[ref].add(identity)
            continue
        pair = None
        if isinstance(row.document, dict):
            fields = row.document.get("fields")
            credit = _metadata_credit(row.document)
            if isinstance(credit, tuple):
                pair = credit
                pending[pair].append(ref)
            elif credit:
                artists[ref].update(credit)
                continue
            elif "catalog_identity_v1" in row.document or (
                isinstance(fields, dict)
                and (fields.get("mb_recording_id") or fields.get("mb_release_id"))
            ):
                # An incoherent snapshot or a contradicted MB identity is not missing evidence.
                continue
        if row.recording_id:
            recordings[row.recording_id][ref] = pair
    cached = _cached_credits(session, pending)
    for ref, members in edition_credits(session, recordings).items():
        if ref in cached and cached[ref] != members:
            cached[ref] = set()
        else:
            cached[ref] = members
    missing = {
        ref
        for refs in recordings.values()
        for ref, pair in refs.items()
        if pair is None and ref not in cached
    }
    if missing:
        cached.update(catalog_artist_evidence(session, owner, missing))
    artists.update(cached)
    likes: dict[UUID, datetime] = {}
    tracks: dict[UUID, set[UUID]] = {}
    for ref, members in artists.items():
        if artist is not None:
            members = members.intersection({artist})
        if not members:
            continue
        if ref in heard:
            tracks[ref] = members
        if ref in favorites:
            for mbid in members:
                likes[mbid] = min(likes.get(mbid, favorites[ref]), favorites[ref])
    return tracks, likes


def _aliases(session: Session, owner: UUID) -> dict[UUID, UUID]:
    # Portable sync can adopt the IDs of several legacy copies of one play.
    # Single-ID rows are already unique by the listening_event primary key.
    copy = PortableAccountRecordRow
    ids = copy.document.op("->")("event_ids")
    aliases: dict[UUID, UUID] = {}
    for record, values in session.execute(
        select(copy.record_id, ids).where(
            copy.user_id == owner, copy.kind == "LISTENING", func.jsonb_array_length(ids) > 1
        )
    ):
        for value in values:
            if identity := canonical_mbid(value):
                aliases[identity] = record
    return aliases


def _audience(
    session: Session, owner: UUID, now: datetime, artist: UUID | None
) -> tuple[ReleaseAudienceMember, ...]:
    if now.utcoffset() is None:
        raise ValueError("release audience requires a timezone")
    now = now.astimezone(UTC)
    follow = ArtistSubscriptionRow
    explicit = select(follow.artist_mbid, follow.subscription_id, follow.subscribed_at).where(
        follow.user_id == owner
    )
    if artist is not None:
        explicit = explicit.where(follow.artist_mbid == artist)
    result = {
        mbid: ReleaseAudienceMember(mbid, identity, started, True)
        for mbid, identity, started in session.execute(explicit)
    }
    liked_artists, excluded = favorite_release_artists(session, owner, now)
    if artist in excluded:
        return tuple(result.values())
    tracks, likes = _credits(session, owner, now, artist)
    for mbid, liked in liked_artists.items():
        if artist is None or artist == mbid:
            likes[mbid] = min(likes.get(mbid, liked), liked)
    ignored = excluded | result.keys()
    tracks = {ref: credits - ignored for ref, credits in tracks.items() if not credits <= ignored}
    if tracks:
        aliases = _aliases(session, owner)
        seen: set[UUID] = set()
        totals: dict[UUID, int] = defaultdict(int)
        event = ListeningEventRow
        track = UserTrackRefRow
        plays = (
            select(
                event.listening_event_id, event.user_track_ref_id, event.started_at, event.played_ms
            )
            .join(track, track.user_track_ref_id == event.user_track_ref_id)
            .where(
                event.user_id == owner,
                track.user_id == owner,
                track.deleted_at.is_(None),
                or_(event.recording_id.is_(None), event.recording_id == track.recording_id),
                event.started_at <= now,
                event.played_ms > 0,
                ~event.excluded_from_taste,
            )
            .order_by(event.started_at, event.listening_event_id)
            .execution_options(yield_per=2048)
        )
        if len(tracks) <= 1024:
            plays = plays.where(event.user_track_ref_id.in_(tracks.keys()))
        for identity, ref, started, played in session.execute(plays):
            if ref not in tracks:
                continue
            if identity in aliases:
                if aliases[identity] in seen:
                    continue
                seen.add(aliases[identity])
            start = started.astimezone(UTC)
            for mbid in tracks[ref]:
                if mbid in result:
                    continue
                remaining = _HOUR_MS - totals[mbid]
                totals[mbid] += min(played, (now - start) // _MS)
                if totals[mbid] >= _HOUR_MS:
                    result[mbid] = ReleaseAudienceMember(
                        mbid, listening_audience_id(owner, mbid), start + remaining * _MS, False
                    )
    for mbid, liked in likes.items():
        if mbid in excluded:
            continue
        current = result.get(mbid)
        # A current heart is independent of the earlier listening threshold
        # and of the generation and start date of an explicit subscription.
        if current is not None and (current.explicit or current.subscribed_at <= liked):
            result[mbid] = replace(current, favorite=True)
        else:
            result[mbid] = ReleaseAudienceMember(
                mbid, listening_audience_id(owner, mbid), liked, False, favorite=True
            )
    return tuple(result[key] for key in sorted(result))


def personal_release_audience(
    session: Session, owner: UUID, now: datetime
) -> tuple[ReleaseAudienceMember, ...]:
    return _audience(session, owner, now, None)


def release_audience_member(
    session: Session, owner: UUID, artist: UUID, now: datetime
) -> ReleaseAudienceMember | None:
    members = _audience(session, owner, now, artist)
    return members[0] if members else None

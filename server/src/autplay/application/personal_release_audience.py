"""Read-only audience for release checks. Listening never creates a subscription."""

from collections import defaultdict
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from itertools import batched
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import JSON, DateTime, Text, Uuid, bindparam, func, or_, select, text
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

_HOUR_MS = 3_600_000
_MS = timedelta(milliseconds=1)
_EDITION = "musicbrainz:album-edition-v3:"


@dataclass(frozen=True, slots=True)
class ReleaseAudienceMember:
    artist_mbid: UUID
    subscription_id: UUID
    subscribed_at: datetime
    explicit: bool


def listening_audience_id(owner: UUID, artist: UUID) -> UUID:
    """Stable consumer ID even after the evidence has been removed."""
    return uuid5(owner, f"autplay:listening-release:v1:{artist}")


# Resolve each heard track once, before reading its plays. Never credit an album's
# artist to every track. A conflicted reference must not fall through to metadata.
_CREDITS = (
    text("""
    WITH heard AS (
        SELECT DISTINCT e.user_track_ref_id FROM library.listening_event e
        WHERE e.user_id=:owner AND e.started_at<=:now AND e.played_ms>0
          AND NOT e.excluded_from_taste
    ), owned AS (
        SELECT u.user_track_ref_id, r.artist_credit_id
        FROM heard h JOIN library.user_track_ref u USING(user_track_ref_id)
        LEFT JOIN catalog.recording r ON r.recording_id=u.recording_id
        LEFT JOIN library.user_track_preference pref USING(user_track_ref_id)
        WHERE u.user_id=:owner AND u.deleted_at IS NULL
          AND NOT coalesce(pref.excluded_from_taste, false)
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
    SELECT o.user_track_ref_id, l.mbid, md.document
    FROM owned o LEFT JOIN links l USING(user_track_ref_id)
    LEFT JOIN library.track_metadata md ON l.artist_id IS NULL
      AND md.user_track_ref_id=o.user_track_ref_id AND md.state='READY'
      AND md.document->'fields'->>'mb_recording_id' IS NOT NULL
      AND md.document->'fields'->>'mb_release_id' IS NOT NULL
    WHERE l.mbid=coalesce(:target,l.mbid) OR md.document IS NOT NULL
    """)
    .bindparams(
        bindparam("owner", type_=Uuid()),
        bindparam("now", type_=DateTime(timezone=True)),
        bindparam("target", type_=Text()),
    )
    .columns(user_track_ref_id=Uuid(), mbid=Text(), document=JSON())
    .execution_options(yield_per=256)
)


def _mbid(value: object) -> UUID | None:
    if isinstance(value, str):
        try:
            identity = UUID(value)
            if identity.int and str(identity) == value:
                return identity
        except ValueError:
            pass
    return None


def _members(rows: object) -> set[UUID]:
    if not isinstance(rows, list):
        return set()
    result: set[UUID] = set()
    for row in rows:
        if not isinstance(row, dict) or (identity := _mbid(row.get("mbid"))) is None:
            return set()
        result.add(identity)
    return result


def _metadata_credit(document: dict[str, Any]) -> set[UUID] | tuple[str, str]:
    """Use a coherent recording credit or request an exact cached release/recording pair."""
    fields = document.get("fields")
    if not isinstance(fields, dict):
        return set()
    recording = _mbid(fields.get("mb_recording_id"))
    release = _mbid(fields.get("mb_release_id"))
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


def _credits(
    session: Session, owner: UUID, now: datetime, artist: UUID | None
) -> dict[UUID, set[UUID]]:
    artists: dict[UUID, set[UUID]] = defaultdict(set)
    pending: dict[tuple[str, str], list[UUID]] = defaultdict(list)
    params = {"owner": owner, "now": now, "target": str(artist) if artist else None}
    for row in session.execute(_CREDITS, params):
        ref = row.user_track_ref_id
        if identity := _mbid(row.mbid):
            artists[ref].add(identity)
        elif isinstance(row.document, dict):
            credit = _metadata_credit(row.document)
            if isinstance(credit, tuple):
                pending[credit].append(ref)
            elif credit:
                artists[ref].update(credit)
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
                if credits[0] and all(c == credits[0] for c in credits):
                    for ref in pending.get((release, recording), []):
                        artists[ref].update(credits[0])
    return artists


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
            if identity := _mbid(value):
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
    if artist is not None and result:
        return tuple(result.values())
    tracks = _credits(session, owner, now, artist)
    if artist is not None:
        tracks = {ref: {artist} for ref, credits in tracks.items() if artist in credits}
    else:
        tracks = {ref: credits for ref, credits in tracks.items() if not credits <= result.keys()}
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

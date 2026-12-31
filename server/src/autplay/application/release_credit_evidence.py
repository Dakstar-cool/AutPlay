"""Read-only artist evidence for release checks on otherwise unlinked recordings."""

from collections import defaultdict
from hashlib import sha256
from itertools import batched
from typing import TypeGuard
from unicodedata import normalize
from uuid import UUID

from sqlalchemy import JSON, Uuid, bindparam, select, text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import CatalogBrowsePageRow
from autplay.application.release_track_credits import canonical_mbid

_PREFIX = "autplay:release-credits:apple:v1:"

# A missing link is different from an ambiguous link. Never reinterpret an
# existing MusicBrainz identity, a split credit or a disputed recording here.
_UNLINKED = (
    text("""
    SELECT u.user_track_ref_id, u.raw_artist, u.raw_title, u.raw_duration_ms,
           CASE WHEN n.artist_credit_id IS NULL THEN c.display_name
                ELSE n.credited_name END AS credited_name, md.document
    FROM library.user_track_ref u
    JOIN catalog.recording r ON r.recording_id=u.recording_id
    JOIN catalog.artist_credit c ON c.artist_credit_id=r.artist_credit_id
    LEFT JOIN catalog.artist_credit_name n ON n.artist_credit_id=c.artist_credit_id
    LEFT JOIN catalog.artist a ON a.artist_id=n.artist_id
    LEFT JOIN library.track_metadata md ON md.user_track_ref_id=u.user_track_ref_id
    WHERE u.user_id=:owner AND u.user_track_ref_id IN :refs AND u.deleted_at IS NULL
      AND u.resolution_status='RESOLVED' AND u.raw_duration_ms>0
      AND r.deleted_at IS NULL AND r.identity_status IN ('ACTIVE','PROVISIONAL')
      AND c.deleted_at IS NULL AND (n.artist_credit_id IS NULL OR
          (a.deleted_at IS NULL AND a.identity_status IN ('ACTIVE','PROVISIONAL')))
      AND (md.user_track_ref_id IS NULL OR md.state IN ('NOT_FOUND','QUEUED'))
      AND (SELECT count(*) FROM catalog.artist_credit_name m
           WHERE m.artist_credit_id=c.artist_credit_id)<=1
      AND NOT EXISTS (
          SELECT 1 FROM identity.external_reference x
          JOIN identity.source_provider p USING(provider_id)
          WHERE x.recording_id=r.recording_id AND x.deleted_at IS NULL
            AND p.deleted_at IS NULL AND p.provider_key='musicbrainz'
      )
      AND NOT EXISTS (
          SELECT 1 FROM identity.external_reference x
          JOIN identity.source_provider p USING(provider_id)
          WHERE x.artist_id=a.artist_id AND x.deleted_at IS NULL
            AND p.deleted_at IS NULL AND p.provider_key='musicbrainz'
      )
      AND NOT EXISTS (
          SELECT 1 FROM catalog.release_track t
          WHERE t.recording_id=r.recording_id AND t.deleted_at IS NULL
            AND t.artist_credit_id<>c.artist_credit_id
      )
    """)
    .bindparams(bindparam("owner", type_=Uuid()), bindparam("refs", type_=Uuid(), expanding=True))
    .columns(user_track_ref_id=Uuid(), document=JSON())
)


def _norm(value: object) -> str:
    if not isinstance(value, str):
        return ""
    return " ".join(normalize("NFC", value).casefold().split())


def _positive(value: object) -> TypeGuard[int]:
    return type(value) is int and value > 0


def _same_fields(fields: object, artist: str, title: str) -> bool:
    return (
        isinstance(fields, dict)
        and not any(key.startswith("mb_") for key in fields)
        and _norm(fields.get("artist", artist)) == artist
        and _norm(fields.get("title", title)) == title
    )


def _unlocked(proof: object) -> bool:
    return (
        isinstance(proof, dict)
        and not proof.get("locked")
        and proof.get("source") not in ("USER", "MUSICBRAINZ")
    )


def _compatible(document: object, artist: str, title: str) -> bool:
    if document is None:
        return True
    if not isinstance(document, dict) or "catalog_identity_v1" in document:
        return False
    if document.get("conflicts") or document.get("conflict"):
        return False
    if document.get("selection") is not None or document.get("musicbrainz_performance_v1"):
        return False
    if not _same_fields(document.get("fields", {}), artist, title):
        return False
    # A queued refresh can still contain the last published fields as well
    # as a pending source document. Neither may disagree with the raw tags.
    for key in ("acquisition_evidence", "pending_acquisition_evidence"):
        source = document.get(key, {})
        if not isinstance(source, dict) or not _same_fields(
            source.get("fields", {}), artist, title
        ):
            return False
    proofs = document.get("provenance", {})
    if not isinstance(proofs, dict) or not all(_unlocked(proof) for proof in proofs.values()):
        return False
    art = document.get("artwork_source")
    if art is not None and not _unlocked(art):
        return False
    group = document.get("album_group_v1")
    return group is None or (
        isinstance(group, dict)
        and group.get("provider") != "MUSICBRAINZ"
        and _unlocked(group.get("evidence"))
    )


type _Index = dict[str, list[tuple[int, UUID]]]
type _Tracks = dict[UUID, tuple[str, int]]


def _index(document: object, name: str) -> _Index:
    """Reject the entire bucket on bad data, which might conceal a namesake."""
    if not isinstance(document, dict) or type(document.get("version")) is not int:
        return {}
    artists = document.get("artists")
    if document["version"] != 1 or not isinstance(artists, list):
        return {}
    apple_ids: dict[int, UUID] = {}
    recordings: dict[int, tuple[str, int, UUID]] = {}
    index: _Index = defaultdict(list)
    for artist in artists:
        if not isinstance(artist, dict) or _norm(artist.get("name")) != name:
            return {}
        mbid = canonical_mbid(artist.get("mbid"))
        apple = artist.get("apple_id")
        tracks = artist.get("tracks")
        if not mbid or not _positive(apple) or not isinstance(tracks, list):
            return {}
        if apple_ids.setdefault(apple, mbid) != mbid:
            return {}
        for track in tracks:
            if not isinstance(track, dict):
                return {}
            title = _norm(track.get("title"))
            ms, identity = track.get("ms"), track.get("id")
            if not title or not _positive(ms) or not _positive(identity):
                return {}
            if recordings.setdefault(identity, (title, ms, mbid)) != (title, ms, mbid):
                return {}
            index[title].append((ms, mbid))
    return index


def _matches(tracks: _Tracks, index: _Index) -> dict[UUID, set[UUID]]:
    # Each title must support the same artist on its own. Never transfer an
    # identity to the rest of the library just because the name agrees.
    by_artist: dict[UUID, dict[UUID, str]] = defaultdict(dict)
    for ref, (title, duration) in tracks.items():
        ids = {mbid for ms, mbid in index.get(title, ()) if abs(ms - duration) <= 1000}
        if len(ids) == 1:
            by_artist[ids.pop()][ref] = title
    winners = [mbid for mbid, refs in by_artist.items() if len(set(refs.values())) >= 2]
    if len(winners) != 1:
        return {}
    (artist,) = winners
    return {ref: {artist} for ref in by_artist[artist]}


def catalog_artist_evidence(
    session: Session, owner: UUID, refs: set[UUID]
) -> dict[UUID, set[UUID]]:
    """Match only the supplied eligible signals, without persisting an artist assignment."""
    grouped: dict[str, _Tracks] = defaultdict(dict)
    result: dict[UUID, set[UUID]] = {}
    with session.no_autoflush:
        for batch in batched(refs, 512, strict=False):
            for row in session.execute(_UNLINKED, {"owner": owner, "refs": batch}):
                name, title = _norm(row.raw_artist), _norm(row.raw_title)
                if not name or not title or not _positive(row.raw_duration_ms):
                    continue
                if _norm(row.credited_name) == name and _compatible(row.document, name, title):
                    grouped[name][row.user_track_ref_id] = (title, row.raw_duration_ms)
        keys = {
            _PREFIX + sha256(name.encode("utf-8")).hexdigest(): name
            for name, tracks in grouped.items()
            if len({title for title, _ in tracks.values()}) >= 2
        }
        page = CatalogBrowsePageRow
        for pages in batched(keys, 128, strict=False):
            for key, document in session.execute(
                select(page.page_key, page.document).where(page.page_key.in_(pages))
            ):
                name = keys[key]
                result.update(_matches(grouped[name], _index(document, name)))
    return result

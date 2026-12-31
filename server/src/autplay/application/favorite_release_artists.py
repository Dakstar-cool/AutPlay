"""Read the account's artist hearts and exclusions without subscribing to artists."""

from datetime import UTC, datetime, timedelta
from itertools import batched
from uuid import UUID

from sqlalchemy import Text, Uuid, bindparam, select, text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import PortableAccountRecordRow
from autplay.application.release_track_credits import canonical_mbid

_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
_MS = timedelta(milliseconds=1)

# A bare artist key belongs to a catalogue, not to MusicBrainz. Require both a
# live credit visible to this owner and exactly one current MusicBrainz identity.
_CATALOGUE = (
    text("""
    WITH owned AS (
        SELECT DISTINCT r.recording_id, r.artist_credit_id
        FROM library.user_track_ref u JOIN catalog.recording r USING(recording_id)
        WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
          AND r.deleted_at IS NULL AND r.identity_status IN ('ACTIVE','PROVISIONAL')
    ), editions AS (
        SELECT t.artist_credit_id AS track_credit, a.artist_credit_id AS album_credit
        FROM owned o JOIN catalog.release_track t USING(recording_id)
        JOIN catalog.medium m USING(medium_id) JOIN catalog.release a USING(release_id)
        WHERE t.deleted_at IS NULL AND m.deleted_at IS NULL AND a.deleted_at IS NULL
    ), credits AS (
        SELECT artist_credit_id FROM owned
        UNION ALL SELECT track_credit FROM editions
        UNION ALL SELECT album_credit FROM editions
    )
    SELECT a.artist_id, min(x.external_id) AS mbid
    FROM catalog.artist a JOIN identity.external_reference x USING(artist_id)
    JOIN identity.source_provider p USING(provider_id)
    WHERE a.artist_id IN :artists AND a.deleted_at IS NULL
      AND a.identity_status IN ('ACTIVE','PROVISIONAL')
      AND x.external_entity_type='ARTIST' AND x.market_scope='GLOBAL' AND x.deleted_at IS NULL
      AND p.provider_key='musicbrainz' AND p.deleted_at IS NULL
      AND EXISTS (
          SELECT 1 FROM catalog.artist_credit_name n
          JOIN catalog.artist_credit c USING(artist_credit_id)
          WHERE n.artist_id=a.artist_id AND c.deleted_at IS NULL
            AND c.artist_credit_id IN (SELECT artist_credit_id FROM credits)
      )
    GROUP BY a.artist_id HAVING count(DISTINCT x.external_id)=1
    """)
    .bindparams(
        bindparam("owner", type_=Uuid()), bindparam("artists", type_=Uuid(), expanding=True)
    )
    .columns(artist_id=Uuid(), mbid=Text())
)


def favorite_release_artists(
    session: Session, owner: UUID, now: datetime
) -> tuple[dict[UUID, datetime], set[UUID]]:
    """Return current likes and the independent veto set used for implicit audiences."""
    if now.utcoffset() is None:
        raise ValueError("release audience requires a timezone")
    through = (now.astimezone(UTC) - _EPOCH) // _MS
    record = PortableAccountRecordRow
    rows = session.execute(
        select(record.kind, record.document).where(
            record.user_id == owner, record.kind.in_(("ARTIST_PREFERENCE", "ARTIST_EXCLUSION"))
        )
    )
    # Each key is merged on upload. Different keys can resolve to the same MBID.
    # Compare their clocks before filtering out unlikes. A tie must not revive a like.
    states: dict[UUID, tuple[int, bool]] = {}
    catalogue: dict[UUID, tuple[int, bool]] = {}
    excluded: set[UUID] = set()
    for kind, doc in rows:
        if not isinstance(doc, dict):
            continue
        if kind == "ARTIST_EXCLUSION":
            key = doc.get("artist_id")
            if (
                isinstance(key, str)
                and key.startswith("mb:")
                and doc.get("excluded") is True
                and (mbid := canonical_mbid(key[3:]))
            ):
                excluded.add(mbid)
            continue
        key, changed, liked = doc.get("artist_key"), doc.get("updated_at_ms"), doc.get("liked")
        if not isinstance(key, str) or type(changed) is not int or type(liked) is not bool:
            continue
        # A name or the UUID suffix of a profile/artist alias is not identity evidence.
        identity = canonical_mbid(key.removeprefix("mb:"))
        if identity is None or not 0 <= changed <= through:
            continue
        target = states if key.startswith("mb:") else catalogue
        target[identity] = max(target.get(identity, (-1, False)), (changed, not liked))
    for batch in batched(catalogue, 512, strict=False):
        for artist, value in session.execute(_CATALOGUE, {"owner": owner, "artists": batch}):
            if mbid := canonical_mbid(value):
                states[mbid] = max(states.get(mbid, (-1, False)), catalogue[artist])
    return {
        mbid: _EPOCH + changed * _MS
        for mbid, (changed, removed) in states.items()
        if not removed and mbid not in excluded
    }, excluded

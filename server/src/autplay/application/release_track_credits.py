"""Recover a recording's missing credits from confirmed MusicBrainz edition tracks."""

from collections import defaultdict
from itertools import batched
from uuid import UUID

from sqlalchemy import Text, Uuid, bindparam, text
from sqlalchemy.orm import Session

# Resolve only positions for the requested recordings. The album artist does not
# participate. A missing, malformed or ambiguous member invalidates that credit.
_POSITIONS = (
    text("""
    WITH positions AS (
        SELECT DISTINCT t.recording_id, m.release_id, t.artist_credit_id
        FROM catalog.release_track t JOIN catalog.medium m USING(medium_id)
        JOIN catalog.release r USING(release_id)
        WHERE t.recording_id IN :recordings AND t.deleted_at IS NULL
          AND m.deleted_at IS NULL AND r.deleted_at IS NULL
    ), providers AS (
        SELECT provider_id FROM identity.source_provider
        WHERE provider_key='musicbrainz' AND deleted_at IS NULL
    ), recordings AS (
        SELECT x.recording_id,
               CASE WHEN count(DISTINCT x.external_id)=1 THEN min(x.external_id) END AS mbid
        FROM identity.external_reference x JOIN providers USING(provider_id)
        WHERE x.external_entity_type='RECORDING' AND x.market_scope='GLOBAL'
          AND x.deleted_at IS NULL AND x.recording_id IN (SELECT recording_id FROM positions)
        GROUP BY x.recording_id
    ), releases AS (
        SELECT x.release_id,
               CASE WHEN count(DISTINCT x.external_id)=1 THEN min(x.external_id) END AS mbid
        FROM identity.external_reference x JOIN providers USING(provider_id)
        WHERE x.external_entity_type='RELEASE' AND x.market_scope='GLOBAL' AND x.deleted_at IS NULL
          AND x.release_id IN (SELECT release_id FROM positions)
        GROUP BY x.release_id
    ), members AS (
        SELECT c.artist_credit_id, n.artist_id,
               CASE WHEN count(DISTINCT x.external_id)=1 THEN min(x.external_id) END AS mbid
        FROM catalog.artist_credit c JOIN catalog.artist_credit_name n USING(artist_credit_id)
        LEFT JOIN catalog.artist a ON a.artist_id=n.artist_id AND a.deleted_at IS NULL
          AND a.identity_status IN ('ACTIVE','PROVISIONAL')
        LEFT JOIN identity.external_reference x ON x.artist_id=a.artist_id
          AND x.external_entity_type='ARTIST' AND x.market_scope='GLOBAL' AND x.deleted_at IS NULL
          AND x.provider_id IN (SELECT provider_id FROM providers)
        WHERE c.deleted_at IS NULL
          AND c.artist_credit_id IN (SELECT artist_credit_id FROM positions)
        GROUP BY c.artist_credit_id, n.artist_id
    )
    SELECT t.recording_id, r.mbid AS recording, e.mbid AS edition,
           t.artist_credit_id, a.mbid AS artist
    FROM positions t JOIN recordings r USING(recording_id) JOIN releases e USING(release_id)
    LEFT JOIN members a USING(artist_credit_id)
    """)
    .bindparams(bindparam("recordings", type_=Uuid(), expanding=True))
    .columns(
        recording_id=Uuid(),
        recording=Text(),
        edition=Text(),
        artist_credit_id=Uuid(),
        artist=Text(),
    )
)


def canonical_mbid(value: object) -> UUID | None:
    if isinstance(value, str):
        try:
            identity = UUID(value)
            if identity.int and str(identity) == value:
                return identity
        except ValueError:
            pass
    return None


def edition_credits(
    session: Session, recordings: dict[UUID, dict[UUID, tuple[str, str] | None]]
) -> dict[UUID, set[UUID]]:
    """A known edition pins the choice. Otherwise every confirmed position must agree."""
    result: dict[UUID, set[UUID]] = {}
    for batch in batched(recordings, 512, strict=False):
        credits: dict[UUID, dict[tuple[str, UUID], set[UUID | None]]] = defaultdict(
            lambda: defaultdict(set)
        )
        identities: dict[UUID, str] = {}
        invalid: set[UUID] = set()
        for row in session.execute(_POSITIONS, {"recordings": batch}):
            key = row.recording_id
            if not canonical_mbid(row.recording) or not canonical_mbid(row.edition):
                invalid.add(key)
                continue
            identities[key] = row.recording
            credits[key][row.edition, row.artist_credit_id].add(canonical_mbid(row.artist))
        for key in batch:
            if key not in identities and key not in invalid:
                continue
            for ref, pair in recordings[key].items():
                if key in invalid or (pair and pair[1] != identities[key]):
                    result[ref] = set()
                    continue
                matches = [
                    group
                    for (edition, _), group in credits[key].items()
                    if not pair or edition == pair[0]
                ]
                if not matches:
                    continue
                first = matches[0]
                if None in first or any(members != first for members in matches):
                    result[ref] = set()
                else:
                    result[ref] = {mbid for mbid in first if mbid is not None}
    return result

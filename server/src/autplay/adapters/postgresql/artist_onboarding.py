"""Owner-scoped catalog discovery and first-Wave artist evidence."""

from collections.abc import Sequence
from typing import TypedDict
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.engine import RowMapping
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.listening_context import (
    EXPLICIT_TASTE,
    GENERAL_LISTEN,
    ORGANIC_LISTEN,
)
from autplay.adapters.postgresql.shared_catalog import (
    OWNER_AUDIO,
    PUBLISHED_AUDIO,
    ensure_catalog_refs,
)
from autplay.adapters.postgresql.stage_credits import CATALOG_MEMBERS
from autplay.application.release_track_credits import canonical_mbid
from autplay.application.sync import _acquire_sync_owner_publish_lock

# Read only confirmed favorites from sources enabled for taste. Playlist rows,
# session previews and Spotify metadata must never enter the taste profile.
_ELIGIBLE_IMPORT = """(c.provider='yandex' OR
    (c.provider='soundcloud' AND c.snapshot->>'catalog_selection'='true'))"""
_FAVORITES = f"""
    SELECT DISTINCT ref.user_track_ref_id, ref.raw_artist, ref.raw_title,
           coalesce(ref.recording_id, link.source_recording_id) AS recording_id
    FROM importing.collection_import c JOIN importing.import_entry e USING(import_job_id)
    JOIN library.user_track_ref ref ON ref.user_track_ref_id=e.user_track_ref_id
    JOIN library.user_track_preference pref ON pref.user_track_ref_id=ref.user_track_ref_id
    JOIN library.library_entry le ON le.user_track_ref_id=ref.user_track_ref_id
    LEFT JOIN playlist.imported_track_reference link ON link.user_track_ref_id=ref.user_track_ref_id
    WHERE c.owner=:owner AND {_ELIGIBLE_IMPORT} AND c.action='FAVORITES' AND c.state='SAVED'
      AND ref.user_id=:owner AND ref.deleted_at IS NULL AND pref.preference='LIKED'
      AND le.user_id=:owner AND le.removed_at IS NULL
      AND (NOT pref.excluded_from_taste OR (pref.row_version=1 AND EXISTS (
        SELECT FROM sync.sync_event ev WHERE ev.user_id=c.owner
          AND ev.aggregate_id=ref.user_track_ref_id
          AND ev.aggregate_type='USER_TRACK_PREFERENCE'
          AND ev.event_type='EXTERNAL_COLLECTION_PROJECTED'
          AND ev.server_row_version=1)))
"""

_CATALOG = f"""
WITH favorites AS ({_FAVORITES}),
published_variants AS (
    SELECT recording_id,audio_variant_id FROM ({PUBLISHED_AUDIO}) published
),
visible AS (
    SELECT recording_id FROM published_variants
    UNION SELECT recording_id FROM favorites WHERE recording_id IS NOT NULL
    UNION SELECT ref.recording_id FROM library.library_entry le
    JOIN library.user_track_ref ref USING(user_track_ref_id)
    WHERE le.user_id=:owner AND ref.user_id=:owner AND le.removed_at IS NULL
      AND ref.deleted_at IS NULL AND ref.recording_id IS NOT NULL
      AND NOT EXISTS (SELECT FROM importing.import_entry e
          JOIN importing.collection_import c USING(import_job_id)
          WHERE c.owner=:owner AND e.user_track_ref_id=ref.user_track_ref_id
            AND NOT {_ELIGIBLE_IMPORT})
), credits AS (
    SELECT r.recording_id, r.artist_credit_id,
        coalesce(a.artist_id,c.artist_credit_id) AS artist_id,
           coalesce(a.name,c.display_name) AS name, r.title
    FROM visible JOIN catalog.recording r USING(recording_id)
    JOIN catalog.artist_credit c USING(artist_credit_id)
    LEFT JOIN catalog.artist_credit_name n USING(artist_credit_id)
    LEFT JOIN catalog.artist a ON a.artist_id=n.artist_id
    WHERE r.deleted_at IS NULL AND c.deleted_at IS NULL
      AND (n.artist_id IS NULL OR (a.deleted_at IS NULL
          AND a.identity_status IN ('ACTIVE','PROVISIONAL')))
), names AS (
    SELECT lower(trim(name)) AS name, (array_agg(DISTINCT artist_id))[1] AS artist_id
    FROM credits GROUP BY lower(trim(name)) HAVING count(DISTINCT artist_id)=1
), unresolved AS (
    SELECT md5(CAST(:owner AS text)||'/favorite-artist/'||lower(trim(f.raw_artist)))::uuid
        AS artist_id,
           f.raw_artist AS name, f.raw_title AS title, f.user_track_ref_id
    FROM favorites f WHERE f.recording_id IS NULL AND trim(f.raw_artist)<>''
    AND NOT EXISTS (SELECT FROM credits c WHERE lower(trim(c.name))=lower(trim(f.raw_artist)))
), artists AS (
    SELECT artist_id,name,title,recording_id FROM credits UNION ALL
    SELECT artist_id,name,title,NULL::uuid FROM unresolved
), imported AS (
    SELECT c.artist_id, f.user_track_ref_id, f.raw_title FROM favorites f
    JOIN credits c ON c.recording_id=f.recording_id
    UNION SELECT n.artist_id, f.user_track_ref_id, f.raw_title FROM favorites f
    JOIN names n ON n.name=lower(trim(f.raw_artist)) WHERE f.recording_id IS NULL
    UNION SELECT artist_id,user_track_ref_id,title FROM unresolved
), affinity AS (
    SELECT artist_id, count(DISTINCT user_track_ref_id) AS hits, min(raw_title) AS example
    FROM imported GROUP BY artist_id
), seeds AS (
    SELECT artist_id, 4 AS weight FROM affinity
    UNION ALL SELECT unnest(onboarding_artists), 5 FROM account.user_account WHERE user_id=:owner
), weighted AS (
    SELECT artist_id, max(weight) AS weight FROM (
        SELECT * FROM seeds
        UNION ALL SELECT n.artist_id,5 FROM names n JOIN seeds s ON s.weight=5
          AND s.artist_id=md5(CAST(:owner AS text)||'/favorite-artist/'||n.name)::uuid
    ) mapped GROUP BY artist_id
)
"""

# For both discovery and the first Wave, another account's manual genres are private.
# The caller supplies the visible recording IDs in genre_tracks.
_RECORDING_GENRES = """
, eligible_metadata AS MATERIALIZED (
    SELECT selected.recording_id,m.document#>'{fields,genres}' AS genres
    FROM genre_tracks selected
    JOIN library.user_track_ref u
      ON u.recording_id=selected.recording_id AND u.deleted_at IS NULL
    JOIN library.track_metadata m USING(user_track_ref_id)
    LEFT JOIN published_variants pub ON pub.recording_id=selected.recording_id
    LEFT JOIN vault.audio_variant v ON v.audio_variant_id=pub.audio_variant_id
    LEFT JOIN vault.vault_object o ON o.vault_object_id=v.vault_object_id
    WHERE u.user_id=:owner OR (
        (m.document#>>'{provenance,genres,source}'='EMBEDDED' AND
         m.document#>>'{provenance,genres,source_id}'='sha256:'||encode(o.sha256,'hex'))
        OR (m.document#>>'{provenance,genres,source}'='MUSICBRAINZ' AND EXISTS (
            SELECT FROM vault.acquisition_record ac
            WHERE ac.audio_variant_id=pub.audio_variant_id
              AND ac.authorized_by_user_id=u.user_id)))
), recording_labels AS (
    SELECT DISTINCT recording_id,lower(trim(label)) AS genre
    FROM eligible_metadata
    CROSS JOIN LATERAL jsonb_array_elements_text(CASE
        WHEN jsonb_typeof(genres)='array' THEN genres ELSE '[]'::jsonb END) label
    WHERE length(trim(label)) BETWEEN 1 AND 100
)
"""

# Collaborations, shared releases and independently generated recording tags.
_RELATED = (
    """
, genre_tracks AS (SELECT DISTINCT recording_id FROM credits)
"""
    + _RECORDING_GENRES
    + f"""
, anchor AS (SELECT DISTINCT recording_id FROM credits WHERE artist_id=:parent),
rel AS (SELECT DISTINCT m.release_id FROM catalog.release_track t
    JOIN catalog.medium m USING(medium_id)
    JOIN catalog.release r USING(release_id) JOIN anchor USING(recording_id)
    WHERE t.deleted_at IS NULL AND m.deleted_at IS NULL AND r.deleted_at IS NULL),
tag_variants AS (
    SELECT recording_id,audio_variant_id FROM published_variants
    UNION ALL SELECT recording_id,audio_variant_id FROM ({OWNER_AUDIO}) owned WHERE user_id=:owner
),
labels AS (
    SELECT recording_id,genre AS name FROM recording_labels
    UNION SELECT s.recording_id,lower(trim(tag->>'key')) FROM ml.recording_tag_set s
    JOIN tag_variants USING(recording_id,audio_variant_id)
    JOIN ml.embedding_model model USING(embedding_model_id)
    CROSS JOIN LATERAL jsonb_array_elements(CASE
        WHEN jsonb_typeof(s.tag_document)='array' THEN s.tag_document ELSE '[]'::jsonb END) tag
    WHERE model.status='ACTIVE' AND s.retired_at IS NULL AND s.output_schema_version=1
      AND jsonb_typeof(tag->'score')='number' AND tag->'score'>='0.5'::jsonb
      AND jsonb_typeof(tag->'key')='string'
      AND length(trim(tag->>'key')) BETWEEN 1 AND 100
    UNION SELECT link.source_recording_id,lower(trim(genre))
    FROM library.user_track_ref ref JOIN library.track_metadata m USING(user_track_ref_id)
    JOIN playlist.imported_track_reference link USING(user_track_ref_id)
    CROSS JOIN LATERAL jsonb_array_elements_text(CASE
        WHEN jsonb_typeof(m.document->'fields'->'genres')='array'
            THEN m.document->'fields'->'genres'
        ELSE '[]'::jsonb END) genre
    WHERE ref.user_id=:owner AND ref.deleted_at IS NULL AND ref.recording_id IS NULL
      AND length(trim(genre)) BETWEEN 1 AND 100
), tags AS (SELECT DISTINCT name FROM labels JOIN anchor USING(recording_id)),
related AS (
    SELECT c.artist_id, 4 AS strength FROM credits c JOIN anchor USING(recording_id)
    UNION ALL SELECT c.artist_id, 2 FROM credits c JOIN catalog.release_track t USING(recording_id)
        JOIN catalog.medium m USING(medium_id) JOIN rel USING(release_id)
        WHERE t.deleted_at IS NULL AND m.deleted_at IS NULL
    UNION ALL SELECT c.artist_id, 1 FROM credits c JOIN labels USING(recording_id) JOIN tags
        ON tags.name=labels.name
)
"""
)


_MINIMUM_ARTISTS = 10


def _artist_cards(session: Session, rows: Sequence[RowMapping]) -> list[dict[str, str]]:
    # A card ID may be a credit or a synthetic favorite ID. Never send it to MusicBrainz.
    if not rows:
        return []
    identities = {
        artist: str(mbid)
        for artist, value in session.execute(
            text("""
                SELECT a.artist_id,min(x.external_id)
                FROM catalog.artist a JOIN identity.external_reference x USING(artist_id)
                JOIN identity.source_provider p USING(provider_id)
                WHERE a.artist_id=ANY(:ids) AND a.deleted_at IS NULL
                  AND a.identity_status IN ('ACTIVE','PROVISIONAL')
                  AND x.external_entity_type='ARTIST' AND x.market_scope='GLOBAL'
                  AND x.deleted_at IS NULL AND p.provider_key='musicbrainz' AND p.deleted_at IS NULL
                GROUP BY a.artist_id HAVING count(DISTINCT x.external_id)=1
            """),
            {"ids": [row["id"] for row in rows]},
        )
        if (mbid := canonical_mbid(value))
    }
    return [
        {
            "id": str(row["id"]),
            "name": row["name"],
            "track": row["track"],
            **({"artist_mbid": identities[row["id"]]} if row["id"] in identities else {}),
        }
        for row in rows
    ]


class ArtistOnboardingStatus(TypedDict):
    pending: bool
    required_count: int
    imported_artist_ids: list[str]


def _artist_requirements(session: Session, owner: UUID) -> tuple[int, list[UUID]]:
    row = session.execute(
        text(
            _CATALOG
            + """
            SELECT (SELECT count(*) FROM (
                SELECT DISTINCT artist_id FROM artists LIMIT :minimum
            ) available) AS required_count,
            ARRAY(
                SELECT DISTINCT i.artist_id FROM imported i
                WHERE EXISTS (SELECT FROM credits c WHERE c.artist_id=i.artist_id)
                ORDER BY i.artist_id LIMIT :minimum
            ) AS imported_ids
            """
        ),
        {"owner": owner, "minimum": _MINIMUM_ARTISTS},
    ).one()
    return row.required_count, row.imported_ids


class ArtistOnboarding:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    def status(self, owner: UUID) -> ArtistOnboardingStatus:
        with self.sessions() as session:
            pending = bool(
                session.scalar(
                    text(
                        "SELECT onboarding_artists IS NULL FROM account.user_account "
                        "WHERE user_id=:owner"
                    ),
                    {"owner": owner},
                )
            )
            required, imported_ids = _artist_requirements(session, owner) if pending else (0, [])
            return {
                "pending": pending,
                "required_count": required,
                "imported_artist_ids": [str(artist_id) for artist_id in imported_ids],
            }

    def browse(
        self, owner: UUID, parent: UUID | None, query: str, seen: list[UUID]
    ) -> list[dict[str, str]]:
        related = parent is not None
        sql = (
            _CATALOG
            + (_RELATED if related else "")
            + """
        SELECT c.artist_id AS id, min(c.name) AS name,
            coalesce(min(f.example),min(c.title)) AS track
        FROM artists c LEFT JOIN affinity f USING(artist_id)
        """
            + (
                "JOIN (SELECT artist_id,sum(strength) AS score FROM related "
                "GROUP BY artist_id) sim USING(artist_id)"
                if related
                else ""
            )
            + """
        WHERE c.artist_id <> ALL(CAST(:seen AS uuid[])) AND strpos(lower(c.name),lower(:query))>0
        GROUP BY c.artist_id ORDER BY """
            + ("max(sim.score) DESC," if related else "")
            + """
        max(f.hits) DESC NULLS LAST, count(DISTINCT c.recording_id) DESC, c.artist_id LIMIT :limit
        """
        )
        with self.sessions() as session:
            rows = session.execute(
                text(sql),
                {
                    "owner": owner,
                    "parent": parent,
                    "query": query,
                    "seen": [*seen, *([parent] if parent else [])],
                    "limit": 3 if related else 18,
                },
            )
            return _artist_cards(session, rows.mappings().all())

    def wheel_profile(self, owner: UUID) -> dict[str, dict[str, float]]:
        """One starting vote per chosen artist and confirmed favorite, split over known genres."""
        sql = (
            _CATALOG
            + """
        , favorite_labels AS (
            SELECT DISTINCT f.user_track_ref_id AS ref, lower(trim(label)) AS genre
            FROM favorites f JOIN library.track_metadata m USING(user_track_ref_id)
            CROSS JOIN LATERAL jsonb_array_elements_text(CASE
                WHEN jsonb_typeof(m.document#>'{fields,genres}')='array'
                THEN m.document#>'{fields,genres}' ELSE '[]'::jsonb END) label
            WHERE length(trim(label)) BETWEEN 1 AND 100
            UNION
            SELECT DISTINCT f.user_track_ref_id, lower(trim(e.raw_payload->>'genre'))
            FROM favorites f JOIN importing.import_entry e USING(user_track_ref_id)
            JOIN importing.collection_import c USING(import_job_id)
            LEFT JOIN library.track_metadata m USING(user_track_ref_id)
            WHERE c.owner=:owner AND c.provider='yandex'
              AND c.action='FAVORITES' AND c.state='SAVED'
              AND jsonb_typeof(e.raw_payload->'genre')='string'
              AND length(trim(e.raw_payload->>'genre')) BETWEEN 1 AND 100
              AND m.document#>'{fields,genres}' IS NULL
              AND m.document#>'{provenance,genres}' IS NULL
        ), untagged_favorites AS (
            SELECT artist_id,1.0/count(*) OVER (PARTITION BY user_track_ref_id) AS share
            FROM imported i WHERE NOT EXISTS (SELECT FROM favorite_labels fl
                                               WHERE fl.ref=i.user_track_ref_id)
        ), vote_totals AS (
            SELECT w.artist_id,CASE WHEN w.weight=5 THEN 1 ELSE 0 END
                + coalesce(f.shares,0) AS votes
            FROM weighted w
            LEFT JOIN (SELECT artist_id,sum(share) AS shares FROM untagged_favorites
                       GROUP BY artist_id) f USING(artist_id)
        ), artist_votes AS (
            SELECT artist_id,min(name) AS name,votes
            FROM vote_totals JOIN artists USING(artist_id)
            WHERE votes>0 GROUP BY artist_id,votes
        ), voted_tracks AS (
            SELECT DISTINCT artist_id,recording_id
            FROM artist_votes JOIN credits USING(artist_id)
        ), genre_tracks AS (SELECT DISTINCT recording_id FROM voted_tracks)
        """
            + _RECORDING_GENRES
            + """
        , artist_labels AS (
            SELECT artist_id,recording_id,genre FROM voted_tracks
            JOIN recording_labels USING(recording_id)
        ), track_shares AS (
            SELECT artist_id,genre,1.0/count(*) OVER (PARTITION BY artist_id,recording_id) AS share
            FROM artist_labels
        ), artist_shares AS (
            SELECT artist_id,genre,sum(share) AS share FROM track_shares GROUP BY artist_id,genre
        ), signals AS (
            SELECT 'genres' AS kind, genre AS label,
                1.0/count(*) OVER (PARTITION BY ref) AS weight FROM favorite_labels
            UNION ALL
            SELECT 'genres',genre,votes*share/sum(share) OVER (PARTITION BY s.artist_id)
            FROM artist_shares s JOIN artist_votes USING(artist_id)
            UNION ALL
            SELECT 'artists',lower(trim(name)),votes FROM artist_votes a WHERE votes>0
                AND NOT EXISTS (SELECT FROM artist_labels l WHERE l.artist_id=a.artist_id)
        ), totals AS (
            SELECT kind,label,sum(weight) AS weight FROM signals GROUP BY kind,label
        ) SELECT kind,label,weight FROM (
            SELECT *,row_number() OVER (PARTITION BY kind ORDER BY weight DESC,label) AS pos
            FROM totals
        ) ranked WHERE pos<=200 ORDER BY kind,pos
        """
        )
        result: dict[str, dict[str, float]] = {"genres": {}, "artists": {}}
        with self.sessions() as session:
            if not _has_starter_evidence(session, owner):
                return result
            for kind, label, weight in session.execute(text(sql), {"owner": owner}):
                result[kind][label] = float(weight)
        return result

    def saved_artists(self, owner: UUID) -> list[dict[str, str]]:
        with self.sessions() as session:
            rows = session.execute(
                text(
                    _CATALOG
                    + """
                    SELECT c.artist_id AS id, min(c.name) AS name,
                           coalesce(min(f.example), min(c.title)) AS track
                    FROM account.user_account a
                    CROSS JOIN LATERAL unnest(a.onboarding_artists)
                        WITH ORDINALITY AS choice(artist_id, position)
                    JOIN artists c ON c.artist_id=choice.artist_id
                    LEFT JOIN affinity f ON f.artist_id=c.artist_id
                    WHERE a.user_id=:owner
                    GROUP BY c.artist_id, choice.position ORDER BY choice.position
                    """
                ),
                {"owner": owner},
            )
            return _artist_cards(session, rows.mappings().all())

    def finish(
        self,
        owner: UUID,
        artists: list[UUID],
        *,
        require_minimum: bool = False,
        replace_existing: bool = False,
    ) -> None:
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, owner)
            current = session.scalar(
                text(
                    "SELECT onboarding_artists FROM account.user_account "
                    "WHERE user_id=:owner FOR UPDATE"
                ),
                {"owner": owner},
            )
            if current is not None and not replace_existing:
                return  # Two devices may finish the same welcome flow.
            if artists:
                visible = set(
                    session.scalars(
                        text(
                            _CATALOG
                            + "SELECT DISTINCT artist_id FROM artists WHERE artist_id=ANY(:ids)"
                        ),
                        {"owner": owner, "ids": artists},
                    )
                )
                if visible != set(artists):
                    raise ValueError("artist_unavailable")
            if require_minimum:
                required, imported_ids = _artist_requirements(session, owner)
                if len(set(artists).union(imported_ids)) < required:
                    raise ValueError("more_artists_required")
            session.execute(
                text(
                    "UPDATE account.user_account SET onboarding_artists=CAST(:ids AS uuid[]) "
                    "WHERE user_id=:owner"
                ),
                {"ids": artists, "owner": owner},
            )
            picks = (
                session.execute(
                    text(
                        _CATALOG
                        + f"""
                , matches AS (
                    SELECT c.recording_id,w.artist_id,w.weight, row_number() OVER
                      (PARTITION BY w.artist_id ORDER BY c.recording_id) AS pos
                    FROM credits c JOIN weighted w USING(artist_id)
                    JOIN ({PUBLISHED_AUDIO}) published USING(recording_id)
                    JOIN catalog.recording r USING(recording_id)
                    WHERE r.identity_status='ACTIVE'
                ), sample AS (
                    SELECT recording_id,min(pos) AS pos,max(weight) AS weight FROM matches
                    WHERE pos<=6 GROUP BY recording_id
                        ORDER BY min(pos),max(weight) DESC,recording_id LIMIT 144
                )
                SELECT pub.*,r.title,ac.display_name AS artist,v.duration_ms,
                    {CATALOG_MEMBERS} AS members
                FROM sample JOIN ({PUBLISHED_AUDIO}) pub USING(recording_id)
                JOIN catalog.recording r USING(recording_id)
                    JOIN catalog.artist_credit ac USING(artist_credit_id)
                JOIN vault.audio_variant v USING(audio_variant_id)
                """
                    ),
                    {"owner": owner},
                )
                .mappings()
                .all()
            )
            if picks:
                ensure_catalog_refs(session, owner, picks)


def _has_starter_evidence(session: Session, owner: UUID) -> bool:
    return bool(
        session.scalar(
            text(f"""SELECT EXISTS(SELECT FROM account.user_account WHERE user_id=:owner
        AND cardinality(onboarding_artists)>0) OR EXISTS(SELECT FROM importing.collection_import c
        WHERE c.owner=:owner AND c.action='FAVORITES' AND c.state='SAVED'
            AND {_ELIGIBLE_IMPORT})"""),
            {"owner": owner},
        )
    )


def starter_evidence(
    session: Session, owner: UUID, *, explicit_only: bool = False
) -> tuple[dict[str, int], Sequence[RowMapping]]:
    if not _has_starter_evidence(session, owner):
        return {}, ()
    weights = dict(
        session.execute(
            text(
                _CATALOG
                + """
        SELECT artist_credit_id::text,max(weight) FROM credits JOIN weighted USING(artist_id)
        GROUP BY artist_credit_id"""
            ),
            {"owner": owner},
        )
        .tuples()
        .all()
    )
    if not weights:
        return {}, ()
    # Only exact, currently published variants with an existing handle for this owner.
    # V7 already rotates the owner's library with its real preferences. Don't
    # reintroduce a song outside that rotation as a neutral publication.
    outside_library = """NOT EXISTS (
        SELECT FROM library.library_entry entry
        JOIN library.user_track_ref ref USING(user_track_ref_id)
        WHERE entry.user_id=:owner AND entry.removed_at IS NULL
          AND ref.user_id=:owner AND ref.deleted_at IS NULL AND ref.recording_id=r.recording_id
    )"""
    organic = ORGANIC_LISTEN if explicit_only else "event_origin<>'RECOMMENDED'"
    recommended = (
        "event_origin IN ('RECOMMENDED','WAVE')" if explicit_only else "event_origin='RECOMMENDED'"
    )
    public = (
        session.execute(
            text(f"""
        SELECT DISTINCT ON (r.recording_id) r.recording_id,u.user_track_ref_id,
            r.artist_credit_id::text AS artist_key,
            NULL AS release_key, ARRAY[r.recording_kind,r.normalized_title] AS metadata_tokens,
            'VAULT' AS availability,true AS authorized,r.identity_status,
                'NEUTRAL' AS preference,false AS excluded,
            h.play_count,h.organic_play_count,h.recommended_play_count,h.last_played_at_ms,
            floor(extract(epoch FROM u.created_at)*1000)::bigint AS added_at_ms,
                NULL AS release_date_ordinal
        FROM ({PUBLISHED_AUDIO}) p JOIN catalog.recording r USING(recording_id)
        JOIN library.user_track_ref_external_reference x
            ON x.external_reference_id=p.external_reference_id
        JOIN library.user_track_ref u USING(user_track_ref_id)
        LEFT JOIN LATERAL (
            SELECT count(*) AS play_count,
                count(*) FILTER (WHERE {organic}) AS organic_play_count,
                count(*) FILTER (WHERE {recommended}) AS recommended_play_count,
                floor(extract(epoch FROM max(started_at))*1000)::bigint AS last_played_at_ms
            FROM library.listening_event e WHERE user_id=:owner
              AND recording_id=r.recording_id AND NOT excluded_from_taste
              AND {GENERAL_LISTEN if explicit_only else "true"}
        ) h ON true
        WHERE u.user_id=:owner AND u.deleted_at IS NULL AND x.relation_role='PRIMARY_SOURCE'
          AND {outside_library if explicit_only else "true"}
          AND (u.recording_id IS NULL OR u.recording_id=r.recording_id)
              AND r.artist_credit_id=ANY(CAST(:credits AS uuid[]))
          AND NOT EXISTS (SELECT FROM library.user_track_ref other
            LEFT JOIN playlist.imported_track_reference imported
                ON imported.user_track_ref_id=other.user_track_ref_id
            JOIN library.user_track_preference pref
                ON pref.user_track_ref_id=other.user_track_ref_id
            WHERE other.user_id=:owner AND other.deleted_at IS NULL AND
            (other.user_track_ref_id=u.user_track_ref_id
                OR coalesce(other.recording_id,imported.source_recording_id)=r.recording_id)
            AND (pref.preference='DISLIKED' OR pref.excluded_from_taste))
          AND NOT coalesce((
            SELECT signal.interaction='EXCLUDE'
                OR (signal.interaction IN ('DISLIKE','SKIP') AND signal.weight<0)
            FROM library.portable_taste_signal signal
            JOIN library.user_track_ref ref ON ref.user_track_ref_id=signal.user_track_ref_id
            WHERE signal.user_id=:owner AND ref.user_id=:owner AND ref.deleted_at IS NULL
              AND (ref.recording_id=r.recording_id OR ref.user_track_ref_id=u.user_track_ref_id)
              AND signal.occurred_at_ms<=floor(extract(epoch FROM now())*1000)
                  AND signal.updated_at<=now()
              AND {EXPLICIT_TASTE if explicit_only else "true"}
            ORDER BY signal.occurred_at_ms DESC,signal.record_id LIMIT 1),false)
        ORDER BY r.recording_id,u.user_track_ref_id LIMIT 144
        """),
            {"owner": owner, "credits": list(weights)},
        )
        .mappings()
        .all()
    )
    return weights, public

"""Write-once server-wide artist portraits from authenticated users' track covers."""

from datetime import UTC, datetime
from typing import cast
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.catalog_images import image_bytes
from autplay.adapters.postgresql.models.catalogue_context import CatalogBrowsePageRow
from autplay.adapters.postgresql.shared_catalog import PUBLISHED_AUDIO
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal
from autplay.domain.track_metadata import MUZMO_PLACEHOLDER_ARTWORK_SHA256


# This namespace is durable and independent of provider cache refresh and query trimming.
def _key(artist: UUID) -> str:
    return f"sona:artist-portrait-override-v1:{artist}"


_COVERS = f"""
    SELECT ref.user_track_ref_id AS track_ref_id, md.artwork_sha256 AS sha256,
           left(coalesce(nullif(md.document#>>'{{fields,title}}', ''), rec.title), 256) AS title
    FROM catalog.artist_credit_name credit
    JOIN catalog.recording rec ON rec.artist_credit_id=credit.artist_credit_id
    JOIN library.user_track_ref ref ON ref.recording_id=rec.recording_id
    JOIN library.track_metadata md USING (user_track_ref_id)
    JOIN library.metadata_artwork art ON art.sha256=md.artwork_sha256
    WHERE credit.artist_id=:artist AND ref.user_id=:owner
      AND ref.deleted_at IS NULL AND rec.deleted_at IS NULL
      AND md.document#>>'{{artwork_source,source}}' IN
          ('PUBLIC_CATALOG', 'MUSICBRAINZ', 'SOURCE_NATIVE', 'EMBEDDED')
      AND md.artwork_sha256 <> '{MUZMO_PLACEHOLDER_ARTWORK_SHA256}'
      AND (substring(art.content from 1 for 3)=decode('ffd8ff','hex')
           OR substring(art.content from 1 for 8)=decode('89504e470d0a1a0a','hex'))
"""


class ArtistPortraitOverrides:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    @staticmethod
    def _artist(session: Session, identity: UUID, musicbrainz: bool) -> UUID | None:
        if not musicbrainz:
            found = session.scalar(
                text("""
                SELECT artist_id FROM catalog.artist WHERE artist_id=:id AND deleted_at IS NULL
                  AND identity_status IN ('ACTIVE', 'PROVISIONAL')
            """),
                {"id": identity},
            )
            return cast(UUID | None, found)
        found = session.scalar(
            text("""
            SELECT a.artist_id FROM identity.external_reference ref
            JOIN identity.source_provider provider USING (provider_id)
            JOIN catalog.artist a USING (artist_id)
            WHERE provider.provider_key='musicbrainz' AND provider.deleted_at IS NULL
              AND ref.external_entity_type='ARTIST' AND ref.market_scope='GLOBAL'
              AND ref.external_id=:mbid AND ref.deleted_at IS NULL
              AND a.identity_status IN ('ACTIVE', 'PROVISIONAL') AND a.deleted_at IS NULL
        """),
            {"mbid": str(identity)},
        )
        return cast(UUID | None, found)

    def artwork(
        self, identity: UUID, musicbrainz: bool, *, include_catalog: bool = False
    ) -> bytes | None:
        with self.sessions() as session:
            artist = self._artist(session, identity, musicbrainz)
            if artist is None:
                return None
            row = session.get(CatalogBrowsePageRow, _key(artist))
            if row:
                return image_bytes(session, row.document)
            if not include_catalog:
                return None
            # A new listener has no personal track references yet. Only use named
            # provider portraits from published recordings, never a user's track art.
            sha = session.scalar(
                text(f"""
                WITH photos AS (
                    SELECT photo->>'provider' AS provider, photo->>'artist_id' AS profile,
                           photo->>'sha256' AS sha
                    FROM catalog.artist a JOIN catalog.artist_credit_name n USING(artist_id)
                    JOIN catalog.artist_credit c USING(artist_credit_id)
                    JOIN catalog.recording r USING(artist_credit_id)
                    JOIN ({PUBLISHED_AUDIO}) pub USING(recording_id)
                    JOIN library.user_track_ref ref ON ref.recording_id=r.recording_id
                    JOIN library.track_metadata md USING(user_track_ref_id)
                    CROSS JOIN LATERAL (SELECT md.document->'catalog_artist_image_v1' AS photo) p
                    WHERE a.artist_id=:artist AND ref.deleted_at IS NULL AND c.deleted_at IS NULL
                      AND lower(trim(coalesce(md.document#>>'{{fields,title}}',ref.raw_title)))=
                          lower(trim(r.title))
                      AND photo->>'provider' IN ('DEEZER','YANDEX')
                      AND photo->>'artist_id' ~ '^[1-9][0-9]*$'
                      AND lower(trim(photo->>'name'))=lower(trim(a.name))
                      AND lower(trim(coalesce(photo->>'credit',photo->>'name')))=
                          lower(trim(coalesce(md.document#>>'{{fields,artist}}',ref.raw_artist)))
                      AND photo->>'sha256' ~ '^[a-f0-9]{{64}}$'
                )
                SELECT min(sha) FROM photos
                JOIN library.metadata_artwork art ON art.sha256=photos.sha
                WHERE NOT EXISTS (
                    SELECT FROM photos GROUP BY provider HAVING count(DISTINCT profile)>1
                ) GROUP BY provider
                ORDER BY provider LIMIT 1
                """),
                {"artist": artist},
            )
            return image_bytes(session, {"image_sha256": sha}) if sha else None

    @staticmethod
    def _provider_portrait(session: Session, artist: UUID) -> bool:
        # A cached negative catalogue lookup has no image. A recording's album cover
        # is likewise distinct from a provider's named artist portrait.
        return bool(
            session.scalar(
                text("""
            SELECT EXISTS (
                SELECT 1 FROM identity.external_reference ref
                JOIN identity.source_provider provider USING (provider_id)
                JOIN catalog.browse_page page ON page.page_key =
                    'musicbrainz:artist-portrait-v2:' || ref.external_id
                WHERE ref.artist_id=:artist AND ref.external_entity_type='ARTIST'
                  AND ref.market_scope='GLOBAL' AND ref.deleted_at IS NULL
                  AND provider.provider_key='musicbrainz' AND provider.deleted_at IS NULL
                  AND (page.document->>'image' <> '' OR EXISTS (
                      SELECT 1 FROM library.metadata_artwork art
                      WHERE art.sha256=page.document->>'image_sha256'))
                UNION ALL
                SELECT 1 FROM catalog.artist a
                JOIN catalog.artist_credit_name credit USING (artist_id)
                JOIN catalog.recording rec USING (artist_credit_id)
                JOIN library.user_track_ref ref USING (recording_id)
                JOIN library.track_metadata md USING (user_track_ref_id)
                JOIN library.metadata_artwork art
                  ON art.sha256=md.document#>>'{catalog_artist_image_v1,sha256}'
                WHERE a.artist_id=:artist AND rec.deleted_at IS NULL AND ref.deleted_at IS NULL
                  AND md.document#>>'{catalog_artist_image_v1,provider}' IN ('DEEZER', 'YANDEX')
                  AND lower(trim(md.document#>>'{catalog_artist_image_v1,name}'))
                      =lower(trim(a.name))
            )
        """),
                {"artist": artist},
            )
        )

    def access(self, identity: UUID, musicbrainz: bool) -> dict[str, bool]:
        with self.sessions() as session:
            artist = self._artist(session, identity, musicbrainz)
            locked = artist is not None and (
                session.get(CatalogBrowsePageRow, _key(artist)) is not None
                or self._provider_portrait(session, artist)
            )
            return {"can_edit": artist is not None and not locked, "locked": locked}

    def choices(
        self,
        actor: Principal,
        identity: UUID,
        musicbrainz: bool,
        offset: int,
        limit: int,
    ) -> dict[str, object]:
        with self.sessions() as session:
            artist = self._artist(session, identity, musicbrainz)
            if artist is None:
                return {"items": [], "selected_sha256": None, "next_offset": None, "locked": False}
            current = session.get(CatalogBrowsePageRow, _key(artist))
            if current is not None:
                return {
                    "items": [],
                    "selected_sha256": current.document.get("image_sha256"),
                    "next_offset": None,
                    "locked": True,
                }
            if self._provider_portrait(session, artist):
                return {"items": [], "selected_sha256": None, "next_offset": None, "locked": True}
            rows = (
                session.execute(
                    text(f"""
                SELECT * FROM (
                    SELECT DISTINCT ON (sha256) * FROM ({_COVERS}) matches
                    ORDER BY sha256, title, track_ref_id
                ) covers
                ORDER BY title, sha256 OFFSET :offset LIMIT :limit
            """),
                    {
                        "artist": artist,
                        "owner": actor.user_id,
                        "offset": offset,
                        "limit": limit + 1,
                    },
                )
                .mappings()
                .all()
            )
            return {
                "items": [dict(row) for row in rows[:limit]],
                "selected_sha256": None,
                "next_offset": offset + limit if len(rows) > limit else None,
                "locked": False,
            }

    def choose(
        self,
        actor: Principal,
        identity: UUID,
        musicbrainz: bool,
        track_ref: UUID,
        sha: str,
    ) -> None:
        with self.sessions.begin() as session:
            artist = self._artist(session, identity, musicbrainz)
            if artist is None:
                raise self._unavailable()
            key = _key(artist)
            if session.get(CatalogBrowsePageRow, key) is not None or self._provider_portrait(
                session, artist
            ):
                raise self.locked()
            match = session.scalar(
                text(f"""
                SELECT sha256 FROM ({_COVERS}) matches WHERE track_ref_id=:track AND sha256=:sha
            """),
                {"artist": artist, "owner": actor.user_id, "track": track_ref, "sha": sha},
            )
            if match is None:
                raise self._unavailable()
            inserted = session.scalar(
                insert(CatalogBrowsePageRow)
                .values(
                    page_key=key, document={"image_sha256": match}, observed_at=datetime.now(UTC)
                )
                .on_conflict_do_nothing(index_elements=[CatalogBrowsePageRow.page_key])
                .returning(CatalogBrowsePageRow.page_key)
            )
            if inserted is None:
                raise self.locked()

    @staticmethod
    def locked() -> MusicError:
        return MusicError(
            "artist_portrait_locked", "This artist cover has already been fixed.", 409
        )

    @staticmethod
    def _unavailable() -> MusicError:
        return MusicError("artist_portrait_cover_unavailable", "This cover is unavailable.", 404)

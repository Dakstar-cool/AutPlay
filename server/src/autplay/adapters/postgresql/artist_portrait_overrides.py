"""Server-wide artist portraits curated from the Sona owner's library."""

from datetime import UTC, datetime
from typing import cast
from uuid import UUID

from sqlalchemy import delete, text
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.catalog_images import image_bytes
from autplay.adapters.postgresql.models.catalogue_context import CatalogBrowsePageRow
from autplay.application.music_library import MusicError
from autplay.domain.auth import AccountRole, Principal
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
      AND octet_length(art.content)<=1048576
      AND (substring(art.content from 1 for 3)=decode('ffd8ff','hex')
           OR substring(art.content from 1 for 8)=decode('89504e470d0a1a0a','hex'))
"""


class ArtistPortraitOverrides:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    @staticmethod
    def _require_owner(actor: Principal) -> None:
        if actor.role is not AccountRole.OWNER:
            raise MusicError(
                "artist_portrait_forbidden", "Only the Sona owner can edit portraits.", 403
            )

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

    def artwork(self, identity: UUID, musicbrainz: bool) -> bytes | None:
        with self.sessions() as session:
            artist = self._artist(session, identity, musicbrainz)
            row = session.get(CatalogBrowsePageRow, _key(artist)) if artist else None
            return image_bytes(session, row.document) if row else None

    def choices(
        self,
        actor: Principal,
        identity: UUID,
        musicbrainz: bool,
        offset: int,
        limit: int,
    ) -> dict[str, object]:
        self._require_owner(actor)
        with self.sessions() as session:
            artist = self._artist(session, identity, musicbrainz)
            if artist is None:
                return {"items": [], "selected_sha256": None, "next_offset": None}
            current = session.get(CatalogBrowsePageRow, _key(artist))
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
                "selected_sha256": current.document.get("image_sha256") if current else None,
                "next_offset": offset + limit if len(rows) > limit else None,
            }

    def choose(
        self,
        actor: Principal,
        identity: UUID,
        musicbrainz: bool,
        track_ref: UUID,
        sha: str,
    ) -> None:
        self._require_owner(actor)
        with self.sessions.begin() as session:
            artist = self._artist(session, identity, musicbrainz)
            if artist is None:
                raise self._unavailable()
            match = session.scalar(
                text(f"""
                SELECT sha256 FROM ({_COVERS}) matches WHERE track_ref_id=:track AND sha256=:sha
            """),
                {"artist": artist, "owner": actor.user_id, "track": track_ref, "sha": sha},
            )
            if match is None:
                raise self._unavailable()
            statement = insert(CatalogBrowsePageRow).values(
                page_key=_key(artist),
                document={"image_sha256": match},
                observed_at=datetime.now(UTC),
            )
            session.execute(
                statement.on_conflict_do_update(
                    index_elements=[CatalogBrowsePageRow.page_key],
                    set_={
                        "document": statement.excluded.document,
                        "observed_at": statement.excluded.observed_at,
                    },
                )
            )

    def reset(self, actor: Principal, identity: UUID, musicbrainz: bool) -> None:
        self._require_owner(actor)
        with self.sessions.begin() as session:
            artist = self._artist(session, identity, musicbrainz)
            if artist is not None:
                session.execute(
                    delete(CatalogBrowsePageRow).where(
                        CatalogBrowsePageRow.page_key == _key(artist)
                    )
                )

    @staticmethod
    def _unavailable() -> MusicError:
        return MusicError("artist_portrait_cover_unavailable", "This cover is unavailable.", 404)

"""Durable public artwork links backed by the existing immutable image store."""

import base64
import binascii
import hashlib
from datetime import UTC, datetime
from typing import Any
from uuid import UUID

from sqlalchemy import func, or_, select
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models.catalogue_context import CatalogBrowsePageRow
from autplay.adapters.postgresql.models.track_metadata import MetadataArtworkRow, TrackMetadataRow


def release_artwork_key(release: UUID) -> str:
    return f"coverartarchive:front-500:{release}"


def edition_artwork_key(release: UUID) -> str:
    return f"coverartarchive:edition-front-500:{release}"


def group_artwork_key(group: UUID) -> str:
    return f"coverartarchive:group-front-500:{group}"


def artist_artwork_key(artist: UUID) -> str:
    return f"musicbrainz:artist-portrait-v2:{artist}"


def deezer_portrait_key(artist: str) -> str:
    return f"deezer:artist-portrait:{artist}"


def store_image(session: Session, data: bytes) -> str:
    sha = hashlib.sha256(data).hexdigest()
    session.execute(
        insert(MetadataArtworkRow).values(sha256=sha, content=data).on_conflict_do_nothing()
    )
    return sha


def image_bytes(session: Session, document: dict[str, object]) -> bytes | None:
    if isinstance(sha := document.get("image_sha256"), str):
        image = session.get(MetadataArtworkRow, sha)
        return image.content if image is not None else None
    if isinstance(encoded := document.get("image"), str) and len(encoded) <= 1_398_104:
        try:
            data = base64.b64decode(encoded, validate=True)
        except binascii.Error:
            return None
        if data.startswith((b"\xff\xd8\xff", b"\x89PNG\r\n\x1a\n")):
            return data
    return None


def stored_image(session: Session, key: str) -> bytes | None:
    row = session.get(CatalogBrowsePageRow, key)
    return image_bytes(session, row.document) if row is not None else None


def retain_public_artwork(session: Session, row: TrackMetadataRow) -> None:
    """Embedded, user-supplied and unrelated track art stays in its authorized track view."""
    portrait = row.document.get("catalog_artist_image_v1") or {}
    artist_id = portrait.get("artist_id")
    if (
        portrait.get("provider") == "DEEZER"
        and isinstance(artist_id, str)
        and artist_id.isascii()
        and artist_id.isdecimal()
        and 1 <= len(artist_id) <= 17
        and not artist_id.startswith("0")
        and isinstance(sha := portrait.get("sha256"), str)
    ):
        _retain_image(session, deezer_portrait_key(artist_id), sha)

    if row.artwork_sha256:
        _retain_release(session, row.document, row.artwork_sha256)


def _retain_release(session: Session, document: dict[str, Any], sha: str) -> None:
    fields = document.get("fields") or {}
    art = document.get("artwork_source") or {}
    provenance = document.get("provenance") or {}
    evidence = provenance.get("mb_release_id") or {}
    source_id = art.get("source_id")
    release_id = fields.get("mb_release_id")
    group_id = fields.get("mb_release_group_id")
    provider = art.get("source")
    try:
        if (
            provider == "MUSICBRAINZ"
            and evidence.get("source") == "MUSICBRAINZ"
            and source_id == evidence.get("source_id") == f"musicbrainz:release:{release_id}"
        ) or (
            provider == "PUBLIC_CATALOG" and source_id == f"COVER_ART_ARCHIVE:release:{release_id}"
        ):
            key = edition_artwork_key(UUID(release_id))
        elif (
            art.get("source") == "PUBLIC_CATALOG"
            and art.get("match_basis") == "selected_release_group"
            and source_id == f"COVER_ART_ARCHIVE:release-group:{group_id}"
            and (provenance.get("mb_release_group_id") or {}).get("source") == "MUSICBRAINZ"
        ):
            key = group_artwork_key(UUID(group_id))
        else:
            return
    except AttributeError, TypeError, ValueError:
        return
    _retain_image(session, key, sha)


def _retain_image(session: Session, key: str, sha: str) -> None:
    size = session.scalar(
        select(func.octet_length(MetadataArtworkRow.content)).where(
            MetadataArtworkRow.sha256 == sha
        )
    )
    if size is None or not 0 < size <= 1_048_576:
        return
    statement = insert(CatalogBrowsePageRow).values(
        page_key=key, document={"image_sha256": sha}, observed_at=datetime.now(UTC)
    )
    session.execute(
        statement.on_conflict_do_update(
            index_elements=[CatalogBrowsePageRow.page_key],
            set_={
                "document": statement.excluded.document,
                "observed_at": statement.excluded.observed_at,
            },
            where=~or_(
                CatalogBrowsePageRow.document.has_key("image"),
                CatalogBrowsePageRow.document.has_key("image_sha256"),
            ),
        )
    )

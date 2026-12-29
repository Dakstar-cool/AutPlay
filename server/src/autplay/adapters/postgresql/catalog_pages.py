"""Durable public metadata pages, with a single provider read per cache key."""

from collections import OrderedDict
from collections.abc import Callable, Sequence
from datetime import UTC, datetime, timedelta
from threading import Lock
from time import monotonic
from typing import Any
from uuid import UUID

from sqlalchemy import func, or_, select, text
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.catalog_images import image_bytes, store_image
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    CatalogBrowsePageRow,
    RecordingCanonicalVariantRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.adapters.postgresql.shared_catalog import (
    OWNER_AUDIO,
    PUBLISHED_AUDIO,
    owner_catalog_download,
)
from autplay.domain.catalogue_context import (
    CatalogueContextEntity,
    CatalogueTrackCard,
    parse_catalogue_card,
)
from autplay.domain.vault import ByteRange, OpaqueStorageKey, StorageSafetyError
from autplay.ports.track_metadata import MetadataProviderError
from autplay.ports.vault import VaultStorage

# An owner can reach a catalogue artist through a recording or an album containing it.
_VISIBLE_ARTIST = """
    SELECT n.artist_id FROM catalog.artist_credit_name n
    JOIN catalog.recording rec ON rec.artist_credit_id=n.artist_credit_id
    JOIN library.user_track_ref u ON u.recording_id=rec.recording_id
    WHERE u.user_id=:owner AND u.deleted_at IS NULL AND rec.deleted_at IS NULL
    UNION ALL
    SELECT n.artist_id FROM catalog.artist_credit_name n
    JOIN catalog.release rel ON rel.artist_credit_id=n.artist_credit_id
    JOIN catalog.medium m USING(release_id)
    JOIN catalog.release_track t USING(medium_id)
    JOIN catalog.recording rec ON rec.recording_id=t.recording_id
    JOIN library.user_track_ref u ON u.recording_id=rec.recording_id
    WHERE u.user_id=:owner AND u.deleted_at IS NULL AND rec.deleted_at IS NULL
      AND rel.deleted_at IS NULL AND m.deleted_at IS NULL AND t.deleted_at IS NULL
"""


class CatalogPageCache:
    def __init__(
        self, sessions: sessionmaker[Session], *, storage: Callable[[], VaultStorage] | None = None
    ) -> None:
        self.sessions = sessions
        self.storage = storage
        self._backoff: OrderedDict[str, tuple[float, str]] = OrderedDict()
        self._guard = Lock()

    def visible_album_positions(
        self, owner: UUID, album: str, artist: str, year: int | None
    ) -> list[dict[str, Any]]:
        """Position evidence only from recordings this account can play."""
        with self.sessions() as session:
            rows = (
                session.execute(
                    text(f"""
                SELECT DISTINCT t.recording_id::text AS recording, t.title,
                    credit.display_name AS artist,
                    m.position AS disc, t.sequence_no AS sequence, t.number_text AS number,
                    coalesce(t.duration_ms, r.duration_ms) AS duration_ms,
                    NULL::text AS mb_recording
                FROM catalog.release rel
                JOIN catalog.artist_credit a ON a.artist_credit_id=rel.artist_credit_id
                JOIN catalog.medium m USING(release_id)
                JOIN catalog.release_track t USING(medium_id)
                JOIN catalog.artist_credit credit ON credit.artist_credit_id=t.artist_credit_id
                JOIN catalog.recording r ON r.recording_id=t.recording_id
                WHERE lower(rel.title)=lower(:album) AND lower(a.display_name)=lower(:artist)
                  AND (CAST(:year AS integer) IS NULL OR rel.release_date IS NULL
                       OR extract(year FROM rel.release_date)=:year)
                  AND rel.deleted_at IS NULL AND m.deleted_at IS NULL AND t.deleted_at IS NULL
                  AND (EXISTS (SELECT FROM ({OWNER_AUDIO}) own WHERE own.user_id=:owner
                            AND own.recording_id=r.recording_id)
                    OR EXISTS (SELECT FROM ({PUBLISHED_AUDIO}) pub
                               WHERE pub.recording_id=r.recording_id))
                UNION
                SELECT u.recording_id::text, coalesce(nullif(f->>'title',''),u.raw_title,r.title),
                    coalesce(nullif(f->>'artist',''),u.raw_artist,credit.display_name),
                    CASE WHEN f->>'disc_number' ~ '^[1-9][0-9]{{0,3}}$'
                         THEN (f->>'disc_number')::int END,
                    CASE WHEN f->>'track_number' ~ '^[1-9][0-9]{{0,3}}$'
                         THEN (f->>'track_number')::int END,
                    NULL, v.duration_ms, f->>'mb_recording_id'
                FROM library.user_track_ref u
                JOIN catalog.recording r USING(recording_id)
                JOIN catalog.artist_credit credit USING(artist_credit_id)
                LEFT JOIN library.track_metadata md USING(user_track_ref_id)
                CROSS JOIN LATERAL (SELECT md.document->'fields' AS f) meta
                JOIN ({OWNER_AUDIO}) own ON own.user_id=u.user_id
                  AND own.recording_id=u.recording_id
                JOIN vault.audio_variant v ON v.audio_variant_id=own.audio_variant_id
                WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
                  AND lower(coalesce(nullif(f->>'album',''),u.raw_album))=lower(:album)
                  AND lower(coalesce(nullif(f->>'album_artist',''),
                            (regexp_split_to_array(coalesce(nullif(f->>'artist',''), u.raw_artist,
                                    credit.display_name), ' +(feat[.]?|ft[.]?|featuring) +','i'))[1]
                          ))=lower(:artist)
                LIMIT 5001
            """),
                    {"owner": owner, "album": album, "artist": artist, "year": year},
                )
                .mappings()
                .all()
            )
            return [dict(row) for row in rows] if len(rows) <= 5000 else []

    def available_recordings(self, owner: UUID, mbids: list[str]) -> dict[str, str]:
        if not mbids:
            return {}
        with self.sessions() as session:
            return dict(
                session.execute(
                    text(f"""
                SELECT DISTINCT ON (mbid) mbid, recording_id::text FROM (
                SELECT x.external_id AS mbid, x.recording_id, 0 AS priority
                FROM identity.external_reference x
                  JOIN identity.source_provider p USING(provider_id)
                WHERE p.provider_key='musicbrainz' AND x.external_entity_type='RECORDING'
                  AND x.deleted_at IS NULL AND p.deleted_at IS NULL AND x.external_id = ANY(:mbids)
                  AND (EXISTS (SELECT FROM ({OWNER_AUDIO}) own WHERE own.user_id=:owner
                    AND own.recording_id=x.recording_id)
                    OR EXISTS (SELECT FROM ({PUBLISHED_AUDIO}) pub
                      WHERE pub.recording_id=x.recording_id))
                UNION ALL
                SELECT d.mbid, d.recording_id, 1
                FROM ({owner_catalog_download(":owner", ":mbids")}) d
                    WHERE NOT EXISTS (
                        SELECT FROM identity.external_reference x
                        JOIN identity.source_provider p USING(provider_id)
                        WHERE p.provider_key='musicbrainz' AND p.deleted_at IS NULL
                          AND x.external_entity_type='RECORDING' AND x.deleted_at IS NULL
                          AND x.external_id=d.mbid AND x.recording_id <> d.recording_id)
                UNION ALL
                SELECT f->>'mb_recording_id', min(u.recording_id::text)::uuid, 2
                FROM library.track_metadata md
                JOIN library.user_track_ref u USING(user_track_ref_id)
                CROSS JOIN LATERAL (SELECT md.document->'fields' AS f) tags
                JOIN ({OWNER_AUDIO}) own ON own.recording_id=u.recording_id
                  AND own.user_id=u.user_id
                WHERE u.user_id=:owner AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
                  AND f->>'mb_recording_id'=ANY(:mbids)
                  AND md.document#>>'{{provenance,mb_recording_id,source}}'='MUSICBRAINZ'
                  AND md.document#>>'{{provenance,mb_recording_id,source_id}}'=
                      'musicbrainz:release:' || (f->>'mb_release_id')
                  AND NOT EXISTS (SELECT FROM identity.external_reference x
                    JOIN identity.source_provider p USING(provider_id)
                    WHERE p.provider_key='musicbrainz' AND p.deleted_at IS NULL
                      AND x.external_entity_type='RECORDING' AND x.deleted_at IS NULL
                      AND x.external_id=f->>'mb_recording_id' AND x.recording_id<>u.recording_id)
                GROUP BY f->>'mb_recording_id' HAVING count(DISTINCT u.recording_id)=1
                ) visible ORDER BY mbid, priority, recording_id
            """),
                    {"owner": owner, "mbids": mbids},
                )
                .tuples()
                .all()
            )

    def download_availability(self, owner: UUID, mbids: list[str]) -> tuple[set[str], set[str]]:
        visible = self.available_recordings(owner, mbids)
        if not visible or self.storage is None:
            return set(visible), set()
        # Check the same immutable object proof as streaming, without reading audio.
        storage = self.storage()
        canonical, variant = RecordingCanonicalVariantRow, AudioVariantRow
        obj, replica = VaultObjectRow, VaultReplicaRow
        with self.sessions() as session:
            rows = session.execute(
                select(
                    canonical.recording_id,
                    obj.sha256,
                    obj.byte_size,
                    replica.storage_key,
                    replica.verified_at,
                )
                .join_from(
                    canonical, variant, canonical.audio_variant_id == variant.audio_variant_id
                )
                .join(obj, obj.vault_object_id == variant.vault_object_id)
                .join(replica, replica.vault_object_id == obj.vault_object_id)
                .where(
                    canonical.recording_id.in_([UUID(value) for value in visible.values()]),
                    replica.storage_backend == "LOCAL_FILESYSTEM",
                    replica.replica_status == "AVAILABLE",
                    replica.verified_at.is_not(None),
                )
            ).all()
        present = set()
        for recording, digest, size, key, verified in rows:
            if key != digest.hex() or verified is None:
                continue
            try:
                storage.open_range(
                    OpaqueStorageKey(key), ByteRange(0, 0), expected_size=size, verified_at=verified
                ).close()
            except StorageSafetyError:
                continue
            present.add(str(recording))
        valid = {mbid for mbid, recording_id in visible.items() if recording_id in present}
        return valid, set(visible) - valid

    def library_artist_id(self, owner: UUID, mbid: UUID) -> str | None:
        with self.sessions() as session:
            artist = session.scalar(
                text(f"""
                    SELECT x.artist_id FROM identity.external_reference x
                    JOIN identity.source_provider p USING (provider_id)
                    WHERE p.provider_key = 'musicbrainz' AND p.deleted_at IS NULL
                        AND x.deleted_at IS NULL AND x.market_scope = 'GLOBAL'
                        AND x.external_entity_type = 'ARTIST' AND x.external_id = :mbid
                        AND x.artist_id IN ({_VISIBLE_ARTIST})
                """),
                {"mbid": str(mbid), "owner": owner},
            )
            return str(artist) if artist is not None else None

    def artist_recordings(self, owner: UUID, artist: UUID) -> tuple[str | None, dict[str, str]]:
        with self.sessions() as session:
            rows = session.execute(
                text("""
                SELECT DISTINCT artist_ref.external_id, recording_ref.external_id, rec.recording_id
                FROM library.user_track_ref ref
                JOIN catalog.recording rec ON rec.recording_id = ref.recording_id
                  AND rec.deleted_at IS NULL
                JOIN catalog.artist_credit_name member
                  ON member.artist_credit_id = rec.artist_credit_id
                JOIN identity.source_provider p ON p.provider_key='musicbrainz'
                  AND p.deleted_at IS NULL
                JOIN identity.external_reference artist_ref ON artist_ref.provider_id=p.provider_id
                  AND artist_ref.artist_id=member.artist_id
                    AND artist_ref.external_entity_type='ARTIST'
                  AND artist_ref.deleted_at IS NULL
                LEFT JOIN identity.external_reference recording_ref
                  ON recording_ref.provider_id=p.provider_id
                  AND recording_ref.recording_id=rec.recording_id
                    AND recording_ref.external_entity_type='RECORDING'
                  AND recording_ref.deleted_at IS NULL
                WHERE ref.user_id=:owner AND ref.deleted_at IS NULL AND member.artist_id=:artist
            """),
                {"owner": owner, "artist": artist},
            ).all()
            artists = {row[0] for row in rows}
            if not artists:
                # An imported edition can have confirmed album credits before any of
                # the owner's recordings have their performer credit confirmed.
                artists = set(
                    session.scalars(
                        text(f"""
                    SELECT x.external_id FROM identity.external_reference x
                    JOIN identity.source_provider p USING(provider_id)
                    WHERE x.artist_id=:artist AND x.artist_id IN ({_VISIBLE_ARTIST})
                      AND x.external_entity_type='ARTIST' AND x.market_scope='GLOBAL'
                      AND p.provider_key='musicbrainz' AND p.deleted_at IS NULL
                      AND x.deleted_at IS NULL
                """),
                        {"owner": owner, "artist": artist},
                    )
                )
            if len(artists) != 1:
                return None, {}
            return artists.pop(), {row[1]: str(row[2]) for row in rows if row[1]}

    def read(self, key: str, refresh: Callable[[], dict[str, object]]) -> dict[str, object]:
        return self.update(key, lambda _: refresh())

    def saved(self, key: str) -> tuple[dict[str, object], datetime] | None:
        with self.sessions() as session:
            page = session.get(CatalogBrowsePageRow, key)
            return (page.document, page.observed_at) if page is not None else None

    def saved_artwork(self, key: str) -> tuple[bytes | None, datetime] | None:
        with self.sessions() as session:
            page = session.get(CatalogBrowsePageRow, key)
            return (image_bytes(session, page.document), page.observed_at) if page else None

    def read_artwork(
        self, key: str, refresh: Callable[[], bytes | tuple[bytes, dict[str, str]] | None]
    ) -> bytes | None:
        def prepare(session: Session, document: dict[str, object]) -> dict[str, object]:
            data = document.get("bytes")
            if isinstance(data, tuple):
                image, credit = data
                return {"image_sha256": store_image(session, image), "credit": credit}
            return {"image_sha256": store_image(session, data)} if isinstance(data, bytes) else {}

        def keep(document: dict[str, object]) -> bool:
            return "image_sha256" in document or "image" in document

        document = self.update(key, lambda _: {"bytes": refresh()}, retain=keep, prepare=prepare)
        with self.sessions() as session:
            return image_bytes(session, document)

    def remember_cards(self, rows: Sequence[object]) -> None:
        documents = {}
        for row in rows[:5000]:
            if not isinstance(row, dict):
                continue
            kind = row.get("entity_type")
            if kind not in {"artist", "release", "recording", "release_track"}:
                continue
            try:
                identity = UUID(str(row.get("entity_id")))
            except ValueError:
                continue
            if row.get("id") != f"musicbrainz:{kind}:{identity}" or not row.get("title"):
                continue
            public = {
                k: v
                for k, v in row.items()
                if k not in {"vault_available", "playable_recording_id"}
            }
            documents[f"musicbrainz:card-v1:{kind}:{identity}"] = public
        self._remember(documents, touch=False)

    @staticmethod
    def _track_key(entity_type: CatalogueContextEntity, entity: UUID, release: UUID | None) -> str:
        return f"musicbrainz:lookup-v1:{entity_type}:{release or '-'}:{entity}"

    def remember_tracks(self, cards: Sequence[CatalogueTrackCard]) -> None:
        documents: dict[str, dict[str, object]] = {
            self._track_key(card.entity_type, card.entity_id, card.release_mbid): dict(
                card.document()
            )
            for card in cards
        }
        self._remember(documents, touch=True)

    def saved_track(
        self, entity_type: CatalogueContextEntity, entity: UUID, release: UUID | None
    ) -> tuple[CatalogueTrackCard, datetime] | None:
        saved = self.saved(self._track_key(entity_type, entity, release))
        if saved is None:
            return None
        document, observed_at = saved
        try:
            card = parse_catalogue_card(document)
        except ValueError:
            return None
        if (card.entity_type, card.entity_id, card.release_mbid) != (entity_type, entity, release):
            return None
        return card, observed_at

    def _remember(self, documents: dict[str, dict[str, object]], *, touch: bool) -> None:
        if not documents:
            return
        now = datetime.now(UTC)
        with self.sessions.begin() as session:
            statement = insert(CatalogBrowsePageRow).values(
                [
                    {"page_key": key, "document": doc, "observed_at": now}
                    for key, doc in sorted(documents.items())
                ]
            )
            session.execute(
                statement.on_conflict_do_update(
                    index_elements=[CatalogBrowsePageRow.page_key],
                    set_={"document": statement.excluded.document, "observed_at": now},
                    where=None
                    if touch
                    else CatalogBrowsePageRow.document.is_distinct_from(
                        statement.excluded.document
                    ),
                )
            )

    def update(
        self,
        key: str,
        refresh: Callable[[dict[str, object] | None], dict[str, object]],
        *,
        pending: Callable[[dict[str, object]], bool] | None = None,
        retain: Callable[[dict[str, object]], bool] | None = None,
        prepare: Callable[[Session, dict[str, object]], dict[str, object]] | None = None,
        ttl: timedelta = timedelta(hours=12),
    ) -> dict[str, object]:
        with self.sessions.begin() as session:
            cutoff = datetime.now(UTC) - ttl
            page = session.get(CatalogBrowsePageRow, key)
            if (
                page is not None
                and (page.observed_at >= cutoff or bool(retain and retain(page.document)))
                and not (pending and pending(page.document))
            ):
                return page.document
            # Serve stale data during refresh. Cold readers share the completed provider response.
            locked = session.scalar(
                select(func.pg_try_advisory_xact_lock(func.hashtextextended(key, 0)))
            )
            if not locked:
                if page is not None:
                    return page.document
                session.execute(text("SET LOCAL lock_timeout='8s'"))
                try:
                    session.scalar(
                        select(func.pg_advisory_xact_lock(func.hashtextextended(key, 0)))
                    )
                except OperationalError as exc:
                    state = getattr(exc.orig, "sqlstate", None)
                    # The API statement deadline can cancel this specific cold-page
                    # lock wait before lock_timeout. Do not retry the SQL or change
                    # cancellation handling for other pages or provider calls.
                    artist_page = key.startswith(
                        ("musicbrainz:artist-overview-v1:", "musicbrainz:query-v1:artist-name:")
                    )
                    if state == "55P03" or (artist_page and state == "57014"):
                        raise MetadataProviderError(
                            "metadata_provider_busy", retryable=True
                        ) from exc
                    raise
            page = session.get(CatalogBrowsePageRow, key, populate_existing=True)
            if (
                page is not None
                and (page.observed_at >= cutoff or bool(retain and retain(page.document)))
                and not (pending and pending(page.document))
            ):
                return page.document
            with self._guard:
                deadline, code = self._backoff.get(key, (0.0, ""))
            remaining = deadline - monotonic()
            if remaining > 0:
                if page is not None:
                    return page.document
                raise MetadataProviderError(
                    code, retry_after_seconds=max(1, int(remaining + 0.999))
                )
            try:
                document = refresh(page.document if page is not None else None)
            except MetadataProviderError as exc:
                if exc.retryable:
                    with self._guard:
                        self._backoff[key] = (monotonic() + exc.retry_after_seconds, exc.code)
                        self._backoff.move_to_end(key)
                        if len(self._backoff) > 512:
                            self._backoff.popitem(last=False)
                    if page is not None:
                        return page.document
                raise
            if prepare is not None:
                document = prepare(session, document)
            is_query = key.startswith("musicbrainz:query-v1:")
            if is_query:
                # Another query can evict this key while its provider request is running.
                session.execute(
                    text("SELECT pg_advisory_xact_lock(hashtextextended('catalog-query-budget',0))")
                )
            observed = datetime.now(UTC)
            result = insert(CatalogBrowsePageRow).values(
                page_key=key, document=document, observed_at=observed
            )
            session.execute(
                result.on_conflict_do_update(
                    index_elements=[CatalogBrowsePageRow.page_key],
                    set_={"document": result.excluded.document, "observed_at": observed},
                    where=None
                    if prepare is None
                    else ~or_(
                        CatalogBrowsePageRow.document.has_key("image"),
                        CatalogBrowsePageRow.document.has_key("image_sha256"),
                    ),
                )
            )
            if prepare is not None:
                current = session.get(CatalogBrowsePageRow, key, populate_existing=True)
                assert current is not None
                return current.document
            if is_query:
                session.execute(
                    text("""
                        DELETE FROM catalog.browse_page WHERE page_key IN
                        (SELECT page_key FROM catalog.browse_page
                         WHERE page_key LIKE 'musicbrainz:query-v1:%'
                         ORDER BY observed_at DESC, page_key OFFSET 256)
                    """)
                )
            return document

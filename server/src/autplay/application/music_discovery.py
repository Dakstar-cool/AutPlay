"""Private catalogue reads over one explicitly owned provider context per operation."""

import hashlib
import json
import logging
from collections.abc import Callable, Sequence
from contextlib import AbstractContextManager, suppress
from datetime import UTC, date, datetime, timedelta
from threading import BoundedSemaphore
from typing import Any
from urllib.parse import urlencode
from uuid import UUID

from autplay.adapters.discogs_tracklist import (
    annotate_discogs_positions,
    discogs_edition,
    edition_choices,
    linked_discogs,
)
from autplay.adapters.postgresql.catalog_images import (
    artist_artwork_key,
    deezer_portrait_key,
    edition_artwork_key,
    group_artwork_key,
    release_artwork_key,
)
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.public_music_search import _credit
from autplay.adapters.public_track_metadata import _lucene, is_cover_url
from autplay.application.artist_overview import artist_overview_view, build_artist_overview
from autplay.application.artist_portraits import (
    RAMMSTEIN,
    active_artist_links,
    deezer_artist_link,
    wikidata_portrait,
)
from autplay.application.artist_release_index import ArtistReleaseIndex
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal
from autplay.domain.catalog_artwork import commons_thumbnail, discogs_thumbnail, image_url
from autplay.domain.music_discovery import (
    MAX_BROWSE_OFFSET,
    MAX_DISCOVERY_OFFSET,
    MusicDiscoveryKind,
    MusicDiscoveryPage,
    MusicDiscoveryValidationError,
    discovery_page_bounds,
    discovery_query,
    source_title,
)
from autplay.domain.web_artwork import yandex_search_url
from autplay.domain.yandex_artists import artist_query, artist_suggestions
from autplay.ports.music_discovery import DatedArtistReleases, MusicDiscoveryProvider
from autplay.ports.track_metadata import MetadataProviderError

type MusicDiscoveryProviderFactory = Callable[
    [Principal], AbstractContextManager[MusicDiscoveryProvider]
]


def _public_cards(document: dict[str, object]) -> list[object]:
    rows = document.get("items")
    return rows if isinstance(rows, list) else []


class MusicDiscoveryService:
    def __init__(
        self,
        provider_factory: MusicDiscoveryProviderFactory,
        page_cache: CatalogPageCache | None = None,
        read_public: Callable[[Principal, str], bytes | None] | None = None,
        discogs_search: bool = False,
        release_index: ArtistReleaseIndex | None = None,
    ) -> None:
        self.provider_factory = provider_factory
        self.page_cache = page_cache
        self.read_public = read_public
        self.discogs_search = discogs_search
        self.release_index = release_index
        # Artwork, stale overviews and linked releases all use the same two
        # catalogue HTTP slots. Keep one available for a cold or interactive read.
        self._background_slot = BoundedSemaphore(1)

    def _image(self, principal: Principal, url: str) -> bytes | None:
        assert self.read_public is not None
        is_portrait = bool(image_url(url, "artist"))
        commons = commons_thumbnail(url)
        for _ in range(5):
            if (
                not is_cover_url(url)
                or commons_thumbnail(url) != commons
                or bool(image_url(url, "artist")) != is_portrait
            ):
                break
            data = self.read_public(principal, url)
            if data is None:
                return None
            if data.startswith((bytes.fromhex("ffd8ff"), bytes.fromhex("89504e470d0a1a0a"))):
                return data
            try:
                url = json.loads(data)["redirect"]
                if not isinstance(url, str):
                    break
            except KeyError, TypeError, ValueError:
                break
        raise MetadataProviderError("metadata_artwork_invalid", retryable=False)

    def _public_document(self, principal: Principal, url: str) -> dict[str, Any]:
        assert self.read_public is not None
        data = self.read_public(principal, url)
        if data is None:
            return {}
        try:
            value = json.loads(data)
            if isinstance(value, dict):
                return value
        except ValueError:
            pass
        raise MetadataProviderError("metadata_response_invalid", retryable=False)

    @staticmethod
    def _missing_image() -> MusicError:
        return MusicError("catalog_cover_missing", "Image unavailable.", 404)

    def _cached_image(
        self, key: str, refresh: Callable[[], bytes | tuple[bytes, dict[str, str]] | None]
    ) -> bytes:
        if self.page_cache is None:
            raise self._missing_image()
        try:
            saved = self.page_cache.read_artwork(key, refresh)
        except MetadataProviderError as exc:
            raise MusicError(
                "catalog_cover_unavailable",
                "Image temporarily unavailable.",
                503,
                retryable=exc.retryable,
                retry_after_seconds=exc.retry_after_seconds,
            ) from exc
        if saved is None:
            raise self._missing_image()
        return saved

    def _group_for_release(self, release: UUID) -> UUID | None:
        if self.page_cache is None:
            return None
        card = self.page_cache.saved(f"musicbrainz:card-v1:release:{release}")
        if card is None:
            return None
        try:
            return UUID(str(card[0].get("release_group_id")))
        except ValueError:
            return None

    def release_cover(self, principal: Principal, release: UUID) -> bytes:
        cache = self.page_cache
        if cache is None:
            raise self._missing_image()
        exact_key = edition_artwork_key(release)
        exact = cache.saved_artwork(exact_key)
        if exact and exact[0]:
            return exact[0]
        known_group = self._group_for_release(release)

        def refresh() -> bytes | None:
            if known_group is not None:
                saved_group = cache.saved_artwork(group_artwork_key(known_group))
                if saved_group and saved_group[0]:
                    return saved_group[0]
            if self.read_public is None:
                return None
            image = cache.read_artwork(
                exact_key,
                lambda: self._image(
                    principal, f"https://coverartarchive.org/release/{release}/front-500"
                ),
            )
            if image is not None:
                return image
            identity = known_group
            if identity is None:
                doc = self._public_document(
                    principal,
                    f"https://musicbrainz.org/ws/2/release/{release}?inc=release-groups&fmt=json",
                )
                group = doc.get("release-group")
                if doc.get("id") != str(release) or not isinstance(group, dict):
                    return None
                try:
                    identity = UUID(str(group["id"]))
                except KeyError, ValueError:
                    return None
            return cache.read_artwork(
                group_artwork_key(identity),
                lambda: self._image(
                    principal, f"https://coverartarchive.org/release-group/{identity}/front-500"
                ),
            )

        return self._cached_image(release_artwork_key(release), refresh)

    def _artwork_request(
        self, principal: Principal, kind: str, identity: UUID | int
    ) -> tuple[str, Callable[[], bytes]]:
        if kind == "discogs" and isinstance(identity, int):
            return (
                f"discogs:release-thumb:{identity}",
                lambda: self.discogs_release_cover(principal, identity),
            )
        if kind == "artist" and isinstance(identity, UUID):
            return artist_artwork_key(identity), lambda: self.artist_portrait(principal, identity)
        assert kind == "release" and isinstance(identity, UUID)
        return release_artwork_key(identity), lambda: self.release_cover(principal, identity)

    def _run_background(self, task: Callable[[], None]) -> None:
        if not self._background_slot.acquire(blocking=False):
            return
        try:
            task()
        finally:
            self._background_slot.release()

    def _prefetch_artwork(self, jobs: list[Callable[[], bytes]]) -> None:
        def fetch() -> None:
            for job in jobs:
                try:
                    job()
                except MusicError as error:
                    if error.status_code == 503 and error.retryable:
                        return
                except Exception:
                    logging.getLogger(__name__).warning("Catalog artwork prefetch failed")
                    return

        self._run_background(fetch)

    def deferred_artwork(
        self,
        principal: Principal,
        kind: str,
        identity: UUID | int,
        schedule: Callable[[Callable[[], None]], None],
    ) -> bytes | None:
        cache = self.page_cache
        if cache is None:
            raise self._missing_image()
        key, job = self._artwork_request(principal, kind, identity)
        if kind == "release" and isinstance(identity, UUID):
            exact = cache.saved_artwork(edition_artwork_key(identity))
            if exact and exact[0]:
                return exact[0]
        saved = cache.saved_artwork(key)
        if saved and saved[0]:
            return saved[0]
        if kind == "release" and isinstance(identity, UUID):
            group = self._group_for_release(identity)
            if group is not None:
                stored_group = cache.saved_artwork(group_artwork_key(group))
                if stored_group and stored_group[0]:
                    return stored_group[0]
        if saved and datetime.now(UTC) - saved[1] < timedelta(hours=12):
            raise self._missing_image()
        if self.read_public is None:
            raise self._missing_image()
        schedule(lambda: self._prefetch_artwork([job]))
        return None

    def _observe_cards(
        self,
        principal: Principal,
        rows: Sequence[object],
        schedule: Callable[[Callable[[], None]], None] | None,
    ) -> None:
        cache = self.page_cache
        if cache is None:
            return
        cache.remember_cards(rows)
        if schedule is None or self.read_public is None:
            return
        jobs: dict[str, Callable[[], bytes]] = {}
        for item in rows:
            if len(jobs) >= 4:
                break
            if not isinstance(item, dict) or item.get("entity_type") not in {"artist", "release"}:
                continue
            try:
                identity = UUID(str(item.get("entity_id")))
            except ValueError:
                continue
            key, job = self._artwork_request(principal, item["entity_type"], identity)
            jobs.setdefault(key, job)
        if jobs:
            schedule(lambda: self._prefetch_artwork(list(jobs.values())))

    def discogs_release_cover(self, principal: Principal, release: int) -> bytes:
        def refresh() -> bytes | None:
            if self.read_public is None:
                return None
            doc = self._public_document(principal, f"https://api.discogs.com/releases/{release}")
            if doc.get("id") != release:
                return None
            image = discogs_thumbnail(doc.get("thumb"))
            return self._image(principal, image) if image else None

        return self._cached_image(f"discogs:release-thumb:{release}", refresh)

    def artist_portrait(self, principal: Principal, artist: UUID) -> bytes:
        def refresh() -> tuple[bytes, dict[str, str]] | None:
            if self.read_public is None:
                return None
            links: list[str] = []
            if artist != RAMMSTEIN:
                doc = self._public_document(
                    principal, f"https://musicbrainz.org/ws/2/artist/{artist}?inc=url-rels&fmt=json"
                )
                if doc.get("id") != str(artist):
                    return None
                links = active_artist_links(doc.get("relations"))
            ids = {identity for link in links if (identity := deezer_artist_link(link))}

            def profile_portrait() -> bytes | None:
                entry = self._public_document(
                    principal, f"https://api.deezer.com/artist/{identity}"
                )
                photo = image_url(entry.get("picture_big"), "artist")
                if str(entry.get("id")) != identity or not photo:
                    return None
                return self._image(principal, photo)

            deezer_error: MetadataProviderError | None = None
            if len(ids) == 1:
                identity = ids.pop()
                assert self.page_cache is not None
                try:
                    image = self.page_cache.read_artwork(
                        deezer_portrait_key(identity), profile_portrait
                    )
                except MetadataProviderError as exc:
                    deezer_error = exc
                else:
                    if image is not None:
                        return image, {
                            "provider": "Deezer",
                            "source": f"https://www.deezer.com/artist/{identity}",
                        }
            commons = wikidata_portrait(
                artist, links, lambda url: self._public_document(principal, url)
            )
            if commons is not None:
                url, credit = commons
                image = self._image(principal, url)
                if image is not None:
                    return image, credit
            if deezer_error is not None:
                raise deezer_error
            return None

        return self._cached_image(artist_artwork_key(artist), refresh)

    def artist_portrait_credit(self, artist: UUID, image: bytes) -> dict[str, object] | None:
        saved = self.page_cache.saved(artist_artwork_key(artist)) if self.page_cache else None
        if saved is None or saved[0].get("image_sha256") != hashlib.sha256(image).hexdigest():
            return None
        credit = saved[0].get("credit")
        return credit if isinstance(credit, dict) else None

    def yandex_artists(self, principal: Principal, name: str) -> dict[str, object]:
        """One explicit, uncached lookup, without publishing any catalogue or library state."""
        try:
            query = artist_query(name)
        except ValueError as exc:
            raise MusicError(
                "music_discovery_query_invalid", "Check the artist name.", 422
            ) from exc
        try:
            if self.read_public is None:
                raise MetadataProviderError("metadata_provider_unavailable")
            document = self._public_document(principal, yandex_search_url(query))
            return artist_suggestions(query, document)
        except MetadataProviderError as exc:
            raise MusicError(
                "music_discovery_unavailable",
                "Artist lookup is unavailable.",
                503,
                retryable=exc.retryable,
                retry_after_seconds=exc.retry_after_seconds,
            ) from exc
        except ValueError as exc:
            raise MusicError(
                "music_discovery_unavailable", "Invalid catalogue response.", 503
            ) from exc

    def artist_by_name(
        self, principal: Principal, name: str, country: str | None, note: str | None
    ) -> str | None:
        if self.read_public is None:
            return None
        params = urlencode({"query": f'artist:"{_lucene(name)}"', "limit": 50, "fmt": "json"})

        def key(value: str) -> str:
            return " ".join(value.casefold().split())

        def lookup() -> dict[str, object]:
            return self._public_document(principal, "https://musicbrainz.org/ws/2/artist?" + params)

        try:
            digest = hashlib.sha256(params.encode()).hexdigest()
            doc = (
                self.page_cache.read(f"musicbrainz:query-v1:artist-name:{digest}", lookup)
                if self.page_cache
                else lookup()
            )
            rows = doc.get("artists")
            if not isinstance(rows, list) or doc.get("count") != len(rows) or len(rows) > 50:
                return None
            matches = {
                str(UUID(row["id"]))
                for row in rows
                if isinstance(row, dict)
                and isinstance(row.get("name"), str)
                and key(row["name"]) == key(name)
                and (not country or (row.get("country") or "").upper() == country.upper())
                and (not note or key(row.get("disambiguation") or "") == key(note))
            }
        except MetadataProviderError as exc:
            raise MusicError(
                "music_discovery_unavailable",
                "Artist lookup is unavailable.",
                503,
                retryable=exc.retryable,
                retry_after_seconds=exc.retry_after_seconds,
            ) from exc
        except (ValueError, KeyError, TypeError, AttributeError) as exc:
            raise MusicError(
                "music_discovery_unavailable", "Artist lookup is unavailable.", 503
            ) from exc
        return matches.pop() if len(matches) == 1 else None

    def artist_ranking(
        self,
        principal: Principal,
        artist: UUID,
        name: str | None = None,
        country: str | None = None,
        note: str | None = None,
    ) -> dict[str, object]:
        empty: dict[str, object] = {"source": "ListenBrainz", "counts": {}}
        cache, reader = self.page_cache, self.read_public
        if cache is None:
            return empty
        mbid, recordings = cache.artist_recordings(principal.user_id, artist)
        # A name lookup may decorate an artist page, but cannot identify an artist
        # for cross-device rules. Only the owner's library references prove that link.
        confirmed = bool(mbid)
        if not mbid and name:
            mbid = self.artist_by_name(principal, name, country, note)
        if not mbid:
            return empty

        identity = {
            **empty,
            "artist_mbid": mbid,
            "artist_mbid_confirmed": confirmed,
            "library_recordings": recordings,
        }
        if reader is None:
            return {**identity, "ranking_available": False}

        def refresh() -> dict[str, object]:
            data = reader(
                principal,
                f"https://api.listenbrainz.org/1/popularity/top-recordings-for-artist/{UUID(mbid)}",
            )
            if data is None:
                raise MetadataProviderError("metadata_ranking_unavailable", retryable=True)
            try:
                rows = json.loads(data)
                if not isinstance(rows, list):
                    raise ValueError()
                return {
                    str(UUID(row["recording_mbid"])): row["total_listen_count"]
                    for row in rows
                    if isinstance(row, dict)
                    and mbid in (row.get("artist_mbids") or [])
                    and type(row.get("total_listen_count")) is int
                    and row["total_listen_count"] >= 0
                }
            except (ValueError, KeyError, TypeError) as exc:
                raise MetadataProviderError("metadata_response_invalid", retryable=False) from exc

        try:
            counts = cache.read(f"listenbrainz:top-recordings:{mbid}", refresh)
        except MetadataProviderError:
            return {**identity, "ranking_available": False}
        return {
            **identity,
            "recording_counts": counts,
            "counts": {
                recordings[key]: count for key, count in counts.items() if key in recordings
            },
        }

    def search(
        self,
        principal: Principal,
        query: str,
        kind: MusicDiscoveryKind,
        *,
        limit: int = 25,
        offset: int = 0,
        schedule: Callable[[Callable[[], None]], None] | None = None,
    ) -> dict[str, object]:
        try:
            query = discovery_query(query)
            kind = MusicDiscoveryKind(kind)
        except ValueError as error:
            raise MusicError(
                "music_discovery_query_invalid", "Check the catalogue query.", 422
            ) from error
        return self._read(
            principal,
            limit,
            offset,
            lambda provider: provider.search(query, kind, limit=limit, offset=offset),
            key=f"query-v1:{kind.value}:{hashlib.sha256(query.encode()).hexdigest()}",
            schedule=schedule,
            maximum_offset=MAX_DISCOVERY_OFFSET,
        )

    def artist_overview(
        self,
        principal: Principal,
        artist: UUID,
        schedule: Callable[[Callable[[], None]], None],
        known_baseline: UUID | None = None,
    ) -> dict[str, object]:
        cache = self.page_cache
        key = f"musicbrainz:artist-overview-v1:{artist}"

        def needs_credit_check(doc: dict[str, object]) -> bool:
            # Subscriptions and discography share this key. An incremental refresh
            # merges old releases, so rebuild a legacy non-empty preview once.
            releases = doc.get("releases")
            return doc.get("release_credits_version") != 1 and (
                bool(doc.get("latest"))
                or (isinstance(releases, dict) and bool(_public_cards(releases)))
            )

        def refresh(previous: dict[str, object] | None) -> dict[str, object]:
            now = datetime.now(UTC)
            if previous is not None and needs_credit_check(previous):
                previous = None
            try:
                with self.provider_factory(principal) as provider:
                    updated = build_artist_overview(provider, artist, previous, now.date())
                updated["release_credits_version"] = 1
                updated.pop("retry_at", None)
                return updated
            except MetadataProviderError as error:
                if previous is None or not error.retryable:
                    raise
                wait = timedelta(seconds=max(5, error.retry_after_seconds))
                return {**previous, "retry_at": (now + wait).isoformat()}

        def pending(doc: dict[str, object]) -> bool:
            if isinstance(retry_at := doc.get("retry_at"), str):
                return datetime.now(UTC) >= datetime.fromisoformat(retry_at)
            return doc.get("delta_offset") is not None

        def update_saved() -> None:
            assert cache is not None
            # Commit each provider page separately. Another worker can continue from that cursor.
            prior_cursor: object = -1
            for _ in range(4):
                try:
                    updated = cache.update(key, refresh, pending=pending, ttl=timedelta(hours=6))
                except MetadataProviderError:
                    return
                cursor = updated.get("delta_offset")
                if cursor is None or cursor == prior_cursor or "retry_at" in updated:
                    return
                prior_cursor = cursor

        try:
            saved = cache.saved(key) if cache is not None else None
            if saved is None:
                data = cache.update(key, refresh) if cache is not None else refresh(None)
                due = pending(data)
            elif cache is not None and needs_credit_check(saved[0]):
                data = cache.update(key, refresh, pending=needs_credit_check)
                if needs_credit_check(data):
                    # A concurrent refresh or provider cooldown can return stale data.
                    raise MetadataProviderError("metadata_provider_busy", retryable=True)
                due = pending(data)
            else:
                data, observed = saved
                due = pending(data) or (
                    "retry_at" not in data and datetime.now(UTC) - observed >= timedelta(hours=6)
                )
            view = artist_overview_view(data, known_baseline)
            rows: list[object] = [{"entity_type": "artist", "entity_id": str(artist)}]
            for key_name in ("latest", "releases", "tracks"):
                value = view.get(key_name)
                if isinstance(value, dict) and isinstance(value.get("items"), list):
                    rows.extend(value["items"])
            if due and cache is not None:
                schedule(lambda: self._run_background(update_saved))
            self._observe_cards(principal, rows, schedule)
            if self.release_index is not None and self.read_public is not None:
                try:
                    view.update(
                        self.release_index.supplement(
                            artist,
                            data,
                            lambda: self._public_document(
                                principal,
                                f"https://musicbrainz.org/ws/2/artist/{artist}?inc=url-rels&fmt=json",
                            ),
                            schedule,
                            background_slot=self._background_slot,
                        )
                    )
                except Exception:
                    logging.getLogger(__name__).warning("Supplementary release cache unavailable")
            return {
                **view,
                "artist_mbid": str(artist),
                "library_artist_id": (
                    cache.library_artist_id(principal.user_id, artist)
                    if cache is not None
                    else None
                ),
                "refreshing": cache is not None
                and (due or data.get("delta_offset") is not None or "retry_at" in data),
            }
        except MetadataProviderError as exc:
            raise MusicError(
                "music_discovery_busy"
                if exc.code == "metadata_provider_busy"
                else "music_discovery_unavailable",
                "Artist overview is unavailable.",
                503,
                retryable=exc.retryable,
                retry_after_seconds=exc.retry_after_seconds,
            ) from exc

    def artist_releases(
        self,
        principal: Principal,
        artist_id: UUID,
        *,
        limit: int = 25,
        offset: int = 0,
        schedule: Callable[[Callable[[], None]], None] | None = None,
    ) -> dict[str, object]:
        return self._read(
            principal,
            limit,
            offset,
            lambda provider: provider.artist_releases(artist_id, limit=limit, offset=offset),
            key=f"artist_releases_v2:{artist_id}",
            schedule=schedule,
        )

    def artist_tracks(
        self,
        principal: Principal,
        artist_id: UUID,
        *,
        limit: int = 25,
        offset: int = 0,
        schedule: Callable[[Callable[[], None]], None] | None = None,
    ) -> dict[str, object]:
        return self._read(
            principal,
            limit,
            offset,
            lambda provider: provider.artist_tracks(artist_id, limit=limit, offset=offset),
            key=f"artist_tracks_v2:{artist_id}",
            schedule=schedule,
        )

    def recording_candidates(self, principal: Principal, query: str) -> list[dict[str, Any]]:
        """Fallback metadata for phone searches, through the existing catalogue transport."""
        if self.read_public is None:
            return []
        url = "https://musicbrainz.org/ws/2/recording/?" + urlencode(
            {"query": _lucene(query), "fmt": "json", "limit": 25}
        )
        rows = self._public_document(principal, url).get("recordings")
        if not isinstance(rows, list) or len(rows) > 25:
            return []
        results = []
        for row in rows:
            if not isinstance(row, dict) or not isinstance(row.get("title"), str):
                continue
            note = row.get("disambiguation")
            if note is not None and not isinstance(note, str):
                continue
            with suppress(ValueError):
                recording = UUID(str(row.get("id")))
                title = source_title(row["title"], None, note)
                artist = _credit(row.get("artist-credit"))
                if title and artist:
                    results.append(
                        {
                            "_recording_mbid": str(recording),
                            "artist": artist,
                            "title": title,
                            "duration_ms": row.get("length"),
                        }
                    )
        return results

    def recording_sources(self, principal: Principal, recording: UUID) -> dict[str, object]:
        """One cached public recording lookup only when admitted sources compete."""
        if self.read_public is None:
            return {}
        url = (
            f"https://musicbrainz.org/ws/2/recording/{recording}"
            "?inc=artist-credits+url-rels+releases+release-groups&fmt=json"
        )

        def lookup() -> dict[str, object]:
            return self._public_document(principal, url)

        if self.page_cache is None:
            return lookup()
        return self.page_cache.read(f"musicbrainz:source-v1:{recording}", lookup)

    def official_recordings(self, principal: Principal, recordings: list[UUID]) -> set[str]:
        """Check one discography page by recording ID. Missing release evidence is neutral."""
        if not recordings or self.read_public is None:
            return set()
        discovery_page_bounds(len(recordings), 0)
        ids = {str(recording) for recording in recordings}
        query = "status:official AND (" + " OR ".join(f'rid:"{i}"' for i in sorted(ids)) + ")"
        params = urlencode({"query": query, "limit": len(ids), "fmt": "json"})
        url = "https://musicbrainz.org/ws/2/recording?" + params
        try:
            page = self._public_document(principal, url)
        except MetadataProviderError:
            return set()
        rows = page.get("recordings")
        if not isinstance(rows, list) or len(rows) > len(ids):
            return set()
        return {
            r["id"]
            for r in rows
            if isinstance(r, dict) and isinstance(r.get("id"), str) and r["id"] in ids
        }

    def release_tracks(
        self,
        principal: Principal,
        release_id: UUID,
        *,
        limit: int = 25,
        offset: int = 0,
        schedule: Callable[[Callable[[], None]], None] | None = None,
    ) -> dict[str, object]:
        cache = self.page_cache
        if cache is None:
            return self._read(
                principal,
                limit,
                offset,
                lambda provider: provider.release_tracks(release_id, limit=limit, offset=offset),
                key=f"release_tracks:{release_id}",
            )
        try:
            discovery_page_bounds(limit, offset, MAX_BROWSE_OFFSET)
        except MusicDiscoveryValidationError as exc:
            raise MusicError(str(exc), "Check the catalogue page.", 422) from exc

        try:
            public = self._mb_edition(principal, release_id, schedule=schedule)
        except MetadataProviderError as exc:
            if exc.code == "metadata_release_missing":
                raise MusicError(
                    "music_discovery_entity_not_found", "The edition is unavailable.", 404
                ) from exc
            raise MusicError(
                "music_discovery_busy"
                if exc.code == "metadata_provider_busy"
                else "music_discovery_unavailable",
                "The catalogue is temporarily unavailable.",
                503,
                retryable=exc.retryable,
                retry_after_seconds=exc.retry_after_seconds,
            ) from exc
        rows = public["items"]
        if not isinstance(rows, list):
            raise MusicError("music_discovery_unavailable", "The edition is unavailable.", 503)
        cache.remember_cards(rows)
        playable = cache.available_recordings(
            principal.user_id, [row["recording_id"] for row in rows]
        )
        items = [
            {
                **row,
                "vault_available": row["recording_id"] in playable,
                "playable_recording_id": playable.get(row["recording_id"]),
            }
            for row in rows[offset : offset + limit]
        ]
        return {
            **public,
            "items": items,
            "limit": limit,
            "offset": offset,
            "truncated": False,
            "next_offset": offset + limit if offset + limit < len(rows) else None,
            "vault_count": sum(row["recording_id"] in playable for row in rows),
        }

    def _mb_edition(
        self,
        principal: Principal,
        release_id: UUID,
        *,
        schedule: Callable[[Callable[[], None]], None] | None = None,
    ) -> dict[str, Any]:
        def edition() -> dict[str, object]:
            with self.provider_factory(principal) as provider:
                page = provider.release_tracks(release_id, limit=50, offset=0)
                if page.edition_items is None:
                    raise MetadataProviderError("metadata_response_invalid", retryable=False)
                return {
                    **page.view(),
                    "items": [item.view() for item in page.edition_items],
                    "edition_title": page.edition_title,
                    "edition_artist": page.edition_artist,
                }

        cache = self.page_cache
        if cache is None:
            return edition()
        # Older cached edition tracks lack guest IDs used by the subscription policy.
        key = f"musicbrainz:album-edition-v3:{release_id}"
        if schedule is not None and (saved := cache.saved(key)) is not None:
            if datetime.now(UTC) - saved[1] >= timedelta(hours=12):

                def refresh_saved() -> None:
                    with suppress(MetadataProviderError):
                        cache.read(key, edition)

                schedule(refresh_saved)
            return saved[0]
        return cache.read(key, edition)

    def _album_mb_rows(self, principal: Principal, mbid: UUID) -> list[dict[str, Any]]:
        edition = self._mb_edition(principal, mbid)
        rows = edition["items"]
        cache = self.page_cache
        playable = (
            cache.available_recordings(principal.user_id, [r["recording_id"] for r in rows])
            if cache
            else {}
        )
        tracks = [
            {
                "position": str(r["track_number"] or ""),
                "disc": r["disc_number"],
                "title": r["title"],
                "artist": r["artist"],
                "duration_ms": r["duration_ms"],
                "mbid": r["recording_id"],
                "recording": playable.get(r["recording_id"]),
                "in_vault": r["recording_id"] in playable if cache else None,
            }
            for r in rows
        ]
        unresolved = [t for t in tracks if not t["recording"] and t["artist"]]
        if cache and unresolved and edition.get("edition_title") and edition.get("edition_artist"):
            evidence = cache.visible_album_positions(
                principal.user_id, edition["edition_title"], edition["edition_artist"], None
            )
            annotate_discogs_positions(unresolved, evidence)
        for track in tracks:
            track.pop("mbid")
        return tracks

    def album_tracklist(
        self,
        principal: Principal,
        mbid: UUID | None,
        discogs_id: int | None,
        title: str,
        artist: str,
        year: int | None,
    ) -> dict[str, Any]:
        def read(url: str) -> dict[str, Any]:
            if self.read_public is None:
                raise MetadataProviderError("metadata_provider_unavailable")
            return self._public_document(principal, url)

        primary_error: MetadataProviderError | None = None
        try:
            if not discogs_id:
                try:
                    if mbid is None and title and artist:
                        options, complete = edition_choices(
                            read, "musicbrainz", title, artist, year
                        )
                        if len(options) == 1 and complete:
                            mbid = UUID(options[0]["id"])
                        elif options:
                            return {"choices": options}
                    if mbid:
                        rows = self._album_mb_rows(principal, mbid)
                        if rows:
                            return {
                                "source": "musicbrainz",
                                "id": str(mbid),
                                "tracks": rows,
                            }
                except MetadataProviderError as exc:
                    primary_error = exc
                except ValueError, KeyError, TypeError, AttributeError:
                    primary_error = MetadataProviderError(
                        "metadata_response_invalid", retryable=False
                    )
                if mbid:
                    # The coordinator already handles short backoffs. A busy provider cannot
                    # verify the link to Discogs, so keep the selected edition for a retry.
                    if primary_error and primary_error.code == "metadata_provider_busy":
                        raise primary_error
                    try:
                        discogs_id, mb_title, mb_artist = linked_discogs(read, mbid)
                        title, artist = mb_title or title, mb_artist or artist
                    except MetadataProviderError as exc:
                        if exc.code == "metadata_provider_busy":
                            raise
                        primary_error = primary_error or exc
                    except ValueError, KeyError, TypeError, AttributeError:
                        primary_error = primary_error or MetadataProviderError(
                            "metadata_response_invalid", retryable=False
                        )
                if not discogs_id and self.discogs_search and title and artist:
                    options, complete = edition_choices(read, "discogs", title, artist, year)
                    if len(options) == 1 and complete:
                        discogs_id = int(options[0]["id"])
                    elif options:
                        return {"choices": options}
            if not discogs_id:
                if primary_error and primary_error.retryable:
                    raise primary_error
                return {"choices": []}
            edition = discogs_edition(read, discogs_id)
            cache = self.page_cache
            evidence = (
                cache.visible_album_positions(
                    principal.user_id, edition["title"], edition["artist"], edition["year"]
                )
                if cache
                else []
            )
            annotate_discogs_positions(edition["tracks"], evidence)
            return edition
        except MetadataProviderError as exc:
            if exc.code == "metadata_release_missing":
                return {"choices": []}
            raise MusicError(
                "music_discovery_unavailable",
                "Tracklist temporarily unavailable.",
                503,
                retryable=exc.retryable,
                retry_after_seconds=exc.retry_after_seconds,
            ) from exc
        except (KeyError, TypeError, ValueError, AttributeError) as exc:
            raise MusicError(
                "music_discovery_unavailable", "Invalid catalogue tracklist.", 503
            ) from exc

    def discography_page(
        self,
        principal: Principal,
        step: str,
        target: UUID,
        offset: int,
        window: tuple[date, date] | None = None,
    ) -> dict[str, object]:
        # A stale fallback is fine for browsing, but cannot certify a completed scan.
        def fetch(provider: MusicDiscoveryProvider) -> MusicDiscoveryPage:
            if step == "changes":
                assert window is not None
                if isinstance(provider, DatedArtistReleases):
                    return provider.recent_artist_releases(target, *window, limit=50, offset=offset)
                # The full release index is always reconciled next.
                return MusicDiscoveryPage((), 50, 0, 0, 0)
            if step == "tracks":
                return provider.artist_tracks(target, limit=50, offset=offset)
            if step == "releases":
                return provider.artist_releases(target, limit=50, offset=offset)
            assert step == "edition"
            return provider.release_tracks(target, limit=50, offset=offset)

        return self._read(principal, 50, offset, fetch, whole_edition=step == "edition")

    def _read(
        self,
        principal: Principal,
        limit: int,
        offset: int,
        action: Callable[[MusicDiscoveryProvider], MusicDiscoveryPage],
        key: str | None = None,
        maximum_offset: int = MAX_BROWSE_OFFSET,
        schedule: Callable[[Callable[[], None]], None] | None = None,
        whole_edition: bool = False,
    ) -> dict[str, object]:
        try:
            discovery_page_bounds(limit, offset, maximum_offset)
        except MusicDiscoveryValidationError as error:
            raise MusicError(str(error), "Check the catalogue page.", 422) from error

        def refresh() -> dict[str, object]:
            with self.provider_factory(principal) as provider:
                page = action(provider)
                if whole_edition and page.edition_items is not None:
                    return {
                        **page.view(),
                        "items": [card.view() for card in page.edition_items],
                        "next_offset": None,
                        "truncated": len(page.edition_items) != page.total_count,
                    }
                return page.view()

        try:
            cache = self.page_cache
            if cache is None or key is None:
                return refresh()
            page_key = f"musicbrainz:{key}:{limit}:{offset}"
            saved = cache.saved(page_key) if schedule is not None else None
            result = saved[0] if saved is not None else cache.read(page_key, refresh)
            self._observe_cards(principal, _public_cards(result), schedule)
            if saved and schedule and datetime.now(UTC) - saved[1] >= timedelta(hours=12):

                def refresh_saved() -> None:
                    with suppress(MetadataProviderError):
                        cache.remember_cards(_public_cards(cache.read(page_key, refresh)))

                schedule(refresh_saved)
            return result
        except MetadataProviderError as error:
            if error.code in {"metadata_release_missing", "metadata_artist_missing"}:
                raise MusicError(
                    "music_discovery_entity_not_found", "The catalogue entity is unavailable.", 404
                ) from error
            code = (
                "music_discovery_busy"
                if error.code == "metadata_provider_busy"
                else "music_discovery_unavailable"
            )
            raise MusicError(
                code,
                "Catalogue search is temporarily unavailable.",
                503,
                retryable=error.retryable,
                retry_after_seconds=error.retry_after_seconds,
            ) from error

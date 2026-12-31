"""Supplementary discographies and private lookup hints, never audio grants."""

import logging
import re
from collections import defaultdict
from collections.abc import Callable
from datetime import UTC, date, datetime, timedelta
from threading import BoundedSemaphore, Lock
from typing import Any
from uuid import UUID

from autplay.adapters.artist_release_sources import ArtistRelease, ArtistReleaseSources
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.release_source_http import ReleaseSourceError
from autplay.application.artist_portraits import active_artist_links
from autplay.domain.artist_release_rules import older_edition, release_date, release_title
from autplay.domain.popular_releases import precise_date
from autplay.ports.track_metadata import MetadataProviderError

_LINKS = {
    "apple": re.compile(
        r"https://(?:music|itunes)\.apple\.com/(?:[A-Za-z]{2}/)?artist/"
        r"(?:[^/?#]+/)?(?:id)?([1-9][0-9]{0,18})/?(?:\?[^#]*)?"
    ),
    "yandex": re.compile(
        r"https://music\.yandex\.(?:ru|com|by|kz)/artist/([1-9][0-9]{0,16})"
        r"(?:/tracks|/albums)?/?(?:\?[^#]*)?"
    ),
    "jamendo": re.compile(
        r"https://(?:www\.)?jamendo\.com/(?:[a-z]{2}/)?artist/([1-9][0-9]{0,18})"
        r"(?:/[^/?#]+)?/?(?:\?[^#]*)?"
    ),
}
# The six-hour batch may start a little earlier than the previous fetch finished.
_TTL = timedelta(hours=5, minutes=45)
_RETRY = timedelta(minutes=15)
_FIELDS = ("artist_mbid", "artist", "artist_id", "source", "release_id", "title", "date")
_SCAN_FIELDS = ("artist_mbid", "source", "release_id", "title", "date")
_SCAN_LIMIT_PER_SOURCE = 125
_LOG = logging.getLogger(__name__)


def linked_artist_ids(artist: UUID, document: dict[str, Any]) -> dict[str, str]:
    if not artist.int or document.get("id") != str(artist):
        return {}
    links = active_artist_links(document.get("relations"))
    result = {}
    for source, pattern in _LINKS.items():
        ids = {m[1] for link in links if len(link) <= 2048 and (m := pattern.fullmatch(link))}
        if len(ids) == 1:  # Never choose between competing profiles by name or popularity.
            result[source] = ids.pop()
    # The fresh feed already uses the artist MBID. It never needs a profile URL or a name.
    result["listenbrainz"] = str(artist)
    return result


def _keys(row: ArtistRelease) -> list[tuple[str, str]]:
    keys = [("title", release_title(row.title))]
    if row.upc:
        keys.append(("barcode", row.upc.zfill(14)))
    if row.group:
        keys.append(("group", row.group))
    if row.source == "listenbrainz":
        keys.append(("edition", row.release_id))
    return keys


def _clusters(rows: list[ArtistRelease]) -> list[list[ArtistRelease]]:
    """One displayed card even when a third catalogue links two prior observations."""
    parent = list(range(len(rows)))
    seen: dict[tuple[str, str], int] = {}

    def root(index: int) -> int:
        while parent[index] != index:
            parent[index] = parent[parent[index]]
            index = parent[index]
        return index

    for index, row in enumerate(rows):
        for key in _keys(row):
            parent[root(seen.setdefault(key, index))] = index
    groups: dict[int, list[ArtistRelease]] = defaultdict(list)
    for index, row in enumerate(rows):
        groups[root(index)].append(row)
    return list(groups.values())


def _supplement(
    artist: UUID, name: str, candidates: list[ArtistRelease], today: date
) -> list[dict[str, object]]:
    # These groups are only for display. Never combine audio or rights by name.
    items = []
    records: dict[tuple[str, str], ArtistRelease] = {}
    for candidate in candidates:
        if candidate.date <= today.isoformat():
            records.setdefault((candidate.source, candidate.release_id), candidate)
    for group in _clusters(list(records.values())):
        # A reissue in a later month cannot make an old release new again. For
        # the same month prefer a precise day and an edition with MusicBrainz art.
        row = min(
            group,
            key=lambda x: (
                x.date[:7],
                -len(x.date),
                x.source != "listenbrainz",
                x.source != "apple",
                x.date,
                x.release_id,
            ),
        )
        item: dict[str, object] = {
            "artist_mbid": str(artist),
            "artist": name,
            "artist_id": row.artist_id,
            "source": row.source,
            "release_id": row.release_id,
            "title": row.title,
            "date": row.date,
            # Keep all translated titles, edition IDs and product codes private.
            "_aliases": sorted({key for alias in group for key in _keys(alias)}),
        }
        items.append(item)
    return sorted(items, key=lambda item: str(item["date"]), reverse=True)[:100]


def _visible(
    artist: UUID, overview: dict[str, object], extra: dict[str, object]
) -> list[dict[str, str]]:
    latest = overview.get("latest")
    page = overview.get("releases")
    baseline = page.get("items") if isinstance(page, dict) else None
    group_dates = overview.get("first_group_dates")
    today = datetime.now(UTC).date().isoformat()
    identities: dict[tuple[str, str], str] = {}
    for native in (latest, baseline):
        if not isinstance(native, list):
            continue
        for row in native:
            if not isinstance(row, dict):
                continue
            released = release_date(row.get("release_date"), year=True)
            if not released or released > today:
                continue
            keys = [("edition", row.get("release_id")), ("group", row.get("release_group_id"))]
            if isinstance(title := row.get("title"), str):
                keys.append(("title", release_title(title)))
            if isinstance(code := row.get("barcode"), str):
                keys.append(("barcode", code.zfill(14)))
            for key, value in keys:
                if isinstance(value, str) and value:
                    previous = identities.get((key, value))
                    if (
                        not previous
                        or older_edition(released, previous)
                        or released.startswith(previous)
                    ):
                        identities[key, value] = released
    rows = extra.get("items")
    if not isinstance(rows, list):
        return []
    visible = []
    for item in rows:
        if (
            not isinstance(item, dict)
            or item.get("artist_mbid") != str(artist)
            or item.get("source") not in (*_LINKS, "listenbrainz")
            or not all(isinstance(item.get(k), str) for k in _FIELDS)
        ):
            continue
        day = release_date(item.get("date"))
        if not day or day > today:
            continue
        # A bare year cannot replace a known month in the same year.
        aliases = [("title", release_title(item["title"]))]
        if isinstance(evidence := item.get("_aliases"), list):
            aliases.extend(
                (pair[0], pair[1])
                for pair in evidence
                if isinstance(pair, (tuple, list))
                and len(pair) == 2
                and all(isinstance(v, str) for v in pair)
            )
        if isinstance(group_dates, dict) and any(
            key == "group" and older_edition(release_date(group_dates.get(value), year=True), day)
            for key, value in aliases
        ):
            continue
        if any(
            (saved := identities.get(key)) and (len(saved) >= 7 or older_edition(saved, day))
            for key in aliases
        ):
            continue
        visible.append({k: item[k] for k in _FIELDS})
    return visible[:25]


def _scan_candidates(
    artist: UUID, candidates: list[ArtistRelease], today: date
) -> list[dict[str, str]]:
    """Keep distinct editions even when a native month or another title hides a card."""
    oldest = today - timedelta(days=6)
    seen: dict[str, set[str]] = defaultdict(set)
    hints = []
    for row in sorted(candidates, key=lambda x: x.date, reverse=True):
        day = precise_date(row.date)
        if not day or not oldest <= day <= today:
            continue
        identities = seen[row.source]
        if row.release_id in identities or len(identities) >= _SCAN_LIMIT_PER_SOURCE:
            continue
        identities.add(row.release_id)
        hints.append(
            {
                "artist_mbid": str(artist),
                "source": row.source,
                "release_id": row.release_id,
                "title": row.title,
                "date": row.date,
            }
        )
    return hints


class ArtistReleaseIndex:
    """A missing or stale supplement never blocks the MusicBrainz response."""

    def __init__(self, cache: CatalogPageCache, sources: ArtistReleaseSources) -> None:
        self.cache = cache
        self.sources = sources
        self._lock = Lock()
        self._active: set[UUID] = set()

    def _fetch(
        self, artist: UUID, lookup: Callable[[], dict[str, Any]], now: datetime
    ) -> dict[str, object]:
        document = lookup()
        if document.get("id") != str(artist):
            return {"items": []}
        name = document.get("name")
        if not isinstance(name, str) or not name.strip() or len(name) > 500:
            return {"items": []}
        candidates: list[ArtistRelease] = []
        retry = False
        for source, identity in linked_artist_ids(artist, document).items():
            try:
                rows = self.sources.releases(source, identity)
            except ReleaseSourceError as exc:
                retry |= exc.code not in ("missing_credentials", "credential_configuration_invalid")
                continue
            candidates.extend(
                row for row in rows if row.source == source and row.artist_id == identity
            )
        return {
            "items": _supplement(artist, name.strip(), candidates, now.date()),
            "scan_candidates": _scan_candidates(artist, candidates, now.date()),
            "retry": retry,
        }

    def supplement(
        self,
        artist: UUID,
        overview: dict[str, object],
        lookup: Callable[[], dict[str, Any]],
        schedule: Callable[[Callable[[], None]], None],
        *,
        scan: list[dict[str, str]] | None = None,
        background_slot: BoundedSemaphore | None = None,
    ) -> dict[str, object]:
        # Older pages have only grouped display cards and cannot support an edition scan.
        key = f"musicbrainz:linked-releases-v3:{artist}"
        saved = self.cache.saved(key)
        now = datetime.now(UTC)
        data, observed = saved if saved else ({}, datetime.min.replace(tzinfo=UTC))
        age = now - observed
        current = data if age < _TTL else {}
        visible = _visible(artist, overview, current)
        if scan is not None:
            # The API response below never contains these ungrouped observations.
            scan.clear()
            rows = current.get("scan_candidates")
            if isinstance(rows, list):
                scan.extend(
                    {key: row[key] for key in _SCAN_FIELDS}
                    for row in rows
                    if isinstance(row, dict)
                    and row.get("artist_mbid") == str(artist)
                    and row.get("source") in (*_LINKS, "listenbrainz")
                    and all(isinstance(row.get(k), str) for k in _SCAN_FIELDS)
                )
        result: dict[str, object] = {"external_releases": visible}
        if age < (_RETRY if data.get("retry") else _TTL):
            return result
        with self._lock:
            if artist in self._active:
                return {**result, "external_refreshing": True}
            if len(self._active) >= 8:
                return result
            self._active.add(artist)

        def refresh() -> None:
            admitted = background_slot is None or background_slot.acquire(blocking=False)
            try:
                # Skipped work must not populate the failure cache or leave the
                # artist marked active. A later poll can try again.
                if not admitted:
                    return
                # Finish the HTTP calls before acquiring a transactional cache lock.
                try:
                    fresh = self._fetch(artist, lookup, now)
                except MetadataProviderError:
                    fresh = {**current, "retry": True}
                self.cache.update(
                    key, lambda _: fresh, pending=lambda old: bool(old.get("retry")), ttl=_TTL
                )
            except Exception:
                # No third-party response, credentials, URL or artist identifier in logs.
                _LOG.warning("Supplementary release refresh unavailable")
            finally:
                if admitted and background_slot is not None:
                    background_slot.release()
                with self._lock:
                    self._active.discard(artist)

        try:
            schedule(refresh)
        except Exception:
            with self._lock:
                self._active.discard(artist)
            raise
        return {**result, "external_refreshing": True}

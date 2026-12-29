"""Bounded public discographies. A catalogue response supplies no audio permissions."""

import re
import time
from collections import defaultdict, deque
from collections.abc import Callable, Iterable, Iterator
from contextlib import closing, nullcontext
from dataclasses import dataclass
from datetime import UTC, datetime
from threading import Lock
from typing import Any
from urllib.parse import urlencode
from uuid import UUID

from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseHttp, ReleaseSourceError
from autplay.domain.artist_release_rules import older_edition, reissue_label, release_date
from autplay.domain.web_artwork import discography_url

_NUMBER = re.compile(r"[1-9][0-9]{0,18}")
_YANDEX = re.compile(r"[1-9][0-9]{0,16}")
_FRESH = "https://api.listenbrainz.org/1/explore/fresh-releases/"
_JAMENDO = "https://api.jamendo.com/v3.0/albums/"
_BUDGETS = {"apple": 20, "yandex": 60, "jamendo": 20, "listenbrainz": 4}


@dataclass(frozen=True, slots=True)
class ArtistRelease:
    source: str
    artist_id: str
    release_id: str
    title: str
    date: str
    upc: str | None = None
    track_count: int | None = None
    group: str | None = None


def _mbid(value: object) -> str | None:
    if isinstance(value, str) and len(value) == 36:
        try:
            identity = UUID(value)
        except ValueError:
            return None
        if identity.int and str(identity) == value:
            return value
    return None


def _number(value: object) -> str | None:
    if type(value) in (str, int) and _NUMBER.fullmatch(str(value)):
        return str(value)
    return None


def _date(value: object) -> str | None:
    if isinstance(value, str) and 11 < len(value) <= 35 and value[10] == "T":
        try:
            datetime.fromisoformat(value)
        except ValueError:
            return None
        value = value[:10]
    return release_date(value)


def _barcode(value: object) -> str | None:
    # Only use a complete, checksum-valid UPC/EAN as cross-catalogue evidence.
    if not isinstance(value, str) or not re.fullmatch(r"[0-9]{12,14}", value) or not int(value):
        return None
    total = sum(int(digit) * (3 if i % 2 else 1) for i, digit in enumerate(reversed(value)))
    return value if total % 10 == 0 else None


def _release(
    source: str,
    artist: str,
    identity: str | None,
    title: object,
    released: object,
    *,
    upc: object = None,
    count: object = None,
    group: str | None = None,
    first: object = None,
) -> ArtistRelease | None:
    day = _date(released)
    if not identity or not day or not isinstance(title, str) or not 1 <= len(title.strip()) <= 500:
        return None
    if not title.isprintable() or reissue_label(title):
        return None
    if older_edition(_date(first) or release_date(first, year=True), day):
        return None
    size = count if type(count) is int and 1 <= count <= 10_000 else None
    return ArtistRelease(source, artist, identity, title.strip(), day, _barcode(upc), size, group)


def _results(doc: dict[str, Any]) -> list[dict[str, Any]]:
    rows = doc.get("results")
    if not isinstance(rows, list) or not all(isinstance(item, dict) for item in rows):
        raise ReleaseSourceError("schema_invalid")
    return rows


def _apple(doc: dict[str, Any], artist: str) -> Iterator[ArtistRelease]:
    rows = _results(doc)
    if len(rows) > 51 or doc.get("resultCount") != len(rows):
        raise ReleaseSourceError("schema_invalid")
    if rows and (
        rows[0].get("wrapperType") != "artist" or _number(rows[0].get("artistId")) != artist
    ):
        raise ReleaseSourceError("artist_mismatch")
    for row in rows[1:]:
        if (
            row.get("wrapperType") != "collection"
            or row.get("collectionType") != "Album"
            or _number(row.get("artistId")) != artist
        ):
            continue
        if release := _release(
            "apple",
            artist,
            _number(row.get("collectionId")),
            row.get("collectionName"),
            row.get("releaseDate"),
            upc=row.get("upc"),
            count=row.get("trackCount"),
            first=row.get("originalReleaseDate"),
        ):
            yield release


def _jamendo(doc: dict[str, Any], artist: str) -> Iterator[ArtistRelease]:
    meta = doc.get("headers")
    rows = _results(doc)
    if (
        not isinstance(meta, dict)
        or meta.get("status") != "success"
        or meta.get("code") != 0
        or meta.get("results_count") != len(rows)
        or len(rows) > 50
    ):
        raise ReleaseSourceError("schema_invalid")
    for row in rows:
        if _number(row.get("artist_id")) != artist:
            continue
        if release := _release(
            "jamendo",
            artist,
            _number(row.get("id")),
            row.get("name"),
            row.get("releasedate"),
        ):
            yield release


def _credited(row: dict[str, Any], artist: str) -> bool:
    members = row.get("artists")
    return isinstance(members, list) and any(
        isinstance(m, dict) and not m.get("various") and _number(m.get("id")) == artist
        for m in members
    )


def _yandex(get: Callable[[str], dict[str, Any]], artist: str) -> Iterator[ArtistRelease]:
    # Use the same public discography and page bound as the collection importer.
    for page in range(12):
        data = get(discography_url(artist, page)).get("result")
        if not isinstance(data, dict) or not isinstance(pager := data.get("pager"), dict):
            raise ReleaseSourceError("schema_invalid")
        tracks = data.get("tracks")
        total = pager.get("total")
        if (
            type(total) is not int
            or total < 0
            or type(pager.get("page")) is not int
            or pager.get("page") != page
            or not isinstance(tracks, list)
            or len(tracks) != min(70, total - page * 70)
            or type(pager.get("perPage")) is not int
            or pager.get("perPage") not in (len(tracks), 70)
        ):
            raise ReleaseSourceError("schema_invalid")
        for track in tracks:
            if not isinstance(track, dict) or not _credited(track, artist):
                continue
            albums = track.get("albums")
            if not isinstance(albums, list) or len(albums) > 32:
                continue
            for row in albums:
                if not isinstance(row, dict) or not _credited(row, artist):
                    continue
                if row.get("type") == "compilation" or reissue_label(row.get("version")):
                    continue
                if release := _release(
                    "yandex",
                    artist,
                    _number(row.get("id")),
                    row.get("title"),
                    row.get("releaseDate"),
                    upc=row.get("upc"),
                    count=row.get("trackCount"),
                    first=row.get("originalReleaseDate"),
                ):
                    yield release
        if total <= 70 * (page + 1):
            break


def _listenbrainz(doc: dict[str, Any]) -> dict[str, list[ArtistRelease]]:
    payload = doc.get("payload")
    rows = payload.get("releases") if isinstance(payload, dict) else None
    if not isinstance(rows, list) or len(rows) > 12_000:
        raise ReleaseSourceError("schema_invalid")
    by_artist: dict[str, list[ArtistRelease]] = defaultdict(list)
    for row in rows:
        if not isinstance(row, dict):
            continue
        credits = row.get("artist_mbids")
        if not isinstance(credits, list) or not 1 <= len(credits) <= 20:
            continue
        if row.get("release_group_primary_type") not in ("Album", "EP", "Single"):
            continue
        secondary = row.get("release_group_secondary_type")
        if secondary == "Compilation" or (
            isinstance(secondary, list) and "Compilation" in secondary
        ):
            continue
        for artist in {_mbid(identity) for identity in credits}:
            if artist and (
                release := _release(
                    "listenbrainz",
                    artist,
                    _mbid(row.get("release_mbid")),
                    row.get("release_name"),
                    row.get("release_date"),
                    group=_mbid(row.get("release_group_mbid")),
                    first=row.get("first_release_date"),
                )
            ):
                by_artist[artist].append(release)
    return dict(by_artist)


class ArtistReleaseSources:
    """Share one instance per process. No user tokens, audio or outbound name search."""

    def __init__(
        self,
        http: ReleaseHttp | None = None,
        *,
        jamendo_client_id: str | None = None,
        yandex_enabled: bool = True,
        country: str = "US",
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if not re.fullmatch("[a-zA-Z]{2}", country):
            raise ValueError("invalid_market")
        self._http = http
        self._jamendo = jamendo_client_id
        self._yandex_enabled = yandex_enabled
        self._country = country.upper()
        self._clock = clock
        self._lock = Lock()
        self._blocked: dict[str, float] = {}
        self._times: dict[str, deque[float]] = defaultdict(deque)
        self._feed_lock = Lock()
        self._feed: dict[str, list[ArtistRelease]] = {}
        self._expires = 0.0

    def _reserve(self, source: str) -> None:
        with self._lock:
            now = self._clock()
            times = self._times[source]
            while times and times[0] <= now - 60:
                times.popleft()
            until = self._blocked.get(source, 0.0)
            if len(times) >= _BUDGETS[source]:
                until = max(until, times[0] + 60)
            if now < until:
                raise ReleaseSourceError("rate_limited", retry_after=int(until - now) + 1)
            times.append(now)

    def _lookup(self, source: str, artist: str, http: ReleaseHttp) -> Iterable[ArtistRelease]:
        def get(url: str) -> dict[str, Any]:
            self._reserve(source)
            # Only a provider response can extend its cooldown, never a local retry.
            try:
                return http.json(url)
            except ReleaseSourceError as error:
                if error.code in ("rate_limited", "temporarily_unavailable"):
                    with self._lock:
                        self._blocked[source] = max(
                            self._blocked.get(source, 0), self._clock() + error.retry_after
                        )
                raise

        if source == "apple":
            params = urlencode(
                dict(id=artist, entity="album", sort="recent", country=self._country, limit=50)
            )
            return _apple(get("https://itunes.apple.com/lookup?" + params), artist)
        if source == "yandex":
            return _yandex(get, artist)
        if source == "jamendo":
            params = urlencode(
                dict(
                    client_id=self._jamendo,
                    artist_id=artist,
                    format="json",
                    order="releasedate_desc",
                    limit=50,
                )
            )
            return _jamendo(get(_JAMENDO + "?" + params), artist)
        # One public weekly feed shared by every artist. Never send listening histories.
        with self._feed_lock:
            if self._clock() >= self._expires:
                params = urlencode(
                    dict(
                        release_date=datetime.now(UTC).date().isoformat(),
                        past="true",
                        future="false",
                        days=7,
                    )
                )
                self._feed = _listenbrainz(get(_FRESH + "?" + params))
                self._expires = self._clock() + 5.5 * 3600
            return self._feed.get(artist, ())

    def releases(self, source: str, artist_id: str) -> list[ArtistRelease]:
        if not isinstance(artist_id, str) or source not in _BUDGETS:
            raise ReleaseSourceError("invalid_artist")
        if source == "listenbrainz":
            if not _mbid(artist_id):
                raise ReleaseSourceError("invalid_artist")
            with self._feed_lock:
                if self._clock() < self._expires:
                    return self._unique(self._feed.get(artist_id, ()))
        elif not (_YANDEX if source == "yandex" else _NUMBER).fullmatch(artist_id):
            raise ReleaseSourceError("invalid_artist")
        if source == "yandex" and not self._yandex_enabled:
            return []
        if source == "jamendo":
            if not self._jamendo:
                raise ReleaseSourceError("missing_credentials")
            if not re.fullmatch(r"[A-Za-z0-9_-]{4,100}", self._jamendo):
                raise ReleaseSourceError("credential_configuration_invalid")
        transport = (
            nullcontext(self._http)
            if self._http is not None
            else closing(PublicReleaseHttp(max_requests=12, artist_lookup=True))
        )
        with transport as http:
            return self._unique(self._lookup(source, artist_id, http))

    @staticmethod
    def _unique(rows: Iterable[ArtistRelease]) -> list[ArtistRelease]:
        unique: dict[str, ArtistRelease] = {}
        for row in rows:
            unique.setdefault(row.release_id, row)
        return sorted(unique.values(), key=lambda item: item.date, reverse=True)

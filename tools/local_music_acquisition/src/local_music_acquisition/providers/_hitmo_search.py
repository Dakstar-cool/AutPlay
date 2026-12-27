"""Parse public Hitmo HTML without executing page code or exporting media addresses."""

from __future__ import annotations

import json
import re
import time
from dataclasses import dataclass, field
from html.parser import HTMLParser
from urllib.parse import quote, urlencode

import requests

from ..acquisition_policy import MAX_TRACK_SECONDS, track_duration_allowed
from ..matching import (
    hitmo_match_rank,
    latin_search_text,
    normalize,
    recording_identity,
    reference_spelling,
    roman_artist,
)
from ..recording import TOLERANCE, duration_support

Row = dict[str, object]
_DOWNLOAD_HOSTS = {
    "https://rus.hitmos.fm": ("dw1.hitmos.fm", "dw2.hitmos.fm"),
    "https://music.hitmo.net": ("d1.hitmo.net",),
}


@dataclass(frozen=True)
class Download:
    url: str = field(repr=False)
    size: int | None
    track_id: int | None = field(default=None, repr=False, compare=False)


def allowed_download(origin: str, url: str) -> bool:
    # Hitmo's opaque attachment names can contain literal slashes. Match the
    # complete URL, disallowing dot segments, escaped paths, ports and queries.
    return any(
        re.fullmatch(
            r"https://" + re.escape(host) + r"/[A-Za-z0-9_+-][A-Za-z0-9_+/-]{0,511}={0,2}\.mp3",
            url,
        )
        for host in _DOWNLOAD_HOSTS.get(origin, ())
    )


_MAX_BYTES = 2 * 1024 * 1024
_VOID = frozenset(
    [
        "area",
        "base",
        "br",
        "col",
        "embed",
        "hr",
        "img",
        "input",
        "link",
        "meta",
        "param",
        "source",
        "track",
        "wbr",
    ]
)
_HEADINGS = frozenset(["h1", "h2", "h3", "h4", "h5", "h6"])


@dataclass(frozen=True)
class SearchSite:
    origin: str
    rows: str
    title: str
    artist: str
    duration: str
    download: str
    empty_page: str
    query_in_path: bool = False
    download_popup_domain: str | None = None

    def search_url(self, query: str) -> str:
        if self.query_in_path:
            return f"{self.origin}/search/{quote(query.lower(), safe='')}"
        return f"{self.origin}/search?{urlencode({'q': query})}"


def queries(artist: str, title: str) -> tuple[str, ...]:
    original = f"{title} {artist}"
    alternate = latin_search_text(normalize(f"{artist} {title}"))
    return (original, alternate) if alternate and alternate != original.casefold() else (original,)


def reference_queries(artist: str, title: str) -> tuple[str, ...]:
    """One bounded fallback for punctuation, alternate script or a short artist name."""
    base = queries(artist, title)
    latin = roman_artist(artist)
    if re.fullmatch(r"[a-zA-Z]{1,5}(?:[./][a-zA-Z]{1,5})+\.?", artist):
        extra = re.sub(r"[./]", "", artist) + " " + title
    elif latin and len(latin) >= 6 and re.search(r"[\u0410-\u044fёЁ]", title):
        extra = latin + " " + title
    elif len(normalize(artist)) <= 4 and len(normalize(title)) >= 6:
        extra = title
    else:
        return base
    return (*base, extra) if extra.casefold() not in {q.casefold() for q in base} else base


def reference_candidates(rows: list[Row], artist: str, title: str, expected: float) -> list[Row]:
    """Additional HTTP candidates. A shortened card needs positive ID3 evidence."""
    spellings: list[Row] = []
    shortened: list[Row] = []
    words = normalize(title).split()
    for row in rows:
        seconds = row.get("duration_seconds")
        if (
            row.get("version")
            or type(seconds) is not int
            or seconds < 10
            or not track_duration_allowed(seconds, expected)
            or abs(seconds - expected) > TOLERANCE
        ):
            continue
        by, name = str(row["artist"]), str(row["title"])
        if reference_spelling(artist, title, by, name):
            # Compare embedded credits against the explicit collaboration, even
            # if the card and the tag use two different ambiguous separators.
            if len(recording_identity(artist, "")[0]) > 1:
                row = dict(row, verify_artist=artist)
            spellings.append(row)
        elif (
            len(words) == 2
            and len(words[0]) >= 5
            and len(words[1]) >= 4
            and normalize(by) == normalize(artist)
            and normalize(name) == words[0]
            and re.fullmatch(r"[\u0410-\u044fёЁ ]+", title)
        ):
            shortened.append(dict(row, verify_title=title))

    def quality(row: Row) -> tuple[int, float]:
        rate = row.get("bitrate_kbps")
        duration = row["duration_seconds"]
        assert isinstance(duration, int)
        return (
            rate if type(rate) is int and 8 <= rate <= 4096 else 0,
            -abs(duration - expected),
        )

    return sorted(spellings, key=quality, reverse=True) + sorted(
        shortened, key=quality, reverse=True
    )


def nearby(rows: list[Row], artist: str, title: str, expected: float) -> list[Row]:
    """Screen cards only. A second, verified time is required to accept the file."""
    return [
        row
        for row in rows
        if type(sec := row.get("duration_seconds")) is int
        and 10 <= sec <= MAX_TRACK_SECONDS
        and TOLERANCE < abs(sec - expected) <= 4.5
        and not row.get("version")
        and hitmo_match_rank(artist, title, str(row["artist"]), str(row["title"])) == 2
    ]


def select(rows: list[Row], artist: str, title: str, expected: float | None) -> Row | None:
    matches = ranked(rows, artist, title, expected)
    return matches[0] if matches else None


def ranked(rows: list[Row], artist: str, title: str, expected: float | None) -> list[Row]:
    """Filter by credits, version and duration, then prefer quality within that edition."""
    choices: list[tuple[tuple[int, int, float], Row]] = []
    for row in rows:
        rank = hitmo_match_rank(artist, title, str(row["artist"]), str(row["title"]))
        if not rank or row.get("version"):
            continue
        duration = row.get("duration_seconds")
        if type(duration) is int and (
            duration < 10 or not track_duration_allowed(duration, expected)
        ):
            continue
        delta = 0.0
        if expected is not None:
            if type(duration) is not int or abs(duration - expected) > TOLERANCE:
                continue
            delta = abs(duration - expected)
        rate = row.get("bitrate_kbps")
        kbps = rate if type(rate) is int and 8 <= rate <= 4096 else 0
        choices.append(((rank, kbps, -delta), row))
    if not choices:
        return []
    strongest = max(key[0] for key, _ in choices)
    choices = [(key, row) for key, row in choices if key[0] == strongest]
    if (
        strongest == 1
        and len({recording_identity(str(row["artist"]), str(row["title"])) for _, row in choices})
        > 1
    ):
        return []
    if expected is None:
        # A duration supported by most exact matches beats an isolated first row.
        # Without consensus preserve the first edition, even if another is higher bitrate.
        values = [float(t) for _, row in choices if type(t := row.get("duration_seconds")) is int]
        reference = duration_support(values)
        if reference is None:
            first = choices[0][1]
            seconds = first.get("duration_seconds")
            if type(seconds) is not int:
                return [first]
            reference = float(seconds)
        choices = [
            (key, row)
            for key, row in choices
            if type(duration := row.get("duration_seconds")) is int
            and abs(duration - reference) <= TOLERANCE
        ]
    return [row for _, row in sorted(choices, key=lambda pair: pair[0], reverse=True)]


def _track_data(script: str) -> list[object]:
    # The complete response is byte-limited. Never execute embedded page code.
    prefix = "self.__next_f.push("
    script = script.strip().removesuffix(";")
    if not script.startswith(prefix) or not script.endswith(")") or "duration" not in script:
        return []
    try:
        envelope = json.loads(script[len(prefix) : -1])
        if not isinstance(envelope, list) or len(envelope) != 2 or not isinstance(envelope[1], str):
            return []
        text = envelope[1]
        start = text.find('"list":[{"id":')
        if start >= 0:
            items, _ = json.JSONDecoder().raw_decode(text, start + len('"list":'))
            if isinstance(items, list):
                return items
    except (ValueError, RecursionError):
        pass
    return []


class _Results(HTMLParser):
    def __init__(self, site: SearchSite, limit: int | None) -> None:
        super().__init__()
        self.site = site
        self.limit = limit
        self.stack: list[str] = []
        self.skip = 0
        self.section = ""
        self.headings = 0
        self.heading: list[str] = []
        self.group = 0
        self.row_depth = 0
        self.position = 0
        self.fields: dict[str, list[str]] = {}
        self.field = ""
        self.field_depth = 0
        self.rows: list[Row] = []
        self.controls: dict[int, int] = {}
        self.downloads: dict[int, Download] = {}
        self.hints: list[object] = []
        self.empty = False
        self.has_list = False

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag in _VOID:
            return
        if len(self.stack) >= 128:
            raise ValueError("nesting_limit")
        self.stack.append(tag)
        if self.skip:
            return
        attributes = dict(attrs)
        style = (attributes.get("style") or "").lower().replace(" ", "")
        if (
            tag in {"template", "noscript", "style"}
            or "hidden" in attributes
            or attributes.get("aria-hidden") == "true"
            or "display:none" in style
            or "visibility:hidden" in style
        ):
            self.skip = len(self.stack)
            return
        classes = (attributes.get("class") or "").split()
        if tag in _HEADINGS:
            self.heading = []
            if self.section and tag <= self.section:
                self.section = ""
        if self.site.empty_page and (
            self.site.empty_page[1:] in classes or "search-page__empty" in classes
        ):
            self.empty = True
        if "track-list" in classes:
            self.has_list = True
            self.group = len(self.stack)
        if not self.section or (
            self.limit is not None and self.position >= self.limit and not self.row_depth
        ):
            return
        if self.site.rows.split()[-1][1:] in classes and (self.group or self.site.query_in_path):
            if self.row_depth:
                raise ValueError("nested_row")
            self.position += 1
            self.row_depth = len(self.stack)
            self.fields = {}
        elif self.row_depth:
            if (
                tag == "button"
                and self.site.download.startswith("button.")
                and self.site.download.removeprefix("button.") in classes
                and "disabled" not in attributes
                and attributes.get("aria-disabled") != "true"
            ):
                self.controls[self.position] = self.controls.get(self.position, 0) + 1
            for name in ("artist", "title", "duration"):
                if getattr(self.site, name)[1:] in classes and name not in self.fields:
                    self.field, self.field_depth = name, len(self.stack)
                    self.fields[name] = []
                    break

    def handle_data(self, data: str) -> None:
        if self.skip or not self.stack:
            return
        if self.stack[-1] == "script":
            if not self.hints:
                self.hints = _track_data(data)
        elif self.field:
            self.fields[self.field].append(data)
        elif any(tag in _HEADINGS for tag in self.stack):
            self.heading.append(data)

    def handle_endtag(self, tag: str) -> None:
        if tag in _VOID or not self.stack:
            return
        if self.stack[-1] != tag:
            raise ValueError("unbalanced_markup")
        depth = len(self.stack)
        self.stack.pop()
        if self.skip:
            if depth == self.skip:
                self.skip = 0
            return
        if tag in _HEADINGS and "".join(self.heading).strip().casefold() in {
            "tracks",
            "\u0442\u0440\u0435\u043a\u0438",
        }:
            self.headings += 1
            self.section = tag
        if depth == self.group:
            self.group = 0
        if depth == self.field_depth:
            self.field_depth, self.field = 0, ""
        if depth == self.row_depth:
            self.row_depth = 0
            values = {k: " ".join("".join(v).split()) for k, v in self.fields.items()}
            if not values.get("artist") or not values.get("title"):
                raise ValueError("incomplete_row")
            duration = values.get("duration", "")
            seconds = None
            if re.fullmatch(r"\d{1,2}(?::[0-5]\d){1,2}", duration):
                seconds = 0
                for part in duration.split(":"):
                    seconds = seconds * 60 + int(part)
            self.rows.append(
                dict(
                    position=self.position,
                    artist=values["artist"],
                    title=values["title"],
                    duration_seconds=seconds or None,
                )
            )

    def result(self) -> tuple[str, list[Row]]:
        if self.row_depth or self.stack or self.headings > 1:
            return "result_structure_unsupported", []
        if not self.rows:
            if self.empty and not self.has_list:
                return "exact_match_not_found", []
            return "result_structure_unsupported", []
        for i, row in enumerate(self.rows):
            if i >= len(self.hints):
                break
            info = self.hints[i]
            if not isinstance(info, dict):
                continue
            if (
                info.get("artist") != row["artist"]
                or info.get("title") != row["title"]
                or type(info.get("duration")) is not int
                or info["duration"] != row["duration_seconds"]
            ):
                continue
            if info.get("version"):
                row["version"] = True
                continue
            if isinstance(info.get("image"), str):
                row["search_image"] = info["image"]
            rate = info.get("bitrate")
            if type(rate) is int and 8 <= rate <= 4096:
                row["bitrate_kbps"] = rate
            url, size = info.get("download"), info.get("size")
            if (
                self.controls.get(i + 1) == 1
                and type(info.get("id")) is int
                and info["id"] > 0
                and not info.get("version")
                and isinstance(url, str)
                and allowed_download(self.site.origin, url)
                and (size is None or (type(size) is int and size > 0))
            ):
                self.downloads[i + 1] = Download(url, size, info["id"])
        return "ok", self.rows


def parse(
    body: bytes, site: SearchSite, limit: int | None, downloads: dict[int, Download] | None = None
) -> tuple[str, list[Row]]:
    if downloads is not None:
        downloads.clear()
    parser = _Results(site, limit)
    try:
        parser.feed(body.decode("utf-8-sig"))
        parser.close()
    except (ValueError, AssertionError):
        return "result_structure_unsupported", []
    status, rows = parser.result()
    if downloads is not None and status == "ok":
        downloads.update(parser.downloads)
    return status, rows


class SearchClient:
    def __init__(self) -> None:
        self.downloads: dict[int, Download] = {}
        self.session = requests.Session()
        self.session.trust_env = False
        self.session.headers.update({"Accept": "text/html"})

    def close(self) -> None:
        self.downloads.clear()
        self.session.close()

    def search(
        self, site: SearchSite, query: str, limit: int | None, timeout: float
    ) -> tuple[str, list[Row]]:
        self.downloads.clear()
        start = time.monotonic()
        try:
            self.session.cookies.clear()
            with self.session.get(
                site.search_url(query), timeout=timeout, allow_redirects=False, stream=True
            ) as response:
                if response.status_code in {401, 403, 429}:
                    return "search_access_restricted", []
                if site.query_in_path and response.status_code == 404:
                    return "exact_match_not_found", []
                if response.status_code != 200:
                    return "search_http_error", []
                if (
                    response.headers.get("Content-Type", "").split(";")[0].strip().lower()
                    != "text/html"
                ):
                    return "search_response_invalid", []
                data = bytearray()
                for chunk in response.iter_content(64 * 1024):
                    if time.monotonic() - start > timeout:
                        return "results_timeout", []
                    if len(data) + len(chunk) > _MAX_BYTES:
                        return "search_response_too_large", []
                    data.extend(chunk)
            return parse(bytes(data), site, limit, self.downloads)
        except requests.RequestException:
            return "results_timeout", []
        finally:
            self.session.cookies.clear()

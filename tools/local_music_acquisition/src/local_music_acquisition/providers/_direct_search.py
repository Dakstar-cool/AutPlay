"""Parse public search forms and displayed result rows without executing page code."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from html.parser import HTMLParser
from urllib.parse import unquote, urljoin, urlsplit

from ..acquisition_policy import track_duration_allowed
from ..models import PlaylistItem, ProviderMiss

ORIGINS = {
    "zvyki": "https://zvyki.com",
    "zvukofon": "https://muz.zvukofon.com",
    "lightaudio": "https://web.ligaudio.ru",
    "morsmusic": "https://ruo.morsmusic.org",
}
# Row, artist, title, time, visible download action.
_LAYOUTS = {
    "zvyki": ("track", "cartist", "ctitle", "", "playlist-down"),
    "zvukofon": (
        "topcharts__item",
        "topcharts__item-title-artist",
        "topcharts__item-title-track",
        "topcharts__item-info-time_total",
        "topcharts__item-info-btn_download",
    ),
    "lightaudio": ("item", "autor", "title", "d", "down"),
    "morsmusic": ("track", "media-artist", "media-name", "track__fulltime", "track-download"),
}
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


@dataclass(frozen=True)
class Result:
    artist: str
    title: str
    seconds: int
    href: str = field(repr=False)
    image: str | None = field(default=None, repr=False, compare=False)


def _identity(value: str) -> str:
    return " ".join(value.casefold().split())


def safe_url(source: str, link: str, *, kind: str) -> str | None:
    """Only public HTTPS routes belonging to the selected source. No generic URL fallback."""
    if link.startswith("//") and not link.startswith("///"):
        link = "https:" + link
    if (
        not link
        or len(link) > 4096
        or link.startswith("//")
        or re.search(r"[\x00-\x1f\x7f\\]", link)
    ):
        return None
    try:
        raw = urlsplit(link)
        if raw.fragment or raw.username or raw.password or raw.port is not None:
            return None
        if raw.scheme and (raw.scheme != "https" or not raw.netloc):
            return None
        path = unquote(raw.path)
        if re.search(r"[\x00-\x1f\x7f\\]", path) or any(p in {".", ".."} for p in path.split("/")):
            return None
        url = urljoin(ORIGINS[source] + "/", link)
        parsed = urlsplit(url)
        if parsed.scheme != "https" or parsed.netloc != parsed.hostname:
            return None
        host = parsed.netloc
        same = host == urlsplit(ORIGINS[source]).hostname
        if kind == "attachment_redirect":
            # Only an actual download response may delegate to a storage host.
            # Never accept it as a search result, a page, or a redirect chain.
            if (
                not raw.scheme
                or parsed.query
                or "%" in path
                or path.count("/") != parsed.path.count("/")
                or not path.lower().endswith(".mp3")
            ):
                return None
            if source == "morsmusic" and host == "deliciouscranberry.com":
                return url if re.fullmatch(r"/load/[^/]+/[^/]+", path) else None
            if source == "zvukofon" and re.fullmatch(r"nc[1-9][0-9]?\.deliciouspumpkin\.com", host):
                return url if re.fullmatch(r"/[^/]+/get/[^/]+/[^/]+/[^/]+", path) else None
            return None
        if kind == "search":
            prefixes = {
                "zvyki": "/search/",
                "morsmusic": "/search/",
                "zvukofon": "/music/",
                "lightaudio": "/mp3/",
            }
            return url if same and parsed.path.startswith(prefixes[source]) else None
        if kind == "detail":
            return (
                url
                if source == "zvyki" and same and re.fullmatch(r"/song/[0-9]+/[^/]+/?", parsed.path)
                else None
            )
        if kind != "audio":
            return None
        if source == "zvyki":
            allowed = host == "data.zvyki.com" and parsed.path.startswith("/file/")
        elif source == "lightaudio":
            allowed = bool(
                re.fullmatch(r"storage[0-9]+\.lightaudio\.ru", host)
            ) and parsed.path.startswith("/dm/")
        elif source == "morsmusic":
            allowed = same and parsed.path.startswith("/load/")
        else:
            allowed = same and parsed.path.startswith("/dl/")
        return url if allowed and len(parsed.path.split("/")[-1]) > 0 else None
    except (ValueError, UnicodeError):
        return None


class SearchPage(HTMLParser):
    def __init__(self, source: str):
        super().__init__()
        self.source = source
        self.row, self.artist, self.title, self.clock, self.button = _LAYOUTS[source]
        self.stack: list[tuple[str, str | None]] = []
        self.labels: dict[str, list[str]] = {}
        self.links: list[str] = []
        self.rows: list[Result] = []
        self.image: str | None = None
        self.seen = 0
        self.empty = False
        self.form = False
        self.query_field: str | None = None

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        d = dict(attrs)
        if self.source == "zvukofon":
            if tag == "form":
                self.form = (
                    d.get("action") in {"/music", "/music/"}
                    and (d.get("method") or "").lower() == "post"
                )
            if self.form and tag == "input" and d.get("type") in {"search", "text", None}:
                name = d.get("name") or ""
                if re.fullmatch("[a-zA-Z][a-zA-Z_]{0,30}", name):
                    self.query_field = name
        if self.stack and not self.image:
            if self.source == "lightaudio" and tag == "img":
                self.image = d.get("data-src") or d.get("src")
            elif self.source == "morsmusic" and (style := d.get("style")):
                match = re.search(r"""url\(['"]?(https://avatars\.musmore\.com/[^'")]+)""", style)
                if match:
                    self.image = match[1]
        if tag in _VOID:
            return
        names = (d.get("class") or "").split()
        if not self.stack:
            if self.row not in names or (
                self.source == "lightaudio" and d.get("itemprop") != "track"
            ):
                return
            self.seen += 1
            self.image = None
            if self.source == "zvukofon" and (meta := d.get("data-musmeta")) and len(meta) < 8192:
                try:
                    record = json.loads(meta)
                except (ValueError, RecursionError):
                    record = None
                if isinstance(record, dict) and isinstance(record.get("img"), str):
                    # The background image in this row is the performer's portrait.
                    picture = record["img"]
                    if picture.startswith(("/cover/", "/covers/")):
                        self.image = ORIGINS[self.source] + picture
            self.stack.append((tag, None))
            self.links = []
            self.labels = {"artist": [], "title": [], "seconds": []}
            return
        if len(self.stack) >= 64 or self.seen > 250:
            raise ValueError("invalid_result_layout")
        label = self.stack[-1][1]
        if tag == "a" and self.button in names and d.get("href"):
            self.links.append(d.get("href") or "")
        if tag in {"script", "style", "svg"} or (self.source == "zvyki" and label == "seconds"):
            label = None
        elif self.source == "zvyki" and tag == "em":
            label = "seconds"
        elif self.source != "lightaudio" or tag == "span":
            if self.artist in names:
                label = "artist"
            elif self.title in names:
                label = "title"
            elif self.clock in names:
                label = "seconds"
        self.stack.append((tag, label))

    def handle_data(self, data: str) -> None:
        if self.stack:
            if (label := self.stack[-1][1]) is not None:
                self.labels[label].append(data)
        elif re.fullmatch(
            r"(?:по вашему запросу )?(?:ничего не найдено|нет результатов|no results|"
            r"песни не найдены)[.!]?",
            " ".join(data.split()),
            re.I,
        ):
            self.empty = True

    def handle_endtag(self, tag: str) -> None:
        if tag == "form":
            self.form = False
        if not self.stack or self.stack[-1][0] != tag:
            return
        self.stack.pop()
        if self.stack or len(self.links) != 1:
            return
        values = {k: " ".join("".join(v).split()) for k, v in self.labels.items()}
        artist, title, clock = values["artist"], values["title"], values["seconds"]
        if not all(0 < len(s) <= 500 and s.isprintable() for s in (artist, title)):
            return
        if not re.fullmatch(r"[0-9]{1,3}:[0-5][0-9]", clock):
            return
        minutes, seconds = map(int, clock.split(":"))
        self.rows.append(Result(artist, title, minutes * 60 + seconds, self.links[0], self.image))

    def select(self, item: PlaylistItem) -> Result:
        if self.empty:
            raise ProviderMiss(self.source, "exact_match_not_found")
        matches = [
            row
            for row in self.rows
            if _identity(row.artist) == _identity(item.artist)
            and _identity(row.title) == _identity(item.title)
        ]
        if not matches:
            raise ProviderMiss(self.source, "exact_match_not_found")
        expected = item.expected_duration_seconds
        valid = {
            row.href: row
            for row in matches
            if track_duration_allowed(row.seconds, expected)
            and (expected is None or abs(row.seconds - expected) <= 2)
        }
        if not valid:
            raise ProviderMiss(self.source, "reference_duration_mismatch")
        if len(valid) != 1:
            raise ProviderMiss(self.source, "ambiguous_match")
        return next(iter(valid.values()))


class DetailPage(HTMLParser):
    """Zvyki's search button targets an HTML recording page, not an audio file."""

    def __init__(self, selected: Result):
        super().__init__()
        self.selected = selected
        self.links: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        d = dict(attrs)
        if tag != "a" or "onesongblock-download" not in (d.get("class") or "").split():
            return
        if _identity(d.get("data-artist") or "") != _identity(self.selected.artist):
            return
        if _identity(d.get("data-title") or "") != _identity(self.selected.title):
            return
        self.links.append(d.get("href") or "")

"""Read only visible chart labels. Links, media attributes and scripts are never followed."""

from __future__ import annotations

import hashlib
import re
from html.parser import HTMLParser

from autplay.adapters.release_source_http import ReleaseSourceError
from autplay.domain.popular_releases import ReleaseSignal, ReleaseTrack, normalized

# Row, artist, title, duration. Zvyki places the time in direct text inside <em>.
_LAYOUT = {
    "zvyki": ("track", "cartist", "ctitle", ""),
    "zvukofon": (
        "topcharts__item",
        "topcharts__item-title-artist",
        "topcharts__item-title-track",
        "topcharts__item-info-time_total",
    ),
    "lightaudio": ("item", "autor", "title", "d"),
    "morsmusic": ("track", "media-artist", "media-name", "track__fulltime"),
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


class _Chart(HTMLParser):
    def __init__(self, source: str, limit: int):
        super().__init__()
        self.source = source
        self.limit = limit
        self.row, *self.fields = _LAYOUT[source]
        self.stack: list[tuple[str, int | None]] = []
        self.labels: list[list[str]] = []
        self.tracks: dict[str, ReleaseTrack] = {}
        self.rank = 0

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag in _VOID or len(self.tracks) >= self.limit:
            return
        values = dict(attrs)
        names = (values.get("class") or "").split()
        if not self.stack:
            if self.row not in names or (
                self.source == "lightaudio" and values.get("itemprop") != "track"
            ):
                return
            self.rank += 1
            self.labels = [[], [], []]
            self.stack.append((tag, None))
            return
        if len(self.stack) >= 64:
            raise ReleaseSourceError("schema_invalid")
        field = self.stack[-1][1]
        if self.source == "zvyki" and tag == "em":
            field = 2
        elif tag in {"script", "style", "svg"} or (self.source == "zvyki" and field == 2):
            field = None
        else:
            for index, name in enumerate(self.fields):
                if name in names and (self.source != "lightaudio" or tag == "span"):
                    field = index
        self.stack.append((tag, field))

    def handle_endtag(self, tag: str) -> None:
        if not self.stack or self.stack[-1][0] != tag:
            return
        self.stack.pop()
        if self.stack:
            return
        artist, title, clock = (" ".join("".join(parts).split()) for parts in self.labels)
        if not re.fullmatch(r"[0-9]{1,2}:[0-5][0-9]", clock):
            return
        minutes, seconds = map(int, clock.split(":"))
        identity = "\n".join((normalized(artist), normalized(title), clock))
        key = hashlib.sha256(identity.encode()).hexdigest()
        try:
            track = ReleaseTrack(
                artist,
                title,
                f"{self.source}:{key}",
                (ReleaseSignal(self.source, self.source, rank=self.rank),),
                duration_ms=(minutes * 60 + seconds) * 1000,
            )
        except ValueError:
            return
        self.tracks.setdefault(key, track)

    def handle_data(self, data: str) -> None:
        if self.stack and (index := self.stack[-1][1]) is not None:
            self.labels[index].append(data)


def chart_tracks(source: str, html: str, limit: int) -> list[ReleaseTrack]:
    parser = _Chart(source, limit)
    parser.feed(html)
    parser.close()
    if not parser.tracks:
        raise ReleaseSourceError("schema_invalid")
    return list(parser.tracks.values())

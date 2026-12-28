"""Recognize qualified version labels without treating song titles as version tags."""

import re
import unicodedata
from collections.abc import Mapping
from functools import lru_cache
from pathlib import Path

from autplay.domain.featured_artists import featured_names, primary_credit

KINDS = {"COVER", "REMIX", "LIVE"}

# Distinguish version annotations from titles and credits such as "Cover Me",
# "Undercover" and "feat. Cover Drive". Fold lookalikes only inside marker words.
_EN = re.compile(r"\b[cс][\s./-]*[oо0][\s./-]*v[\s./-]*[eе][\s./-]*r\b", re.I)  # noqa: RUF001
_RU = re.compile(r"\b[кk][\s./-]*[аa][\s./-]*[вb][\s./-]*[еe][\s./-]*[рp]\b", re.I)  # noqa: RUF001
_COVER = re.compile(
    r"\b(?:кавер(?:ы|ов|ом|ная|ный|ное|версия|версии)?|перепев(?:ка)?|covers|"
    r"перепел[аи]?|перепето|перепевает|перепо[её]м|"
    r"originally (?:performed |recorded |sung |released )?by|covered by|"
    r"cover[ -]?(?:by|of|version|song)|covering the song|трибьют[аы]?|трибут|"
    r"(?:по[её]т|исполняет) (?:хит|песню) группы)\b"
    r"|\bcover\s*[.!]*(?:[])]|$)"
    r"|(?:[\[(|:\u2013\u2014-]|#)\s*cover\b(?! (?:art|design|me|girl|drive)\b)"
    r"|\b(?:acoustic|piano|guitar|vocal|metal|rock|instrumental|female|male|drum) cover\b"
    r"|\btribute to\b"
    r"|(?:[\[(|:]|\s[-\u2013\u2014])\s*(?:orig(?:inal)?\.? by|orig\.|"
    r"в оригинале|оригинал:|песня (?:группы|исполнителя)|на мотив песни)\s*\w",
    re.I,
)
# Descriptions also contain unrelated links, artwork credits and advertisements.
_DECLARATION = re.compile(
    r"(?:^|[.!?\n])[ \t]*(?:(?:это |наша? |мой |моя )?(?:кавер(?:[- ]версия)? на |"
    r"перепевка песни |перепел[аи]? песню )|(?:(?:this is |here's )?(?:my |our |a )?)"
    r"(?:cover (?:of|version of) |originally (?:performed |recorded |sung )?by ))",
    re.I,
)


def _clean(text: str) -> str:
    text = unicodedata.normalize("NFKC", text).replace("_", " ")
    text = "".join(c for c in text if unicodedata.category(c) != "Cf")
    return " ".join(text.split())


def has_cover_label(*labels: object) -> bool:
    """Find explicit markers without interpreting unrelated artists as covers."""
    for label in labels:
        if isinstance(label, str):
            text = _clean(label)
            if _COVER.search(_RU.sub("кавер", _EN.sub("cover", text))):
                return True
    return False


def _key(value: str) -> str:
    return _clean(value).casefold().replace("ё", "\u0435").strip(" .!?")


@lru_cache(maxsize=1)
def _reviewed() -> dict[tuple[str, str], str]:
    table = Path(__file__).with_name("labels") / "autplay-reviewed-covers.tsv"
    rows = (line.split("\t") for line in table.read_text(encoding="utf-8").splitlines())
    return {(_key(artist), _key(title)): url for artist, title, url in rows}


def reviewed_cover(artist: object, title: object) -> str | None:
    if not isinstance(artist, str) or not isinstance(title, str):
        return None
    song, _ = featured_names(title, artist)
    return _reviewed().get((_key(primary_credit(artist)), _key(song)))


def cover_evidence(row: Mapping[str, object]) -> str | None:
    """Evaluate provider, queued or receipt fields before they lose display details."""
    if row.get("is_cover") is True or row.get("performance_role") == "COVER":
        return "declared_cover"
    album = row.get("album")
    if isinstance(album, dict):
        album = album.get("name")
    labels = (
        "title",
        "track",
        "fulltitle",
        "alt_title",
        "original_title",
        "_album",
        "version",
        "recording_kind",
        "artist",
        "author",
        "uploader",
        "channel",
    )
    if has_cover_label(album, *(row.get(key) for key in labels)):
        return "cover_label"
    for field in ("shortDescription", "description"):
        description = row.get(field)
        if isinstance(description, str) and _DECLARATION.search(description[:4096]):
            return "cover_description"
    artist = row.get("_primary_artist") or row.get("artist") or row.get("author")
    for title in (row.get("title"), row.get("track")):
        if reviewed_cover(artist, title):
            return "reviewed_cover"
    filename = row.get("filename")
    if isinstance(filename, str):
        stem = re.sub(r"\.(?:mp3|m4a|aac|flac|ogg|opus|wav)$", "", filename, flags=re.I)
        if has_cover_label(stem):
            return "cover_label"
        parts = re.split(r"\s+[-\u2013\u2014]\s+", _clean(stem), maxsplit=1)
        if len(parts) == 2 and reviewed_cover(*parts):
            return "reviewed_cover"
    return None


_LABEL = re.compile(r"(?:\s*[\[(]([^\[\]()]+)[])]|\s+[-\u2013\u2014]\s+([^\u2013\u2014-]+))\s*$")
_LIVE = re.compile(
    r"live(?: version| performance| session|\s+(?:at|in|from|on)\s+.+)?|"
    r"концертная(?: версия| запись)?|живое (?:исполнение|выступление)(?: (?:в|на) .+)?",
    re.I,
)
_LABELS = (
    ("COVER", re.compile(r"(?:.+\s+)?(?:cover|кавер)|(?:cover|кавер|originally by)\s+.+", re.I)),
    ("REMIX", re.compile(r"(?:.+\s+)?(?:remix|ремикс)", re.I)),
    ("LIVE", _LIVE),
)


def split_label(title: str) -> tuple[str, str] | None:
    match = _LABEL.search(title)
    if match:
        return title[: match.start()].rstrip(), (match[1] or match[2]).strip()
    return None


def variation_kind(
    role: str | None, live: bool, kind: str | None, version: str | None, title: str | None
) -> str | None:
    if role in {"REMIX", "COVER"}:
        return role
    if role == "VERSION" and live:
        return "LIVE"
    if kind in KINDS:
        return kind
    labels = [version or ""]
    base = (title or "").strip()
    labels.extend(part.strip() for part in base.split("|")[1:] if _LIVE.fullmatch(part.strip()))
    while part := split_label(base):
        base, suffix = part
        labels.append(suffix)
    return next((k for k, pattern in _LABELS if any(pattern.fullmatch(s) for s in labels)), None)

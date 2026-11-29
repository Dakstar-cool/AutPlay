"""Conservative recording identity matching; OCR corrections belong in reviewed input."""

from __future__ import annotations

import re
import unicodedata

from .normalization import normalize_artist, normalize_text

SEARCH_LIMIT = 20
_DECORATION = re.compile(
    r"\s*[\[(](?:official\s+(?:audio|music\s+video|video|lyric\s+video)|"
    r"audio|lyrics?|lyric\s+video|visuali[sz]er|hd|4k)[\])]\s*$",
    re.IGNORECASE,
)
_FEATURE = re.compile(r"\s*[\[(]?\b(?:feat\.?|ft\.?|featuring|w/)\s+(.+?)[\])]?\s*$", re.I)
_ARTIST_SEPARATOR = re.compile(r"\s*(?:,|\s+&\s+|\s+x\s+|\s+feat\.?\s+|\s+ft\.?\s+)\s*", re.I)
_REMIX_CREDIT = re.compile(r"\s*[\[(]([^\])]+?)\s+remix[\])]\s*$", re.I)
_LYRIC_EDITION_SUFFIX = re.compile(
    r"(?:\s*([\[(])\s*|\s+[-|]\s+)(clean|explicit)(?:\s+(?:version|edit))?\s*([])]?)$",
    re.I,
)


def normalize(value: str) -> str:
    value = unicodedata.normalize("NFKC", value).casefold().replace("\u0451", "\u0435")
    return " ".join(re.sub(r"[^\w]+", " ", value, flags=re.UNICODE).split())


def _lyric_edition_parts(title: str) -> tuple[str, str | None]:
    suffix = _LYRIC_EDITION_SUFFIX.search(title)
    if (
        suffix
        and {"(": ")", "[": "]"}.get(suffix[1], "") == suffix[3]
        and (base := title[: suffix.start()].rstrip())
    ):
        return base, suffix[2].capitalize()
    return title, None


def publication_lyric_title(tagged: str, publication: str, artist: str) -> str | None:
    """Use a publication qualifier only when it describes the tagged recording."""
    publication = normalize_text(publication)
    parts = re.split(r"\s+[-|]\s+", publication, maxsplit=1)
    if len(parts) == 2 and artist and normalize(parts[0]) == normalize(artist):
        publication = parts[1]
    while (cleaned := _DECORATION.sub("", publication)) != publication:
        publication = cleaned
    display_base, display_edition = _lyric_edition_parts(publication)
    tagged_base, tagged_edition = _lyric_edition_parts(normalize_text(tagged))
    if display_edition is None or display_base.casefold() != tagged_base.casefold():
        return tagged
    if tagged_edition is not None:
        return tagged if tagged_edition == display_edition else None
    qualified = f"{tagged} ({display_edition})"
    return qualified if len(qualified) <= 500 else tagged


def recording_identity(artist: str, title: str) -> tuple[frozenset[str], str]:
    artist, title = normalize_artist(artist), normalize_text(title)
    while (cleaned := _DECORATION.sub("", title)) != title:
        title = cleaned
    feature = _FEATURE.search(title)
    if feature:
        artist += ", " + feature.group(1)
        title = title[: feature.start()]
    remix = _REMIX_CREDIT.search(title)
    if remix:
        artist += ", " + remix.group(1)
        title = title[: remix.start()] + " (Remix)"
    artists = frozenset(normalize(part) for part in _ARTIST_SEPARATOR.split(artist) if part.strip())
    return artists, normalize(title)


def candidate_matches(candidate: dict[str, object], *, artist: str, title: str) -> bool:
    """Preserve version labels and all credited artists; remove only presentation suffixes."""
    actual_artist, actual_title = candidate.get("artist"), candidate.get("track")
    if isinstance(actual_artist, list) and all(isinstance(part, str) for part in actual_artist):
        actual_artist = ", ".join(actual_artist)
    if not (isinstance(actual_artist, str) and isinstance(actual_title, str)):
        display = candidate.get("title")
        if not isinstance(display, str):
            return False
        display = normalize_text(display)
        if re.search(r"\s[-|]\s", display):
            actual_artist, actual_title = (
                part.strip() for part in re.split(r"\s[-|]\s", display, maxsplit=1)
            )
        else:
            uploader = candidate.get("uploader")
            if not isinstance(uploader, str) or not uploader.endswith(" - Topic"):
                return False
            actual_artist, actual_title = uploader.removesuffix(" - Topic"), display
    return recording_identity(actual_artist, actual_title) == recording_identity(artist, title)

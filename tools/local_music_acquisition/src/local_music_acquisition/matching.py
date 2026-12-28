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


def latin_search_text(value: str) -> str:
    """Keep non-Latin letters (including Cyrillic short I) intact."""
    result: list[str] = []
    latin = False
    for char in unicodedata.normalize("NFD", value):
        if not unicodedata.combining(char):
            latin = unicodedata.name(char, "").startswith("LATIN ")
        elif latin:
            continue
        result.append(char)
    return unicodedata.normalize("NFC", "".join(result))


def hitmo_match_rank(artist: str, title: str, actual_artist: str, actual_title: str) -> int:
    """Prefer exact credits. Never merge distinct artists by stripping accents."""
    wanted, song = recording_identity(artist, title)
    found, track = recording_identity(actual_artist, actual_title)
    if wanted == found and song == track:
        return 2
    if not wanted or not song or len(wanted) != len(found):
        return 0
    if latin_search_text(song) != latin_search_text(track):
        return 0
    folded = {latin_search_text(part) for part in wanted}
    return int(len(folded) == len(wanted) and folded == {latin_search_text(p) for p in found})


# Restrict transliteration to one-to-one letters. Never drop a soft sign,
# conflate vowels or expand an arbitrary alias in parentheses.
_ROMAN = str.maketrans("абвгдезиклмнопрстуф", "abvgdeziklmnoprstuf")
_ORDINAL = re.compile(r"\b([0-9]{1,4})-?\u0430?я\b", re.I)


def roman_artist(artist: str) -> str | None:
    word = artist.casefold()
    if not re.fullmatch(r"[\u0430-\u044f]{4,40}", word):
        return None
    result = word.translate(_ROMAN)
    return result if result.isascii() else None


def hitmo_credit_match(artist: str, credit: str) -> bool:
    """Compare explicit co-credits without splitting names like AC/DC by default."""
    names = recording_identity(artist, "")[0]
    if len(names) >= 2:
        parts = re.split(r"\s*/\s*|\s+и\s+", normalize_text(credit), flags=re.I)
        if len(parts) == len(names) and {normalize(p) for p in parts} == names:
            return True
    for wanted, printed in ((artist, credit), (credit, artist)):
        # A bilingual label must spell out both forms of the same name.
        pair = re.fullmatch(r"([\u0410-\u044f]+)\s*\(([a-zA-Z.]+)\)", normalize_text(printed))
        if (
            pair
            and roman_artist(pair[1]) == pair[2].replace(".", "").casefold()
            and normalize(wanted) in {normalize(pair[1]), normalize(pair[2])}
        ):
            return True
    return False


def reference_spelling(artist: str, title: str, actual_artist: str, actual_title: str) -> bool:
    """Extra Hitmo spellings for a duration-verified edition only."""
    if normalize(title) == normalize(actual_title):
        if hitmo_credit_match(artist, actual_artist):
            return True
        latin = roman_artist(artist)
        return bool(
            latin
            and len(latin) >= 6
            and re.search(r"[\u0410-\u044fёЁ]", title)
            and actual_artist.casefold() == latin
        )
    return (
        normalize(artist) == normalize(actual_artist)
        and _ORDINAL.search(title) is not None
        and _ORDINAL.search(actual_title) is not None
        and normalize(_ORDINAL.sub(r"\1-я", title))
        == normalize(_ORDINAL.sub(r"\1-я", actual_title))
    )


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

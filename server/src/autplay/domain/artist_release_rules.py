"""Presentation rules only. A matching title is never evidence for acquiring audio."""

import re
import unicodedata
from datetime import date

_REISSUE = re.compile(
    r"\b(?:re[ -]?(?:issue(?:d)?|release(?:d)?|master(?:ed)?)|anniversary edition|"
    r"переиздание|ремастер(?:инг)?)\b",
    re.IGNORECASE,
)


def reissue_label(*values: object) -> bool:
    return any(isinstance(v, str) and _REISSUE.search(v) for v in values)


def release_title(value: str) -> str:
    value = unicodedata.normalize("NFKC", value).casefold().strip()
    value = re.sub(r"\s+[-\u2013\u2014]\s+(?:single|ep)$", "", value)
    return "".join(c for c in value if c.isalnum()) or value


def release_date(value: object, *, year: bool = False) -> str | None:
    """Keep only the precision supplied by the catalogue. Never invent a day."""
    if not isinstance(value, str):
        return None
    try:
        if year and re.fullmatch(r"[0-9]{4}", value) and value != "0000":
            return value
        if re.fullmatch(r"[0-9]{4}-[0-9]{2}", value):
            date(int(value[:4]), int(value[5:]), 1)
            return value
        if re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value):
            return date.fromisoformat(value).isoformat()
    except ValueError:
        pass
    return None


def older_edition(first: str | None, edition: str) -> bool:
    # A month is enough to detect an earlier release. A year alone cannot
    # distinguish two releases in that year. Dates in the same month often
    # differ across countries, formats or catalogues.
    if not first:
        return False
    common = min(len(first), len(edition), 7)
    return first[:common] < edition[:common]

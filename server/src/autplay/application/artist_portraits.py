"""Find attributed Commons portraits through MusicBrainz's linked Wikidata identity."""

import re
from collections.abc import Callable
from html.parser import HTMLParser
from typing import Any
from urllib.parse import quote, urlencode, urlsplit
from uuid import UUID

from autplay.domain.catalog_artwork import commons_thumbnail

RAMMSTEIN = UUID("b2d122f9-eadb-4930-a196-8f221eeb0c66")
RAMMSTEIN_PHOTO = "Rammstein_au_Groupama_Stadium_de_Lyon_en_juillet_2022.jpg"


class _PlainText(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self.parts: list[str] = []

    def handle_data(self, data: str) -> None:
        self.parts.append(data)


def _creator(markup: str) -> str:
    parser = _PlainText()
    parser.feed(markup)
    return " ".join(" ".join(parser.parts).split())[:250]


def wikidata_portrait(
    artist: UUID, relations: list[str], public_document: Callable[[str], dict[str, Any]]
) -> tuple[str, dict[str, str]] | None:
    if artist == RAMMSTEIN:
        url = f"https://thumb.wikimedia.org/wikipedia/commons/thumb/b/bc/{RAMMSTEIN_PHOTO}/960px-{RAMMSTEIN_PHOTO}"
        return url, {
            "provider": "Wikimedia Commons",
            "source": "https://commons.wikimedia.org/wiki/File:" + RAMMSTEIN_PHOTO,
            "author": "Tilly antoine",
            "license": "CC BY-SA 4.0",
            "license_url": "https://creativecommons.org/licenses/by-sa/4.0/",
        }
    else:
        identities = {
            match.group(1)
            for url in relations
            if (match := re.fullmatch(r"https?://www\.wikidata\.org/wiki/(Q[1-9][0-9]{0,11})", url))
        }
        if len(identities) != 1:
            return None
        identity = identities.pop()
        params = urlencode(
            {"action": "wbgetentities", "ids": identity, "props": "claims", "format": "json"}
        )
        entities = public_document("https://www.wikidata.org/w/api.php?" + params)
        claims = entities.get("entities", {}).get(identity, {}).get("claims", {})

        def values(prop: str) -> list[str]:
            return [
                value
                for statement in claims.get(prop, [])
                if statement.get("rank") != "deprecated"
                and isinstance(
                    value := statement.get("mainsnak", {}).get("datavalue", {}).get("value"), str
                )
            ]

        if set(values("P434")) != {str(artist)}:
            return None
        images = values("P18")
        if not images:
            return None
        filename = images[0]
    if not filename.lower().endswith((".jpg", ".jpeg", ".png")) or not 1 <= len(filename) <= 240:
        return None
    params = urlencode(
        {
            "action": "query",
            "format": "json",
            "formatversion": "2",
            "prop": "imageinfo",
            "titles": "File:" + filename,
            "iiprop": "url|extmetadata",
            "iiurlwidth": "960",
            "iiextmetadatafilter": "Artist|LicenseShortName",
        }
    )
    pages = (
        public_document("https://commons.wikimedia.org/w/api.php?" + params)
        .get("query", {})
        .get("pages", [])
    )
    for page in pages:
        for info in page.get("imageinfo", []):
            image = info.get("thumburl", "")
            meta = info.get("extmetadata", {})
            author = _creator(meta.get("Artist", {}).get("value", ""))
            license_name = meta.get("LicenseShortName", {}).get("value", "")
            match = re.fullmatch(r"CC (BY(?:-SA)?) ([1-4]\.0)", license_name)
            if match:
                license_url = f"https://creativecommons.org/licenses/{match[1].lower()}/{match[2]}/"
            elif license_name == "CC0":
                license_url = "https://creativecommons.org/publicdomain/zero/1.0/"
            else:
                continue
            source = "https://commons.wikimedia.org/wiki/" + quote(
                page["title"].replace(" ", "_"), safe=":"
            )
            if author and commons_thumbnail(image):
                return image, {
                    "provider": "Wikimedia Commons",
                    "source": source,
                    "author": author,
                    "license": license_name,
                    "license_url": license_url,
                }
    return None


def active_artist_links(relations: Any) -> list[str]:
    if not isinstance(relations, list):
        return []
    return [
        resource
        for relation in relations
        if isinstance(relation, dict)
        and not relation.get("ended")
        and isinstance(link := relation.get("url"), dict)
        and isinstance(resource := link.get("resource"), str)
    ]


def deezer_artist_link(url: str) -> str | None:
    try:
        parsed = urlsplit(url)
    except ValueError:
        return None
    match = re.fullmatch(r"/(?:[a-z]{2}/)?artist/([1-9][0-9]{0,16})/?", parsed.path)
    if (
        parsed.scheme in {"https", "http"}
        and parsed.netloc in {"deezer.com", "www.deezer.com"}
        and match
    ):
        return match[1]
    return None

"""Versioned descriptive metadata; evidence never merges recording identities."""

from __future__ import annotations

import ipaddress
import json
import re
import unicodedata
from dataclasses import asdict, dataclass, field, replace
from datetime import date, datetime
from typing import Literal, cast
from urllib.parse import parse_qsl, urlsplit
from uuid import UUID

from autplay.domain.featured_artists import featured_names, primary_credit, same_feature_credit
from autplay.domain.title_edits import (
    SESSION_LABEL,
    compact_spelling,
    edit_parts,
    edit_title,
    edition_label,
    joined_title_matches,
    session_label,
)
from autplay.domain.track_names import (
    performance_title,
    strip_source_site,
    strip_title_notices,
    strip_video_credit,
)

MetadataValue = str | int | list[str] | None
MetadataFields = dict[str, MetadataValue]
MetadataSource = Literal[
    "EMBEDDED", "SOURCE_NATIVE", "MUSICBRAINZ", "USER", "FILENAME", "SOURCE_LABEL"
]
TEXT_FIELDS = frozenset(
    {"title", "artist", "album", "album_artist", "composer", "label", "country"}
)
DATE_FIELDS = frozenset({"release_date", "original_release_date", "recording_date"})
ID_FIELDS = frozenset({"mb_recording_id", "mb_release_id", "mb_release_group_id"})
NUMBER_FIELDS = frozenset({"track_number", "disc_number"})
EDITABLE_FIELDS = TEXT_FIELDS | DATE_FIELDS | NUMBER_FIELDS | {"genres", "moods"}
ALL_FIELDS = EDITABLE_FIELDS | ID_FIELDS
AUDIO_MOOD_VERSION = 6
CONTRACT_VERSION = "track-metadata-v1"
NORMALIZATION_VERSION = "lookup-v1"
MAX_SOURCE_METADATA_BYTES = 16384
SOURCE_FIELDS = ALL_FIELDS - {"recording_date", "label", "country"}
# A source banner embedded in Muzmo downloads, identified from the stored image bytes.
MUZMO_PLACEHOLDER_ARTWORK_SHA256 = (
    "a542514cfea99bb5179e1bef8f02792648ac4e3d77e8cf9e082dc24b2ca0ed00"
)


def partial_date(value: str) -> str:
    """Retain actual precision: a known year must not become January 1."""
    if not re.fullmatch(r"[0-9]{4}(?:-[0-9]{2}(?:-[0-9]{2})?)?", value):
        raise ValueError("metadata_date_invalid")
    parts = [int(part) for part in value.split("-")]
    date(parts[0], parts[1] if len(parts) >= 2 else 1, parts[2] if len(parts) == 3 else 1)
    return value


def validate_fields(raw: dict[str, object], *, manual: bool = False) -> MetadataFields:
    """Validate a bounded field patch without silently accepting unknown keys."""
    allowed = EDITABLE_FIELDS if manual else ALL_FIELDS
    if set(raw) - allowed:
        raise ValueError("metadata_field_unknown")
    result: MetadataFields = {}
    for key, value in raw.items():
        if value is None:
            result[key] = None
        elif key in NUMBER_FIELDS:
            if isinstance(value, bool) or not isinstance(value, int) or not 1 <= value <= 9999:
                raise ValueError("metadata_number_invalid")
            result[key] = value
        elif key in {"genres", "moods"}:
            if not isinstance(value, list) or len(value) > 12:
                raise ValueError(f"metadata_{key}_invalid")
            labels: list[str] = []
            for item in value:
                if not isinstance(item, str) or not 1 <= len(item.strip()) <= 100:
                    raise ValueError(f"metadata_{key}_invalid")
                if item.strip() not in labels:
                    labels.append(item.strip())
            result[key] = labels
        elif isinstance(value, str) and 1 <= len(value.strip()) <= 500:
            cleaned = value.strip()
            if any(ord(c) < 32 for c in cleaned):
                raise ValueError("metadata_text_invalid")
            if key in DATE_FIELDS:
                cleaned = partial_date(cleaned)
            if key in ID_FIELDS:
                cleaned = str(UUID(cleaned))
            result[key] = cleaned
        else:
            raise ValueError("metadata_value_invalid")
    return result


@dataclass(frozen=True)
class FieldEvidence:
    source: MetadataSource
    source_id: str
    observed_at: str
    locked: bool = False
    normalization_version: str = NORMALIZATION_VERSION


@dataclass(frozen=True)
class MetadataDocument:
    fields: MetadataFields = field(default_factory=dict)
    provenance: dict[str, FieldEvidence] = field(default_factory=dict)

    def merge(
        self, fields: MetadataFields, evidence: FieldEvidence, *, fill_only: bool = False
    ) -> MetadataDocument:
        """Background refresh never overwrites a user value, including an explicit blank."""
        validated = validate_fields(dict(fields), manual=evidence.source == "USER")
        if evidence.source == "USER":
            evidence = replace(evidence, locked=True)
        values = dict(self.fields)
        sources = dict(self.provenance)
        for key, value in validated.items():
            old = sources.get(key)
            if (
                evidence.source != "USER"
                and old is not None
                and (old.locked or old.source == "USER")
            ):
                continue
            if evidence.source != "USER" and value is None:
                continue
            if (
                fill_only
                and values.get(key) is not None
                and (old is None or old.source not in {"FILENAME", "SOURCE_LABEL"})
            ):
                continue
            values[key] = value
            sources[key] = evidence
        return MetadataDocument(values, sources)


def normalized(value: str) -> str:
    return " ".join(re.sub(r"[^\w]+", " ", unicodedata.normalize("NFKC", value).casefold()).split())


_TITLE_NOISE = frozenset(
    {
        "official video",
        "official music video",
        "official hd video",
        "official hd music video",
        "music video",
        "mood video",
        "official audio",
        "official lyric video",
        "lyric video",
        "lyrics video",
        "lyrics",
        "visualizer",
        "official visualizer",
        "hd",
        "hq",
        "4k",
        "официальный клип",
        "официальное видео",
        "текст песни",
    }
)
_VERSION_MARKERS = {
    "live": r"\b(?:live|концертная|концертный)\b",
    "remix": r"\b(?:remix|ремикс)\b",
    "cover": r"\b(?:cover|кавер)\b",
    "sped_up": r"\b(?:sped\s*up|speed\s*up|nightcore)\b",
    "slowed": r"\b(?:slowed|slow\s*down)\b",
    "instrumental": r"\b(?:instrumental|инструментал)\b",
    "acoustic": r"\b(?:acoustic|акустическая|акустический)\b",
    "karaoke": r"\b(?:karaoke|караоке)\b",
    "demo": r"\bdemo\b",
    "radio_edit": r"\bradio\s+edit\b",
    "extended": r"\bextended\b",
    "remaster": r"\bremaster(?:ed)?\b",
    "edit": r"\bedit\b",
    "mono": r"\bmono\b",
    "stereo": r"\bstereo\b",
}


def lookup_title(value: str, artist: str = "") -> str:
    """Remove only explicit presentation wrappers, never recording version qualifiers."""
    value = strip_source_site(value)
    artist = strip_source_site(artist)
    result = strip_video_credit(unicodedata.normalize("NFKC", value).strip())
    result = (
        re.sub(r"\s*\[(?:official )?music video\]\s*\|\s*GRM Daily\s*$", "", result, flags=re.I)
        or result
    )
    # A source may repeat its real credited artist before the title. Never infer
    # an artist from this separator or from an uploader name.
    pieces = re.split(r"\s+[-\u2013\u2014]\s+", result, maxsplit=1)
    if len(pieces) == 2 and artist and normalized(pieces[0]) == normalized(artist):
        result = pieces[1]
    result = strip_title_notices(result)

    def bracket(match: re.Match[str]) -> str:
        return " " if normalized(match.group(1)) in _TITLE_NOISE else match.group(0)

    result = re.sub(r"[\[(]([^\[\]()]+)[\])]", bracket, result)
    # Suffixes must have a separator; a song actually named 'Lyrics' stays intact.
    pieces = re.split(r"\s+[-|\u2013\u2014]\s+", performance_title(result.strip()))
    while len(pieces) > 1 and normalized(pieces[-1]) in _TITLE_NOISE:
        pieces.pop()
    return edit_title(" ".join(" - ".join(pieces).split()) or value.strip())


_PERFORMANCE_SUFFIX = re.compile(rf"\s+\((live at [^()\n]{{1,80}}|{SESSION_LABEL})\)$", re.I)
_LYRIC_EDITION_SUFFIX = re.compile(
    r"(?:\s*([\[(])\s*|\s+[-\u2013\u2014|]\s+)"
    r"(clean|explicit)(?:\s+(?:version|edit))?\s*([])]?)$",
    re.I,
)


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
    parts = re.split(r"\s+[-\u2013\u2014|]\s+", publication, maxsplit=1)
    if len(parts) == 2 and artist and normalized(parts[0]) == normalized(artist):
        publication = parts[1]
    display_base, display_edition = _lyric_edition_parts(lookup_title(publication))
    tagged_base, tagged_edition = _lyric_edition_parts(tagged)
    display_key = unicodedata.normalize("NFKC", display_base).casefold().split()
    tagged_key = unicodedata.normalize("NFKC", tagged_base).casefold().split()
    if display_edition is None or display_key != tagged_key:
        return tagged
    if tagged_edition is not None:
        return tagged if tagged_edition == display_edition else None
    qualified = f"{tagged} ({display_edition})"
    return qualified if len(qualified) <= 500 else tagged


def lookup_names(title: str, artist: str) -> tuple[str, str]:
    artist = strip_source_site(artist)
    return featured_names(lookup_title(title, artist), artist)


def catalogue_names(title: str, artist: str, recording_title: str | None) -> tuple[list[str], str]:
    """The release track and recording can put the same guest in different fields."""
    name, credit = lookup_names(title, artist)
    if not recording_title:
        return [name], credit
    other, other_credit = lookup_names(recording_title, artist)
    original = strip_source_site(artist)
    if credit == original:
        credit = other_credit
    elif other_credit not in {credit, original} and not same_feature_credit(credit, other_credit):
        return [], ""
    return [name, other], credit


def performance_search_title(title: str) -> str:
    base, _ = edit_parts(title)
    return _PERFORMANCE_SUFFIX.sub("", base) or base


def catalogue_title_matches(
    query_title: str, titles: list[str], disambiguation: str | None
) -> bool:
    query_edition = _PERFORMANCE_SUFFIX.search(query_title)
    expected = normalized(query_edition[1]) if query_edition else None
    evidence = [match[1] for title in titles if (match := _PERFORMANCE_SUFFIX.search(title))]
    note = (disambiguation or "").strip()
    note = session_label(note) or note
    if _PERFORMANCE_SUFFIX.fullmatch(f" ({note})"):
        evidence.append(note)
    if any(normalized(edition) != expected for edition in evidence):
        return False
    base, edit = edit_parts(query_title)
    candidates = [edit_parts(title) for title in titles]
    note_edit = edition_label(note)
    edits = {value for _, value in candidates if value}
    if note_edit:
        edits.add(note_edit)
    if edits != ({edit} if edit else set()):
        return False
    if any(
        normalized(base) == normalized(other) or joined_title_matches(base, other)
        for other, _ in candidates
    ):
        return True
    return bool(
        expected
        and evidence
        and any(
            normalized(title) == normalized(performance_search_title(query_title))
            for title in titles
        )
    )


def metadata_search_terms(title: str, artist: str) -> tuple[tuple[str, str], ...]:
    """Progressively broaden retrieval while leaving the evidence used for matching intact."""
    title, artist = strip_source_site(title.strip()), strip_source_site(artist.strip())
    if not title or not artist:
        return ()
    original = (title, artist)
    clean, artist = lookup_names(title, artist)
    # Keep edition markers for verification but allow catalogue retrieval without a dated
    # language suffix.
    search = (
        re.sub(
            r"\s+(?:\((?:19|20)[0-9]{2}\)\s*\[[A-Za-z]{2}\]|\((?:uncensored|censored|explicit|clean)\))$",
            "",
            clean,
            flags=re.I,
        )
        or clean
    )
    search = performance_search_title(edit_parts(search, search=True)[0])
    words = re.findall(r"[^\W_]+", search)
    shorter = " ".join(words[:4]) if len(words) > 4 else search
    terms = [original, (clean, artist), (search, artist)]
    primary = primary_credit(artist)
    if primary and primary != artist:
        terms.append((search, primary))
    if joined := compact_spelling(search):
        terms.append((joined, artist))
    terms.extend(((shorter, artist), (shorter, artist.split()[0])))
    # Ask the catalog for the spellings used by this artist when no word boundaries are known.
    if search.isalpha() and len(search) >= 12:
        terms.append(("", artist))
    return tuple(dict.fromkeys(terms))


def version_markers(value: str) -> frozenset[str]:
    text = normalized(value)
    return frozenset(key for key, pattern in _VERSION_MARKERS.items() if re.search(pattern, text))


def _bounded_text(value: object, *, maximum: int = 500) -> str:
    if (
        not isinstance(value, str)
        or not 1 <= len(value) <= maximum
        or value != value.strip()
        or any(unicodedata.category(c) == "Cc" for c in value)
    ):
        raise ValueError("metadata_evidence_text_invalid")
    return value


def _opaque_source_id(value: object) -> str:
    identity = _bounded_text(value)
    if (
        "://" in identity
        or "\\" in identity
        or identity.startswith(("/", "file:", "data:"))
        or re.match(r"^[A-Za-z]:[/\\]", identity)
        or any(c in identity for c in "?&#=@")
    ):
        raise ValueError("metadata_evidence_source_id_invalid")
    return identity


def _source_art_url(value: object) -> str:
    url = _bounded_text(value, maximum=2048)
    try:
        parsed = urlsplit(url)
        host = parsed.hostname or ""
        if (
            parsed.scheme != "https"
            or parsed.port not in (None, 443)
            or parsed.username
            or parsed.password
            or parsed.fragment
            or not host
            or "." not in host
            or "\\" in url
            or host.endswith((".local", ".localhost", ".internal", ".test", ".invalid"))
            or any(c.isspace() for c in url)
        ):
            raise ValueError("url")
        try:
            address = ipaddress.ip_address(host)
        except ValueError:
            encoded = host.encode("idna").decode("ascii")
            if (
                not all(
                    re.fullmatch(r"[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?", p)
                    for p in encoded.split(".")
                )
                or encoded.split(".")[-1].isdecimal()
            ):
                raise ValueError("host") from None
        else:
            if not address.is_global:
                raise ValueError("address")
        if parsed.query:
            # Only the documented non-secret native image selector is retained.
            # This is evidence validation, never permission to fetch a new host.
            pairs = parse_qsl(parsed.query, keep_blank_values=True, strict_parsing=True)
            if (
                host != "usercontent.jamendo.com"
                or len(pairs) > 4
                or len({key for key, _ in pairs}) != len(pairs)
                or any(
                    key not in {"type", "id", "width", "trackid"}
                    or re.fullmatch(r"[A-Za-z0-9_-]{1,128}", part) is None
                    for key, part in pairs
                )
            ):
                raise ValueError("query")
    except (ValueError, UnicodeError) as error:
        raise ValueError("metadata_evidence_artwork_url_invalid") from error
    return url


@dataclass(frozen=True)
class SourceArtwork:
    kind: str
    url: str
    source_id: str


@dataclass(frozen=True)
class SourceMetadata:
    schema_version: int
    provider: str
    source_id: str
    fields: MetadataFields
    external_ids: dict[str, str] = field(default_factory=dict)
    artwork: tuple[SourceArtwork, ...] = ()


def source_metadata_document(value: SourceMetadata) -> dict[str, object]:
    return asdict(value) | {"artwork": [asdict(item) for item in value.artwork]}


def parse_source_metadata(raw: object) -> SourceMetadata:
    """Validate acquisition evidence without fetching its URLs or guessing any fields."""
    if not isinstance(raw, dict):
        raise ValueError("metadata_evidence_invalid")
    try:
        size = len(json.dumps(raw, ensure_ascii=False, allow_nan=False).encode("utf-8"))
    except (TypeError, ValueError, RecursionError, UnicodeError) as error:
        raise ValueError("metadata_evidence_invalid") from error
    if size > MAX_SOURCE_METADATA_BYTES:
        raise ValueError("metadata_evidence_too_large")
    if (
        set(raw) - {"schema_version", "provider", "source_id", "fields", "external_ids", "artwork"}
        or not {"schema_version", "provider", "source_id", "fields"} <= set(raw)
        or type(raw["schema_version"]) is not int
        or raw["schema_version"] != 1
        or not isinstance(raw["fields"], dict)
        or set(raw["fields"]) - SOURCE_FIELDS
    ):
        raise ValueError("metadata_evidence_invalid")
    provider = _bounded_text(raw["provider"], maximum=100)
    source_id = _opaque_source_id(raw["source_id"])
    fields = validate_fields(raw["fields"])
    external = raw.get("external_ids", {})
    if not isinstance(external, dict) or set(external) - {
        "isrc",
        "native_album_id",
        "native_artist_id",
    }:
        raise ValueError("metadata_evidence_external_id_invalid")
    external_ids: dict[str, str] = {}
    if "isrc" in external:
        isrc = _bounded_text(external["isrc"], maximum=12)
        if re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", isrc) is None:
            raise ValueError("metadata_evidence_external_id_invalid")
        external_ids["isrc"] = isrc
    for key in ("native_album_id", "native_artist_id"):
        if key in external:
            identity = _bounded_text(external[key], maximum=128)
            if re.fullmatch(r"[A-Za-z0-9._-]{1,128}", identity) is None:
                raise ValueError("metadata_evidence_external_id_invalid")
            external_ids[key] = identity
    pictures = raw.get("artwork", [])
    if not isinstance(pictures, list) or len(pictures) > 4:
        raise ValueError("metadata_evidence_artwork_invalid")
    artwork: list[SourceArtwork] = []
    for item in pictures:
        if (
            not isinstance(item, dict)
            or set(item) != {"kind", "url", "source_id"}
            or not isinstance(item["kind"], str)
            or item["kind"] not in {"album", "track", "thumbnail", "avatar", "waveform"}
        ):
            raise ValueError("metadata_evidence_artwork_invalid")
        artwork.append(
            SourceArtwork(
                item["kind"], _source_art_url(item["url"]), _opaque_source_id(item["source_id"])
            )
        )
    return SourceMetadata(1, provider, source_id, fields, external_ids, tuple(artwork))


def sanitize_source_metadata(raw: object) -> SourceMetadata:
    """Invalid optional evidence cannot discard otherwise valid acquisition fields."""
    if not isinstance(raw, dict) or not isinstance(raw.get("fields"), dict):
        raise ValueError("metadata_evidence_invalid")
    # Check the original size, not just the cleaned document, before inspecting leaves.
    try:
        size = len(json.dumps(raw, ensure_ascii=False, allow_nan=False).encode("utf-8"))
    except (TypeError, ValueError, RecursionError, UnicodeError) as error:
        raise ValueError("metadata_evidence_invalid") from error
    if size > MAX_SOURCE_METADATA_BYTES:
        raise ValueError("metadata_evidence_too_large")
    cleaned = {k: v for k, v in raw.items() if k not in {"fields", "external_ids", "artwork"}}
    result: MetadataFields = {}
    for key, value in raw["fields"].items():
        if key not in SOURCE_FIELDS:
            continue
        try:
            result.update(validate_fields({key: value}))
        except ValueError:
            continue
    cleaned["fields"] = result
    external_ids: dict[str, str] = {}
    if isinstance(raw.get("external_ids"), dict):
        for key, external in raw["external_ids"].items():
            pattern = r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}" if key == "isrc" else r"[A-Za-z0-9._-]{1,128}"
            if (
                key in {"isrc", "native_album_id", "native_artist_id"}
                and isinstance(external, str)
                and re.fullmatch(pattern, external)
            ):
                external_ids[key] = external
    if external_ids:
        cleaned["external_ids"] = external_ids
    pictures: list[dict[str, object]] = []
    if isinstance(raw.get("artwork"), list):
        for picture in raw["artwork"][:4]:
            try:
                validated = parse_source_metadata({**cleaned, "artwork": [picture]})
            except ValueError:
                continue
            pictures.extend(asdict(item) for item in validated.artwork)
    cleaned["artwork"] = pictures
    return parse_source_metadata(cleaned)


@dataclass(frozen=True)
class MetadataQuery:
    title: str
    artist: str
    album: str | None = None
    duration_ms: int | None = None
    recording_mbid: str | None = None
    release_mbid: str | None = None
    release_date: str | None = None
    track_number: int | None = None
    disc_number: int | None = None
    source_metadata: SourceMetadata | None = None
    release_track_mbid: str | None = None


@dataclass(frozen=True)
class MetadataCandidate:
    candidate_id: str
    fields: MetadataFields
    duration_ms: int | None
    score: int
    source_id: str
    auto_eligible: bool = True
    release_status: str | None = None
    release_primary_type: str | None = None
    release_secondary_types: tuple[str, ...] = ()
    release_hydrated: bool = False
    release_position_ambiguous: bool = False
    recording_disambiguation: str | None = None
    recording_title: str | None = None
    mb_release_track_id: str | None = None
    recording_members: tuple[dict[str, str], ...] = ()
    release_members: tuple[dict[str, str], ...] = ()
    track_members: tuple[dict[str, str], ...] = ()

    def __post_init__(self) -> None:
        # JSON snapshots represent tuples as arrays; old snapshots omit all new fields.
        if (
            not isinstance(self.release_secondary_types, tuple | list)
            or len(self.release_secondary_types) > 12
            or any(
                not isinstance(item, str) or not 1 <= len(item) <= 500
                for item in self.release_secondary_types
            )
            or type(self.auto_eligible) is not bool
            or type(self.release_hydrated) is not bool
            or type(self.release_position_ambiguous) is not bool
        ):
            raise ValueError("metadata_candidate_invalid")
        object.__setattr__(self, "release_secondary_types", tuple(self.release_secondary_types))
        if self.mb_release_track_id is not None:
            _bounded_text(self.mb_release_track_id)
            object.__setattr__(self, "mb_release_track_id", str(UUID(self.mb_release_track_id)))

    def exact_for(self, query: MetadataQuery) -> bool:
        """Only a conservative text/duration/edition agreement can auto-fill fields."""
        if not self.auto_eligible or self.release_position_ambiguous:
            return False
        title, artist = self.fields.get("title"), self.fields.get("artist")
        if not isinstance(title, str) or not isinstance(artist, str):
            return False
        query_title, query_artist = lookup_names(query.title, query.artist)
        if not normalized(query_title) or not normalized(query_artist):
            return False
        titles, candidate_artist = catalogue_names(
            title, artist, self.recording_title if self.release_hydrated else None
        )
        if not titles:
            return False
        note = self.recording_disambiguation or ""
        if version_markers(query_title) != version_markers(
            " ".join(titles)
            + " "
            + (edition_label(note) or note)
            + " "
            + ("" if self.release_hydrated else self.recording_title or "")
            + " "
            + " ".join(self.release_secondary_types)
        ):
            return False
        if any(normalized(kind) == "compilation" for kind in self.release_secondary_types) and not (
            query.album or query.release_mbid
        ):
            return False
        if self.release_status is not None and normalized(self.release_status) != "official":
            return False
        if not (
            normalized(candidate_artist) == normalized(query_artist)
            or same_feature_credit(candidate_artist, query_artist)
        ) or not catalogue_title_matches(query_title, titles, self.recording_disambiguation):
            return False
        if query.album and normalized(str(self.fields.get("album") or "")) != normalized(
            query.album
        ):
            return False
        if query.recording_mbid and self.fields.get("mb_recording_id") != query.recording_mbid:
            return False
        if query.release_mbid and self.fields.get("mb_release_id") != query.release_mbid:
            return False
        if query.release_track_mbid and (
            not query.recording_mbid
            or not query.release_mbid
            or not self.release_hydrated
            or self.mb_release_track_id != query.release_track_mbid
        ):
            return False
        if query.release_date:
            release_date = self.fields.get("release_date")
            if not isinstance(release_date, str) or not release_date.startswith(query.release_date):
                return False
        if self.release_hydrated:
            if normalized(self.release_status or "") != "official":
                return False
            for key in ("disc_number", "track_number"):
                expected = getattr(query, key)
                if expected is not None and self.fields.get(key) != expected:
                    return False
        if query.duration_ms is None or self.duration_ms is None:
            return query.recording_mbid is not None
        return abs(query.duration_ms - self.duration_ms) <= 2000 and self.score >= 95


@dataclass(frozen=True)
class AlbumGroupV1:
    schema_version: int
    key: str
    provider: str
    release_id: str
    title: str
    album_artist: str | None
    release_date: str | None
    disc_number: int | None
    track_number: int | None
    evidence: FieldEvidence


def album_group_document(value: AlbumGroupV1) -> dict[str, object]:
    return asdict(value)


def parse_album_group(raw: object) -> AlbumGroupV1:
    if not isinstance(raw, dict) or set(raw) != {
        "schema_version",
        "key",
        "provider",
        "release_id",
        "title",
        "album_artist",
        "release_date",
        "disc_number",
        "track_number",
        "evidence",
    }:
        raise ValueError("metadata_album_group_invalid")
    provider = _bounded_text(raw["provider"], maximum=100)
    if provider == "MUSICBRAINZ":
        identity = str(UUID(_bounded_text(raw["release_id"])))
        key = f"musicbrainz:release:{identity}"
    else:
        identity = _bounded_text(raw["release_id"], maximum=128)
        if (
            re.fullmatch(r"[A-Z][A-Z0-9_]{0,99}", provider) is None
            or re.fullmatch(r"[A-Za-z0-9._-]{1,128}", identity) is None
        ):
            raise ValueError("metadata_album_group_invalid")
        key = f"native:{provider.lower()}:album:{identity}"
    if type(raw["schema_version"]) is not int or raw["schema_version"] != 1 or raw["key"] != key:
        raise ValueError("metadata_album_group_invalid")
    values = validate_fields(
        {
            "album": raw["title"],
            "album_artist": raw["album_artist"],
            "release_date": raw["release_date"],
            "disc_number": raw["disc_number"],
            "track_number": raw["track_number"],
        }
    )
    title = _bounded_text(values["album"])
    if not strip_source_site(title):
        raise ValueError("metadata_album_group_invalid")
    evidence = raw["evidence"]
    if not isinstance(evidence, dict) or set(evidence) != {
        "source",
        "source_id",
        "observed_at",
        "normalization_version",
        "locked",
    }:
        raise ValueError("metadata_album_group_invalid")
    source: MetadataSource = "MUSICBRAINZ" if provider == "MUSICBRAINZ" else "SOURCE_NATIVE"
    if (
        evidence["source"] != source
        or type(evidence["locked"]) is not bool
        or (provider == "MUSICBRAINZ" and evidence["source_id"] != key)
    ):
        raise ValueError("metadata_album_group_invalid")
    observed_at = _bounded_text(evidence["observed_at"], maximum=100)
    datetime.fromisoformat(observed_at)
    proof = FieldEvidence(
        source,
        _opaque_source_id(evidence["source_id"]),
        observed_at,
        evidence["locked"],
        _bounded_text(evidence["normalization_version"], maximum=100),
    )
    return AlbumGroupV1(
        1,
        key,
        provider,
        identity,
        title,
        _bounded_text(values["album_artist"]) if values["album_artist"] is not None else None,
        cast(str | None, values["release_date"]),
        cast(int | None, values["disc_number"]),
        cast(int | None, values["track_number"]),
        proof,
    )


def album_group_for(candidate: MetadataCandidate, evidence: FieldEvidence) -> AlbumGroupV1 | None:
    """Service must also verify that edition fields were applied and no manual lock conflicts."""
    if (
        not candidate.release_hydrated
        or candidate.release_position_ambiguous
        or (not candidate.auto_eligible and not evidence.locked)
    ):
        return None
    try:
        return parse_album_group(
            {
                "schema_version": 1,
                "key": candidate.source_id,
                "provider": "MUSICBRAINZ",
                "release_id": candidate.fields.get("mb_release_id"),
                "title": candidate.fields.get("album"),
                "album_artist": candidate.fields.get("album_artist"),
                "release_date": candidate.fields.get("release_date"),
                "disc_number": candidate.fields.get("disc_number"),
                "track_number": candidate.fields.get("track_number"),
                "evidence": asdict(evidence),
            }
        )
    except ValueError, TypeError:
        return None


def native_album_group_for(source: SourceMetadata, evidence: FieldEvidence) -> AlbumGroupV1 | None:
    """Native album ID denotes an explicit selected track-to-album association.

    The producer must omit this ID for playlists, ambiguous multi-album tracks,
    uploaders or inferred title groups. The service checks effective field locks
    and contradictory embedded MB release evidence before publishing it.
    """
    identity = source.external_ids.get("native_album_id")
    if not identity or evidence.source != "SOURCE_NATIVE":
        return None
    provider = source.provider.upper()
    # Transport lanes cannot namespace provider-specific album IDs safely.
    if provider in {"YT_DLP", "YTDLP", "MUSIC_SITES", "MUSICBRAINZ", "NATIVE", "UNKNOWN"}:
        return None
    try:
        return parse_album_group(
            {
                "schema_version": 1,
                "key": f"native:{provider.lower()}:album:{identity}",
                "provider": provider,
                "release_id": identity,
                "title": source.fields.get("album"),
                "album_artist": source.fields.get("album_artist"),
                "release_date": source.fields.get("release_date"),
                "disc_number": source.fields.get("disc_number"),
                "track_number": source.fields.get("track_number"),
                "evidence": asdict(evidence),
            }
        )
    except ValueError, TypeError:
        return None


def automatic_candidate(
    query: MetadataQuery, candidates: tuple[MetadataCandidate, ...]
) -> MetadataCandidate | None:
    """Different releases remain ambiguous even when they contain the same recording."""
    exact = tuple(candidate for candidate in candidates if candidate.exact_for(query))
    return exact[0] if len(exact) == 1 else None

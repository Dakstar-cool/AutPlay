"""Display labels are derived from source evidence independently of recording identity."""

import json
import re
import unicodedata
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from autplay.domain.artist_credits import (
    RecordingCredit,
    declared_credit,
    display_credit,
    display_provisional_credit,
    recording_credit,
    single_stage_credit,
    trim_repeated_credit,
)
from autplay.domain.featured_artists import featured_names, primary_credit
from autplay.domain.title_edits import edit_title, session_parts

_AUDIO = re.compile(r"\.(?:mp3|flac|m4a|aac|ogg|oga|opus|wav|aif|aiff|alac|wma|aifc)$", re.I)
_BAND = re.compile(r"(?<![\w])25\s*(?:[/\u2010\u2011\u2013—-]|\s)\s*17(?![\w])")
_TYPOGRAPHY = str.maketrans("\u2019\u2018\u2010\u2011\u2013—", "''----")

_SEPARATOR = re.compile(r"\s+[-\u2013—]\s+|_[-\u2013—]_")
_SNAKE_WORD = re.compile(r"[^\W_]+(?:[-\u2019'][^\W_]+)*")
_PREMIERE_LABEL = (
    r"(?:(?:официальная )?премьера (?:трека|песни|сингла|клипа)|"
    r"официальная премьера|official track premiere)"
)
_VIDEO_LABEL = (
    r"(?:официальное аудио|официальный видеоклип|лирик[-\u2013—]видео"
    r"|текст песни|видео \u0441 текстом)"
)
_PROMO_LABEL = r"(?:новый трек|новая песня|новинка (?:19|20)[0-9]{2}|new song)"
_TITLE_NOTICE_SEPARATOR = r"(?:\s*[\u2013—|]\s*|\s+(?:-|//)\s+)"


def _notice_rules() -> dict[str, list[str]]:
    rules: dict[str, list[str]] = {"source": [], "display": []}
    file = Path(__file__).with_name("labels") / "autplay-title-notices.tsv"
    for line in file.read_text(encoding="utf-8").splitlines():
        kind, pattern = line.split("\t", 1)
        rules[kind].append(pattern)
    return rules


def _title_notice_pattern(rules: list[str], *, allow_mixed_groups: bool) -> re.Pattern[str]:
    label = "(?:" + "|".join(rules) + ")"
    group_separator = rf"(?:\s*[/|,]\s*|{_TITLE_NOTICE_SEPARATOR})"
    group = rf"{label}(?:{group_separator}{label})*" if allow_mixed_groups else label
    return re.compile(
        rf"(?:{_TITLE_NOTICE_SEPARATOR})?(?:\(\s*{group}\s*[!.]*\s*\)|\[\s*{group}\s*[!.]*\s*\])"
        rf"|(?:{_TITLE_NOTICE_SEPARATOR}{label}|(?:\s*-\s*|\s+){_PREMIERE_LABEL}"
        rf"|(?P<leading_premiere>^{_PREMIERE_LABEL}))"
        rf"\s*[!.]*(?:\s*\|(?=\s*$))?(?=\s*(?:$|[\[(]|{_TITLE_NOTICE_SEPARATOR}))",
        re.I,
    )


_AUDITED_TITLE_NOTICES = _notice_rules()
_SOURCE_TITLE_NOTICES = [
    _PREMIERE_LABEL,
    _VIDEO_LABEL,
    _PROMO_LABEL,
    *_AUDITED_TITLE_NOTICES["source"],
]
_TITLE_NOTICE = _title_notice_pattern(_SOURCE_TITLE_NOTICES, allow_mixed_groups=False)
_DISPLAY_TITLE_NOTICE = _title_notice_pattern(
    _SOURCE_TITLE_NOTICES + _AUDITED_TITLE_NOTICES["display"], allow_mixed_groups=True
)
_CAPTIONED_LYRICS = re.compile(r"(\(\s*lyrics?\s*\)|\[\s*lyrics?\s*])\s*\[\s*cc\s*]", re.I)
_NOTICE = (
    r"(?:official (?:music video|audio|video|lyrics? video|visualizer)"
    r"|mood video|официальный клип|официальное видео)"
)
_DETAIL = r"(?:19|20)\d{2}|remaster(?:ed)?(?: \d{4})?|hd|4k|with lyrics|feat\.? [^\[\]()]+"
_GROUP_NOTICE = re.compile(
    r"(?:\s+[|\u2013—-]\s*)?([\[(])\s*"
    + _NOTICE
    + r"(?:\s*[-\u2013—/|:,]\s*([^\[\]()]+?)|\s+("
    + _DETAIL
    + r"))?\s*!?\s*([\])])",
    re.I,
)
_GROUP_NOTICE_AFTER_DETAIL = re.compile(
    r"([\[(])\s*([^\[\]()]+?)\s*(?:[/|,]|\s[-\u2013—]\s)\s*" + _NOTICE + r"\s*([\])])", re.I
)
_SEPARATE_NOTICE = re.compile(
    r"""(?:\s+[-\u2013—]\s*|\s*\|\s*|(?<=[)\]"”»])\s+)"""
    + _NOTICE
    + r"(?:\s+((?:19|20)\d{2}))?(?:\s+(?:HD|4K))?(?:\s*\|(?=\s*$))?"
    + r"(?=\s*(?:$|[\[(|]|\s[-\u2013—]\s))",
    re.I,
)
_PLACEHOLDERS = {"unknown artist", "<unknown>"}
_DERIVED = {"FILENAME", "SOURCE_LABEL"}
_PROVISIONAL = _DERIVED | {"EMBEDDED", "SOURCE_NATIVE"}
_HCWW_VIDEO_CREDIT = re.compile(
    r"\s+[-\u2013—|]\s*HC WORLDWIDE\s*\(OFFICIAL (?:FULL HD|HD|4K) VERSION HCWW\)\s*$", re.I
)
_POSSIBLE_DECORATION = re.compile(r'[_@|\u2013—\[\]()"”»-]')
_VENUE_CREDIT = re.compile(r"\s+(?:live\s+@\s*([^@|()\[\]]{1,80})|@\s*(16\s+тонн))$", re.I)
DISPLAY_VERSION = "display-v9"

_SITE = r"(?:https?://)?(?:www\.)?(?:muzmo\.ru|hitmos?(?:\.(?:ru|me|top|net|com|fm))?|lightaudio\.ru|mp3on\.net|zaycev\.net)/?"
_SITE_HINT = re.compile(r"muzmo|hitmo|lightaudio|mp3on|zaycev", re.I)
_SITE_GROUP = re.compile(rf"\[\s*{_SITE}\s*\]|\(\s*{_SITE}\s*\)", re.I)
_SITE_TAG = rf"(?:{_SITE_GROUP.pattern}|{_SITE})"
_JOIN = r"(?:\s*[,;|_]\s*|\s+[-\u2013\u2014]\s+|\s+)"
_SITE_EDGES = re.compile(rf"^(?:{_SITE_TAG}(?:{_JOIN}|$))+|(?:(?:{_JOIN}){_SITE_TAG})+$", re.I)
_SITE_BETWEEN = re.compile(rf"{_JOIN}{_SITE_TAG}(?={_JOIN})", re.I)


def strip_source_site(value: str) -> str:
    """Only remove known source tags, keeping other domains and punctuation in names."""
    if not _SITE_HINT.search(value):
        return value
    value = value.strip()
    extension = _AUDIO.search(value)
    stem = value[: extension.start()] if extension else value
    clean = _SITE_EDGES.sub("", stem)
    clean = display(_SITE_GROUP.sub(" ", _SITE_BETWEEN.sub("", clean)))
    return clean + extension[0] if extension and clean else clean


def performance_title(title: str) -> str:
    """Keep the venue or session as an edition qualifier on a provisional title."""
    title = _VENUE_CREDIT.sub(lambda m: f" (Live at {m[1] or m[2]})", title)
    base, session = session_parts(title)
    return edit_title(f"{base} ({session})" if session else title)


def strip_video_credit(title: str) -> str:
    title = _HCWW_VIDEO_CREDIT.sub("", title) or title
    return re.sub(
        r"([\[(])(uncensored|censored|explicit|clean)\s+official\s+(?:music\s+)?video([\])])",
        r"\1\2\3",
        title,
        flags=re.I,
    )


def display(value: str) -> str:
    return " ".join(unicodedata.normalize("NFC", value).split())


def strip_title_notices(title: str, *, display_only: bool = False) -> str:
    """Use the wider display rules only after recording lookup and metadata projection."""
    normalized = display(title)
    pattern = _DISPLAY_TITLE_NOTICE if display_only else _TITLE_NOTICE
    current = normalized
    while True:
        without_caption_tag = _CAPTIONED_LYRICS.sub(r"\1", current)
        stripped = display(
            pattern.sub(
                lambda match: match[0] if match["leading_premiere"] else " ", without_caption_tag
            )
        )
        if not stripped:
            return title
        if stripped == current:
            return title if current == normalized else current
        current = stripped


def search_label(value: str) -> str:
    value = unicodedata.normalize("NFKC", value).translate(_TYPOGRAPHY)
    return _BAND.sub("25/17", " ".join(value.split())).casefold()


def _unpack_words(label: str) -> str:
    if "_" not in label:
        return label
    words = label.split("_")
    if len(words) < 2 or not all(
        _SNAKE_WORD.fullmatch(word) or word.casefold() in {"ft.", "feat."} for word in words
    ):
        return label
    if len(words) == 2 and any(len(w) < 2 or not w.isalpha() or w.isupper() for w in words):
        return label
    if sum(any(c.isalpha() for c in word) for word in words) < 2:
        return label
    return " ".join(words)


def _remove_notice(match: re.Match[str]) -> str:
    opening, *details, closing = match.groups()
    if (opening, closing) not in {("(", ")"), ("[", "]")}:
        return match[0]
    detail = next((value.strip() for value in details if value), "")
    if detail and detail.casefold() not in {"hd", "4k", "with lyrics"}:
        return f" {opening}{detail}{closing} "
    return " "


def _source_artist(value: str) -> str:
    return display_credit(_BAND.sub("25/17", value))


def track_names(
    title: str | None,
    artist: str | None,
    *,
    filename: bool = True,
    source_id: str | None = None,
    catalog: RecordingCredit | None = None,
    move_featured: bool = True,
) -> tuple[str | None, str | None]:
    name, credit = _source_names(
        title, artist, filename=filename, source_id=source_id, catalog=catalog
    )
    if not move_featured or not name or not credit:
        return name, credit
    return featured_names(name, credit, guest_name=None if catalog else _source_artist)


def _source_names(
    title: str | None,
    artist: str | None,
    *,
    filename: bool = True,
    source_id: str | None = None,
    catalog: RecordingCredit | None = None,
    infer_placeholder: bool = True,
) -> tuple[str | None, str | None]:
    """Clean provisional source labels; a verified catalog title keeps its published spelling."""
    name = display(title) if title else title
    label = display(artist) if artist else artist
    if filename:
        if name:
            name = strip_source_site(name) or None
        if label:
            label = strip_source_site(label) or None
    linked = catalog if catalog and label and catalog.matches(label) else None
    credit = linked.preferred if linked else _source_artist(label) if label else label
    if not filename or not name:
        return name, credit
    is_file = bool(_AUDIO.search(name))
    stage = (
        linked.single
        if linked
        else single_stage_credit(credit) or (declared_credit(label) if label else None)
    )
    stem = _AUDIO.sub("", name) if is_file else name
    if (
        source_id
        and source_id.isascii()
        and source_id.isdecimal()
        and stem.endswith("_" + source_id)
    ):
        stem = stem[: -len(source_id) - 1] or stem
    if is_file:
        stem = strip_source_site(stem.replace("_", " "))
        if not stem:
            return None, credit
    elif re.search(r"_[-\u2013—]_", stem):
        stem = " - ".join(_unpack_words(part) for part in re.split(r"_[-\u2013—]_", stem))
    without_labels = strip_title_notices(stem)
    if without_labels != stem and (
        not credit
        or (
            not (stage and stage.key.fullmatch(without_labels))
            and search_label(without_labels) != search_label(credit)
        )
    ):
        stem = without_labels
    if not stage and not is_file and not _POSSIBLE_DECORATION.search(name):
        return edit_title(stem), credit
    # First remove wrappers so 'Artist - Title - Official Video' retains the recording title.
    groups = _GROUP_NOTICE_AFTER_DETAIL.sub(
        _remove_notice, _GROUP_NOTICE.sub(_remove_notice, strip_video_credit(stem))
    )
    stem = display(_SEPARATE_NOTICE.sub(lambda m: f" ({m[1]}) " if m[1] else " ", groups)) or stem
    known = search_label(credit) if credit else None
    if infer_placeholder and not linked and known in _PLACEHOLDERS:
        known = None
    while (separator := _SEPARATOR.search(stem)) is not None:
        prefix, rest = stem[: separator.start()], stem[separator.end() :]
        matches = known and (
            (stage is not None and stage.key.fullmatch(prefix) is not None)
            or search_label(display_credit(prefix)) == known
            or search_label(display_credit(_unpack_words(prefix))) == known
        )
        infer = is_file and not known and not _SEPARATOR.search(rest)
        if not rest or not prefix or not (matches or infer):
            break
        if infer:
            credit = _source_artist(prefix)
            stage = single_stage_credit(credit)
            known = search_label(credit)
        stem = rest
    if not is_file and search_label(stem) != known:
        stem = _unpack_words(stem)
    if stage:
        stem = stage.trim_title(stem)
    elif credit and known:
        stem = trim_repeated_credit(stem, credit)
    return performance_title(stem or name), credit


def project_names(
    document: dict[str, Any],
    raw_title: str | None,
    raw_artist: str | None,
    catalog: RecordingCredit | None = None,
) -> dict[str, Any]:
    fields = dict(document.get("fields", {}))
    proofs = dict(document.get("provenance", {}))
    confirmed = document.get("catalog_identity_v1") or {}
    canonical = confirmed.get("fields") or {}
    if not (
        canonical.get("mb_recording_id")
        and canonical["mb_recording_id"] == fields.get("mb_recording_id")
        and canonical.get("mb_release_id")
        and canonical["mb_release_id"] == fields.get("mb_release_id")
    ):
        canonical = {}
    if canonical:
        for kind in ("track_members", "recording_members"):
            linked = recording_credit(confirmed.get(kind))
            if linked and linked.matches(str(canonical.get("artist") or "")):
                catalog = linked
                break
    artist_proof = proofs.get("artist") or {}

    def cleared_source_tag(key: str) -> bool:
        proof = proofs.get(key) or {}
        return (
            proof.get("source") in _PROVISIONAL
            and proof.get("normalization_version") in {"display-v8", DISPLAY_VERSION}
            and fields.get(key) is None
        )

    def protected(key: str) -> bool:
        proof = proofs.get(key) or {}
        return bool(
            proof.get("locked")
            or proof.get("source") == "USER"
            or (key in fields and fields[key] is None and not cleared_source_tag(key))
        )

    hint = fields.get("artist", raw_artist)
    if artist_proof.get("source") in _DERIVED or cleared_source_tag("artist"):
        hint = raw_artist
    if canonical.get("artist") and not protected("artist"):
        hint = canonical["artist"]
    originals = dict(document.get("name_originals_v1", {}))
    # A new title must not inherit guests that came solely from its predecessor.
    previous_artist = originals.get("artist") or {}
    original_artist = previous_artist.get("value")
    original_proof = previous_artist.get("provenance") or {}
    restore_credit = (
        not canonical
        and not protected("artist")
        and artist_proof.get("source") in {"EMBEDDED", "SOURCE_NATIVE"}
        and artist_proof.get("normalization_version") == DISPLAY_VERSION
        and original_proof.get("source_id") == artist_proof.get("source_id")
        and isinstance(hint, str)
        and isinstance(original_artist, str)
        and primary_credit(hint) != hint
    )
    if restore_credit:
        hint = original_artist
    # A normalized embedded tag may be the only place the two roles were declared.
    if (
        not canonical
        and isinstance(hint, str)
        and not artist_proof.get("locked")
        and artist_proof.get("source") in {"EMBEDDED", "SOURCE_NATIVE"}
        and artist_proof.get("normalization_version")
        in {
            "display-v3",
            "display-v4",
            "display-v5",
            "display-v6",
            "display-v7",
            "display-v8",
            DISPLAY_VERSION,
        }
    ):
        original = (originals.get("artist") or {}).get("value")
        declared = declared_credit(original) if isinstance(original, str) else None
        if declared and declared.stage.casefold() == hint.casefold():
            hint = original
    native_id = (document.get("acquisition_evidence") or {}).get("source_id")
    infer_placeholder = (
        not canonical
        and not protected("artist")
        and ("artist" not in fields or artist_proof.get("source") in _PROVISIONAL)
    )
    title, artist = _source_names(
        raw_title,
        hint,
        source_id=native_id if isinstance(native_id, str) else None,
        catalog=catalog,
        infer_placeholder=infer_placeholder,
    )
    # A name recovered from a filename must not be attributed to an embedded placeholder.
    recovered_artist = (
        infer_placeholder
        and isinstance(hint, str)
        and search_label(hint) in _PLACEHOLDERS
        and artist
        and search_label(artist) not in _PLACEHOLDERS
    )
    if artist and not canonical and not (catalog and hint and catalog.matches(hint)):
        artist = display_provisional_credit(artist)
    title_proof = proofs.get("title") or {}
    stored_title = fields.get("title")
    if isinstance(stored_title, str) and title_proof.get("source") in {"EMBEDDED", "SOURCE_NATIVE"}:
        title = _source_names(
            stored_title, hint, catalog=catalog, infer_placeholder=infer_placeholder
        )[0]
        # The embedded tag can be the only evidence for a guest after an earlier projection.
        original_title = (originals.get("title") or {}).get("value")
        if (
            title_proof.get("normalization_version") == DISPLAY_VERSION
            and isinstance(original_title, str)
            and artist
        ):
            original_name = _source_names(
                original_title, hint, catalog=catalog, infer_placeholder=infer_placeholder
            )[0]
            if (
                original_name
                and original_name != title
                and featured_names(original_name, artist)[0] == title
            ):
                title = original_name
    display_title = canonical.get("title") or title
    display_artist = canonical.get("artist") or artist
    if display_artist and catalog and catalog.matches(display_artist):
        display_artist = catalog.preferred
    movable = {
        key
        for key in ("title", "artist")
        if not protected(key)
        and (
            key not in fields
            or canonical.get(key)
            or (proofs.get(key) or {}).get("source") in _PROVISIONAL
        )
    }
    moved = {}
    if "title" in movable and display_title and display_artist:
        credit = display_artist if "artist" in movable else fields.get("artist")
        if isinstance(credit, str):
            normalize = "artist" in movable and not canonical and not catalog
            name, combined = featured_names(
                display_title, credit, guest_name=_source_artist if normalize else None
            )
            if name != display_title and (combined == credit or "artist" in movable):
                moved = {"title": name, "artist": combined}
    changed = False
    for key, fallback, raw in (("artist", artist, raw_artist), ("title", title, raw_title)):
        old = fields.get(key)
        proof = proofs.get(key) or {}
        if protected(key):
            continue
        if canonical.get(key):
            value = canonical[key]
            if key == "artist" and catalog and catalog.matches(value):
                value = catalog.preferred
            source, source_id = "MUSICBRAINZ", canonical["mb_recording_id"]
        elif (
            key in fields
            and proof.get("source") not in _DERIVED
            and not cleared_source_tag(key)
            and not (key == "artist" and recovered_artist)
        ):
            if not isinstance(old, str):
                continue
            value = display(old)
            if key == "artist":
                if catalog and catalog.matches(value):
                    value = catalog.preferred
                elif proof.get("source") in _PROVISIONAL:
                    value = _source_artist(value)
                if proof.get("source") in _PROVISIONAL:
                    if restore_credit:
                        value = artist
                    else:
                        value = strip_source_site(value) or None
                        if value and not (catalog and catalog.matches(value)):
                            value = display_provisional_credit(value)
            if key == "title" and proof.get("source") in {"EMBEDDED", "SOURCE_NATIVE"}:
                value = fallback
            if not proof or (key not in moved and value == old):
                continue
            source, source_id = proof["source"], proof["source_id"]
        else:
            value = fallback
            source = "FILENAME" if raw_title and _AUDIO.search(raw_title) else "SOURCE_LABEL"
            source_id = "track-description-v9"
            if key not in moved and value == raw and key not in fields:
                continue
        value = moved.get(key, value)
        evidence_value = old if isinstance(old, str) else raw
        site_only = (
            value is None
            and isinstance(evidence_value, str)
            and bool(_SITE_HINT.search(evidence_value))
            and not strip_source_site(evidence_value)
        )
        if (
            value == old
            and (key in fields or not site_only)
            and (source != "MUSICBRAINZ" or proof.get("source") == source)
        ):
            continue
        if value is None and proof.get("source") in _DERIVED and not site_only:
            fields.pop(key)
            proofs.pop(key)
        elif site_only or (
            isinstance(value, str) and 0 < len(value) <= 500 and all(ord(c) >= 32 for c in value)
        ):
            fields[key] = value
            proofs[key] = {
                "source": source,
                "source_id": source_id,
                "observed_at": proof.get("observed_at")
                if proof.get("source") == source
                else datetime.now(UTC).isoformat(),
                "locked": False,
                "normalization_version": DISPLAY_VERSION,
            }
        else:
            continue
        originals.setdefault(
            key,
            {
                "present": key in document.get("fields", {}),
                "value": old,
                "provenance": proof or None,
            },
        )
        changed = True
    if not changed:
        return document
    result = {**document, "fields": fields, "provenance": proofs, "name_originals_v1": originals}
    # Match the JSONB column's serialized size limit, including the original descriptive evidence.
    return result if len(json.dumps(result, ensure_ascii=False).encode()) <= 65536 else document

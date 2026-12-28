"""Separate a reliable reason to retry from evidence fit for a Vault reference."""

import re
import unicodedata
from collections.abc import Callable
from typing import Any

from autplay.domain.featured_artists import featured_names, primary_credit
from autplay.domain.music_variations import cover_evidence, split_label, variation_kind

Document = dict[str, Any]
Lookup = Callable[[str, str], Document]
MIN_SCORE = 0.98
MIN_REFERENCE_BPS = 192_000


def reference_bitrate(value: object) -> bool:
    return type(value) is int and value >= MIN_REFERENCE_BPS


# Alternate credits used in the public catalogue. An alias alone cannot certify a file.
_ALIASES = {
    "земфира": "zемфира",  # noqa: RUF001
    "наутилуспомпилиус": "nautiluspompilius",
    "тату": "tatu",
    "серебро": "serebro",  # noqa: RUF001
    "дельфин": "dolphin",
    "сироткин": "sirotkin",
    "смысловыегаллюцинации": "smyslovyegallyutsinatsii",
}
_BACKING = re.compile(r"\b(?:минусовк[аиу]|karaoke version|backing track|minus one)\b", re.I)
_SPECIAL = re.compile(
    r"\blive\b|stereo mix|dolby atmos|DJ.mix|\bclean\b|remix|karaoke|instrumental|demo version",
    re.I,
)


def key(value: str) -> str:
    return "".join(
        unicodedata.normalize("NFD", ch)[0] if unicodedata.name(ch, "").startswith("LATIN") else ch
        for ch in value.casefold().replace("ё", "\u0435")
        if ch.isalnum()
    )


def _credit(name: str) -> str:
    value = key(name)
    return _ALIASES.get(value, value)


def fits(job: Document, row: Document) -> bool:
    return key(job["title"]) == key(row["title"]) and _credit(job["artist"]) in {
        _credit(n) for n in row["artists"]
    }


def rows(job: Document) -> list[Document]:
    return [
        dict(
            row,
            score=group["score"],
            acoustid=group["id"],
            gap=abs(job["seconds"] - (row.get("duration") or 0)),
        )
        for group in job["matches"]
        for row in group["recordings"]
    ]


def screen(job: Document) -> str:
    artist, title = job["artist"], job["title"]
    if not _BACKING.search(title) and any(_BACKING.search(v) for v in job["tags"].values()):
        return "backing_track"
    pool = rows(job)
    if any(fits(job, row) for row in pool):
        return "matched"
    # Mixed attribution, featuring credits, transliterations and a weak or missing
    # fingerprint are not grounds for discarding a perfectly good recording.
    lead = _credit(primary_credit(artist))
    song, _ = featured_names(title, artist)
    strong = [r for r in pool if r["score"] >= MIN_SCORE]
    if (
        strong
        and lead
        and all(
            r["artists"]
            and key(r["title"]) == key(song)
            and all(
                _credit(a)
                and _credit(a).isascii() == lead.isascii()
                and _credit(a) not in _credit(artist)
                and lead not in _credit(a)
                for a in r["artists"]
            )
            for r in strong
        )
    ):
        return "artist_conflict"
    return "review"


def _performance_links(doc: Document) -> list[Document]:
    return [
        r
        for r in doc.get("relations", [])
        if r.get("type") == "performance"
        and r.get("direction") == "forward"
        and r.get("target-type") == "work"
    ]


def live_recording(doc: Document) -> bool:
    """Only use recording-level evidence. A live compilation can contain studio tracks."""
    note = doc.get("disambiguation") or ""
    return bool(
        re.search(r"\blive\b|\bконцертн(?:ая|ое|ый)\b", note, re.I)  # noqa: RUF001
        or variation_kind(None, False, None, None, doc.get("title")) == "LIVE"
        or any("live" in (r.get("attributes") or []) for r in _performance_links(doc))
    )


def _version_matches(job: Document, row: Document) -> bool:
    if fits(job, row):
        return True
    title = row["title"]
    label = split_label(title)
    if label and variation_kind(None, False, None, None, title) == "LIVE":
        return fits(job, dict(row, title=label[0]))
    return False


def check_version(job: Document, codes: set[str], lookup: Lookup) -> str:
    """Reject only a confidently identified live performance of a non-live request."""
    if variation_kind(None, False, None, None, job["title"]) == "LIVE":
        return "requested_live"
    if proof := job.get("vault_proof"):
        ids = {proof["mbid"]}
    else:
        eligible = [
            r
            for r in rows(job)
            if _version_matches(job, r) and r["score"] >= MIN_SCORE and r["gap"] <= 2
        ]
        supported = [r for r in eligible if codes.intersection(r["isrcs"])]
        ids = {r["id"] for r in supported or eligible}
    if not ids:
        return "unconfirmed"
    if len(ids) > 1:
        return "ambiguous"
    identifier = next(iter(ids))
    doc = lookup("recording", identifier)
    if doc.get("id") != identifier:
        return "unavailable"
    credit = [v.get("artist", {}).get("name", "") for v in doc.get("artist-credit", [])]
    if not _version_matches(job, {"title": doc.get("title", ""), "artists": credit}):
        return "ambiguous"
    if not live_recording(doc):
        return "checked"
    # A runner-up may be the only recording within the time tolerance.
    # Duration alone cannot settle competing high-confidence attributions.
    if not proof and any(
        r["id"] != identifier and r["score"] >= MIN_SCORE and _version_matches(job, r)
        for r in rows(job)
    ):
        return "ambiguous"
    return "live"


def duration_evidence(job: Document, expected: float, lookup: Lookup) -> Document | None:
    """Resolve two nearby timings only through the same independent recording."""
    actual = job["seconds"]
    if (
        job["provider"] != "hitmo"
        or not 2 < abs(actual - expected) <= 4
        or cover_evidence(job)
        or cover_evidence(job["tags"])
        or job.get("version_check") in {"live", "requested_live", "unavailable"}
    ):
        return None
    # Require a single ISRC-backed attribution, not just a plausible duration.
    candidates = [r for r in rows(job) if r["score"] >= MIN_SCORE and r["gap"] <= 2 and r["isrcs"]]
    if not candidates or any(not fits(job, r) for r in candidates):
        return None
    best = max(candidates, key=lambda r: r["score"])
    if (
        len({r["id"] for r in candidates}) != 1
        or best["score"] < 0.99
        or not best["acoustid"]
        or abs(best["duration"] - expected) > 2
    ):
        return None
    doc = lookup("recording", best["id"])
    ms = doc.get("length")
    codes = set(best["isrcs"]).intersection(doc.get("isrcs", []))
    credit = [v.get("artist", {}).get("name", "") for v in doc.get("artist-credit", [])]
    if (
        doc.get("id") != best["id"]
        or type(ms) is not int
        or abs(ms / 1000 - expected) > 2
        or abs(ms / 1000 - actual) > 2
        or len(codes) != 1
        or not fits(job, {"title": doc.get("title", ""), "artists": credit})
        or live_recording(doc)
        or _SPECIAL.search(doc.get("disambiguation", ""))
        or any(r.get("attributes") for r in _performance_links(doc))
        or not any(r.get("status") == "Official" and r.get("id") for r in doc.get("releases", []))
    ):
        return None
    code = codes.pop()
    if not re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", code) or any(
        tag and re.sub(r"[\s-]", "", tag.upper()) != code
        for tag in (job["tags"].get("isrc"), job["tags"].get("tsrc"))
    ):
        return None
    return dict(
        sha256=job["sha256"],
        expected=expected,
        length_ms=ms,
        mbid=best["id"],
        isrc=code,
        score=best["score"],
    )


def assess(job: Document, codes: set[str], lookup: Lookup) -> Document:
    """Verify release, credit, ISRC, and both directions of the work relationship."""
    cover = cover_evidence(job) or cover_evidence(job["tags"])
    candidates = rows(job)
    suitable = [r for r in candidates if fits(job, r)]
    result: Document = {
        "status": "cover" if cover else "review",
        "cover": cover,
        "artist_title": bool(suitable),
        "official": False,
        "isrcs": [],
        "unique": False,
    }
    if not suitable:
        return result

    def rank(r: Document) -> tuple[bool, bool, bool, float, float]:
        return (
            r["score"] >= MIN_SCORE,
            r["gap"] <= 2,
            bool(codes.intersection(r["isrcs"])),
            r["score"],
            -r["gap"],
        )

    choice = max(suitable, key=rank)
    matched = [
        r
        for r in suitable
        if r["score"] >= MIN_SCORE and r["gap"] <= 2 and codes.intersection(r["isrcs"])
    ]
    doc = lookup("recording", choice["id"])
    if doc.get("id") != choice["id"]:
        return result
    releases = [
        r["id"] for r in doc.get("releases", []) if r.get("status") == "Official" and r.get("id")
    ]
    isrcs = sorted(codes.intersection(choice["isrcs"]).intersection(doc.get("isrcs", [])))
    links = _performance_links(doc)
    if any("cover" in r.get("attributes", []) for r in links):
        cover = "performance_cover"
        result.update(status="cover", cover=cover)
    rivals = [
        r
        for r in candidates
        if r["score"] >= MIN_SCORE
        and r["gap"] <= 2
        and not {_credit(n) for n in r["artists"]}.intersection(
            _credit(n) for n in choice["artists"]
        )
    ]
    credited = [v.get("artist", {}).get("name", "") for v in doc.get("artist-credit", [])]
    result.update(
        mbid=choice["id"],
        acoustid=choice["acoustid"],
        score=choice["score"],
        official=bool(releases),
        isrcs=isrcs,
        conflicting=bool(rivals),
        release=releases[0] if releases else None,
    )
    if (
        cover
        or rivals
        or not releases
        or choice["score"] < MIN_SCORE
        or choice["gap"] > 2
        or not choice["acoustid"]
        or not fits(job, {"title": doc.get("title", ""), "artists": credited})
        or live_recording(doc)
        or _SPECIAL.search(doc.get("disambiguation", ""))
        or any(x.get("attributes") for x in links)
    ):
        return result
    result.update(status="studio")
    if len(links) != 1 or links[0].get("attributes") != [] or not isrcs:
        return result
    work = links[0].get("work", {}).get("id")
    if not work:
        return result
    reverse = lookup("work", work)
    links_back = [
        r
        for r in reverse.get("relations", [])
        if r.get("type") == "performance"
        and r.get("direction") == "backward"
        and r.get("recording", {}).get("id") == choice["id"]
    ]
    if reverse.get("id") == work and len(links_back) == 1 and links_back[0].get("attributes") == []:
        unique = len({r["id"] for r in matched}) == len(isrcs) == 1
        result.update(status="strong", unique=unique, work=work)
    return result

"""Safe presentation of the owner's archive, including legacy scanner rows."""

import re
from typing import Any
from urllib.parse import urlsplit
from uuid import uuid4

from autplay.adapters.preservation_search import public_link

_PRIVATE = re.compile(
    r"(?i)://|\\|(?:^|[\s=:])/(?:\S+/)|(?:bearer\s|(?:token|secret|password|signature|api[_-]?key)\s*[:=])"
)
_PUBLIC_SITES = {
    "musicbrainz.org",
    "community.metabrainz.org",
    "www.theguardian.com",
    "time.com",
    "www.thefader.com",
    "en.yna.co.kr",
}
_PROVIDERS = {
    "youtube": "YouTube",
    "soundcloud": "SoundCloud",
    "musicbrainz": "MusicBrainz",
    "apple": "Apple Music",
    "jamendo": "Jamendo",
    "yandex": "Yandex Music",
}
_PUBLICATION_IDS = {
    "youtube": re.compile(r"[A-Za-z0-9_-]{11}"),
    "soundcloud": re.compile(r"[1-9][0-9]{0,18}"),
}
_FIELDS = (
    "artist",
    "title",
    "version",
    "edition_id",
    "isrc",
    "recording_id",
    "release_id",
    "year",
    "tracklist",
    "track_number",
    "duration_ms",
    "fingerprint",
    "sha256",
)


def archive_text(value: object) -> str:
    """Never interpolate paths, links or credentials as descriptions."""
    if isinstance(value, list):
        return " · ".join(archive_text(item) for item in value)
    if value is None or value == "" or isinstance(value, dict):
        return "—"
    text = str(value)
    return "—" if _PRIVATE.search(text) else text


def evidence_link(value: object) -> str | None:
    if isinstance(value, str) and value.startswith("https://") and "\\" not in value:
        try:
            url = urlsplit(value)
        except ValueError:
            return None
        if url.netloc in _PUBLIC_SITES and not url.query and not url.fragment:
            return value
    return None


def _source_link(candidate: dict[str, Any]) -> str | None:
    # Never use a stored provider URL directly, even for an otherwise valid result.
    canonical = public_link(candidate["source"], candidate["object_id"])
    return canonical if canonical == candidate.get("link") else None


def _copy_summary(copies: dict[str, Any]) -> dict[str, Any]:
    """Keep only display fields. A publication ID is never a URL or a search label."""
    counts = {}
    for key in ("total", "ready", "missing_id", "missing_print"):
        count = copies.get(key)
        counts[key] = count if type(count) is int and count >= 0 else 0
    recent = copies.get("recent")
    rows = []
    for row in recent[:50] if isinstance(recent, list) else []:
        if not isinstance(row, dict):
            continue
        provider, proof = row.get("provider"), row.get("proof")
        digest, duration = row.get("digest"), row.get("duration_ms")
        if (
            not isinstance(provider, str)
            or provider not in _PUBLICATION_IDS
            or proof not in ("receipt", "registry")
            or not isinstance(digest, str)
            or not re.fullmatch(r"[a-f0-9]{64}", digest)
            or type(duration) is not int
            or duration <= 0
        ):
            continue
        identifier = row.get("publication_id")
        if not isinstance(identifier, str) or not _PUBLICATION_IDS[provider].fullmatch(identifier):
            identifier = ""
        rows.append(
            {
                "provider": provider,
                "publication_id": identifier,
                "digest": digest,
                "duration_ms": duration,
                "proof": proof,
                "full": row.get("full") is True,
            }
        )
    return {**counts, "recent": rows}


def archive_context(report: dict[str, Any]) -> dict[str, Any]:
    versions = [dict(row) for row in report["versions"]]
    review = [v for v in versions if v["needs_review"]]
    jobs = {v["job_id"]: v for v in versions if v["job_id"]}
    for index, version in enumerate(versions):
        version["index"] = index
        meta = version["metadata"]
        observed = meta.get("file_metadata") or {}
        conflicts = meta.get("comparison") or []
        version["fields"] = [
            (
                key,
                archive_text(version.get(key, meta.get(key))),
                archive_text(observed.get(key)),
                key in conflicts,
            )
            for key in _FIELDS
            if (version.get(key) or meta.get(key) or observed.get(key) or key in conflicts)
        ]
    archive = {**report, "versions": versions}
    copies = archive.pop("copies", None)
    if isinstance(copies, dict):
        archive["copies"] = _copy_summary(copies)
    return {
        "archive": archive,
        "archive_review": review,
        "archive_versions": {v["event"]: v for v in versions},
        "archive_files": {(v["event"], v["sha256"]): v for v in versions if v["sha256"]},
        "archive_protected": sum(v["status"] in {"verified", "restored"} for v in versions),
        "archive_jobs": jobs.values(),
        "archive_job_errors": sum(
            v["job_state"] in {"FAILED", "CANCELLED"} or bool(v["error_code"])
            for v in jobs.values()
        ),
        "archive_text": archive_text,
        "archive_evidence": evidence_link,
        "archive_source_link": _source_link,
        "archive_provider": lambda name: _PROVIDERS.get(name, archive_text(name)),
        "archive_operation": uuid4,
    }

"""Build an owner-scoped registry from explicitly connected, operator-controlled inputs.

The generated registry is informational. Never use a previous snapshot for authorization.
"""

import hashlib
import json
import os
import re
import stat
import tempfile
import time
import wave
from datetime import UTC, date, datetime
from pathlib import Path
from typing import Any
from uuid import UUID

import mutagen

from autplay.adapters.media.preservation_acoustics import acoustic_evidence
from autplay.adapters.preservation_search import public_link
from autplay.application.preservation_ranking import identity
from autplay.application.preservation_versions import compare_versions, version_candidates

_FORMATS = {"wav", "flac", "mp3", "m4a", "ogg", "opus"}
_ID = re.compile(r"[A-Za-z0-9][A-Za-z0-9_-]{0,119}")
_PRIVATE = re.compile(
    r"(?i)://|\\|(?:^|[\s=:])/(?:\S+/)|(?:bearer\s|(?:token|secret|password|signature|api[_-]?key)\s*[:=])"
)
_MAX_TRACKS = 10000
_TAGS = {
    "artist": ("artist", "TPE1", "©ART"),
    "title": ("title", "TIT2", "©nam"),
    "version": ("version", "TXXX:VERSION", "TIT3"),
    "isrc": ("isrc", "TSRC"),
    "recording_id": ("musicbrainz_trackid", "TXXX:MusicBrainz Track Id"),
    "release_id": ("musicbrainz_albumid", "TXXX:MusicBrainz Album Id"),
    "fingerprint": ("acoustid_fingerprint", "TXXX:Acoustid Fingerprint"),
    "track_number": ("tracknumber", "TRCK", "trkn"),
    "year": ("date", "TDRC", "©day"),
}
_CATALOG_DATES = ("uploaded_at", "published_at", "release_date")
_TRACK_FIELDS = {
    *_TAGS,
    *_CATALOG_DATES,
    "provider",
    "provider_object_id",
    "official",
    "object_id",
    "edition_id",
    "duration_ms",
    "sha256",
    "tracklist",
    "extension",
    "allow_vault",
    "grant_id",
    "expires_at",
    "revoked",
}


def _unique(items: list[tuple[str, Any]]) -> dict[str, Any]:
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("registry_invalid")
    return result


def _checked(path: Path, *, directory: bool = False) -> os.stat_result:
    info = path.lstat()
    if (
        (
            getattr(info, "st_file_attributes", 0)
            & getattr(stat, "FILE_ATTRIBUTE_REPARSE_POINT", 0x400)
        )
        or (directory and not stat.S_ISDIR(info.st_mode))
        or (not directory and (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1))
    ):
        raise ValueError("registry_invalid")
    return info


def _document(path: Path, owner: UUID) -> dict[str, Any]:
    _checked(path)
    limit = 16 * 1024 * 1024
    with path.open("rb") as stream:
        body = stream.read(limit + 1)
    if len(body) > limit:
        raise ValueError("registry_invalid")
    data = json.loads(body.decode("utf-8-sig"), object_pairs_hook=_unique)
    if not isinstance(data, dict):
        raise ValueError("registry_invalid")
    if data.get("owner") != str(owner):
        raise ValueError("registry_owner_mismatch")
    return data


def _text(value: object, limit: int = 300) -> str:
    if (
        not isinstance(value, str)
        or not 0 < len(value.strip()) <= limit
        or not value.isprintable()
        or _PRIVATE.search(value)
        or value.startswith("/")
    ):
        raise ValueError("registry_invalid")
    return value.strip()


def _identifier(value: object) -> str:
    if not isinstance(value, str) or not _ID.fullmatch(value):
        raise ValueError("registry_invalid")
    return value


def _key(value: str) -> str:
    return hashlib.sha256(value.encode()).hexdigest()


def _tags(tags: Any) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for field, names in _TAGS.items():
        value = next((tags.get(name) for name in names if tags.get(name)), None)
        if value is None:
            continue
        if isinstance(value, list):
            value = value[0]
        if isinstance(value, tuple):
            value = value[0]
        text = str(value)
        if field in ("year", "track_number"):
            result[field] = int(re.split("[/-]", text)[0])
        elif field == "fingerprint":
            result[field] = _key(text)
        else:
            result[field] = _text(text)
    # ID3 stores the MusicBrainz recording identifier as a UFID frame.
    if (frame := tags.get("UFID:http://musicbrainz.org")) and hasattr(frame, "data"):
        result["recording_id"] = str(UUID(frame.data.decode("ascii")))
    return result


def _inspect(path: Path, expected_digest: str | None, *, acoustic: bool = False) -> dict[str, Any]:
    before = _checked(path)
    with path.open("rb") as stream:
        if not os.path.samestat(before, os.fstat(stream.fileno())):
            raise ValueError("file_changed")
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if expected_digest and digest != expected_digest:
            # Report substitution even if the replacing bytes are not valid audio.
            return {"sha256": digest}
        stream.seek(0)
        audio = mutagen.File(stream)
        if audio is None:
            raise ValueError("invalid_audio")
        metadata = _tags(audio.tags or {})
        duration = round(audio.info.length * 1000)
        if path.suffix.lower() == ".wav":
            stream.seek(0)
            with wave.open(stream, "rb") as wav:
                # Reject truncated PCM even when the header declares a valid duration.
                wav.setpos(max(0, wav.getnframes() - 1))
                if len(wav.readframes(1)) != wav.getsampwidth() * wav.getnchannels():
                    raise ValueError("invalid_audio")
        if not 0 < duration <= 3600000:
            raise ValueError("invalid_audio")
        if acoustic and (evidence := acoustic_evidence(stream, duration)):
            metadata["_acoustic"] = evidence
    after = _checked(path)
    if not os.path.samestat(before, after) or (
        before.st_size != after.st_size or before.st_mtime_ns != after.st_mtime_ns
    ):
        raise ValueError("file_changed")
    return {**metadata, "sha256": digest, "duration_ms": duration}


class ProbeCache:
    """Per-watcher polling optimization. Authorization always bypasses this cache."""

    def __init__(self) -> None:
        self._entries: dict[Path, tuple[tuple[int, ...], str | None, dict[str, Any]]] = {}

    def inspect(self, path: Path, expected_digest: str | None) -> dict[str, Any]:
        info = _checked(path)
        signature = (
            info.st_dev,
            info.st_ino,
            info.st_size,
            info.st_mtime_ns,
            info.st_ctime_ns,
            int(time.monotonic() // 3600),
        )
        cached = self._entries.get(path)
        if cached and cached[0] == signature and cached[1] == expected_digest:
            return dict(cached[2])
        metadata = _inspect(path, expected_digest, acoustic=True)
        if not cached and len(self._entries) >= _MAX_TRACKS:
            del self._entries[next(iter(self._entries))]
        self._entries[path] = (signature, expected_digest, dict(metadata))
        return metadata


def _catalog_track(track: Any) -> dict[str, Any]:
    if not isinstance(track, dict) or track.keys() - _TRACK_FIELDS:
        raise ValueError("registry_invalid")
    data = dict(track)
    for key in ("object_id", "grant_id", "edition_id", "provider"):
        if key == "object_id" or key in data:
            _identifier(data.get(key))
    if "provider_object_id" in data:
        if "provider" not in data:
            raise ValueError("registry_invalid")
        provider = data["provider"].lower()
        if provider in {"soundcloud", "youtube"}:
            if not public_link(provider, data["provider_object_id"]) and not (
                provider == "soundcloud"
                and isinstance(data["provider_object_id"], str)
                and re.fullmatch(r"[1-9][0-9]{0,18}", data["provider_object_id"])
            ):
                raise ValueError("registry_invalid")
        else:
            _identifier(data["provider_object_id"])
    for key in _CATALOG_DATES:
        if key in data:
            value = _text(data[key], 40)
            if re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", value):
                date.fromisoformat(value)
            elif (
                not re.fullmatch(
                    r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}"
                    r"(?::[0-9]{2}(?:\.[0-9]{1,6})?)?(?:Z|[+-](?:[01][0-9]|2[0-3]):[0-5][0-9])",
                    value,
                )
                or datetime.fromisoformat(value).tzinfo is None
            ):
                raise ValueError("registry_invalid")
            data[key] = value
    for key in ("artist", "title", "version", "isrc", "expires_at"):
        if key in data:
            data[key] = _text(data[key])
    for key in ("recording_id", "release_id"):
        if key in data:
            data[key] = str(UUID(_text(data[key])))
    if "isrc" in data and not re.fullmatch("[a-zA-Z]{2}[a-zA-Z0-9]{3}[0-9]{7}", data["isrc"]):
        raise ValueError("registry_invalid")
    if "fingerprint" in data:
        data["fingerprint"] = _key(_text(data["fingerprint"], 65536))
    if "tracklist" in data:
        if not isinstance(data["tracklist"], list) or not 0 < len(data["tracklist"]) <= 500:
            raise ValueError("registry_invalid")
        data["tracklist"] = [_text(value) for value in data["tracklist"]]
    for key, maximum in (("year", 9999), ("track_number", 500), ("duration_ms", 3600000)):
        if key in data and (type(data[key]) is not int or not 0 < data[key] <= maximum):
            raise ValueError("registry_invalid")
    for key in ("allow_vault", "revoked", "official"):
        if key in data and type(data[key]) is not bool:
            raise ValueError("registry_invalid")
    if "sha256" in data and (
        not isinstance(data["sha256"], str) or not re.fullmatch("[a-f0-9]{64}", data["sha256"])
    ):
        raise ValueError("registry_invalid")
    if "expires_at" in data and datetime.fromisoformat(data["expires_at"]).tzinfo is None:
        raise ValueError("registry_invalid")
    if _identifier(data.get("extension", "wav")) not in _FORMATS:
        raise ValueError("registry_invalid")
    return data


def _permission(track: dict[str, Any]) -> str:
    if track.get("revoked"):
        return "permission_revoked"
    if not (track.get("allow_vault") and track.get("grant_id") and track.get("expires_at")):
        return "permission_unconfirmed"
    if datetime.fromisoformat(track["expires_at"]) <= datetime.now(UTC):
        return "permission_expired"
    if not track.get("sha256"):
        return "hash_unknown"
    return ""


def _row(
    path: Path,
    event: str,
    track: dict[str, Any],
    *,
    local: bool,
    cache: ProbeCache | None,
    acoustic: bool,
) -> dict[str, Any]:
    issue = "" if local else _permission(track)
    metadata: dict[str, Any] = {}
    if not issue:
        try:
            if cache is not None:
                metadata = cache.inspect(path, track.get("sha256"))
            else:
                metadata = _inspect(path, track.get("sha256"), acoustic=acoustic)
        except FileNotFoundError:
            issue = "file_missing"
        except (wave.Error, mutagen.MutagenError, EOFError, ValueError, ArithmeticError) as error:
            if str(error) == "registry_invalid":
                raise
            issue = "file_changed" if str(error) == "file_changed" else "invalid_audio"
    evidence = metadata.pop("_acoustic", None)
    if local:
        # Explicit folder labels are the owner's declaration of edition. File tags
        # can fill missing labels but must never override a conflicting declaration.
        track = {**metadata, **track}
        if track.get("artist") and track.get("version") and "edition_id" not in track:
            track["edition_id"] = track.get("release_id") or _key(
                f"{track['artist']}:{track['version']}"
            )
    conflicts = compare_versions(track, metadata)
    if not issue:
        if "sha256" in conflicts:
            issue = "file_changed"
        elif conflicts:
            issue = "version_conflict"
        elif not all(
            track.get(k) for k in ("edition_id", "artist", "title", "version", "duration_ms")
        ):
            issue = "edition_unconfirmed"
    source = "local" if local else "library"
    row: dict[str, Any] = {
        "artist": "",
        "title": "",
        "version": "",
        "edition_id": "",
        "duration_ms": 0,
        "grant_id": "",
        "expires_at": "",
        "sha256": "",
        **track,
        "event": event,
        "scope": source,
        "source": source,
        "date": "",
        "kind": "track",
        "status": "active",
        "confidence": "review" if issue else "confirmed",
        "provenance": "owner_file" if local else "trusted_catalog",
        "url": "",
        "allow_vault": not issue,
        "reason": issue or "verified_reference",
        "review_reason": issue,
        "comparison": conflicts,
        "file_metadata": metadata,
    }
    if row["sha256"]:
        row["original_sha256"] = row["sha256"]
    if evidence:
        row["acoustic_algorithm"], row["acoustic_hash"] = evidence
    return row


def _owned(folder: Path, grant: str) -> list[tuple[Path, dict[str, Any]]]:
    _checked(folder, directory=True)
    result = []
    for parent, directories, files in folder.walk(on_error=_raise_io):
        if len(parent.relative_to(folder).parts) > 2:
            raise ValueError("registry_invalid")
        for directory in directories:
            _checked(parent / directory, directory=True)
        for name in files:
            path = parent / name
            _checked(path)
            if path.suffix.lower()[1:] not in _FORMATS:
                continue
            relative = path.relative_to(folder)
            track = {"object_id": _key(relative.as_posix()), "grant_id": grant}
            if len(relative.parts) == 3:
                artist, version, _ = relative.parts
                track.update(
                    artist=_text(artist),
                    version=_text(version),
                    edition_id=_key(relative.parent.as_posix()),
                    title=_text(re.sub(r"^\d+\s*-\s+", "", path.stem)),
                )
            result.append((path, track))
            if len(result) > _MAX_TRACKS:
                raise ValueError("registry_invalid")
    return result


def _raise_io(error: OSError) -> None:
    raise error


def _publish(root: Path, owner: UUID, entries: dict[str, dict[str, Any]]) -> None:
    destination = root / "registry.json"
    content = json.dumps(
        {"owner": str(owner), "entries": entries}, sort_keys=True, ensure_ascii=False
    ).encode()
    if destination.exists():
        _checked(destination)
        if destination.stat().st_size == len(content) and destination.read_bytes() == content:
            return
    temporary: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(dir=root, delete=False) as stream:
            temporary = Path(stream.name)
            stream.write(content)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(temporary, destination)
    finally:
        if temporary is not None:
            temporary.unlink(missing_ok=True)


def _scan(
    root: Path,
    owner: UUID,
    *,
    publish: bool,
    target: str | None = None,
    cache: ProbeCache | None = None,
) -> tuple[dict[str, dict[str, Any]], dict[str, Path]]:
    entries: dict[str, dict[str, Any]] = {}
    paths: dict[str, Path] = {}
    try:
        try:
            config = _document(root / "connections.json", owner)
        except FileNotFoundError:
            if (root / "registry.json").exists():
                raise ValueError("registry_unavailable") from None
            return {}, {}
        if (
            config.keys() - {"owner", "local_grant", "library"}
            or type(config.get("library", False)) is not bool
        ):
            raise ValueError("registry_invalid")
        files: list[tuple[Path, dict[str, Any]]] = []
        if "local_grant" in config:
            files.extend(_owned(root / "owned", _identifier(config["local_grant"])))
        if config.get("library"):
            library = root / "library"
            _checked(library, directory=True)
            catalog = _document(root / "catalog.json", owner)
            tracks = catalog.get("tracks")
            if (
                catalog.keys() != {"owner", "complete", "tracks"}
                or catalog["complete"] is not True
                or not isinstance(tracks, list)
                or len(files) + len(tracks) > _MAX_TRACKS
            ):
                raise ValueError("registry_invalid")
            for raw in tracks:
                track = _catalog_track(raw)
                name = track["object_id"] + "." + track.get("extension", "wav")
                if re.fullmatch("CON|PRN|AUX|NUL|COM[0-9]|LPT[0-9]", track["object_id"], re.I):
                    raise ValueError("registry_invalid")
                files.append((library / name, track))
        origins: set[tuple[str, str]] = set()
        for path, track in files:
            local = path.is_relative_to(root / "owned")
            source = "local" if local else "library"
            event = "mpw2-" + _key(f"{owner}:{source}:{track['object_id']}")
            # Use exactly the history key, including implicit local/library sources.
            origin = identity({**track, "source": source})
            if event in paths or origin in origins:
                raise ValueError("registry_invalid")
            origins.add(origin)
            paths[event] = path
            if target is None or event == target:
                entries[event] = _row(
                    path, event, track, local=local, cache=cache, acoustic=target is None
                )
        if target is None:
            for event, alternatives in version_candidates(entries).items():
                entries[event]["candidate_events"] = alternatives
        if publish:
            _publish(root, owner, entries)
        return entries, paths
    except OSError:
        raise ValueError("registry_unavailable") from None
    except (ValueError, RecursionError) as error:
        if str(error) in {"registry_owner_mismatch", "registry_unavailable"}:
            raise
        raise ValueError("registry_invalid") from None


def scan_registry(
    root: Path, owner: UUID, *, publish: bool = True, cache: ProbeCache | None = None
) -> dict[str, dict[str, Any]]:
    """Validate all inputs before publishing. Report-only scans never write files."""
    return _scan(root, owner, publish=publish, cache=cache)[0]


def resolve_original(root: Path, owner: UUID, entry: dict[str, Any]) -> Path:
    """Revalidate a queued reference against live inputs before reading or publishing."""
    event = entry["event"]
    entries, paths = _scan(root, owner, publish=False, target=event)
    current = entries.get(event)
    if not current:
        raise ValueError("permission_revoked")
    if not current["allow_vault"]:
        raise ValueError(current["review_reason"])
    if current["sha256"] != entry.get("sha256"):
        raise ValueError("file_changed")
    advisory = {"candidate_events", "acoustic_algorithm", "acoustic_hash"}
    if current != {key: value for key, value in entry.items() if key not in advisory}:
        raise ValueError("source_changed")
    return paths[event]

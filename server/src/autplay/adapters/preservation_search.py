"""Metadata-only search. The caller must enforce the owner's configured provider list."""

import html
import json
import math
import os
import re
import subprocess
import threading
import time
from datetime import UTC, date, datetime
from http.client import HTTPException, HTTPSConnection
from pathlib import Path
from typing import Any
from urllib.parse import urlencode, urlsplit

from autplay.adapters.preservation_sources import wait_musicbrainz_slot
from autplay.adapters.release_source_http import retry_after

type Doc = dict[str, Any]
_NUMERIC = r"[1-9][0-9]{0,18}"
_MBID = r"[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
_LINKS = {
    "youtube": ("https://youtu.be/", r"[A-Za-z0-9_-]{11}"),
    "soundcloud": ("https://soundcloud.com/", r"[A-Za-z0-9_-]{1,100}/[A-Za-z0-9_-]{1,150}"),
    "musicbrainz": ("https://musicbrainz.org/recording/", _MBID),
    "apple": ("https://music.apple.com/us/song/", _NUMERIC),
    "jamendo": ("https://www.jamendo.com/track/", _NUMERIC),
    "yandex": ("https://music.yandex.ru/track/", _NUMERIC),
}
PROVIDERS = frozenset(_LINKS)
_API = {
    "youtube": ("youtube.googleapis.com", "/youtube/v3/search", 1.0),
    "soundcloud": ("api.soundcloud.com", "/tracks", 1.0),
    "musicbrainz": ("musicbrainz.org", "/ws/2/recording", 1.1),
    "apple": ("itunes.apple.com", "/search", 3.1),
    "jamendo": ("api.jamendo.com", "/v3.0/tracks/", 1.0),
}
_LOCKS = {provider: threading.Lock() for provider in _API}
_NEXT: dict[str, float] = {}
_BLOCKED: dict[str, tuple[float, str]] = {}
_LIMIT = 10
_MAX = 1_048_576
_PREFIX = "AUTPLAY_PRESERVATION_"
_LOADER_FIELDS = frozenset(
    {
        "object_id",
        "title",
        "artist",
        "channel",
        "version",
        "duration_ms",
        "isrc",
        "created_at",
        "published_at",
        "release_date",
        "uploaded_at",
        "upload_basis",
    }
)
YOUTUBE_UPLOAD = "playerMicroformatRenderer.uploadDate"
_PRIVATE = re.compile(
    r"(?i)://|www\.|\S+@\S+|\\|(?:^|\s)/|"
    r"(?:bearer\s|(?:client_id|token|secret|password|signature|api[_-]?key)\s*[:=])"
)


class SearchError(ValueError):
    def __init__(self, code: str, delay: int | None = None) -> None:
        self.code, self.retry_after = code, delay
        super().__init__(code)


def public_link(source: str, object_id: str) -> str | None:
    if source not in PROVIDERS or not isinstance(object_id, str):
        return None
    prefix, pattern = _LINKS[source]
    return prefix + object_id if re.fullmatch(pattern, object_id) else None


def _text(value: object) -> str:
    if not isinstance(value, str) or not value.isprintable() or _PRIVATE.search(value):
        return ""
    return value.strip() if len(value) <= 300 else ""


def _date(value: object) -> str | None:
    if not isinstance(value, str):
        return None
    try:
        if re.fullmatch(r"\d{4}-?\d{2}-?\d{2}", value):
            return date.fromisoformat(value).isoformat()
        stamp = datetime.fromisoformat(value)
        if stamp.tzinfo:
            return stamp.astimezone(UTC).isoformat()
    except ValueError, OverflowError:
        pass
    return None


def _credential(key: str) -> str:
    value = os.getenv(_PREFIX + key, "")
    if not re.fullmatch(r"[!-~]{1,4096}", value):
        raise SearchError("not_configured")
    return value


def _request(provider: str, artist: str, title: str) -> Doc:
    host, path, interval = _API[provider]
    headers = {
        "Accept": "application/json",
        "User-Agent": "AutPlay-MPW/2.1 (https://github.com/Dakstar-cool/AutPlay)",
    }
    q = f"{artist} {title}"
    args: Doc = {"limit": _LIMIT}
    if provider == "youtube":
        headers["X-Goog-Api-Key"] = _credential("YOUTUBE_API_KEY")
        args = dict(
            q=q,
            part="snippet",
            type="video",
            maxResults=_LIMIT,
            fields="items(id/videoId,snippet(title,publishedAt,channelTitle))",
        )
    elif provider == "soundcloud":
        headers["Authorization"] = "OAuth " + _credential("SOUNDCLOUD_TOKEN")
        args.update(q=q, linked_partitioning="true")
    elif provider == "musicbrainz":
        a, t = artist.replace('"', r"\""), title.replace('"', r"\"")
        args.update(query=f'artist:"{a}" AND recording:"{t}"', fmt="json")
    elif provider == "apple":
        args.update(term=q, entity="song", media="music", country="us")
    else:
        args.update(
            search=q,
            type="single albumtrack",
            client_id=_credential("JAMENDO_CLIENT_ID"),
            format="json",
        )
    with _LOCKS[provider]:
        until, code = _BLOCKED.get(provider, (0.0, ""))
        wait = until - time.monotonic()
        if wait > 0:
            raise SearchError(code, math.ceil(wait))
        if provider == "musicbrainz":
            wait_musicbrainz_slot()
        else:
            time.sleep(max(0, _NEXT.get(provider, 0) - time.monotonic()))
        conn = HTTPSConnection(host, timeout=6)
        try:
            deadline = time.monotonic() + 12
            conn.request("GET", path + "?" + urlencode(args), headers=headers)
            response = conn.getresponse()
            if response.status in (401, 403, 429, 503):
                code = {
                    401: "access_denied",
                    403: "access_denied",
                    429: "rate_limited",
                    503: "unavailable",
                }[response.status]
                delay = retry_after(response.getheader("Retry-After"))
                # The per-track retry window alone leaves the next track free
                # to hit the same overloaded endpoint seconds later.
                if response.status == 503:
                    delay = max(300, delay)
                _BLOCKED[provider] = (time.monotonic() + delay, code)
                raise SearchError(code, delay)
            if response.status != 200:
                raise SearchError("unavailable")
            mime = (response.getheader("Content-Type") or "").split(";")[0].strip().lower()
            if mime not in {"application/json", "text/javascript", "application/javascript"}:
                raise SearchError("invalid_response")
            body = bytearray()
            while chunk := response.read1(65536):
                if time.monotonic() > deadline or len(body) + len(chunk) > _MAX:
                    raise SearchError("invalid_response")
                body.extend(chunk)
            length = response.getheader("Content-Length")
            if length is not None and int(length) != len(body):
                raise SearchError("invalid_response")
            data = json.loads(body)
            if not isinstance(data, dict):
                raise SearchError("invalid_response")
            return data
        finally:
            conn.close()
            _NEXT[provider] = time.monotonic() + interval


def _map(provider: str, raw: Doc) -> Doc:
    if provider == "youtube":
        if not raw.get("id", {}).get("videoId"):
            return {}
        snippet = raw["snippet"]
        return dict(
            object_id=raw["id"]["videoId"],
            title=html.unescape(snippet["title"]),
            channel=snippet.get("channelTitle"),
            published_at=snippet.get("publishedAt"),
        )
    if provider == "soundcloud":
        if raw.get("kind", "track") != "track":
            return {}
        url = urlsplit(raw["permalink_url"])
        if (
            url.scheme != "https"
            or url.netloc != "soundcloud.com"
            or url.query
            or url.fragment
            or raw.get("sharing") != "public"
            or raw.get("secret_token")
        ):
            return {}
        meta = raw.get("publisher_metadata") or {}
        return dict(
            object_id=url.path.removeprefix("/"),
            publication_id=raw.get("id"),
            artist=meta.get("artist"),
            title=raw["title"],
            channel=(raw.get("user") or {}).get("username"),
            isrc=meta.get("isrc") or raw.get("isrc"),
            duration_ms=raw.get("duration"),
            created_at=raw.get("created_at"),
            displayed_at=raw.get("display_date"),
            published_at=raw.get("published_at"),
            release_date=raw.get("release_date"),
        )
    if provider == "apple":
        if raw.get("kind") != "song":
            return {}
        return dict(
            object_id=raw["trackId"],
            artist=raw["artistName"],
            title=raw["trackName"],
            version={"explicit": "explicit", "cleaned": "clean"}.get(
                raw.get("trackExplicitness", "")
            ),
            release_date=raw.get("releaseDate"),
            duration_ms=raw.get("trackTimeMillis"),
        )
    if provider == "jamendo":
        return dict(
            object_id=raw["id"],
            artist=raw["artist_name"],
            title=raw["name"],
            release_date=raw.get("releasedate"),
            duration_ms=int(raw["duration"]) * 1000,
        )
    isrcs = raw.get("isrcs") or []
    artist = "".join(c["name"] + c.get("joinphrase", "") for c in raw["artist-credit"])
    return dict(
        object_id=raw["id"],
        recording_id=raw["id"],
        artist=artist,
        title=raw["title"],
        version=raw.get("disambiguation"),
        duration_ms=raw.get("length"),
        release_date=raw.get("first-release-date"),
        isrc=isrcs[0] if len(isrcs) == 1 else None,
    )


def _candidate(provider: str, row: Doc, *, exported: bool) -> Doc | None:
    identifier = str(row.get("object_id", ""))
    title = _text(row.get("title"))
    if not title or not public_link(provider, identifier):
        return None
    result: Doc = dict(source=provider, object_id=identifier, title=title)
    for key in ("artist", "version", "channel"):
        if value := _text(row.get(key)):
            result[key] = value
    for key in ("uploaded_at", "published_at", "release_date", "created_at"):
        raw_date = row.get(key)
        if key == "uploaded_at" and exported:
            if (
                raw_date
                and row.get("upload_date")
                and ((_date(raw_date) or "")[:10] != _date(row["upload_date"]))
            ):
                raise SearchError("invalid_export")
            raw_date = raw_date or row.get("upload_date")
        if stamp := _date(raw_date):
            result[key] = (
                date.fromisoformat(str(raw_date)[:10]).isoformat()
                if key == "release_date" and len(str(raw_date)) >= 10
                else stamp
            )
    if provider == "soundcloud" and (displayed := _date(row.get("displayed_at"))):
        result["displayed_at"] = displayed
    if provider == "soundcloud" and not exported:
        # A search ID locates a candidate. It is not evidence that a file came from it.
        publication = row.get("publication_id")
        if type(publication) in (str, int) and re.fullmatch(_NUMERIC, str(publication)):
            result["publication_id"] = str(publication)
    duration = row.get("duration_ms")
    if type(duration) is int and 0 < duration <= 86_400_000:
        result["duration_ms"] = duration
    for key in ("recording_id", "release_id"):
        if re.fullmatch(_MBID, mbid := _text(row.get(key)).lower()):
            result[key] = mbid
    isrc = _text(row.get("isrc")).replace("-", "").upper()
    if re.fullmatch("[A-Z]{2}[A-Z0-9]{3}[0-9]{7}", isrc):
        result["isrc"] = isrc
    if exported:
        if type(row.get("official")) is bool:
            result["official"] = row["official"]
        algorithm = _text(row.get("acoustic_algorithm")).lower()
        digest = _text(row.get("acoustic_hash")).lower()
        if algorithm in {"chromaprint-1-120s", "spectrum-v1"} and re.fullmatch(
            "[a-f0-9]{64}", digest
        ):
            result.update(acoustic_algorithm=algorithm, acoustic_hash=digest)
    return result


def _loader_object(pairs: list[tuple[str, Any]]) -> Doc:
    # A duplicate key could silently replace a failed query or its date evidence.
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise SearchError("invalid_loader")
    return obj


def _loader_results(provider: str, rows: list[Any]) -> list[Doc]:
    results: dict[str, Doc] = {}
    allowed = (
        _LOADER_FIELDS | {"displayed_at", "publication_id"}
        if provider == "soundcloud"
        else _LOADER_FIELDS
    )
    for row in rows:
        if (
            not isinstance(row, dict)
            or not row.keys() <= allowed
            or any(value is not None and type(value) not in (str, int) for value in row.values())
        ):
            raise SearchError("invalid_loader")
        hit = _candidate(provider, row, exported=False)
        if not hit or not (hit.get("artist") or hit.get("channel")):
            raise SearchError("invalid_loader")
        if "publication_id" in row and "publication_id" not in hit:
            raise SearchError("invalid_loader")
        if provider == "youtube" and row.get("upload_basis") == YOUTUBE_UPLOAD:
            if "uploaded_at" in hit:
                hit["upload_basis"] = YOUTUBE_UPLOAD
        else:
            hit.pop("uploaded_at", None)
        if results.setdefault(hit["object_id"], hit) != hit:
            raise SearchError("invalid_loader")
    return list(results.values())


def _local_file(path: str) -> Path:
    file = Path(path)
    if (
        not file.is_absolute()
        or file.as_posix().startswith("//")
        or ".." in file.parts
        or file.is_symlink()
        or not file.is_file()
    ):
        raise SearchError("invalid_loader")
    return file


def _loader_environment(provider: str) -> dict[str, str]:
    env: dict[str, str] = {}
    if os.name == "nt" and "SYSTEMROOT" in os.environ:
        env["SYSTEMROOT"] = os.environ["SYSTEMROOT"]
        if provider == "jamendo":
            # Jamendo locates curl.exe. Never inherit the server's executable search path.
            env["PATH"] = str(Path(env["SYSTEMROOT"]) / "System32")
    key = {
        "jamendo": "ACQUISITION_JAMENDO_ID",
        "soundcloud": "ACQUISITION_SOUNDCLOUD_CLIENT_ID",
    }.get(provider)
    if key and key in os.environ:
        env[key] = str(_local_file(os.environ[key]))
    proxy_provider = {"youtube": "yt_dlp", "soundcloud": "soundcloud"}.get(provider)
    if proxy_provider and proxy_provider in os.getenv("ACQUISITION_PROXY_PROVIDERS", "").split(","):
        env["ACQUISITION_PROXY_PROVIDERS"] = proxy_provider
        if "ACQUISITION_XRAY_PROXY_URL" in os.environ:
            proxy = os.environ["ACQUISITION_XRAY_PROXY_URL"]
            port = urlsplit(proxy).port
            if not port or proxy != f"socks5h://127.0.0.1:{port}":
                raise SearchError("invalid_loader")
            env["ACQUISITION_XRAY_PROXY_URL"] = proxy
    return env


def _run_loader(provider: str, python: str, artist: str, title: str) -> bytes:
    executable = Path(python)
    pattern = r"python(?:3(?:\.\d+)?)?" + (r"\.exe" if os.name == "nt" else "")
    if (
        not executable.is_absolute()
        or executable.as_posix().startswith("//")
        or ".." in executable.parts
        or not re.fullmatch(pattern, executable.name.lower())
    ):
        raise SearchError("invalid_loader")
    # A virtualenv can symlink its interpreter. Check the target but launch
    # through the configured path so the installed loader remains importable.
    target = _local_file(str(executable.resolve(strict=True)))
    if not re.fullmatch(pattern, target.name.lower()) or not os.access(target, os.X_OK):
        raise SearchError("invalid_loader")
    with target.open("rb") as binary:
        if not binary.read(4).startswith(b"MZ" if os.name == "nt" else b"\x7fELF"):
            raise SearchError("invalid_loader")
    request = json.dumps([dict(artist=artist, title=title)], ensure_ascii=False).encode("utf-8")
    try:
        process = subprocess.run(
            [str(executable), "-I", "-B", "-m", "local_music_acquisition.preservation", provider],
            input=request,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            shell=False,
            close_fds=True,
            env=_loader_environment(provider),
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            timeout=90,
            check=False,
        )
    except OSError, subprocess.SubprocessError:
        raise SearchError("unavailable") from None
    if process.returncode:
        raise SearchError("unavailable")
    return process.stdout


def _loader_search(provider: str, payload: bytes, artist: str, title: str) -> list[Doc]:
    """Read one query. Only an explicit empty page is a successful miss."""
    if len(payload) > 8 * _MAX:
        raise SearchError("invalid_loader")
    data = json.loads(payload.decode("utf-8"), object_pairs_hook=_loader_object)
    if (
        not isinstance(data, dict)
        or data.keys() != {"schema", "provider", "queries"}
        or data["schema"] != "watcher-loader-v1"
        or data["provider"] != provider
        or not isinstance(data["queries"], list)
        or len(data["queries"]) > 10_000
    ):
        raise SearchError("invalid_loader")
    pages: dict[tuple[str, str], list[Any] | None] = {}
    for query in data["queries"]:
        if not isinstance(query, dict):
            raise SearchError("invalid_loader")
        key = (_text(query.get("artist")).casefold(), _text(query.get("title")).casefold())
        if not all(key) or key in pages:
            raise SearchError("invalid_loader")
        if query.keys() == {"artist", "title", "error"} and query["error"] == "unavailable":
            pages[key] = None
        elif (
            query.keys() == {"artist", "title", "results"}
            and isinstance(query["results"], list)
            and len(query["results"]) <= 20
        ):
            pages[key] = query["results"]
        else:
            raise SearchError("invalid_loader")
    page = pages.get((artist.casefold(), title.casefold()))
    if page is None:
        raise SearchError("unavailable")
    return _loader_results(provider, page)


def search(provider: str, track: Doc) -> list[Doc]:
    """Read a loader page, scan an export or issue one bounded network query."""
    if provider not in PROVIDERS:
        raise SearchError("unknown_provider")
    artist, title = _text(track.get("artist")), _text(track.get("title"))
    if not artist or not title:
        raise SearchError("invalid_query")
    prefix = _PREFIX + provider.upper()
    export = os.getenv(prefix + "_EXPORT")
    loader = os.getenv(prefix + "_LOADER")
    python = os.getenv(prefix + "_LOADER_PYTHON")
    if loader is not None or python is not None:
        if (
            provider not in {"youtube", "soundcloud", "jamendo"}
            or export is not None
            or (loader is not None and python is not None)
        ):
            raise SearchError("invalid_loader")
        try:
            if python is not None:
                payload = _run_loader(provider, python, artist, title)
            else:
                with _local_file(loader or "").open("rb") as stream:
                    payload = stream.read(8 * _MAX + 1)
            return _loader_search(provider, payload, artist, title)
        except SearchError:
            raise
        except OSError, ValueError, RecursionError, OverflowError:
            raise SearchError("invalid_loader") from None
    try:
        if export:
            file = Path(export)
            if not file.is_absolute() or file.is_symlink() or not file.is_file():
                raise SearchError("invalid_export")
            with file.open("rb") as stream:
                payload = stream.read(8 * _MAX + 1)
            if len(payload) > 8 * _MAX:
                raise SearchError("invalid_export")
            rows = json.loads(payload)
        elif provider == "yandex":
            raise SearchError("not_configured")
        else:
            data = _request(provider, artist, title)
            if provider == "jamendo" and data["headers"]["status"] != "success":
                raise SearchError("unavailable")
            rows = data[
                {"youtube": "items", "soundcloud": "collection", "musicbrainz": "recordings"}.get(
                    provider, "results"
                )
            ]
        invalid = "invalid_export" if export else "invalid_response"
        if not isinstance(rows, list) or len(rows) > (10000 if export else _LIMIT):
            raise SearchError(invalid)
        results: dict[str, Doc] = {}
        for raw in rows:
            if export and raw.get("kind", "track") not in {"track", "song", "video"}:
                continue
            item = _candidate(
                provider, raw if export else _map(provider, raw), exported=bool(export)
            )
            if item:
                if results.setdefault(item["object_id"], item) != item:
                    raise SearchError(invalid)
            elif export:
                raise SearchError(invalid)
        if not export:
            return list(results.values())
        return sorted(
            (
                row
                for row in results.values()
                if row.get("artist", "").casefold() == artist.casefold()
                and row["title"].casefold() == title.casefold()
            ),
            key=lambda row: (row.get("uploaded_at", "~"), row["object_id"]),
        )
    except SearchError:
        raise
    except OSError, HTTPException:
        raise SearchError("invalid_export" if export else "unavailable") from None
    except ValueError, TypeError, KeyError, AttributeError, RecursionError, OverflowError:
        raise SearchError("invalid_export" if export else "invalid_response") from None

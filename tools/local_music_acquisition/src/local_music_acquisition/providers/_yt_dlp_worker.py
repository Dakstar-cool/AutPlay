"""Private JSON worker for the bounded yt-dlp contour."""

from __future__ import annotations

import hashlib
import json
import re
import shutil
import subprocess
import sys
import tempfile
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from pathlib import Path
from typing import Any
from urllib.parse import urlencode

from yt_dlp import YoutubeDL
from yt_dlp.downloader.external import ExternalFD
from yt_dlp.globals import plugin_dirs
from yt_dlp.utils import DownloadError

from .. import network_budget
from ..acquisition_policy import album_edit_conflict, track_review_reasons
from ..audio_validation import audio_duration
from ..matching import SEARCH_LIMIT, normalize
from ..preflight import node_status
from ..source_catalog import track_url
from ..source_metadata import confirmed_publication, yt_dlp_metadata
from ..xray import proxy_address
from ._proxy_transport import socks_transport
from .hitmo import _looks_like_audio, _publish_exclusive, _safe_filename
from .yt_dlp import candidate_matches

_VIDEO_ID = re.compile(r"[A-Za-z0-9_-]{11}")


class _SilentLogger:
    def debug(self, _message: str) -> None: ...

    def info(self, _message: str) -> None: ...

    def warning(self, _message: str) -> None: ...

    def error(self, _message: str) -> None: ...


def _size_hook(max_bytes: int) -> Callable[[dict[str, object]], None]:
    charged = 0
    paced = network_budget.enabled()

    def check(progress: dict[str, object]) -> None:
        nonlocal charged
        for name in ("downloaded_bytes", "total_bytes", "total_bytes_estimate"):
            value = progress.get(name)
            if isinstance(value, int) and value > max_bytes:
                raise DownloadError("download_too_large")
        # Native yt-dlp reports cumulative bytes, including across fragments.
        # A final callback may repeat the total or give the smaller remuxed size.
        received = progress.get("downloaded_bytes")
        if not paced or type(received) is not int or received < 0:
            return
        if received < charged and progress.get("status") == "downloading":
            charged = 0  # transfer restarted
        if received > charged:
            network_budget.charge(received - charged)
            charged = received

    return check


@contextmanager
def _download_transport(proxy_url: object) -> Iterator[None]:
    # Each private worker runs a single request. Block tools that bypass the
    # progress hook, including native HLS fallback. Local postprocessing stays on.
    if proxy_url is not None or not network_budget.enabled():
        with socks_transport(proxy_url):
            yield
        return
    original = ExternalFD.real_download

    def blocked(_downloader: Any, _filename: Any, _info: Any) -> bool:
        raise DownloadError("budget_external_downloader_unsupported")

    ExternalFD.real_download = blocked
    try:
        yield
    finally:
        ExternalFD.real_download = original


def _probe_audio(path: Path) -> bool:
    try:
        completed = subprocess.run(
            [
                "ffprobe",
                "-v",
                "error",
                "-show_entries",
                "stream=codec_type",
                "-of",
                "json",
                str(path),
            ],
            check=False,
            capture_output=True,
            text=True,
            timeout=20,
        )
        document = json.loads(completed.stdout)
    except (OSError, subprocess.SubprocessError, json.JSONDecodeError):
        return False
    streams = document.get("streams") if isinstance(document, dict) else None
    return (
        completed.returncode == 0
        and isinstance(streams, list)
        and any(
            isinstance(stream, dict) and stream.get("codec_type") == "audio" for stream in streams
        )
    )


def _content_ref(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return f"sha256:{digest.hexdigest()[:12]}"


def _options(proxy_url: object = None) -> dict[str, object]:
    if proxy_url is not None:
        proxy_address(proxy_url)
    return {
        **(
            {
                "buffersize": network_budget.QUANTUM,
                "noresizebuffer": True,
                "concurrent_fragment_downloads": 1,
            }
            if network_budget.enabled()
            else {}
        ),
        "proxy": proxy_url or "",
        "quiet": True,
        "no_warnings": True,
        "ignoreconfig": True,
        "logger": _SilentLogger(),
        "socket_timeout": 20,
        "retries": 2,
        "fragment_retries": 2,
        "noplaylist": True,
        "cachedir": False,
        "cookiefile": None,
        "usenetrc": False,
        "username": None,
        "password": None,
        "js_runtimes": {"node": {}},
        "remote_components": set(),
    }


def _find_exact(entries: object, *, artist: str, title: str) -> dict[str, object] | None:
    if not isinstance(entries, list):
        return None
    for entry in entries[:SEARCH_LIMIT]:
        if not isinstance(entry, dict):
            continue
        video_id = entry.get("id")
        extractor = entry.get("ie_key") or entry.get("extractor_key") or entry.get("extractor")
        if not isinstance(video_id, str) or _VIDEO_ID.fullmatch(video_id) is None:
            continue
        if not isinstance(extractor, str) or extractor.casefold() != "youtube":
            continue
        if candidate_matches(entry, artist=artist, title=title):
            return entry
    return None


def _audio_metric(value: object) -> float:
    if isinstance(value, (int, float)) and not isinstance(value, bool) and 0 < value < float("inf"):
        return value
    return 0


def _search_rank(
    detail: dict[str, object],
    *,
    artist: str,
    title: str,
    recording_mbid: str | None,
    album: str | None,
) -> tuple[float, ...] | None:
    # Rank only evidence that survives the same validation as the acquisition receipt.
    metadata = yt_dlp_metadata(detail, provider="yt_dlp") or {}
    fields, ids = metadata.get("fields"), metadata.get("external_ids")
    if (
        not isinstance(fields, dict)
        or not isinstance(ids, dict)
        or not fields.get("album")
        or not candidate_matches(
            {"artist": fields.get("artist"), "track": fields.get("title")},
            artist=artist,
            title=title,
        )
    ):
        return None

    requested_album = ""
    if recording_mbid is not None:
        # A recording may occur on several releases. Reject a conflicting recording
        # or arrangement, then prefer the requested edition over other publications.
        if fields.get("mb_recording_id", recording_mbid) != recording_mbid or album_edit_conflict(
            fields["album"], title, album
        ):
            return None
        requested_album = normalize(album or "")

    def same_artist(value: object) -> bool:
        return candidate_matches(
            {"artist": value, "track": fields["title"]}, artist=artist, title=title
        )

    # yt-dlp collapses artist and ordinary badges. A verified channel associated
    # with the artist is supporting evidence only, never proof of official status.
    channel, artist_id = detail.get("channel_id"), ids.get("native_artist_id")
    linked = (
        detail.get("channel_is_verified") is True
        and isinstance(channel, str)
        and re.fullmatch(r"UC[A-Za-z0-9_-]{22}", channel) is not None
        and (channel == artist_id if artist_id else same_artist(detail.get("channel")))
    )
    # The search pass selects the same audio-only format as the download pass.
    return (
        int(bool(requested_album) and normalize(fields["album"]) == requested_album),
        int(recording_mbid is not None and fields.get("mb_recording_id") == recording_mbid),
        int("isrc" in ids or "mb_recording_id" in fields),
        int("native_album_id" in ids or "mb_release_id" in fields),
        int(bool(artist_id)),
        int(linked),
        int(same_artist(fields.get("album_artist"))),
        int("release_date" in fields) + int("track_number" in fields),
        _audio_metric(detail.get("abr")),
        _audio_metric(detail.get("asr")),
        _audio_metric(detail.get("audio_channels")),
    )


def _find_with_metadata(
    ydl: Any,
    entries: object,
    *,
    artist: str,
    title: str,
    expected_duration_seconds: object = None,
    recording_mbid: str | None = None,
    album: str | None = None,
) -> dict[str, object] | None:
    if not isinstance(entries, list):
        return None
    best = protected = None
    best_rank: tuple[float, ...] = ()
    error = None
    seen: set[str] = set()
    for entry in entries[:5]:
        if not isinstance(entry, dict) or entry.get("ie_key") != "Youtube":
            continue
        video_id = entry.get("id")
        if not isinstance(video_id, str) or not _VIDEO_ID.fullmatch(video_id) or video_id in seen:
            continue
        seen.add(video_id)
        try:
            detail = _find_url(
                ydl, f"https://www.youtube.com/watch?v={video_id}", artist=artist, title=title
            )
        except DownloadError as exc:
            error = exc
            continue
        if detail is None:
            continue
        if detail.get("has_drm"):
            protected = detail
            continue
        # Match the catalogue queue's two-second limit before downloading.
        if expected_duration_seconds is not None and not (
            isinstance(expected_duration_seconds, (int, float))
            and not isinstance(expected_duration_seconds, bool)
            and expected_duration_seconds > 0
            and abs(_audio_metric(detail["duration"]) - expected_duration_seconds) <= 2
        ):
            continue
        rank = _search_rank(
            detail, artist=artist, title=title, recording_mbid=recording_mbid, album=album
        )
        if rank is not None and rank > best_rank:
            best, best_rank = detail, rank
    if best is None and protected is None and error is not None:
        raise error
    return best or protected


def _find_url(ydl: Any, url: str, *, artist: str, title: str) -> dict[str, object] | None:
    canonical = track_url(url, "yt_dlp")
    if canonical is None:
        raise ValueError("source_url_invalid")
    detail = ydl.extract_info(canonical, download=False)
    if not isinstance(detail, dict) or detail.get("id") != canonical.split("v=")[-1]:
        return None
    seconds = detail.get("duration")
    if (
        not isinstance(seconds, (int, float))
        or isinstance(seconds, bool)
        or detail.get("categories") != ["Music"]
        or detail.get("is_live")
        or detail.get("live_status") not in {None, "not_live"}
        or not isinstance(detail.get("album"), str)
        or not detail["album"].strip()
        or not candidate_matches(
            {"artist": detail.get("artist"), "track": detail.get("track")},
            artist=artist,
            title=title,
        )
        or track_review_reasons(
            seconds, detail.get("title"), detail.get("track"), detail.get("album")
        )
    ):
        return None
    return _find_exact([detail], artist=artist, title=title)


def _download(request: dict[str, object]) -> dict[str, object]:
    try:
        with _download_transport(request.get("proxy_url")):
            return _download_track(request)
    except network_budget.BudgetUnavailable:
        return {"status": "failed", "code": "network_budget_unavailable"}


def _download_track(request: dict[str, object]) -> dict[str, object]:
    artist = request.get("artist")
    title = request.get("title")
    output_value = request.get("output_directory")
    max_bytes = request.get("max_bytes")
    if (
        not isinstance(artist, str)
        or not artist.strip()
        or not isinstance(title, str)
        or not title.strip()
        or not isinstance(output_value, str)
        or not isinstance(max_bytes, int)
        or not 1024 <= max_bytes <= 1024 * 1024 * 1024
    ):
        return {"status": "failed", "code": "request_invalid"}
    source_url = request.get("source_url")
    if "source_url" in request and track_url(source_url, "yt_dlp") is None:
        return {"status": "failed", "code": "source_url_invalid"}
    recording_mbid = request.get("recording_mbid") if source_url is None else None
    album = request.get("album") if recording_mbid is not None else None
    if album is not None and not isinstance(album, str):
        return {"status": "failed", "code": "request_invalid"}
    if recording_mbid is not None and (
        not isinstance(recording_mbid, str)
        or not re.fullmatch(r"[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}", recording_mbid)
    ):
        return {"status": "failed", "code": "request_invalid"}
    if shutil.which("ffmpeg") is None or shutil.which("ffprobe") is None:
        return {"status": "failed", "code": "ffmpeg_unavailable"}
    node = node_status()
    if node != "configured":
        return {"status": "failed", "code": node}

    audio_format = (
        "bestaudio[protocol=https]/bestaudio[protocol=http]/"
        "bestaudio[protocol=m3u8_native]/bestaudio[protocol=http_dash_segments]"
        if request.get("proxy_url")
        else "bestaudio"
    )
    output_directory = Path(output_value)
    try:
        output_directory.mkdir(parents=True, exist_ok=True)
    except OSError:
        return {"status": "failed", "code": "output_unavailable"}
    with tempfile.TemporaryDirectory(prefix="local-music-ytdlp-") as temporary_value:
        temporary = Path(temporary_value)
        download_options = _options(request.get("proxy_url")) | {
            "format": audio_format,
            "extract_flat": "in_playlist",
            "playlistend": SEARCH_LIMIT,
            "skip_download": True,
            "check_formats": False,
            "outtmpl": str(temporary / "%(id)s.%(ext)s"),
            "max_filesize": max_bytes,
            "overwrites": False,
            "continuedl": False,
            "progress_hooks": [_size_hook(max_bytes)],
            "postprocessors": [
                {
                    "key": "FFmpegExtractAudio",
                    "preferredcodec": "mp3",
                    "preferredquality": "0",
                }
            ],
        }
        # Select audio before the first extraction, including reviewed URLs.
        # Keep the same transport and cookie jar for the signed media request.
        stage = "search_failed"
        try:
            with YoutubeDL(download_options) as ydl:
                if isinstance(source_url, str):
                    selected = _find_url(ydl, source_url, artist=artist, title=title)
                else:
                    search = ydl.extract_info(
                        "https://music.youtube.com/search?"
                        + urlencode({"q": f"{artist} - {title}"})
                        + "#songs",
                        download=False,
                    )
                    selected = _find_with_metadata(
                        ydl,
                        search.get("entries") if isinstance(search, dict) else None,
                        artist=artist,
                        title=title,
                        expected_duration_seconds=request.get("expected_duration_seconds"),
                        recording_mbid=recording_mbid,
                        album=album,
                    )
                if selected is None:
                    return {"status": "miss", "code": "exact_match_not_found"}
                if selected.get("has_drm"):
                    return {"status": "miss", "code": "drm_protected"}

                video_id = str(selected["id"])
                expected = request.get("expected_duration_seconds") or selected.get("duration")
                stage = "download_failed"
                ydl.params["skip_download"] = False
                downloaded_info = ydl.process_ie_result(selected, download=True)
        except DownloadError:
            return {"status": "failed", "code": stage}
        if (
            not isinstance(downloaded_info, dict)
            or not confirmed_publication("yt_dlp", video_id, downloaded_info)
            or not confirmed_publication("yt_dlp", video_id, selected)
        ):
            return {"status": "failed", "code": "download_result_invalid"}
        if recording_mbid is not None and (
            _search_rank(
                downloaded_info,
                artist=artist,
                title=title,
                recording_mbid=recording_mbid,
                album=album,
            )
            is None
        ):
            return {"status": "miss", "code": "exact_match_not_found"}
        candidates = [
            path for path in temporary.iterdir() if path.is_file() and path.suffix == ".mp3"
        ]
        if len(candidates) != 1:
            return {"status": "failed", "code": "download_result_invalid"}
        source = candidates[0]
        try:
            size = source.stat().st_size
        except OSError:
            return {"status": "failed", "code": "download_result_invalid"}
        if not 0 < size <= max_bytes or not _looks_like_audio(source) or not _probe_audio(source):
            return {"status": "failed", "code": "downloaded_content_invalid"}
        try:
            audio_duration(
                source,
                expected_seconds=float(expected) if isinstance(expected, (int, float)) else None,
            )
        except ValueError as error:
            return {"status": "failed", "code": str(error)}
        name = _safe_filename(f"{artist} - {title}.mp3")
        try:
            published = _publish_exclusive(source, output_directory, name)
            artifact_ref = _content_ref(published)
        except OSError:
            return {"status": "failed", "code": "publish_failed"}
    return {
        "status": "downloaded",
        "artifact_ref": artifact_ref,
        "source_metadata": yt_dlp_metadata(
            downloaded_info
            if candidate_matches(downloaded_info, artist=artist, title=title)
            else selected,
            provider="yt_dlp",
        ),
    }


def main() -> int:
    # The Python API otherwise loads plugins from default user and system locations.
    plugin_dirs.value = []
    response: dict[str, object]
    try:
        raw = sys.stdin.read(32 * 1024 + 1)
        if len(raw) > 32 * 1024:
            raise ValueError
        request = json.loads(raw)
        if not isinstance(request, dict):
            raise ValueError
    except (json.JSONDecodeError, ValueError):
        response = {"status": "failed", "code": "request_invalid"}
    else:
        response = _download(request)
    sys.stdout.write(json.dumps(response, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

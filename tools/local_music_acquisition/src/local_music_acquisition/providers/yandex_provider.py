"""Optional Yandex Music contour backed by a pinned downloader library."""

from __future__ import annotations

import errno
import hashlib
import os
import re
import shutil
import stat
import subprocess
import tempfile
import time
import unicodedata
from contextlib import suppress
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import requests
import ymd.core as ymd_core
from Crypto.Cipher import AES
from yandex_music import Album, Client, Label, Major, Track
from yandex_music.exceptions import UnauthorizedError, YandexMusicError

from ..acquisition_policy import album_edit_conflict
from ..matching import recording_identity
from ..models import AcquiredArtifact, PlaylistItem, ProviderFailure, ProviderMiss
from ..source_metadata import native_metadata
from ._transfer_deadline import TransferDeadline
from .jamendo import sanitize_filename

_QUALITY = {
    "low": ymd_core.CoreTrackQuality.LOW,
    "normal": ymd_core.CoreTrackQuality.NORMAL,
    "lossless": ymd_core.CoreTrackQuality.LOSSLESS,
}


def _identity(value: str) -> str:
    folded = unicodedata.normalize("NFKC", value).casefold()
    folded = re.sub(r"[^\w]+", " ", folded, flags=re.UNICODE)
    return " ".join(folded.split())


@dataclass(frozen=True, slots=True)
class _TitleIdentity:
    title: str
    versions: tuple[str, ...]


def _title_identity(title: str, explicit_version: object = None) -> _TitleIdentity:
    """Keep recording-version evidence separate from the base title."""

    match = re.fullmatch(r"(.*?)\s*[\(\[]([^\)\]]+)[\)\]]\s*", title)
    embedded_version = match.group(2) if match else None
    base_title = match.group(1) if match else title
    versions = {
        normalized
        for raw in (embedded_version, explicit_version)
        if isinstance(raw, str) and (normalized := _identity(raw))
    }
    return _TitleIdentity(_identity(base_title), tuple(sorted(versions)))


def _content_ref(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return f"sha256:{digest.hexdigest()[:12]}"


def _load_token(path: Path) -> str:
    try:
        details = path.stat()
        if not stat.S_ISREG(details.st_mode) or path.is_symlink():
            raise OSError
        if os.name != "nt" and stat.S_IMODE(details.st_mode) & 0o077:
            raise ProviderFailure("yandex", "token_file_permissions_invalid")
        if not 20 <= details.st_size <= 4096:
            raise ProviderFailure("yandex", "token_file_invalid")
        token = path.read_text(encoding="utf-8").strip()
    except ProviderFailure:
        raise
    except (OSError, UnicodeError) as error:
        raise ProviderFailure("yandex", "token_file_unavailable") from error
    if not 20 <= len(token) <= 4096 or any(character.isspace() for character in token):
        raise ProviderFailure("yandex", "token_file_invalid")
    return token


def _track_matches(track: Track, *, artist: str, title: str) -> bool:
    if track.version is not None and not isinstance(track.version, str):
        return False
    if not isinstance(track.title, str) or _title_identity(
        track.title,
        getattr(track, "version", None),
    ) != _title_identity(title):
        return False
    names = _artist_names(track.artists)
    if not names:
        return False
    credited = {_identity(a.name) for a in track.artists}
    return (
        "" not in credited
        and len(credited) == len(track.artists)
        and recording_identity(names, "") == recording_identity(artist, "")
    )


def _albums(track: Track, requested: str | None) -> list[Album]:
    if not isinstance(track.albums, list) or not all(isinstance(a, Album) for a in track.albums):
        return []
    return [
        a
        for a in track.albums
        if not requested
        or (isinstance(a.title, str) and _identity(a.title) == _identity(requested))
    ]


def _compatible_album(album: Album, title: str, requested: str | None) -> bool:
    versions = _title_identity(title).versions
    if album.version and (
        not isinstance(album.version, str) or _identity(album.version) not in versions
    ):
        return False
    return not album_edit_conflict(album.title, title, requested)


def _credits(artists: object) -> tuple[tuple[str, str], ...]:
    if not isinstance(artists, list) or not _artist_names(artists):
        return ()
    credits = []
    for artist in artists:
        identity = str(getattr(artist, "id", ""))
        if not re.fullmatch(r"[1-9][0-9]*", identity):
            return ()
        credits.append((identity, _identity(artist.name)))
    return tuple(sorted(credits))


def _publisher(value: object) -> bool:
    return (
        isinstance(value, (Label, Major))
        and type(value.id) is int
        and value.id > 0
        and isinstance(value.name, str)
        and _identity(value.name) not in ("", "noname", "unknown")
        and (not isinstance(value, Label) or value.type in (None, "musical"))
    )


def _published_edition(track: Track, item: PlaylistItem) -> bool:
    # A provider-linked label on the artist's own release is evidence for ranking only.
    # Search has neither an official flag nor a stream codec/bitrate.
    albums = _albums(track, item.album)
    if len(albums) != 1 or track.available is not True:
        return False
    album = albums[0]
    return (
        type(album.id) is int
        and album.id > 0
        and isinstance(album.title, str)
        and bool(_identity(album.title))
        and album.available is not False
        and album.type in (None, "album", "single")
        and album.meta_type in (None, "music")
        and _credits(album.artists) == _credits(track.artists)
        and (
            _publisher(track.major)
            or (isinstance(album.labels, list) and any(map(_publisher, album.labels)))
        )
    )


def _select_track(results: list[Any], item: PlaylistItem) -> Track:
    exact: list[Track] = []
    for track in results:
        if not isinstance(track, Track) or not _track_matches(
            track, artist=item.artist, title=item.title
        ):
            continue
        if (
            track.available is False
            or track.error is not None
            or track.state is not None
            or track.type not in (None, "music")
            or track.track_source is not None
            or track.substituted is not None
            or track.user_info is not None
            or track.can_publish is not None
            or track.filename is not None
            or track.desired_visibility is not None
        ):
            continue
        duration = track.duration_ms
        expected = item.expected_duration_seconds
        if expected is not None and not (
            type(duration) is int and duration > 0 and abs(duration / 1000 - expected) <= 2
        ):
            continue
        albums = _albums(track, item.album)
        if (item.album and not albums) or any(
            album.error is not None or not _compatible_album(album, item.title, item.album)
            for album in albums
        ):
            continue
        exact.append(track)
    if not exact:
        raise ProviderMiss("yandex", "exact_match_not_found")
    if len(exact) == 1:
        return exact[0]
    # A stronger release must never break ties between namesakes or different recordings.
    credits = {_credits(track.artists) for track in exact}
    durations = [t.duration_ms for t in exact if type(t.duration_ms) is int and t.duration_ms > 0]
    if (
        len(credits) == 1
        and () not in credits
        and len(durations) == len(exact)
        and max(durations) - min(durations) <= 2000
        and all(
            t.explicit is exact[0].explicit and t.content_warning == exact[0].content_warning
            for t in exact
        )
    ):
        preferred = [track for track in exact if _published_edition(track, item)]
        if len(preferred) == 1:
            return preferred[0]
    raise ProviderMiss("yandex", "ambiguous_match")


def _validate_audio(path: Path, suffix: str, *, deadline: float) -> None:
    try:
        size = path.stat().st_size
        with path.open("rb") as handle:
            header = handle.read(64)
    except OSError as error:
        raise ProviderFailure("yandex", "audio_invalid") from error
    if size < 1024:
        raise ProviderFailure("yandex", "audio_invalid")
    valid = {
        ".mp3": header.startswith(b"ID3")
        or (len(header) >= 2 and header[0] == 0xFF and header[1] & 0xE0 == 0xE0),
        ".flac": header.startswith(b"fLaC"),
        ".m4a": len(header) >= 12 and header[4:8] == b"ftyp",
    }.get(suffix, False)
    if not valid:
        raise ProviderFailure("yandex", "audio_invalid")
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise ProviderFailure("yandex", "download_timeout")
    try:
        completed = subprocess.run(
            [
                "ffmpeg",
                "-nostdin",
                "-v",
                "error",
                "-xerror",
                "-i",
                str(path),
                "-map",
                "0:a:0",
                "-f",
                "null",
                "-",
            ],
            check=False,
            capture_output=True,
            timeout=remaining,
        )
    except subprocess.TimeoutExpired as error:
        raise ProviderFailure("yandex", "download_timeout") from error
    except OSError as error:
        raise ProviderFailure("yandex", "audio_probe_unavailable") from error
    if completed.returncode != 0:
        raise ProviderFailure("yandex", "audio_invalid")


def _copy_exclusive(source: Path, destination: Path) -> None:
    created = False
    try:
        with destination.open("xb") as target:
            created = True
            with source.open("rb") as origin:
                shutil.copyfileobj(origin, target, length=1024 * 1024)
            target.flush()
            os.fsync(target.fileno())
    except BaseException:
        if created:
            with suppress(OSError):
                destination.unlink()
        raise


def _publish(source: Path, output_directory: Path, stem: str, suffix: str) -> Path:
    fallback_errnos = {
        errno.EACCES,
        errno.EPERM,
        errno.EXDEV,
        getattr(errno, "ENOTSUP", -1),
        getattr(errno, "EOPNOTSUPP", -1),
    }
    for index in range(100_000):
        candidate_stem = stem if index == 0 else f"{stem} ({index})"
        destination = output_directory / f"{candidate_stem}{suffix}"
        try:
            os.link(source, destination)
        except FileExistsError:
            continue
        except OSError as error:
            if error.errno not in fallback_errnos:
                raise ProviderFailure("yandex", "publish_failed") from error
            try:
                _copy_exclusive(source, destination)
            except FileExistsError:
                continue
            except OSError as copy_error:
                raise ProviderFailure("yandex", "publish_failed") from copy_error
        return destination
    raise ProviderFailure("yandex", "publish_name_exhausted")


def _download_track_bounded(
    client: Client,
    download_info: Any,
    destination: Path,
    *,
    max_bytes: int,
    deadline: float,
    activity_timeout_seconds: int,
) -> float:
    """Return the validation deadline, adjusted only for local budget waits."""
    transfer = TransferDeadline(deadline)
    urls = getattr(download_info, "urls", None)
    if not isinstance(urls, list) or not urls or not isinstance(urls[0], str):
        raise ProviderFailure("yandex", "download_response_invalid")
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise ProviderFailure("yandex", "download_timeout")
    timeout = max(0.001, min(float(activity_timeout_seconds), remaining))
    proxies = getattr(getattr(client, "request", None), "proxies", None)
    cipher = None
    key = getattr(download_info, "decryption_key", None)
    if key:
        try:
            cipher = AES.new(key=bytes.fromhex(key), nonce=bytes(12), mode=AES.MODE_CTR)
        except (TypeError, ValueError) as error:
            raise ProviderFailure("yandex", "download_response_invalid") from error
    try:
        with requests.get(
            urls[0],
            stream=True,
            timeout=(timeout, timeout),
            proxies=proxies,
        ) as response:
            response.raise_for_status()
            content_length = response.headers.get("content-length")
            if content_length is not None:
                try:
                    if int(content_length) > max_bytes:
                        raise ProviderFailure("yandex", "download_size_invalid")
                except ValueError as error:
                    raise ProviderFailure("yandex", "download_response_invalid") from error
            total = 0
            with destination.open("wb") as handle:
                for chunk in response.iter_content(chunk_size=64 * 1024):
                    transfer.charge(len(chunk))
                    if time.monotonic() > transfer.deadline:
                        raise ProviderFailure("yandex", "download_timeout")
                    if not chunk:
                        continue
                    total += len(chunk)
                    if total > max_bytes:
                        raise ProviderFailure("yandex", "download_size_invalid")
                    handle.write(cipher.decrypt(chunk) if cipher is not None else chunk)
                handle.flush()
                os.fsync(handle.fileno())
            return transfer.deadline
    except ProviderFailure:
        raise
    except (OSError, requests.RequestException) as error:
        raise ProviderFailure("yandex", "download_failed") from error


class YandexProvider:
    """Search and acquire one strict exact match without exposing the OAuth token."""

    name = "yandex"
    requires_rights_confirmation = True
    requires_proxy = False

    def __init__(
        self,
        token_file: Path,
        *,
        quality: str = "normal",
        timeout_seconds: int = 10,
        retry_count: int = 1,
        retry_delay_seconds: int = 1,
        search_limit: int = 20,
        max_bytes: int = 200 * 1024 * 1024,
    ) -> None:
        if quality not in _QUALITY:
            raise ValueError("yandex_quality_invalid")
        if not 5 <= timeout_seconds <= 30:
            raise ValueError("yandex_timeout_invalid")
        if not 1 <= retry_count <= 3 or not 0 <= retry_delay_seconds <= 10:
            raise ValueError("yandex_retry_invalid")
        if not 1 <= search_limit <= 50:
            raise ValueError("yandex_search_limit_invalid")
        if not 1024 <= max_bytes <= 1024 * 1024 * 1024:
            raise ValueError("yandex_max_bytes_invalid")
        self._token_file = token_file
        self._quality = _QUALITY[quality]
        self._timeout_seconds = timeout_seconds
        self._retry_count = retry_count
        self._retry_delay_seconds = retry_delay_seconds
        self._search_limit = search_limit
        self._max_bytes = max_bytes
        self._client: Client | None = None

    def _client_or_raise(self) -> Client:
        if self._client is not None:
            return self._client
        token = _load_token(self._token_file)
        try:
            self._client = ymd_core.init_client(
                token,
                self._timeout_seconds,
                self._retry_count,
                self._retry_delay_seconds,
            )
        except UnauthorizedError as error:
            raise ProviderFailure(self.name, "authentication_failed") from error
        except (YandexMusicError, RuntimeError, ValueError, KeyError, TypeError) as error:
            raise ProviderFailure(self.name, "initialization_failed") from error
        return self._client

    def search_tracks(self, query: str) -> list[Any]:
        client = self._client_or_raise()
        try:
            search = client.search(
                query,
                nocorrect=True,
                type_="track",
                page=0,
            )
        except UnauthorizedError as error:
            raise ProviderFailure(self.name, "authentication_failed") from error
        except YandexMusicError as error:
            raise ProviderFailure(self.name, "search_failed") from error
        results = getattr(getattr(search, "tracks", None), "results", None)
        if not isinstance(results, list):
            raise ProviderFailure(self.name, "search_response_invalid")
        return results[: self._search_limit]

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact:
        deadline = time.monotonic() + self._timeout_seconds
        match = _select_track(self.search_tracks(f"{item.artist} - {item.title}"), item)
        client = self._client_or_raise()
        try:
            downloadable = ymd_core.to_downloadable_track(
                match, self._quality, output_directory / "download"
            )
        except UnauthorizedError as error:
            raise ProviderFailure(self.name, "authentication_failed") from error
        except (YandexMusicError, RuntimeError, ValueError, KeyError, TypeError) as error:
            raise ProviderFailure(self.name, "download_failed") from error
        suffix = downloadable.path.suffix.casefold()
        try:
            output_directory.mkdir(parents=True, exist_ok=True)
            descriptor, name = tempfile.mkstemp(
                prefix=".autplay-yandex-",
                suffix=f"{suffix}.part",
                dir=output_directory,
            )
            os.close(descriptor)
        except OSError as error:
            raise ProviderFailure(self.name, "output_directory_unavailable") from error
        temporary = Path(name)
        try:
            deadline = _download_track_bounded(
                client,
                downloadable.download_info,
                temporary,
                max_bytes=self._max_bytes,
                deadline=deadline,
                activity_timeout_seconds=self._timeout_seconds,
            )
            _validate_audio(temporary, suffix, deadline=deadline)
            destination = _publish(
                temporary,
                output_directory,
                sanitize_filename(f"{item.artist} - {item.title}"),
                suffix,
            )
        finally:
            temporary.unlink(missing_ok=True)
        version = _title_identity(match.title, getattr(match, "version", None)).versions
        return AcquiredArtifact(
            self.name,
            _content_ref(destination),
            identity_version=" / ".join(version) or None,
            expected_duration_seconds=match.duration_ms / 1000
            if type(match.duration_ms) is int and match.duration_ms > 0
            else None,
            source_metadata=_native_metadata(match, item.album),
        )


def _native_metadata(track: Track, requested_album: str | None) -> dict[str, object] | None:
    """Preserve the exact recording version and only a single evidenced album edition."""
    title = track.title
    version = getattr(track, "version", None)
    if (
        isinstance(title, str)
        and isinstance(version, str)
        and version
        and _identity(version) not in _title_identity(title).versions
    ):
        title = f"{title} ({version})"
    fields: dict[str, object] = {
        "title": title,
        "artist": _artist_names(track.artists),
    }
    albums = _albums(track, requested_album)
    images: list[dict[str, object]] = []
    album_id = None
    if len(albums) == 1:
        album = albums[0]
        album_id = album.id
        fields.update(
            album=album.title,
            album_artist=_artist_names(album.artists),
        )
        release_date = album.release_date
        if isinstance(release_date, str) and release_date:
            # The provider reports ISO dates/timestamps; keep the day it explicitly gives.
            fields["release_date"] = release_date.split("T", 1)[0]
        elif type(album.year) is int:
            fields["release_date"] = str(album.year)
        if type(album.original_release_year) is int:
            fields["original_release_date"] = str(album.original_release_year)
        if album.genre:
            fields["genres"] = [album.genre]
        position = album.track_position
        if position:
            fields["track_number"] = getattr(position, "index", None)
            fields["disc_number"] = getattr(position, "volume", None)
        if isinstance(album.cover_uri, str) and album.cover_uri:
            images.append(
                {
                    "kind": "album",
                    "url": "https://" + album.cover_uri.replace("%%", "600x600"),
                    "source_id": f"album:{album.id}",
                }
            )
    if not images and isinstance(track.cover_uri, str) and track.cover_uri:
        images.append(
            {
                "kind": "track",
                "url": "https://" + track.cover_uri.replace("%%", "600x600"),
                "source_id": str(track.id),
            }
        )
    return native_metadata(
        "yandex",
        track.id,
        fields,
        native_album_id=album_id,
        native_artist_id=getattr(track.artists[0], "id", None)
        if isinstance(track.artists, list) and len(track.artists) == 1
        else None,
        artwork=images,
    )


def _artist_names(artists: object) -> str | None:
    if not isinstance(artists, list) or not 1 <= len(artists) <= 12:
        return None
    names = [getattr(artist, "name", None) for artist in artists]
    if not all(isinstance(name, str) and name for name in names):
        return None
    return ", ".join(str(name) for name in names)

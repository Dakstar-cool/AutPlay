"""Official Jamendo API v3 adapter for manual, artist-authorized acquisition."""

from __future__ import annotations

import json
import logging
import os
import re
import threading
import time
from collections.abc import Callable, Iterator, Mapping
from contextlib import contextmanager, suppress
from datetime import date
from email.message import Message
from http.client import HTTPException
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import HTTPRedirectHandler, Request, build_opener

import httpx2

from autplay.adapters.media.tools import FfprobeInspector
from autplay.domain.acquisition_policy import track_review_reasons
from autplay.domain.discovery import (
    DiscoveryCandidate,
    DiscoveryError,
    ProviderArtist,
    ProviderArtistTracks,
    ProviderTrackObservation,
    ProviderTrackPage,
)
from autplay.domain.vault import MediaValidationError
from autplay.ports.source_adapters import (
    AdapterLimits,
    CredentialRequirement,
    NetworkPolicy,
    SourceAdapterManifest,
    SourceCapability,
)

JAMENDO_ADAPTER_VERSION = "1.0.0"
JAMENDO_API_VERSION = "3.0"
JAMENDO_TRACKS_URL = "https://api.jamendo.com/v3.0/tracks/"
JAMENDO_ARTISTS_URL = "https://api.jamendo.com/v3.0/artists/"
MAX_RESPONSE_BYTES = 2 * 1024 * 1024
MAX_RESULTS = 25
_AUDIO_TYPES = frozenset(
    {"application/octet-stream", "audio/mp3", "audio/mpeg", "binary/octet-stream"}
)


class _NoRedirects(HTTPRedirectHandler):
    def redirect_request(
        self,
        request: Request,
        file_pointer: object,
        code: int,
        message: str,
        headers: object,
        new_url: str,
    ) -> None:
        del request, file_pointer, code, message, headers, new_url
        return None


class JamendoProvider:
    """Bounded HTTPS client with an exact provider/storage egress allowlist."""

    manifest = SourceAdapterManifest(
        adapter_id="autplay.jamendo.manual",
        adapter_version=JAMENDO_ADAPTER_VERSION,
        capabilities=(
            SourceCapability.RELEASE_DISCOVERY,
            SourceCapability.PLAYABLE_ACQUISITION,
        ),
        credential_requirement=CredentialRequirement.REQUIRED_OPERATOR_SECRET,
        network_policy=NetworkPolicy.PUBLIC_ALLOWLIST_ONLY,
        limits=AdapterLimits(0, 1, MAX_RESULTS, 15.0),
    )

    def __init__(
        self,
        client_id: str,
        *,
        timeout_seconds: float = 15.0,
        download_proxy: str | None = None,
        monotonic_clock: Callable[[], float] = time.monotonic,
        sleeper: Callable[[float], None] = time.sleep,
    ) -> None:
        if re.fullmatch(r"[A-Za-z0-9_-]{4,100}", client_id) is None:
            raise ValueError("Jamendo client ID is invalid")
        if not 1.0 <= timeout_seconds <= self.manifest.limits.timeout_seconds:
            raise ValueError("Jamendo timeout is invalid")
        self._client_id = client_id
        self._timeout_seconds = timeout_seconds
        self._download_proxy = download_proxy
        self._monotonic_clock = monotonic_clock
        self._sleeper = sleeper
        self._gate_lock = threading.Lock()
        self._last_request = 0.0
        self._opener = build_opener(_NoRedirects())

    def search(self, query: str, *, limit: int) -> tuple[DiscoveryCandidate, ...]:
        normalized = " ".join(query.split())
        if not normalized or len(normalized) > 200:
            raise DiscoveryError("discovery_query_invalid")
        if not 1 <= limit <= self.manifest.limits.max_results_per_query:
            raise DiscoveryError("discovery_limit_invalid")
        track_url = re.fullmatch(
            r"https://(?:www\.)?jamendo\.com/track/([0-9]{1,20})(?:/[^/?# ]+)?/?",
            normalized,
            flags=re.IGNORECASE,
        )
        if track_url is not None:
            candidate = self.lookup(track_url[1])
            if track_review_reasons(candidate.duration_seconds, candidate.title, candidate.album):
                return ()
            return (candidate,)
        payload = self._request_json(
            JAMENDO_TRACKS_URL,
            {
                "format": "json",
                "limit": str(limit),
                "order": "relevance",
                "search": normalized,
                "include": "licenses",
                "audiodlformat": "mp32",
                "type": "single albumtrack",
            },
        )
        return tuple(
            c
            for c in _parse_candidates(payload, limit=limit)
            if not track_review_reasons(c.duration_seconds, c.title, c.album)
        )

    def lookup(self, provider_track_id: str) -> DiscoveryCandidate:
        if re.fullmatch(r"\d{1,20}", provider_track_id) is None:
            raise DiscoveryError("discovery_target_not_found")
        payload = self._request_json(
            JAMENDO_TRACKS_URL,
            {
                "format": "json",
                "limit": "1",
                "id": provider_track_id,
                "include": "licenses",
                "audiodlformat": "mp32",
            },
        )
        candidates = _parse_candidates(payload, limit=1)
        if not candidates:
            # Jamendo also indexes tracks under their artist. A fresh exact lookup
            # there can still succeed when the primary track index is empty.
            payload = self._request_json(
                f"{JAMENDO_ARTISTS_URL}tracks/",
                {
                    "format": "json",
                    "track_id": provider_track_id,
                    "track_type": "single albumtrack",
                    "audiodlformat": "mp32",
                    "limit": "1",
                },
            )
            return _artist_track_candidate(payload, provider_track_id)
        if candidates[0].provider_track_id != provider_track_id:
            raise DiscoveryError("discovery_target_not_found")
        return candidates[0]

    def search_artists(self, name: str, *, limit: int = 3) -> tuple[ProviderArtist, ...]:
        normalized = " ".join(name.split())
        if not normalized or len(normalized) > 500 or not 1 <= limit <= 10:
            raise DiscoveryError("discovery_query_invalid")
        payload = self._request_json(
            JAMENDO_ARTISTS_URL,
            {
                "format": "json",
                "limit": str(limit),
                "name": normalized,
                "order": "popularity_total",
            },
        )
        try:
            document = json.loads(payload)
        except (UnicodeDecodeError, json.JSONDecodeError) as error:
            raise DiscoveryError("discovery_provider_response_invalid") from error
        if not isinstance(document, dict):
            raise DiscoveryError("discovery_provider_response_invalid")
        headers = document.get("headers")
        results = document.get("results")
        if (
            not isinstance(headers, dict)
            or headers.get("status") != "success"
            or headers.get("code") != 0
            or not isinstance(results, list)
            or len(results) > limit
        ):
            raise DiscoveryError("discovery_provider_response_invalid")
        artists: list[ProviderArtist] = []
        for raw in results:
            if not isinstance(raw, dict):
                raise DiscoveryError("discovery_provider_response_invalid")
            try:
                artists.append(
                    ProviderArtist(
                        provider_artist_id=_digits(raw, "id"),
                        name=_text(raw, "name", 500),
                        share_url=_text(raw, "shareurl", 1_000),
                    )
                )
            except ValueError as error:
                raise DiscoveryError("discovery_provider_response_invalid") from error
        return tuple(artists)

    def top_tracks(self, provider_artist_id: str, *, limit: int = 25) -> ProviderArtistTracks:
        """Return the most popular bounded prefix and the provider's full count."""

        if re.fullmatch(r"\d{1,20}", provider_artist_id) is None:
            raise DiscoveryError("discovery_target_not_found")
        if not 1 <= limit <= self.manifest.limits.max_results_per_query:
            raise DiscoveryError("discovery_limit_invalid")
        payload = self._request_json(
            JAMENDO_TRACKS_URL,
            {
                "format": "json",
                "limit": str(limit),
                "order": "popularity_total",
                "artist_id": provider_artist_id,
                "fullcount": "true",
                "include": "licenses",
                "audiodlformat": "mp32",
                "type": "single albumtrack",
            },
        )
        candidates = _parse_candidates(payload, limit=limit)
        total_count = _parse_full_count(payload)
        try:
            return ProviderArtistTracks(provider_artist_id, total_count, candidates)
        except ValueError as error:
            raise DiscoveryError("discovery_provider_response_invalid") from error

    def release_tracks(self, provider_artist_id: str, *, offset: int) -> ProviderTrackPage:
        """Read exactly one deterministic A1C release-discovery page.

        This deliberately has a separate port from the manual search/top-track API: callers
        cannot choose an arbitrary size, cursor, chart ordering, or provider artist mapping.
        """

        if re.fullmatch(r"\d{1,20}", provider_artist_id) is None:
            raise DiscoveryError("provider_schema_invalid")
        if offset not in {0, 25}:
            raise DiscoveryError("provider_schema_invalid")
        payload = self._request_json(
            JAMENDO_TRACKS_URL,
            {
                "format": "json",
                "artist_id": provider_artist_id,
                "offset": str(offset),
                "limit": "25",
                "order": "releasedate_desc id_desc",
                "include": "licenses",
                "audiodlformat": "mp32",
                "type": "single albumtrack",
            },
        )
        return _parse_release_track_page(
            payload, provider_artist_id=provider_artist_id, offset=offset
        )

    def acquire(
        self,
        candidate: DiscoveryCandidate,
        destination: Path,
        *,
        max_bytes: int,
        preserve_partial: bool = False,
    ) -> int:
        if (
            not candidate.acquisition_allowed
            or candidate.download_url is None
            or track_review_reasons(candidate.duration_seconds, candidate.title, candidate.album)
        ):
            raise DiscoveryError("discovery_not_eligible")
        if not 1_024 <= max_bytes <= 1024 * 1024 * 1024:
            raise ValueError("Jamendo acquisition limit is invalid")
        request = Request(
            candidate.download_url,
            headers={
                "Accept": "audio/mpeg,application/octet-stream;q=0.9",
                "User-Agent": "AutPlay-Jamendo-Manual/1.0",
            },
            method="GET",
        )
        created = False
        try:
            self._wait_for_request_slot()
            with self._audio_response(request) as (status, headers, chunks):
                if status != 200:
                    raise DiscoveryError("discovery_acquisition_failed")
                content_type = headers.get_content_type().casefold()
                declared = _declared_length(headers, max_bytes)
                # The Jamendo download origin can label an MP3 attachment as text/html.
                # Apply the media probe only to this well-framed attachment response.
                mislabeled_mp3 = (
                    content_type == "text/html"
                    and declared is not None
                    and headers.get_content_disposition() == "attachment"
                    and (headers.get_filename() or "").casefold().endswith(".mp3")
                )
                if content_type not in _AUDIO_TYPES and not mislabeled_mp3:
                    raise DiscoveryError("discovery_content_invalid")
                byte_count = 0
                with destination.open("xb") as output:
                    created = True
                    for chunk in chunks:
                        byte_count += len(chunk)
                        if byte_count > max_bytes:
                            raise DiscoveryError("discovery_response_too_large")
                        output.write(chunk)
                    output.flush()
                    os.fsync(output.fileno())
                if declared is not None and byte_count != declared:
                    raise DiscoveryError("discovery_acquisition_failed")
                if byte_count < 1_024 or not _looks_like_mp3(destination):
                    raise DiscoveryError("discovery_content_invalid")
                if mislabeled_mp3:
                    try:
                        media = FfprobeInspector("ffprobe", timeout_seconds=10).inspect(destination)
                    except MediaValidationError:
                        raise DiscoveryError("discovery_content_invalid") from None
                    if media.codec != "mp3" or media.container != "mp3":
                        raise DiscoveryError("discovery_content_invalid")
        except DiscoveryError:
            if created and not preserve_partial:
                with suppress(OSError):
                    destination.unlink(missing_ok=True)
            raise
        except HTTPError, URLError, OSError, ValueError, HTTPException, httpx2.HTTPError:
            if created and not preserve_partial:
                with suppress(OSError):
                    destination.unlink(missing_ok=True)
            raise DiscoveryError("discovery_acquisition_failed") from None
        return byte_count

    @contextmanager
    def _audio_response(self, request: Request) -> Iterator[tuple[int, Message, Iterator[bytes]]]:
        if self._download_proxy is None:
            with self._opener.open(request, timeout=self._timeout_seconds) as response:
                yield (
                    response.status,
                    response.headers,
                    iter(lambda: response.read(32 * 1024), b""),
                )
            return
        # Storage URLs may carry private download parameters.
        logging.getLogger("httpx2").setLevel(logging.WARNING)
        logging.getLogger("httpcore2").setLevel(logging.WARNING)
        with (
            httpx2.Client(
                proxy=self._download_proxy,
                timeout=self._timeout_seconds,
                follow_redirects=False,
                trust_env=False,
            ) as client,
            client.stream(
                "GET", request.full_url, headers=dict(request.header_items())
            ) as response,
        ):
            headers = Message()
            for name, value in response.headers.multi_items():
                headers[name] = value
            yield response.status_code, headers, response.iter_raw(chunk_size=32 * 1024)

    def _request_json(self, url: str, parameters: Mapping[str, str]) -> bytes:
        query = urlencode({"client_id": self._client_id, **parameters})
        request = Request(
            f"{url}?{query}",
            headers={
                "Accept": "application/json",
                "User-Agent": "AutPlay-Jamendo-Manual/1.0",
            },
            method="GET",
        )
        try:
            self._wait_for_request_slot()
            with self._opener.open(request, timeout=self._timeout_seconds) as response:
                if response.status != 200:
                    raise DiscoveryError("discovery_adapter_unavailable")
                declared = _declared_length(response.headers, MAX_RESPONSE_BYTES)
                payload = bytes(response.read(MAX_RESPONSE_BYTES + 1))
                if declared is not None and len(payload) != declared:
                    raise DiscoveryError("discovery_adapter_unavailable")
        except DiscoveryError:
            raise
        except HTTPError, URLError, OSError, ValueError, HTTPException:
            raise DiscoveryError("discovery_adapter_unavailable") from None
        if len(payload) > MAX_RESPONSE_BYTES:
            raise DiscoveryError("discovery_response_too_large")
        return payload

    def _wait_for_request_slot(self) -> None:
        """Keep every provider surface at the existing one-request-per-second ceiling."""

        with self._gate_lock:
            now = self._monotonic_clock()
            delay = 1.0 - (now - self._last_request)
            if delay > 0:
                self._sleeper(delay)
            self._last_request = self._monotonic_clock()


def _declared_length(headers: Message, maximum: int) -> int | None:
    lengths = headers.get_all("Content-Length", [])
    transfers = headers.get_all("Transfer-Encoding", [])
    if len(lengths) > 1 or len(transfers) > 1 or (lengths and transfers):
        raise DiscoveryError("discovery_provider_response_invalid")
    if transfers and transfers[0].strip().casefold() != "chunked":
        raise DiscoveryError("discovery_provider_response_invalid")
    if not lengths:
        return None
    raw = lengths[0].strip()
    if re.fullmatch(r"[0-9]{1,20}", raw) is None:
        raise DiscoveryError("discovery_provider_response_invalid")
    length = int(raw)
    if length > maximum:
        raise DiscoveryError("discovery_response_too_large")
    return length


def _result_rows(payload: bytes, *, limit: int) -> list[dict[str, object]]:
    try:
        document = json.loads(payload)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise DiscoveryError("discovery_provider_response_invalid") from error
    if not isinstance(document, dict):
        raise DiscoveryError("discovery_provider_response_invalid")
    headers = document.get("headers")
    results = document.get("results")
    if (
        not isinstance(headers, dict)
        or headers.get("status") != "success"
        or headers.get("code") != 0
    ):
        raise DiscoveryError("discovery_adapter_unavailable")
    if (
        not isinstance(results, list)
        or len(results) > limit
        or any(not isinstance(row, dict) for row in results)
    ):
        raise DiscoveryError("discovery_provider_response_invalid")
    return results


def _artist_track_candidate(payload: bytes, track_id: str) -> DiscoveryCandidate:
    artists = _result_rows(payload, limit=1)
    if not artists:
        raise DiscoveryError("discovery_target_not_found")
    artist = artists[0]
    tracks = artist.get("tracks")
    if not isinstance(tracks, list) or len(tracks) > 1:
        raise DiscoveryError("discovery_provider_response_invalid")
    if not tracks:
        raise DiscoveryError("discovery_target_not_found")
    track = tracks[0]
    if not isinstance(track, dict):
        raise DiscoveryError("discovery_provider_response_invalid")
    if track.get("id") != track_id:
        raise DiscoveryError("discovery_target_not_found")
    return _parse_candidate(
        {
            **track,
            "artist_id": artist.get("id"),
            "artist_name": artist.get("name"),
            "shareurl": f"https://www.jamendo.com/track/{track_id}",
        }
    )


def _parse_candidates(payload: bytes, *, limit: int) -> tuple[DiscoveryCandidate, ...]:
    candidates: list[DiscoveryCandidate] = []
    seen: set[str] = set()
    for raw in _result_rows(payload, limit=limit):
        candidate = _parse_candidate(raw)
        if candidate.provider_track_id not in seen:
            seen.add(candidate.provider_track_id)
            candidates.append(candidate)
    return tuple(candidates)


def _parse_full_count(payload: bytes) -> int:
    try:
        document = json.loads(payload)
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        raise DiscoveryError("discovery_provider_response_invalid") from error
    headers = document.get("headers") if isinstance(document, dict) else None
    raw = headers.get("results_fullcount") if isinstance(headers, dict) else None
    if isinstance(raw, str) and raw.isdigit():
        raw = int(raw)
    if isinstance(raw, bool) or not isinstance(raw, int) or not 0 <= raw <= 1_000_000:
        raise DiscoveryError("discovery_provider_response_invalid")
    return raw


def _parse_release_track_page(
    payload: bytes, *, provider_artist_id: str, offset: int
) -> ProviderTrackPage:
    """Parse only the schema required for an A1C checkpointable page."""

    try:
        document = json.loads(payload)
        if not isinstance(document, dict):
            raise ValueError("document")
        headers = document.get("headers")
        results = document.get("results")
        if (
            not isinstance(headers, dict)
            or headers.get("status") != "success"
            or headers.get("code") != 0
            or not isinstance(results, list)
            or len(results) > 25
        ):
            raise ValueError("envelope")
        observations = tuple(
            ProviderTrackObservation(
                candidate=_parse_candidate(raw),
                release_date=_release_date(raw),
                release_timezone="UTC",
            )
            for raw in results
            if isinstance(raw, dict)
        )
        if len(observations) != len(results):
            raise ValueError("result")
        checkpoint = (
            f"v1:{observations[-1].release_date.isoformat()}:{observations[-1].candidate.provider_track_id}"
            if observations
            else None
        )
        return ProviderTrackPage(
            provider_artist_id=provider_artist_id,
            offset=offset,
            observations=observations,
            next_offset=25 if offset == 0 and len(observations) == 25 else None,
            checkpoint=checkpoint,
        )
    except (DiscoveryError, TypeError, ValueError) as error:
        raise DiscoveryError("provider_schema_invalid") from error


def _release_date(value: Mapping[str, object]) -> date:
    raw = value.get("releasedate")
    if not isinstance(raw, str) or len(raw) != 10:
        raise ValueError("release date")
    try:
        return date.fromisoformat(raw)
    except ValueError as error:
        raise ValueError("release date") from error


def _parse_candidate(value: Mapping[str, object]) -> DiscoveryCandidate:
    track_id = _digits(value, "id")
    allowed = value.get("audiodownload_allowed")
    if not isinstance(allowed, bool):
        raise DiscoveryError("discovery_provider_response_invalid")
    download_url = _optional_text(value, "audiodownload", 2_048)
    title = _text(value, "name", 500)
    album = _optional_text(value, "album_name", 500)
    seconds = _integer(value, "duration", 24 * 60 * 60)
    if track_review_reasons(seconds, title, album):
        allowed = False
    if not allowed:
        download_url = None
    try:
        return DiscoveryCandidate(
            provider_track_id=track_id,
            provider_artist_id=_digits(value, "artist_id"),
            title=title,
            artist=_text(value, "artist_name", 500),
            album=album,
            duration_seconds=seconds,
            license_url=_text(value, "license_ccurl", 1_000),
            share_url=_text(value, "shareurl", 1_000),
            acquisition_allowed=allowed,
            download_url=download_url,
        )
    except ValueError as error:
        raise DiscoveryError("discovery_provider_response_invalid") from error


def _text(value: Mapping[str, object], key: str, limit: int) -> str:
    raw = value.get(key)
    if not isinstance(raw, str):
        raise DiscoveryError("discovery_provider_response_invalid")
    cleaned = " ".join(raw.split())
    if not 1 <= len(cleaned) <= limit:
        raise DiscoveryError("discovery_provider_response_invalid")
    return cleaned


def _optional_text(value: Mapping[str, object], key: str, limit: int) -> str | None:
    if value.get(key) in {None, ""}:
        return None
    return _text(value, key, limit)


def _digits(value: Mapping[str, object], key: str) -> str:
    raw = value.get(key)
    if isinstance(raw, int) and not isinstance(raw, bool):
        raw = str(raw)
    if not isinstance(raw, str) or re.fullmatch(r"\d{1,20}", raw) is None:
        raise DiscoveryError("discovery_provider_response_invalid")
    return raw


def _integer(value: Mapping[str, object], key: str, upper: int) -> int:
    raw = value.get(key)
    if isinstance(raw, str) and raw.isdigit():
        raw = int(raw)
    if isinstance(raw, bool) or not isinstance(raw, int) or not 1 <= raw <= upper:
        raise DiscoveryError("discovery_provider_response_invalid")
    return raw


def _looks_like_mp3(path: Path) -> bool:
    try:
        with path.open("rb") as stream:
            header = stream.read(512)
    except OSError as error:
        raise DiscoveryError("discovery_content_invalid") from error
    return header.startswith(b"ID3") or (
        len(header) >= 2 and header[0] == 0xFF and (header[1] & 0xE0) == 0xE0
    )


__all__ = ("JAMENDO_ADAPTER_VERSION", "JamendoProvider")

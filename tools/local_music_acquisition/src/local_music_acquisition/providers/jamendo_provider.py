"""Jamendo contour backed by its official download-permission API."""

from __future__ import annotations

import hashlib
import unicodedata
from pathlib import Path

from ..models import AcquiredArtifact, PlaylistItem, ProviderFailure, ProviderMiss
from ..xray import XrayError, XrayManager
from . import jamendo


def _identity(value: str) -> str:
    return " ".join(unicodedata.normalize("NFKC", value).casefold().split())


def _content_ref(path: Path) -> str:
    """Return a bounded correlation fingerprint of the downloaded bytes."""

    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return f"sha256:{digest.hexdigest()[:12]}"


class JamendoProvider:
    """Acquire only an exact normalized artist/title result from Jamendo."""

    name = "jamendo"
    requires_rights_confirmation = False
    requires_proxy = False

    def __init__(
        self,
        client_id_file: Path,
        *,
        limit: int = 20,
        timeout_seconds: int = 15,
        max_bytes: int = jamendo.DEFAULT_MAX_DOWNLOAD_BYTES,
        media_route: XrayManager | None = None,
    ) -> None:
        self.requires_proxy = media_route is not None
        self._transport = jamendo.CurlTransport(
            client_id_file, timeout_seconds=timeout_seconds, media_route=media_route
        )
        self._limit = limit
        self._max_bytes = max_bytes

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact:
        try:
            candidates = jamendo.search_tracks(
                f"{item.artist} - {item.title}", transport=self._transport, limit=self._limit
            )
            exact = [
                candidate
                for candidate in candidates
                if _identity(candidate.artist) == _identity(item.artist)
                and _identity(candidate.title) == _identity(item.title)
            ]
            duration = item.expected_duration_seconds
            if duration is not None:
                exact = [
                    candidate
                    for candidate in exact
                    if abs(candidate.duration_seconds - duration) <= 2
                ]
                exact.sort(key=lambda candidate: abs(candidate.duration_seconds - duration))
            if not exact:
                raise ProviderMiss(self.name, "exact_match_not_found")
            # A recording ID from a different catalogue cannot distinguish two
            # Jamendo profiles with the same artist name, title and duration.
            if item.catalogue_id and len({candidate.track_id for candidate in exact}) > 1:
                profiles = {candidate.artist_id for candidate in exact}
                if None in profiles or len(profiles) != 1:
                    raise ProviderMiss(self.name, "ambiguous_artist")
            result = jamendo.download_track(
                jamendo.RankedTrack(exact[0], 1.0),
                output_directory,
                transport=self._transport,
                max_bytes=self._max_bytes,
            )
            artifact_ref = _content_ref(result.audio_path)
        except ProviderMiss:
            raise
        except jamendo.JamendoToolError as error:
            raise ProviderFailure(self.name, error.code) from error
        except XrayError as error:
            raise ProviderFailure(self.name, str(error)) from None
        except OSError as error:
            raise ProviderFailure(self.name, "operational_failure") from error
        track = getattr(result, "track", None)
        return AcquiredArtifact(
            self.name,
            artifact_ref,
            expected_duration_seconds=track.duration_seconds
            if isinstance(track, jamendo.TrackCandidate)
            else None,
            source_metadata=track.source_metadata
            if isinstance(track, jamendo.TrackCandidate)
            else None,
        )

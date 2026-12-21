"""Public HTTP search and verified attachment transfer."""

from __future__ import annotations

import re
import threading
from pathlib import Path

from ..matching import SEARCH_LIMIT
from ..models import AcquiredArtifact, PlaylistItem, ProviderFailure, ProviderMiss
from ..related import RelatedCandidate
from ..source_metadata import native_metadata
from . import hitmo
from ._hitmo_search import SearchClient

_SAFE_CODE = re.compile(r"[a-z0-9_.-]{1,100}")


class _WorkerClients(threading.local):
    """Keep the persistent connection pool and result-to-attachment map per worker."""

    def __init__(self) -> None:
        self.client = SearchClient()


class HitmoProvider:
    """Use HTTP unless an operator explicitly selects an existing CDP endpoint."""

    name = "hitmo"
    requires_rights_confirmation = True
    requires_proxy = False

    def __init__(
        self,
        *,
        cdp_endpoint: str | None = None,
        timeout_seconds: float = 120.0,
        max_bytes: int = 200 * 1024 * 1024,
    ) -> None:
        self._mode = "http" if cdp_endpoint is None else "cdp"
        self._cdp_endpoint = "http://127.0.0.1:9222" if cdp_endpoint is None else cdp_endpoint
        self._timeout_seconds = timeout_seconds
        self._max_bytes = max_bytes
        self.max_parallelism = 2 if self._mode == "http" else 1
        self._clients = _WorkerClients()

    @property
    def _search_client(self) -> SearchClient:
        return self._clients.client

    def discover(self, item: PlaylistItem) -> list[RelatedCandidate]:
        candidates: list[dict[str, object]] = []
        try:
            summary = hitmo.download_hitmo_tracks(
                title=item.title,
                artist=item.artist,
                result_limit=SEARCH_LIMIT,
                timeout_seconds=self._timeout_seconds,
                download=False,
                browser=self._mode,
                cdp_endpoint=self._cdp_endpoint,
                candidate_sink=candidates,
                expected_seconds=item.expected_duration_seconds,
                search_client=self._search_client,
            )
            results = summary.get("results")
            if (
                not isinstance(results, list)
                or len(results) != 1
                or not isinstance(results[0], dict)
            ):
                raise ProviderFailure(self.name, "result_invalid")
            status = results[0].get("status")
            if status not in {"matched", "exact_match_not_found", "reference_duration_mismatch"}:
                code = (
                    status
                    if isinstance(status, str) and _SAFE_CODE.fullmatch(status)
                    else "result_invalid"
                )
                raise ProviderFailure(self.name, code)
            return [RelatedCandidate.parse(c, self.name) for c in candidates]
        except ProviderFailure:
            raise
        except (RuntimeError, ValueError, TypeError, AttributeError) as error:
            code = str(error)
            raise ProviderFailure(
                self.name, code if _SAFE_CODE.fullmatch(code) else "discovery_failed"
            ) from error

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact:
        try:
            summary = hitmo.download_hitmo_tracks(
                title=item.title,
                artist=item.artist,
                download_dir=output_directory,
                result_limit=SEARCH_LIMIT,
                timeout_seconds=self._timeout_seconds,
                max_bytes=self._max_bytes,
                download=True,
                rights_confirmed=True,
                expected_seconds=item.expected_duration_seconds,
                search_client=self._search_client,
                browser=self._mode,
                cdp_endpoint=self._cdp_endpoint,
            )
        except RuntimeError as error:
            code = str(error)
            if _SAFE_CODE.fullmatch(code) is None:
                code = "provider_failed"
            raise ProviderFailure(self.name, code) from error
        except OSError as error:
            raise ProviderFailure(self.name, "operational_failure") from error
        results = summary.get("results")
        if not isinstance(results, list) or len(results) != 1 or not isinstance(results[0], dict):
            raise ProviderFailure(self.name, "result_invalid")
        result = results[0]
        status = result.get("status")
        if status in (
            "exact_match_not_found",
            "reference_duration_mismatch",
            "repeated_recording",
            "recording_tags_conflict",
            "acoustic_conflict",
        ):
            raise ProviderMiss(self.name, status)
        if status != "downloaded":
            code = (
                status
                if isinstance(status, str) and _SAFE_CODE.fullmatch(status)
                else "result_invalid"
            )
            raise ProviderFailure(self.name, code)
        artifact_ref = result.get("file_ref")
        if (
            not isinstance(artifact_ref, str)
            or re.fullmatch(r"sha256:[0-9a-f]{12}", artifact_ref) is None
        ):
            raise ProviderFailure(self.name, "result_invalid")
        expected = result.get("expected_duration_seconds")
        digest = result.get("content_sha256")
        evidence = (
            native_metadata(
                self.name,
                "sha256:" + digest,
                {"title": result.get("matched_title"), "artist": result.get("matched_artist")},
            )
            if isinstance(digest, str) and re.fullmatch(r"[0-9a-f]{64}", digest)
            else None
        )
        return AcquiredArtifact(
            self.name,
            artifact_ref,
            identity_version="hitmo-recording-match-v9",
            expected_duration_seconds=float(expected)
            if isinstance(expected, (int, float))
            else None,
            source_metadata=evidence,
        )

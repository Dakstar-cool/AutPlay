"""Search the public songs catalogue and acquire one verified audio track."""

from __future__ import annotations

import json
import re
import subprocess
from pathlib import Path
from typing import Any

from autplay.adapters.child_process import provider_child_launch
from autplay.adapters.filesystem.provider_child import ProviderChildError, download_youtube
from autplay.adapters.filesystem.provider_media import ProviderMediaError, po_token_url


class InternetMusicProviderError(RuntimeError):
    def __init__(self, code: str) -> None:
        self.code = code
        self.retryable = code not in {
            "provider_format_unsupported",
            "provider_runtime_unsupported",
            "provider_source_unavailable",
            "provider_track_policy_rejected",
            "provider_token_configuration_invalid",
            "provider_download_too_large",
        }
        super().__init__(code)


class InternetMusicProvider:
    def __init__(self, *, release_details: bool = False) -> None:
        self.release_details = release_details

    def search(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False)

    def search_interactive(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False, timeout=5, interactive=True)

    def search_favorites(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False, favorites=True)

    def search_released_performance(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=True)

    def search_for_popular_release(self, query: str) -> list[dict[str, Any]]:
        return self._search(query, released_performance=False, include_explicit=True)

    def _search(
        self,
        query: str,
        *,
        released_performance: bool,
        include_explicit: bool = False,
        favorites: bool = False,
        timeout: float = 35,
        interactive: bool = False,
    ) -> list[dict[str, Any]]:
        launcher, environment = provider_child_launch()
        result = subprocess.run(
            [
                launcher[0],
                "-I",
                "-m",
                "autplay.adapters.youtube_music_catalog",
                query,
                *(["--released-performance"] if released_performance else []),
                *(["--include-explicit"] if include_explicit else []),
                *(["--release-details"] if self.release_details else []),
                *(["--favorites-expansion"] if favorites else []),
                *(["--search-artwork"] if interactive else []),
            ],
            capture_output=True,
            timeout=timeout,
            check=True,
            env=environment,
        )
        if len(result.stdout) > 1024 * 1024:
            raise ValueError("music_search_response_too_large")
        candidates: list[dict[str, Any]] = json.loads(result.stdout)
        return candidates

    def download(self, candidate_id: str, directory: Path) -> Path:
        return self._download(candidate_id, directory, released_performance=False)

    def download_favorite(self, candidate_id: str, directory: Path) -> Path:
        return self._download(
            candidate_id, directory, released_performance=False, exclude_covers=True
        )

    def download_released_performance(self, candidate_id: str, directory: Path) -> Path:
        return self._download(candidate_id, directory, released_performance=True)

    def _download(
        self,
        candidate_id: str,
        directory: Path,
        *,
        released_performance: bool,
        exclude_covers: bool = False,
    ) -> Path:
        if not re.fullmatch(r"[A-Za-z0-9_-]{11}", candidate_id):
            raise ValueError("music_candidate_invalid")
        try:
            po_token_url(required=True)
            directory.mkdir(mode=0o700, parents=True, exist_ok=True)
            if exclude_covers:
                return download_youtube(candidate_id, directory, 2 * 1024**3, exclude_covers=True)
            if released_performance:
                return download_youtube(
                    candidate_id, directory, 2 * 1024**3, released_performance=True
                )
            return download_youtube(candidate_id, directory, 2 * 1024**3)
        except (ProviderChildError, ProviderMediaError) as error:
            raise InternetMusicProviderError(error.code) from error

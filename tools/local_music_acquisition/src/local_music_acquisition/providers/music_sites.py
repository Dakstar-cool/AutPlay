"""Opt-in music sources sharing the bounded subprocess transport."""

import subprocess
from collections.abc import Iterator
from contextlib import contextmanager, suppress

from ..models import ProviderFailure
from ..source_client import valid_client_id
from .yt_dlp import YtDlpProvider, _terminate_process_tree


class SoundCloudProvider(YtDlpProvider):
    """Search SoundCloud and acquire a complete, unprotected recording."""

    name = "soundcloud"
    worker_module = "local_music_acquisition.providers._music_sites_worker"
    _session_id: str | None = None
    _idle: subprocess.Popen[str] | None = None
    _warm = False

    def _prepare(self) -> None:
        # A fresh process imports yt-dlp and waits on stdin. No job, client ID or URL yet.
        if self._warm and self._idle is None:
            with suppress(ProviderFailure):
                self._idle = super()._start_worker(None)

    @contextmanager
    def warm_standby(self) -> Iterator[None]:
        """One private one-shot worker for the serial fallback lane."""
        self._warm = True
        try:
            self._prepare()
            yield
        finally:
            self._warm = False
            process, self._idle = self._idle, None
            if process is not None:
                try:
                    process.communicate("", timeout=5)
                except subprocess.TimeoutExpired:
                    _terminate_process_tree(process)

    def _start_worker(self, module: str | None) -> subprocess.Popen[str]:
        if module is None and self._idle is not None:
            process, self._idle = self._idle, None
            if process.poll() is None:
                return process
            process.communicate()
        return super()._start_worker(module)

    def _call_worker(
        self, request: dict[str, object], module: str | None = None
    ) -> dict[str, object]:
        # An explicit client file always wins. Otherwise only the private worker
        # pipe carries the public web-client ID, never receipts or command lines.
        current = self._session_id
        payload = dict(request, share_web_client=True)
        if current:
            payload["soundcloud_client_id"] = current
        try:
            if self._client_id:
                return super()._call_worker(request, module)
            response = super()._call_worker(payload, module)
        finally:
            self._prepare()
        refreshed = response.pop("web_client_id", None)
        if isinstance(refreshed, str) and valid_client_id(refreshed):
            self._session_id = refreshed
        elif response.get("code") == "search_client_id_unavailable" and self._session_id == current:
            self._session_id = None
        return response


class BandcampProvider(YtDlpProvider):
    """Search Bandcamp and acquire an artist-enabled original download."""

    name = "bandcamp"
    worker_module = "local_music_acquisition.providers._music_sites_worker"

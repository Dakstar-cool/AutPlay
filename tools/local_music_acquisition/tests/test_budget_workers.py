from __future__ import annotations

import io
import json
import subprocess
from unittest.mock import Mock

import pytest
from yt_dlp import YoutubeDL
from yt_dlp.downloader.external import ExternalFD
from yt_dlp.downloader.http import HttpFD
from yt_dlp.networking import Response
from yt_dlp.utils import DownloadError

from local_music_acquisition import network_budget
from local_music_acquisition.models import PlaylistItem
from local_music_acquisition.providers import _music_sites_worker, _yt_dlp_worker, yt_dlp


@pytest.fixture
def budget(monkeypatch, tmp_path):
    monkeypatch.setenv(network_budget.ENV, str(tmp_path))
    amounts = []
    monkeypatch.setattr(network_budget, "charge", amounts.append)
    return amounts


@pytest.mark.parametrize("worker", [_yt_dlp_worker, _music_sites_worker])
def test_progress_spends_only_new_bytes_and_handles_restart(worker, budget):
    hook = worker._size_hook(1024)
    hook({"total_bytes": 1000, "total_bytes_estimate": 1001})
    for count in (32, 256, 256, 16, 96):
        hook({"status": "downloading", "downloaded_bytes": count})
    hook({"status": "finished", "downloaded_bytes": 96})
    hook({"status": "finished", "downloaded_bytes": 92})
    assert budget == [32, 224, 16, 80]
    with pytest.raises(DownloadError, match="download_too_large"):
        hook({"downloaded_bytes": 1025})


def test_pinned_native_downloader_reports_bounded_chunks(monkeypatch, tmp_path, budget):
    payload = b"x" * (3 * 65536 + 13)
    options = _yt_dlp_worker._options()
    url = "https://media.invalid/audio.m4a"
    with YoutubeDL(options, auto_init=False) as ydl:
        response = Response(io.BytesIO(payload), url, {"Content-Length": str(len(payload))})
        monkeypatch.setattr(ydl, "urlopen", lambda request: response)
        downloader = HttpFD(ydl, options)
        downloader.add_progress_hook(_yt_dlp_worker._size_hook(len(payload)))
        path = tmp_path / "audio.m4a"
        assert downloader.real_download(str(path), {"url": url})
        assert path.read_bytes() == payload
    assert sum(budget) == len(payload)
    assert max(budget) <= 65536


def test_separate_hooks_share_persistent_budget_and_defer_after_loss(monkeypatch, tmp_path):
    root = tmp_path / "budget"
    network_budget.initialize(root, 8192, 1024)
    monkeypatch.setenv(network_budget.ENV, str(root))
    for worker in (_yt_dlp_worker, _music_sites_worker):
        hook = worker._size_hook(1024)
        hook({"status": "downloading", "downloaded_bytes": 100})
        hook({"status": "finished", "downloaded_bytes": 100})
    assert network_budget.configure(root)["charged_bytes"] == 200
    monkeypatch.setenv(network_budget.ENV, str(tmp_path / "missing"))
    with pytest.raises(network_budget.BudgetUnavailable):
        hook({"status": "downloading", "downloaded_bytes": 200})


@pytest.mark.parametrize("worker", [_yt_dlp_worker, _music_sites_worker])
def test_private_worker_cannot_escape_budget_and_reports_failure(monkeypatch, worker, budget):
    original = ExternalFD.real_download

    def unavailable(amount):
        raise network_budget.BudgetUnavailable()

    def acquire(request, session=None):
        with pytest.raises(DownloadError, match="budget_external_downloader_unsupported"):
            ExternalFD.real_download(None, "audio", {})
        worker._size_hook(1024)({"downloaded_bytes": 64})
        pytest.fail("worker continued after denied charge")

    monkeypatch.setattr(network_budget, "charge", unavailable)
    monkeypatch.setattr(worker, "_download_track", acquire)
    assert worker._download({}) == {"status": "failed", "code": "network_budget_unavailable"}
    assert ExternalFD.real_download is original


def test_only_budget_directory_passes_to_acquisition_and_error_survives(
    monkeypatch, tmp_path, budget
):
    monkeypatch.setenv("ACQUISITION_OTHER", "must-not-pass")
    process = Mock(returncode=0)
    failure = {"status": "failed", "code": "network_budget_unavailable"}
    process.communicate.return_value = (json.dumps(failure), "")
    launch = Mock(return_value=process)
    monkeypatch.setattr(subprocess, "Popen", launch)
    provider = yt_dlp.YtDlpProvider(timeout_seconds=90)
    with pytest.raises(network_budget.BudgetUnavailable):
        provider.acquire(PlaylistItem(1, "Artist", "Title"), tmp_path)
    env = launch.call_args.kwargs["env"]
    assert env[network_budget.ENV] == str(tmp_path)
    assert "ACQUISITION_OTHER" not in env
    assert process.communicate.call_args.kwargs["timeout"] == 180
    provider._start_worker("local_music_acquisition.providers._discovery_worker")
    assert network_budget.ENV not in launch.call_args.kwargs["env"]


def test_budget_disabled_keeps_unmodified_transport(monkeypatch):
    monkeypatch.delenv(network_budget.ENV, raising=False)
    monkeypatch.setattr(network_budget, "charge", lambda amount: pytest.fail("unexpected charge"))
    original = ExternalFD.real_download
    with _yt_dlp_worker._download_transport(None):
        assert ExternalFD.real_download is original
        assert "noresizebuffer" not in _yt_dlp_worker._options()
        _yt_dlp_worker._size_hook(1024)({"downloaded_bytes": 128})

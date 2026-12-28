"""Synthetic fixtures only. No test in this module contacts a music service."""

from __future__ import annotations

import hashlib
import json
import shutil
import subprocess
import time
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest
import requests

from local_music_acquisition import cli
from local_music_acquisition.models import PlaylistItem, ProviderFailure, ProviderMiss
from local_music_acquisition.orchestrator import DownloadSession, PlaylistDownloadError
from local_music_acquisition.playlist import SHARED_HEADER
from local_music_acquisition.providers._direct_search import ORIGINS, SearchPage, safe_url
from local_music_acquisition.providers.base import HTTP_SOURCES
from local_music_acquisition.providers.direct_http import DirectHttpProvider
from local_music_acquisition.queue import catalogue_pass_receipts
from local_music_acquisition.search_catalogues import lookup

ROWS = {
    "zvyki": """<li class="track">
        <em><a href="/song/100/test/" class="playlist-down no-ajaxy">link</a>
        01:05</em><span class="cartist">Fixture</span><span class="ctitle">Silence</span></li>""",
    "zvukofon": """<li class="topcharts__item mustoggler">
        <span class="topcharts__item-title-artist">Fixture</span>
        <span class="topcharts__item-title-track">Silence</span>
        <div class="topcharts__item-info-time_total">01:05</div>
        <a class="topcharts__item-info-btn topcharts__item-info-btn_download"
           href="/dl/100/test.mp3">dl</a></li>""",
    "lightaudio": """<div class="item" itemprop="track"><div class="title">
        <span class="title">Silence</span><span class="autor"><a>Fixture</a></span></div>
        <span class="d">1:05</span>
        <a class="down"
           href="//storage4.lightaudio.ru/dm/100/test.mp3?opaque=fixture">dl</a></div>""",
    "morsmusic": """<div class="track mustoggler"><a class="media-name">Silence</a>
        <div class="media-artist"><a>Fixture</a></div><div class="track__fulltime">01:05</div>
        <a class="track-download" href="/load/100/test.mp3">dl</a></div>""",
}
HOME = '<form method="post" action="/music"><input type="text" name="q"></form>'
DETAIL = """<a class="onesongblock-download no-ajaxy" data-artist="Fixture"
    data-title="Silence" href="https://data.zvyki.com/file/100/demo/test.mp3">dl</a>"""
SONG = PlaylistItem(1, "Fixture", "Silence", expected_duration_seconds=65)


@pytest.fixture(autouse=True)
def network(monkeypatch: pytest.MonkeyPatch) -> Mock:
    request = Mock(side_effect=AssertionError("unexpected network request"))
    monkeypatch.setattr(requests.Session, "request", request)
    return request


@pytest.fixture(scope="module")
def silence() -> bytes:
    if not shutil.which("ffmpeg") or not shutil.which("ffprobe"):
        pytest.skip("requires ffmpeg and ffprobe")
    return subprocess.run(
        [
            "ffmpeg",
            "-nostdin",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "anullsrc=r=44100:cl=stereo",
            "-t",
            "65",
            "-metadata",
            "artist=Fixture",
            "-metadata",
            "title=Silence",
            "-f",
            "mp3",
            "pipe:1",
        ],
        check=True,
        timeout=30,
        capture_output=True,
    ).stdout


@pytest.mark.parametrize(
    ("name", "cdn"),
    [
        ("zvukofon", "https://nc11.deliciouspumpkin.com/id/get/one/two/file.mp3"),
        ("morsmusic", "https://deliciouscranberry.com/load/id/file.mp3"),
    ],
)
def test_storage_redirect_is_one_hop_only(
    tmp_path: Path, network: Mock, silence: bytes, name: str, cdn: str
) -> None:
    assert safe_url(name, cdn, kind="audio") is None
    assert safe_url(name, cdn, kind="attachment_redirect") == cdn
    for bad in (
        cdn.replace("https:", "http:"),
        cdn.replace(".com/", ".com.example/"),
        cdn.replace("id/", "%2e%2e/"),
        cdn.replace("id/", "a%2fb/"),
        cdn.replace("id/", "%252e%252e/"),
        cdn + "?url=elsewhere",
        cdn + "#fragment",
        cdn.replace(".mp3", ".html"),
    ):
        assert safe_url(name, bad, kind="attachment_redirect") is None
    provider = DirectHttpProvider(name, rights_confirmed=True)
    network.side_effect = [
        *sequence(name),
        response(status=302, Location=cdn),
        response(status=302, Location=cdn),
    ]
    with pytest.raises(ProviderFailure, match="redirect_rejected"):
        provider.acquire(SONG, tmp_path)
    network.side_effect = [
        *sequence(name),
        response(status=302, Location=cdn),
        response(silence, "audio/mpeg"),
    ]
    assert provider.acquire(SONG, tmp_path).provider == name


def test_zvyki_keeps_real_m4a_and_rejects_mislabeled_mp3(
    tmp_path: Path, network: Mock, silence: bytes
) -> None:
    provider = DirectHttpProvider("zvyki", rights_confirmed=True)
    network.side_effect = [*sequence("zvyki"), response(silence, "audio/mp4")]
    with pytest.raises(ProviderMiss, match="source_format_unsupported"):
        provider.acquire(SONG, tmp_path)
    path = tmp_path / "input.m4a"
    subprocess.run(
        [
            "ffmpeg",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "anullsrc",
            "-t",
            "65",
            "-c:a",
            "aac",
            str(path),
        ],
        check=True,
        timeout=30,
    )
    data = path.read_bytes()
    path.unlink()
    network.side_effect = [*sequence("zvyki"), response(data, 'audio/mp4; name="sample.m4a"')]
    provider.acquire(SONG, tmp_path)
    assert (tmp_path / (hashlib.sha256(data).hexdigest() + ".m4a")).read_bytes() == data


def response(
    payload: str | bytes = "", mime: str = "text/html", status: int = 200, **headers: str
) -> requests.Response:
    value = requests.Response()
    value._content = payload.encode() if isinstance(payload, str) else payload
    value._content_consumed = True
    value.status_code = status
    value.headers.update({"Content-Type": mime, **headers})
    return value


def sequence(source: str) -> list[requests.Response]:
    search = response(ROWS[source])
    if source == "zvyki":
        return [
            response(status=302, Location="/search/q/Fixture+Silence/"),
            search,
            response(DETAIL),
        ]
    if source == "morsmusic":
        return [response(status=302, Location="/search/Fixture+Silence"), search]
    if source == "zvukofon":
        return [response(HOME), response(status=302, Location="/music/Fixture+Silence"), search]
    return [search]


def arguments(tmp_path: Path, source: str) -> list[str]:
    return [
        str(tmp_path / "list.txt"),
        "--output-dir",
        str(tmp_path / "output"),
        "--queue-dir",
        str(tmp_path / "queue"),
        "--disable-jamendo",
        "--disable-hitmo",
        "--disable-yt-dlp",
        f"--enable-{source}",
    ]


@pytest.mark.parametrize("source", HTTP_SOURCES)
def test_search_bar_stops_after_metadata(source: str, network: Mock) -> None:
    pages = sequence(source)
    if source == "zvyki":
        pages.pop()  # The attachment detail page is unnecessary for a search.
    network.side_effect = pages
    results = lookup(source, "Fixture Silence", {}, time.monotonic() + 5)
    assert results == [{"artist": "Fixture", "title": "Silence", "duration_ms": 65000}]
    assert network.call_count == len(pages)
    assert all(call.kwargs["headers"]["Accept"] == "text/html" for call in network.call_args_list)


@pytest.mark.parametrize("source", HTTP_SOURCES)
def test_authorized_http_queue(tmp_path: Path, source: str, network: Mock, silence: bytes) -> None:
    key = uuid4()
    (tmp_path / "list.txt").write_bytes(
        f"{SHARED_HEADER}\n{key}\tFixture\tSilence\t\t65000\t\n".encode()
    )
    steps = sequence(source)
    network.side_effect = [*steps, response(silence, "audio/mpeg")]
    args = [*arguments(tmp_path, source), f"--{source}-rights-confirmed"]
    assert cli.main(args) == 0
    assert cli.main(args) == 0
    assert network.call_count == len(steps) + 1
    calls = network.call_args_list
    assert all(c.kwargs["allow_redirects"] is False and c.kwargs["stream"] for c in calls)
    if source in {"morsmusic", "zvukofon"}:
        form = next(call for call in calls if call.args[0] == "POST")
        assert form.kwargs["data"] == {"q": "Fixture Silence"}
    else:
        assert "Fixture+Silence" in calls[0].args[1]
    assert calls[-1].args[0] == "GET"
    assert safe_url(source, calls[-1].args[1], kind="audio") == calls[-1].args[1]
    digest = hashlib.sha256(silence).hexdigest()
    receipts = catalogue_pass_receipts(tmp_path / "queue")
    assert receipts[str(key)]["provider"] == source
    assert receipts[str(key)]["sha256"] == digest
    assert abs(receipts[str(key)]["duration_ms"] - 65000) < 2000
    (receipt,) = (tmp_path / "output" / "tracks").glob("*/receipt.json")
    evidence = json.loads(receipt.read_bytes())["source_metadata"]
    assert evidence["provider"] == source.upper()
    assert "opaque" not in receipt.read_text() and "https://" not in receipt.read_text()


@pytest.mark.parametrize("source", HTTP_SOURCES)
def test_denial_precedes_search(
    tmp_path: Path, source: str, network: Mock, capsys: pytest.CaptureFixture[str]
) -> None:
    provider = DirectHttpProvider(source)
    with pytest.raises(PlaylistDownloadError, match=f"{source}_rights_confirmation_required"):
        DownloadSession((provider,), frozenset())
    with pytest.raises(ProviderFailure, match="rights_confirmation_required"):
        provider.acquire(SONG, tmp_path)
    assert cli.main(arguments(tmp_path, source)) == 2
    assert f"{source}_rights_confirmation_required" in capsys.readouterr().err
    assert not (tmp_path / "queue").exists()
    network.assert_not_called()


@pytest.mark.parametrize("source", HTTP_SOURCES)
def test_search_rejects_alternates_and_multiple_recordings(source: str) -> None:
    for row, reason in (
        (ROWS[source].replace("Silence", "Silence (Live)"), "exact_match_not_found"),
        (ROWS[source].replace("1:05", "1:25"), "reference_duration_mismatch"),
        (ROWS[source] + ROWS[source].replace("100", "101"), "ambiguous_match"),
    ):
        page = SearchPage(source)
        page.feed(row)
        page.close()
        with pytest.raises(ProviderMiss, match=reason):
            page.select(SONG)


@pytest.mark.parametrize("source", HTTP_SOURCES)
def test_url_policy_and_registration(source: str) -> None:
    assert set(ORIGINS) == set(HTTP_SOURCES)
    for unsafe in (
        "//127.0.0.1/load/f.mp3",
        "https://storage4.lightaudio.ru.example.org/dm/song.mp3",
        "http://data.zvyki.com/file/x.mp3",
        "https://a@ruo.morsmusic.org/load/a.mp3",
        "https://muz.zvukofon.com:8090/dl/a.mp3",
        "/load/%2e%2e/other",
        "/admin",
        "file:///tmp/song",
    ):
        assert not safe_url(source, unsafe, kind="audio")
        assert not safe_url(source, unsafe, kind="search")


@pytest.mark.parametrize("status", [401, 403, 429, 451, 503])
def test_access_denial_stops_before_media(tmp_path: Path, network: Mock, status: int) -> None:
    network.side_effect = [response(status=status)]
    with pytest.raises(ProviderFailure):
        DirectHttpProvider("morsmusic", rights_confirmed=True).acquire(SONG, tmp_path)
    assert network.call_count == 1 and not list(tmp_path.iterdir())


@pytest.mark.parametrize(
    "problem", ["redirect", "content", "oversize", "truncated", "html", "wrong_title", "timeout"]
)
def test_failed_transfer_is_not_published(tmp_path: Path, network: Mock, problem: str) -> None:
    steps = sequence("zvyki")
    final: object = response("unexpected", "audio/mpeg")
    if problem == "redirect":
        final = response(status=302, Location="https://unrelated.invalid/secret")
    elif problem == "content":
        final = response("login")
    elif problem == "oversize":
        final = response(b"x" * 2049, "audio/mpeg")
    elif problem == "truncated":
        final = response(b"x", "audio/mpeg", **{"Content-Length": "100"})
    elif problem == "wrong_title":
        steps[-1] = response(DETAIL.replace("Silence", "Other"))
    elif problem == "timeout":
        final = requests.Timeout("opaque-secret")
    network.side_effect = [*steps, final]
    with pytest.raises((ProviderFailure, ProviderMiss)) as error:
        DirectHttpProvider("zvyki", rights_confirmed=True, max_bytes=2048).acquire(SONG, tmp_path)
    assert "opaque-secret" not in str(error.value)
    if problem == "wrong_title":
        assert network.call_count == len(steps)
    assert not list(tmp_path.iterdir())


@pytest.mark.parametrize("source", HTTP_SOURCES)
def test_explicit_miss_ignores_sidebar_results(tmp_path: Path, source: str, network: Mock) -> None:
    pages = [response(HOME)] if source == "zvukofon" else []
    pages.append(response("<p>По вашему запросу ничего не найдено</p>" + ROWS[source]))
    network.side_effect = pages
    with pytest.raises(ProviderMiss, match="exact_match_not_found"):
        DirectHttpProvider(source, rights_confirmed=True).acquire(SONG, tmp_path)
    assert network.call_count == len(pages)


@pytest.mark.parametrize(
    ("source", "html", "reason"),
    [
        ("zvukofon", '<form method="post" action="/other"></form>', "search_form_missing"),
        ("morsmusic", "<main>Layout changed</main>", "search_layout_unknown"),
        ("lightaudio", "<script>const text = 'no results'</script>", "search_layout_unknown"),
    ],
)
def test_broken_search_is_not_a_cacheable_miss(
    tmp_path: Path, network: Mock, source: str, html: str, reason: str
) -> None:
    network.side_effect = [response(html)]
    with pytest.raises(ProviderFailure, match=reason):
        DirectHttpProvider(source, rights_confirmed=True).acquire(SONG, tmp_path)
    assert network.call_count == 1


def test_fallback_from_hitmo(
    tmp_path: Path, network: Mock, silence: bytes, monkeypatch: pytest.MonkeyPatch
) -> None:
    first = Mock(side_effect=ProviderMiss("hitmo", "exact_match_not_found"))
    monkeypatch.setattr(cli.HitmoProvider, "acquire", first)
    network.side_effect = [*sequence("lightaudio"), response(silence, "audio/mpeg")]
    key = uuid4()
    (tmp_path / "list.txt").write_bytes(
        f"{SHARED_HEADER}\n{key}\tFixture\tSilence\t\t65000\t\n".encode()
    )
    args = arguments(tmp_path, "lightaudio")
    args.remove("--disable-hitmo")
    assert cli.main([*args, "--hitmo-rights-confirmed", "--lightaudio-rights-confirmed"]) == 0
    first.assert_called_once()
    assert catalogue_pass_receipts(tmp_path / "queue")[str(key)]["provider"] == "lightaudio"


def test_preflight_has_no_network_io(
    tmp_path: Path, network: Mock, capsys: pytest.CaptureFixture[str]
) -> None:
    args = [*arguments(tmp_path, "lightaudio"), "--check-runtime"]
    for enabled in (False, True):
        assert cli.main(args + (["--lightaudio-rights-confirmed"] if enabled else [])) == 0
        data = json.loads(capsys.readouterr().out)
        assert data["queue_sources"] == (["lightaudio"] if enabled else [])
        assert not data["provider_network_verified"]
    network.assert_not_called()

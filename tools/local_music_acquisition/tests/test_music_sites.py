from __future__ import annotations

import functools
import http.server
import json
import subprocess
import threading
from types import SimpleNamespace
from typing import ClassVar

import pytest
from yt_dlp.utils import DownloadError

from local_music_acquisition import cli
from local_music_acquisition.models import PlaylistItem, ProviderMiss
from local_music_acquisition.orchestrator import DownloadSession
from local_music_acquisition.providers import _music_sites_worker as worker
from local_music_acquisition.providers.music_sites import BandcampProvider, SoundCloudProvider


def _format(identity="http_mp3_standard", **extra):
    return {
        "format_id": identity,
        "vcodec": "none",
        "acodec": "mp3",
        "ext": "mp3",
        "protocol": "http",
        "url": "https://cf-media.sndcdn.com/audio.mp3",
        "abr": 128,
        **extra,
    }


def _info(**extra):
    return {
        "id": "1234",
        "extractor_key": "Soundcloud",
        "artist": "Artist",
        "track": "Song",
        "title": "Song",
        "webpage_url": "https://soundcloud.com/artist/song",
        "formats": [_format()],
        "duration": 12,
        **extra,
    }


@pytest.mark.parametrize(
    "value",
    [
        "http://soundcloud.com/artist/song",
        "https://soundcloud.com.evil.test/artist/song",
        "https://user:password@soundcloud.com/artist/song",
        "https://soundcloud.com/artist/sets",
        "https://soundcloud.com/artist/song?secret_token=private",
        "file:///music.mp3",
        "https://soundcloud.com:443/artist/song",
        "https://artist.bandcamp.com/album/songs",
    ],
)
def test_track_urls_reject_other_origins_secrets_and_playlists(value):
    assert worker._track_url(value, "soundcloud") is None
    assert worker._track_url(value, "bandcamp") is None


def test_source_identity_requires_exact_extractor_and_numeric_id():
    assert worker._candidate(_info(), "soundcloud")
    assert worker._candidate(_info(extractor_key="Generic"), "soundcloud") is None
    assert worker._candidate(_info(id="../song"), "soundcloud") is None
    assert worker._candidate(_info(), "bandcamp") is None


def test_native_candidate_rejects_editorial_media_using_its_own_labels():
    assert worker._candidate(_info(title="Chemical Reaction", duration=15), "soundcloud")
    assert worker._candidate(_info(title="Reaction", duration=15), "soundcloud")
    assert worker._candidate(_info(title="Song (Teaser)", duration=15), "soundcloud") is None
    assert worker._candidate(_info(album="Official Preview"), "soundcloud") is None


@pytest.mark.parametrize(
    "message,code",
    [
        ("Read timed out: https://private.test?token=secret", "search_timeout"),
        ("HTTP Error 503: Service Unavailable", "search_service_unavailable"),
        ("HTTP Error 429: rate limit", "search_access_restricted"),
        ("SSL certificate verify failed", "search_tls_failed"),
    ],
)
def test_search_errors_preserve_actionable_category_without_private_details(message, code):
    result = worker._search_error(DownloadError(message))
    assert result.code == code
    assert result.status == "failed"
    assert "private" not in str(result)


def test_soundcloud_credit_punctuation_is_normalized_without_dropping_guests():
    info = _info(artist=None, artists=["Artist\uff0c Guest"], track="Song. w/ Guest")
    assert worker._matches(info, "Artist, Guest", "Song")
    assert not worker._matches(info, "Artist", "Song")
    assert not worker._matches(info, "Artist, Guest", "Song (Live)")
    assert not worker._matches(_info(artist=None, uploader="Artist"), "Artist", "Song")


@pytest.mark.parametrize(
    "extra,code",
    [
        ({"format_id": "hls_mp3_preview"}, "preview_only"),
        ({"has_drm": True}, "drm_protected"),
        ({"protocol": "m3u8"}, "source_format_unsupported"),
        ({"url": "http://127.0.0.1/private.mp3"}, "source_format_unsupported"),
    ],
)
def test_preview_drm_external_downloader_and_untrusted_media_are_rejected(extra, code):
    with pytest.raises(worker._SourceError, match=code):
        worker._formats(_info(formats=[_format(**extra)]), "soundcloud")


def test_bandcamp_prefers_mp3_320_original_and_rejects_listening_stream():
    stream = _format("mp3-128", url="https://t4.bcbits.com/stream/audio.mp3")
    original = _format("mp3-320", url="https://t4.bcbits.com/download/audio.mp3")
    lossless = _format("flac", ext="flac", url="https://t4.bcbits.com/download/audio.flac")
    assert worker._formats(_info(formats=[stream, lossless, original]), "bandcamp")[0] == original
    with pytest.raises(worker._SourceError, match="original_download_unavailable"):
        worker._formats(_info(formats=[stream]), "bandcamp")


def test_soundcloud_prefers_original_then_bitrate_then_direct_mp3():
    direct = _format()
    hls = _format("hls_aac_160k", protocol="m3u8_native", ext="m4a", abr=160)
    original = _format("download", ext="flac")
    assert worker._formats(_info(formats=[direct, hls]), "soundcloud")[0] == hls
    assert worker._formats(_info(formats=[hls, direct, original]), "soundcloud")[0] == original
    for rate in (128, None, "high", float("inf"), float("nan")):
        formats = [dict(hls, abr=rate), direct]
        assert worker._formats(_info(formats=formats), "soundcloud")[0] == direct


def test_repeated_rejection_is_bounded_even_if_search_repeats_a_publication(monkeypatch):
    seen = []

    def reject(request, session, rejected):
        seen.append(rejected)
        assert len(seen) <= 2
        raise worker._Rejected("123", "recording_tags_conflict")

    monkeypatch.setattr(worker, "_attempt", reject)
    with pytest.raises(worker._SourceError, match="recording_tags_conflict"):
        worker._download_track({"provider": "soundcloud"})
    assert seen == [frozenset(), frozenset({"123"})]


def test_stream_hints_ignore_protected_and_snipped_formats():
    def version(preset, protocol="hls", **extra):
        return dict(preset=preset, format=dict(protocol=protocol), **extra)

    assert (
        worker._stream_hint(
            [
                None,
                {},
                version("aac_256k", "ctr-hls"),
                version("aac_320k", snipped=True),
                version("aac_160k"),
                version("mp3_0_0"),
            ]
        )
        == 160
    )
    assert worker._stream_hint([version("mp3_0_0", "progressive")]) == 128
    assert worker._stream_hint([version("aac_160k", has_drm=True), version("aac_96k")]) == 96


@pytest.mark.parametrize(
    "case",
    [
        "advertised",
        "unknown",
        "overstated",
        "original",
        "drm",
        "wrong",
        "changed",
        "rejected",
        "blocked",
        "budget",
    ],
)
def test_soundcloud_compares_publications_before_download(case):
    def row(n, duration, rate):
        return _info(
            id=str(n),
            duration=duration,
            soundcloud_rate_hint=rate,
            webpage_url=f"https://soundcloud.com/user/s{n}",
        )

    mp3 = row(1, 362.796, 128 if case != "unknown" else 0)
    aac = row(2, 362.834, 160 if case not in ("unknown", "blocked", "budget") else 0)
    aac["formats"] = [_format("hls_aac_160k", protocol="m3u8_native", ext="m4a", abr=160)]
    if case == "overstated":
        aac["formats"][0]["abr"] = 96
    if case == "original":
        mp3.update(soundcloud_original_hint=True, formats=[_format("download", ext="flac")])
    if case == "drm":
        aac["formats"][0]["has_drm"] = True
    calls = []

    class Metadata:
        def extract_info(self, url, *, download):
            assert download is False
            if url.startswith("scsearch"):
                return {
                    "entries": [mp3, aac]
                    + ([row(i, 363, 0) for i in range(3, 10)] if case == "budget" else [])
                }
            calls.append(url[-1])
            if url.endswith("/s1"):
                return mp3
            if case == "blocked":
                raise DownloadError("HTTP Error 429")
            if case == "wrong":
                return dict(aac, track="Song (Live)")
            if case == "changed":
                return dict(aac, duration=390)
            if case == "budget":
                return row(int(url[-1]), 363, 0)
            return aac

    def select():
        return worker._select(
            Metadata(),
            "soundcloud",
            "Artist",
            "Song",
            expected=362.718,
            rejected=frozenset({"2"}) if case == "rejected" else frozenset(),
        )

    if case == "blocked":
        with pytest.raises(worker._SourceError, match="source_access_restricted"):
            select()
        return
    selected = select()
    assert selected["id"] == ("2" if case in ("advertised", "unknown") else "1")
    assert len(selected["formats"]) == 1
    if case == "budget":
        assert len(calls) == 3
    elif case == "advertised":
        assert calls == ["2"]
    elif case in ("original", "rejected"):
        assert calls == ["1"]
    else:
        assert len(calls) == 2


def test_soundcloud_search_skips_cover_probes_and_preserves_preview_hint(monkeypatch):
    extractor = worker._SoundCloudSearchIE(worker.YoutubeDL({"cachedir": False}, auto_init=False))
    monkeypatch.setattr(extractor, "_CLIENT_ID", "x" * 32, raising=False)
    monkeypatch.setattr(
        extractor, "_request_webpage", lambda *a, **kw: pytest.fail("artwork request")
    )
    info = {
        "id": 123,
        "title": "Song",
        "artwork_url": "https://i1.sndcdn.com/artworks-123-large.jpg",
        "duration": 30_000,
        "media": {"transcodings": [{"snipped": True}]},
    }
    entry = extractor._extract_info_dict(info, extract_flat=True)
    assert entry["soundcloud_preview"] is True
    assert not entry["thumbnails"]
    info["media"] = {"transcodings": [{"snipped": False}]}
    assert not extractor._extract_info_dict(info, extract_flat=True).get("soundcloud_preview")
    assert worker.SoundcloudIE._extract_thumbnails != type(extractor)._extract_thumbnails


def test_soundcloud_standby_is_one_shot_and_private(monkeypatch, tmp_path):
    results = []

    def popen(command, **kwargs):
        assert command[-1].endswith("._music_sites_worker")
        inputs = []
        results.append(inputs)

        def handle(raw, timeout):
            inputs.append(raw)
            return json.dumps({"status": "miss", "code": "exact_match_not_found"}), ""

        return SimpleNamespace(communicate=handle, poll=lambda: None, returncode=0)

    monkeypatch.setattr(subprocess, "Popen", popen)
    provider = SoundCloudProvider()
    with provider.warm_standby():
        assert results == [[]]
        for i in range(2):
            with pytest.raises(ProviderMiss):
                provider.acquire(PlaylistItem(i + 1, "Artist", str(i)), tmp_path)
            assert len(results) == i + 2 and results[-1] == []
            assert json.loads(results[i][0])["title"] == str(i)
    assert results[-1] == [""] and all(len(r) == 1 for r in results)


def test_soundcloud_no_image_probe_and_only_protected_streams(monkeypatch):
    ydl = worker.YoutubeDL({"cachedir": False}, auto_init=False)
    track = worker._SoundCloudTrackIE(ydl)
    monkeypatch.setattr(track, "_request_webpage", lambda *a, **kw: pytest.fail("image request"))
    assert track.ie_key() == "Soundcloud"
    url = "https://i1.sndcdn.com/artworks-123-large.jpg"
    assert track._extract_thumbnails({"artwork_url": url}) == [{"url": url}]
    assert not track._extract_thumbnails({"user": {"avatar_url": url}})
    extractor = worker._SoundCloudSearchIE(ydl)
    monkeypatch.setattr(extractor, "_CLIENT_ID", "x" * 32, raising=False)
    info = {
        "id": 123,
        "title": "Song",
        "duration": 120000,
        "media": {"transcodings": [{"format": {"protocol": "ctr-hls"}}]},
    }
    assert extractor._extract_info_dict(info, extract_flat=True)["soundcloud_drm_only"]
    allowed = dict(info, downloadable=True)
    assert not extractor._extract_info_dict(allowed, extract_flat=True).get("soundcloud_drm_only")
    info["media"]["transcodings"].append({"format": {"protocol": "hls"}})
    assert not extractor._extract_info_dict(info, extract_flat=True).get("soundcloud_drm_only")

    class Metadata:
        def extract_info(self, url, *, download):
            assert url.startswith("scsearch")
            return {"entries": [_info(soundcloud_drm_only=True)]}

    with pytest.raises(worker._SourceError, match="drm_protected"):
        worker._select(Metadata(), "soundcloud", "Artist", "Song")


def test_soundcloud_orders_distinct_results_before_detail_limit():
    rows = [
        _info(id="1", duration=30, soundcloud_preview=True),
        _info(id="2", duration=None),
        _info(id="3", duration=201),
        _info(id="3", duration=201),
        _info(id="4", duration=202),
        _info(id="5", duration=200),
        _info(id="6", duration=200, track="Song (Live)"),
    ]
    ordered = worker._soundcloud_order(rows, "Artist", "Song", 200)
    assert [r["id"] for r in ordered] == ["5", "3", "4", "2"]
    ordered = worker._soundcloud_order(rows, "Artist", "Song", None)
    # Three durations agree. A missing duration no longer outranks that group.
    assert [r["id"] for r in ordered] == ["3", "4", "5", "2", "1"]


def test_soundcloud_rechecks_duration_and_skips_changed_recording():
    calls = []

    def row(i, duration):
        return _info(id=str(i), duration=duration, webpage_url=f"https://soundcloud.com/user/s{i}")

    class Metadata:
        def extract_info(self, url, *, download):
            assert download is False
            if url.startswith("scsearch"):
                return {"entries": [row(1, 30), row(2, 201), row(3, 200)]}
            calls.append(url)
            return row(3, 230) if url.endswith("/s3") else row(2, 201)

    selected = worker._select(Metadata(), "soundcloud", "Artist", "Song", expected=200)
    assert selected["id"] == "2"
    assert [url.split("/")[-1] for url in calls] == ["s3", "s2"]


def test_full_metadata_is_rechecked_before_download():
    class Metadata:
        def extract_info(self, url, *, download):
            assert download is False
            if url.startswith("scsearch"):
                return {"entries": [_info()]}
            return _info(track="Song (Live)")

    with pytest.raises(worker._SourceError, match="source_unavailable"):
        worker._select(Metadata(), "soundcloud", "Artist", "Song")


def test_metadata_hydration_is_bounded_and_drm_does_not_abort_other_candidates():
    class Metadata:
        calls = 0

        def extract_info(self, url, *, download):
            if url.startswith("scsearch"):
                return {"entries": [_info(id=str(n)) for n in range(20)]}
            self.calls += 1
            raise DownloadError("This track is DRM protected: private URL")

    metadata = Metadata()
    with pytest.raises(worker._SourceError, match="drm_protected"):
        worker._select(metadata, "soundcloud", "Artist", "Song")
    assert metadata.calls == 3


def test_bandcamp_search_checks_schema_bounds_and_origins(monkeypatch):
    class Response:
        status_code = 200
        headers: ClassVar = {"Content-Type": "application/json"}
        payload = json.dumps(
            {
                "auto": {
                    "results": [
                        {
                            "type": "t",
                            "id": 1234,
                            "band_name": "Artist",
                            "name": "Song",
                            "item_url_path": "https://artist.bandcamp.com/track/song",
                        }
                    ]
                }
            }
        ).encode()

        def __enter__(self):
            return self

        def __exit__(self, *args):
            pass

        def iter_content(self, size):
            yield self.payload

    class Session:
        trust_env = True

        def __enter__(self):
            return self

        def __exit__(self, *args):
            pass

        def post(self, url, **kwargs):
            assert self.trust_env is False
            assert url == "https://bandcamp.com/api/bcsearch_public_api/1/autocomplete_elastic"
            assert kwargs["allow_redirects"] is False
            return Response()

    monkeypatch.setattr(worker.requests, "Session", Session)
    assert worker._candidate(worker._bandcamp_search("Artist", "Song")[0], "bandcamp")
    Response.payload = b'{"auto": []}'
    with pytest.raises(worker._SourceError, match="search_response_invalid"):
        worker._bandcamp_search("Artist", "Song")
    Response.payload = b" " * (worker._SEARCH_BYTES + 1)
    with pytest.raises(worker._SourceError, match="search_response_too_large"):
        worker._bandcamp_search("Artist", "Song")
    Response.status_code = 429
    with pytest.raises(worker._SourceError, match="search_access_restricted"):
        worker._bandcamp_search("Artist", "Song")


@pytest.mark.parametrize("provider_type", [SoundCloudProvider, BandcampProvider])
def test_provider_uses_private_worker_and_redacted_miss(monkeypatch, tmp_path, provider_type):
    provider = provider_type()

    def popen(command, **kwargs):
        assert command[-1] == "local_music_acquisition.providers._music_sites_worker"
        assert kwargs["env"]["YTDLP_NO_PLUGINS"] == "1"

        def communicate(raw, timeout):
            assert json.loads(raw)["provider"] == provider.name
            return json.dumps({"status": "miss", "code": "drm_protected"}), "private URL"

        return SimpleNamespace(returncode=0, communicate=communicate)

    monkeypatch.setattr(subprocess, "Popen", popen)
    with pytest.raises(ProviderMiss, match=f"{provider.name}.drm_protected"):
        provider.acquire(PlaylistItem(1, "Artist", "Song"), tmp_path)


def test_unavailable_recording_is_a_miss_and_does_not_open_provider_circuit(tmp_path):
    class Missing:
        name = "soundcloud"
        requires_rights_confirmation = False

        def acquire(self, item, output):
            raise ProviderMiss(self.name, "preview_only")

    session = DownloadSession((Missing(),), frozenset())
    for _ in range(3):
        result = session.download(PlaylistItem(1, "Artist", "Song"), tmp_path)
        assert result.status == "not_found"
        assert result.error_code == "soundcloud.preview_only"
    assert session.available


@pytest.mark.parametrize("site", ["soundcloud", "bandcamp"])
def test_cli_requires_source_rights_before_network_or_input_read(tmp_path, capsys, site):
    result = cli.main(
        [
            str(tmp_path / "missing.txt"),
            "--output-dir",
            str(tmp_path / "music"),
            "--disable-jamendo",
            "--disable-hitmo",
            "--disable-yt-dlp",
            f"--enable-{site}",
        ]
    )
    assert result == 2
    assert f"{site}_rights_confirmation_required" in capsys.readouterr().err
    assert not (tmp_path / "music").exists()


def test_cli_enables_both_sources_in_order_for_durable_queue(monkeypatch, tmp_path):
    from local_music_acquisition import queue

    calls = []
    monkeypatch.setattr(queue, "enqueue", lambda *args, **kwargs: calls.append(kwargs))

    def run(root, **kwargs):
        assert [p.name for p in kwargs["providers"]] == ["soundcloud", "bandcamp"]
        assert kwargs["rights_confirmed"] == frozenset({"soundcloud", "bandcamp"})
        return {
            "state": "finished",
            "failed": 0,
            "not_found": 0,
            "malformed": 0,
            "pending": 0,
            "retry": 0,
            "needs_review": 0,
        }

    monkeypatch.setattr(queue, "run_queue", run)
    result = cli.main(
        [
            str(tmp_path / "input.txt"),
            "--output-dir",
            str(tmp_path),
            "--queue-dir",
            str(tmp_path / "queue"),
            "--disable-jamendo",
            "--disable-hitmo",
            "--disable-yt-dlp",
            "--enable-soundcloud",
            "--soundcloud-rights-confirmed",
            "--enable-bandcamp",
            "--bandcamp-rights-confirmed",
        ]
    )
    assert result == 0
    assert len(calls) == 1


def test_soundcloud_rejects_changed_publication_before_file_validation(monkeypatch, tmp_path):
    selected = _info()
    monkeypatch.setattr(worker, "_select", lambda *args: selected)
    monkeypatch.setattr(worker.YoutubeDL, "urlopen", lambda *a, **k: pytest.fail("network"))

    def replace_id(ydl, info, *, download):
        assert info["id"] == "1234"
        info["id"] = "9876"
        return info

    monkeypatch.setattr(worker.YoutubeDL, "process_ie_result", replace_id)
    output = tmp_path / "output"
    with pytest.raises(worker._SourceError, match="download_result_invalid"):
        worker._download(
            {
                "provider": "soundcloud",
                "artist": "Artist",
                "title": "Song",
                "max_bytes": 100000,
                "output_directory": str(output),
            }
        )
    assert selected["id"] == "9876"
    assert not output.exists()


@pytest.mark.parametrize(
    "provider,seconds,expected_ok",
    [
        ("soundcloud", 12, True),
        ("bandcamp", 12, True),
        ("soundcloud", 1, False),
    ],
)
def test_worker_downloads_real_http_audio_and_rejects_short_fragments(
    monkeypatch,
    tmp_path,
    provider,
    seconds,
    expected_ok,
):
    runtime_options = worker._options
    monkeypatch.setattr(worker, "_options", lambda proxy_url=None: runtime_options(proxy_url))
    audio = tmp_path / "fixture.mp3"
    subprocess.run(
        [
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440",
            "-t",
            str(seconds),
            "-y",
            str(audio),
        ],
        check=True,
    )

    class QuietHandler(http.server.SimpleHTTPRequestHandler):
        def log_message(self, *args):
            pass

    handler = functools.partial(QuietHandler, directory=str(tmp_path))
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        selected = _info(
            formats=[_format(url=f"http://127.0.0.1:{server.server_port}/fixture.mp3")],
            album="Actual Album",
            release_date="20200102",
            native_album_id="44" if provider == "bandcamp" else None,
        )
        monkeypatch.setattr(worker, "_select", lambda *args: selected)
        output = tmp_path / "result"
        request = {
            "provider": provider,
            "artist": "Artist",
            "title": "Song",
            "max_bytes": 1024 * 1024,
            "output_directory": str(output),
        }
        if expected_ok:
            result = worker._download(request)
            assert result["status"] == "downloaded"
            assert result["expected_duration_seconds"] == 12
            assert result["source_metadata"]["fields"]["album"] == "Actual Album"
            assert result["source_metadata"]["fields"]["release_date"] == "2020-01-02"
            assert (output / "Artist - Song.mp3").read_bytes() == audio.read_bytes()
        else:
            with pytest.raises(worker._SourceError, match="downloaded_content_invalid"):
                worker._download(request)
            assert not output.exists()
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


def test_bandcamp_free_download_is_bound_to_track(monkeypatch):
    extractor = worker._NativeBandcampIE()
    extractor._native_membership = {}
    data = {
        "id": 7,
        "current": {"id": 7, "type": "track", "minimum_price": 0},
        "freeDownloadPage": "https://bandcamp.com/download?item=7",
    }
    monkeypatch.setattr(worker.BandcampIE, "_extract_data_attr", lambda *args: data)
    extractor._extract_data_attr("fixture", "7")
    for field in ("require_email", "minimum_price"):
        data["current"][field] = 1
        with pytest.raises(worker._SourceError, match="original_download_unavailable"):
            extractor._extract_data_attr("fixture", "7")
        data["current"][field] = 0
    link = {"url": "https://popplers5.bandcamp.com/download/track?item=7"}
    item = {"type": "track", "item_id": 8, "downloads": {"mp3-320": link, "flac": link}}
    data = {"digital_items": [item]}
    with pytest.raises(worker._SourceError, match="exact_match_not_found"):
        extractor._extract_data_attr("fixture", "7", "blob")
    item["item_id"] = 7
    extractor._extract_data_attr("fixture", "7", "blob")
    assert list(item["downloads"]) == ["mp3-320"]
    item["downloads"] = {"mp3-320": {"url": "https://unrelated.invalid/download/track"}}
    with pytest.raises(worker._SourceError, match="original_download_unavailable"):
        extractor._extract_data_attr("fixture", "7", "blob")


def test_builtin_bandcamp_extractor_retains_only_exact_track_membership(monkeypatch):
    extractor = worker._NativeBandcampIE()
    monkeypatch.setattr(
        worker.BandcampIE,
        "_extract_data_attr",
        lambda *args: {"current": {"type": "track", "id": 1, "album_id": 22, "band_id": 33}},
    )

    def extract(*args):
        extractor._extract_data_attr("fixture", "track")
        return {"id": "1", "album": "Album", "artist": "Artist", "track": "Song"}

    monkeypatch.setattr(worker.BandcampIE, "_real_extract", extract)
    result = extractor._real_extract("https://artist.bandcamp.com/track/song")
    assert extractor.ie_key() == "Bandcamp"
    assert result["native_album_id"] == 22
    assert result["native_artist_id"] == 33
    monkeypatch.setattr(
        worker.BandcampIE,
        "_extract_data_attr",
        lambda *args: {"current": {"type": "track", "id": 99, "album_id": 22}},
    )
    assert "native_album_id" not in extractor._real_extract(
        "https://artist.bandcamp.com/track/song"
    )

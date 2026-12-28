from __future__ import annotations

import subprocess
from unittest.mock import MagicMock

import pytest

from local_music_acquisition.providers import _music_sites_worker as worker
from local_music_acquisition.providers import _soundcloud_hls as hls

ROOT = "https://playback.media-streaming.soundcloud.cloud"
URL = ROOT + "/track/aac_160k/playlist.m3u8?x=one%2Btwo&b=2&b=3"
PLAYLIST = """#EXTM3U
#EXT-X-VERSION:7
#EXT-X-PLAYLIST-TYPE:VOD
#EXT-X-MAP:URI="init.mp4?part=0"
#EXTINF:12.000,
one.m4s?part=1
#EXT-X-ENDLIST
"""


def fmt(**updates):
    return {
        "url": URL,
        "format_id": "hls_aac_160k",
        "protocol": "m3u8_native",
        "vcodec": "none",
        "ext": "m4a",
        "abr": 160,
        **updates,
    }


def test_allows_only_verified_aac_hls_and_keeps_signed_query():
    assert worker._media_url(URL, "soundcloud") == URL
    assert worker._media_url(URL, "bandcamp") is None
    assert worker._formats({"formats": [fmt(abr=96), fmt()]}, "soundcloud")[0] == fmt()
    for change in ({"protocol": "https"}, {"ext": "mp3"}, {"format_id": "hls-aes_aac_160k"}):
        with pytest.raises(worker._SourceError, match="source_format_unsupported"):
            worker._formats({"formats": [fmt(**change)]}, "soundcloud")
    with pytest.raises(worker._SourceError, match="drm_protected"):
        worker._formats({"formats": [fmt(has_drm=True)]}, "soundcloud")
    with pytest.raises(worker._SourceError, match="preview_only"):
        worker._formats({"formats": [fmt(format_id="hls_aac_160k_preview")]}, "soundcloud")


@pytest.mark.parametrize(
    "address",
    [
        URL.replace("https:", "http:"),
        URL.replace("playback.", "other."),
        URL.replace("playback.", "x.playback."),
        URL.replace(".cloud/", ".cloud.invalid/"),
        URL.replace(".cloud/", ".cloud:443/"),
        URL.replace("https://", "https://@"),
        URL.replace("https://", "https://user:pass@"),
        URL.replace("/track/", "/../"),
        URL.replace(".m3u8", ".html"),
        URL + "#fragment",
        URL + "\\other",
        URL + "\n",
    ],
)
def test_bad_playback_origins_are_not_trusted(address):
    assert worker._media_url(address, "soundcloud") is None


def test_playlist_binds_both_init_and_audio_to_the_exact_origin():
    assert hls._playlist(PLAYLIST.encode(), URL, 12) == [
        ROOT + "/track/aac_160k/init.mp4?part=0",
        ROOT + "/track/aac_160k/one.m4s?part=1",
    ]


@pytest.mark.parametrize(
    ("text", "reason"),
    [
        (PLAYLIST.replace("init.mp4", "//example.test/init.mp4"), "playlist_origin_invalid"),
        (PLAYLIST.replace("one.m4s", "file:///one.m4s"), "playlist_origin_invalid"),
        (PLAYLIST.replace("one.m4s", "https://127.0.0.1/one.m4s"), "playlist_origin_invalid"),
        (PLAYLIST.replace("#EXTINF", "#EXT-X-KEY:METHOD=AES-128\n#EXTINF"), "drm_protected"),
        (PLAYLIST.replace("#EXT-X-ENDLIST", ""), "playlist_invalid"),
        (PLAYLIST.replace("12.000", "60.000"), "playlist_duration_mismatch"),
        (PLAYLIST.replace("#EXTINF", "#EXT-X-BYTERANGE:15\n#EXTINF"), "playlist_invalid"),
        (PLAYLIST.replace("one.m4s", "next.m3u8"), "playlist_origin_invalid"),
        (PLAYLIST.replace("one.m4s?part=1", ""), "playlist_invalid"),
    ],
)
def test_bad_manifest_fails_before_segments(text, reason):
    with pytest.raises(hls.MediaError, match=reason):
        hls._playlist(text.encode(), URL, 12)


@pytest.mark.parametrize("code", [302, 307, 401, 403, 429, 503])
def test_never_follows_redirects_or_retries_restricted_media(code):
    resp = MagicMock(status_code=code)
    with pytest.raises(hls.MediaError) as error:
        hls._check_response(resp)
    assert str(error.value) == (
        "source_access_restricted" if code in {401, 403, 429} else "download_failed"
    )
    resp.close.assert_called_once()


def test_size_budget_applies_across_blocks():
    response = MagicMock()
    response.__enter__.return_value = response
    response.headers = {}
    response.iter_content.return_value = [b"a" * 100, b"b" * 90]
    session = MagicMock()
    session.get.return_value = response
    with pytest.raises(hls.MediaError, match="download_too_large"):
        list(hls._blocks(session, URL, 120))
    assert session.get.call_args.kwargs["allow_redirects"] is False


def test_playlist_and_fragments_share_proxy_and_total_byte_limit(monkeypatch, tmp_path):
    seen = []
    proxy = "socks5h://127.0.0.1:12345"

    def blocks(session, url, budget):
        assert not session.trust_env
        assert session.proxies == {"https": proxy, "http": proxy}
        seen.append(url)
        yield PLAYLIST.encode() if url == URL else b"x" * 800

    monkeypatch.setattr(hls, "_blocks", blocks)
    with pytest.raises(hls.MediaError, match="download_too_large"):
        hls.download(URL, tmp_path, 12, 1024, proxy)
    assert len(seen) == 3 and seen[0] == URL
    assert (tmp_path / "stream.part").stat().st_size <= 1024
    assert not (tmp_path / "audio.m4a").exists()


def test_bad_fragment_prevents_all_media_requests(monkeypatch, tmp_path):
    seen = []

    def blocks(session, url, budget):
        seen.append(url)
        yield PLAYLIST.replace("one.m4s", "https://other.invalid/file.m4s").encode()

    monkeypatch.setattr(hls, "_blocks", blocks)
    with pytest.raises(hls.MediaError, match="playlist_origin_invalid"):
        hls.download(URL, tmp_path, 12, 100000, None)
    assert seen == [URL]
    assert not list(tmp_path.iterdir())


def test_native_soundcloud_hls_remuxes_real_aac_and_validates_audio(monkeypatch, tmp_path):
    source = tmp_path / "source"
    source.mkdir()
    subprocess.run(
        [
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=523",
            "-t",
            "12",
            "-c:a",
            "aac",
            "-b:a",
            "96k",
            "-f",
            "hls",
            "-hls_time",
            "4",
            "-hls_segment_type",
            "fmp4",
            "-hls_playlist_type",
            "vod",
            "playlist.m3u8",
        ],
        check=True,
        timeout=30,
        cwd=source,
    )
    visited = []

    def get(self, url, **kwargs):
        assert self.trust_env is False
        assert not kwargs["allow_redirects"]
        assert url.startswith(ROOT + "/track/aac_160k/")
        visited.append(url)
        body = (source / url.split("?")[0].split("/")[-1]).read_bytes()
        resp = MagicMock(status_code=200)
        resp.__enter__.return_value = resp
        resp.headers = {"Content-Length": str(len(body))}
        resp.iter_content.return_value = [body]
        return resp

    monkeypatch.setattr(hls.requests.Session, "get", get)
    selected = {
        "title": "Song",
        "artist": "Artist",
        "track": "Song",
        "duration": 12,
        "id": "45",
        "formats": [fmt()],
    }
    monkeypatch.setattr(worker, "_select", lambda *args: selected)
    out = tmp_path / "result"
    result = worker._download(
        {
            "provider": "soundcloud",
            "artist": "Artist",
            "title": "Song",
            "output_directory": str(out),
            "max_bytes": 1024 * 1024,
        }
    )
    assert result["status"] == "downloaded"
    assert (out / "Artist - Song.m4a").is_file()
    assert visited[0] == URL and len(visited) > 3
    assert URL not in str(result)

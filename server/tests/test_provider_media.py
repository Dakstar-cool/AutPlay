"""Actual FFmpeg/HLS/unknown-length input obeys the contained writer's byte cap."""

from __future__ import annotations

import importlib
import io
import os
import shutil
import subprocess
import sys
import threading
from collections.abc import Iterator
from contextlib import contextmanager, suppress
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from time import monotonic
from typing import Any
from uuid import uuid4

import pytest
from autplay.adapters.child_process import provider_child_launch
from autplay.adapters.filesystem import provider_media
from autplay.adapters.filesystem.provider_media import (
    PROVIDER_RESULT_BYTES,
    SOURCE_METADATA_FILE,
    ProviderMediaError,
    classify_download_error,
    options,
    po_token_url,
    stream_format,
    validated_ffmpeg,
    write_source_metadata,
    youtube_source_metadata,
)
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.filesystem.vault_child import (
    decode_document,
    encode_document,
    read_frame,
    write_frame,
)
from autplay.adapters.filesystem.vault_process import RetainedVaultProcess
from autplay.adapters.media.tools import (
    FfmpegDecodeValidator,
    FfprobeInspector,
    SubprocessExecutableRunner,
    ValidatedMediaInspector,
)
from autplay.adapters.windows_process_tree import WindowsJobTree
from autplay.domain.resource_execution import ExecutionState, ExecutionStatus
from autplay.ports.vault import ProcessResult
from autplay.runtime.resource_io_deadline import ResourceIoDeadline
from process_tree_support import provider_ticket, wait_tree_exit
from test_provider_child import command


def test_native_youtube_music_fields_preserve_precision_and_thumbnail_semantics() -> None:
    native = youtube_source_metadata(
        {
            "id": "abcdefghijk",
            "track": "Song (Live)",
            "artists": ["Artist"],
            "album": "Album",
            "album_artists": ["Various Artists"],
            "release_year": 2020,
            "track_number": 2,
            "thumbnail": "https://i.ytimg.com/vi/abcdefghijk/default.jpg",
            "uploader": "Channel owner",
            "upload_date": "20240203",
            "timestamp": 1706918400,
        },
        "abcdefghijk",
    )
    assert native is not None
    assert native["fields"] == {
        "title": "Song (Live)",
        "artist": "Artist",
        "album": "Album",
        "album_artist": "Various Artists",
        "release_date": "2020",
        "track_number": 2,
    }
    assert native["artwork"] == [
        {
            "kind": "thumbnail",
            "source_id": "abcdefghijk",
            "url": "https://i.ytimg.com/vi/abcdefghijk/default.jpg",
        }
    ]
    assert youtube_source_metadata({"id": "different00"}, "abcdefghijk") is None


@pytest.mark.parametrize(
    ("tagged", "publication", "expected"),
    [
        ("Song", "Artist - Song (Explicit)", "Song (Explicit)"),
        ("Song", "Artist | Song [Clean] (Official Audio)", "Song (Clean)"),
        ("Song", "Artist - Song - Clean Version", "Song (Clean)"),
        ("Song (Clean)", "Artist - Song (Explicit)", None),
        ("Song (Clean)", "Artist - Another Song (Explicit)", "Song (Clean)"),
        ("Song?", "Artist - Song! (Explicit)", "Song?"),
        ("Song (Live)", "Artist - Song (Explicit)", "Song (Live)"),
        ("Clean", "Artist - Clean", "Clean"),
        ("Song", "Artist - Song (Explicit]", "Song"),
        (None, "Artist - Song (Explicit)", None),
    ],
)
def test_publication_lyric_edition_respects_the_music_tag(
    tagged: str | None, publication: str, expected: str | None
) -> None:
    native = youtube_source_metadata(
        {"id": "abcdefghijk", "track": tagged, "title": publication, "artists": ["Artist"]},
        "abcdefghijk",
    )
    assert native is not None
    expected_fields = {"artist": "Artist"}
    if expected is not None:
        expected_fields["title"] = expected
    assert native["fields"] == expected_fields


def test_uploader_upload_date_and_invalid_optional_leaves_are_not_native_music() -> None:
    native = youtube_source_metadata(
        {
            "id": "abcdefghijk",
            "title": "Video title",
            "uploader": "Artist-looking uploader",
            "channel": "Channel",
            "upload_date": "20240203",
            "release_date": "20200231",
            "artist": "x" * 501,
            "track_number": True,
            "album_artist": {"invalid": True},
            "thumbnail": "https://i.ytimg.com/vi/abcdefghijk/default.jpg?token=secret",
        },
        "abcdefghijk",
    )
    assert native is not None and native["fields"] == {} and native["artwork"] == []


def test_fixed_optional_metadata_sidecar_does_not_fail_audio_on_write_error(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.chdir(tmp_path)
    write_source_metadata({"id": "abcdefghijk", "track": "Song"}, "abcdefghijk")
    before = (tmp_path / SOURCE_METADATA_FILE).read_bytes()
    write_source_metadata({"id": "abcdefghijk", "track": "Changed"}, "abcdefghijk")
    assert (tmp_path / SOURCE_METADATA_FILE).read_bytes() == before


def test_native_sidecar_uses_same_full_extraction_as_selected_audio(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    ytdlp = importlib.import_module("yt_dlp")
    info: dict[str, Any] = {
        "id": "abcdefghijk",
        "track": "Studio Song",
        "duration": 180,
        "artist": "Artist",
        "requested_downloads": [
            {"id": "abcdefghijk", "url": "opaque-selected-audio", "vcodec": "none"}
        ],
    }
    calls: list[str] = []

    class Extractor:
        def __init__(self, options: dict[str, Any]) -> None:
            del options

        def __enter__(self) -> Any:
            return self

        def __exit__(self, *args: Any) -> None:
            pass

        def extract_info(self, url: str, *, download: bool) -> dict[str, Any]:
            assert download is False
            calls.append(url)
            return info

    monkeypatch.setenv("AUTPLAY_MUSIC_PO_TOKEN_URL", "http://music-po-token:4416")
    configured_options = options(require_token_provider=True)
    monkeypatch.setattr(provider_media, "options", lambda **kwargs: configured_options)
    monkeypatch.setattr(ytdlp, "YoutubeDL", Extractor)
    monkeypatch.setattr(provider_media, "current_song_duration", lambda _, **kwargs: 181)
    monkeypatch.setattr(
        provider_media,
        "stream_format",
        lambda ydl, selected: (tmp_path / "audio.marker").write_text(selected["url"]),
    )
    monkeypatch.setattr(sys, "argv", ["provider_media", "abcdefghijk"])
    monkeypatch.chdir(tmp_path)
    assert provider_media.main() == 0
    assert calls == ["https://www.youtube.com/watch?v=abcdefghijk"]
    assert (tmp_path / "audio.marker").read_text() == "opaque-selected-audio"
    assert "Studio Song" in (tmp_path / SOURCE_METADATA_FILE).read_text()
    (tmp_path / SOURCE_METADATA_FILE).unlink()
    info["album"] = "Live at Wembley"
    monkeypatch.setattr(sys, "argv", ["provider_media", "abcdefghijk", "--released-performance"])
    assert provider_media.main() == 0
    monkeypatch.setattr(sys, "argv", ["provider_media", "abcdefghijk"])
    monkeypatch.setattr(provider_media, "stream_format", lambda *_: pytest.fail("blocked bytes"))
    monkeypatch.setattr(sys, "argv", ["provider_media", "abcdefghijk", "--exclude-covers"])
    info["album"] = "Acoustic Covers"
    assert (
        provider_media.main()
        == provider_media.MEDIA_ERROR_EXIT_CODES["provider_track_policy_rejected"]
    )
    info["album"] = "Studio"
    info["track"] = "Studio Song (кавер на группу)"
    assert (
        provider_media.main()
        == provider_media.MEDIA_ERROR_EXIT_CODES["provider_track_policy_rejected"]
    )
    info["track"] = "Studio Song"
    info["description"] = "This is my cover of another song."
    assert (
        provider_media.main()
        == provider_media.MEDIA_ERROR_EXIT_CODES["provider_track_policy_rejected"]
    )
    del info["description"]
    monkeypatch.setattr(sys, "argv", ["provider_media", "abcdefghijk"])
    info["album"] = "Live at Wembley"
    assert (
        provider_media.main()
        == provider_media.MEDIA_ERROR_EXIT_CODES["provider_track_policy_rejected"]
    )
    del info["album"]
    info["requested_downloads"].append(dict(info["requested_downloads"][0]))
    assert (
        provider_media.main()
        == provider_media.MEDIA_ERROR_EXIT_CODES["provider_format_unsupported"]
    )


def test_studio_track_with_only_progressive_mp4_outputs_just_its_audio(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    capfdbinary: pytest.CaptureFixture[bytes],
) -> None:
    ffmpeg, ffprobe = shutil.which("ffmpeg"), shutil.which("ffprobe")
    if not ffmpeg or not ffprobe:
        pytest.skip("FFmpeg tools are required for the media fixture")
    source = tmp_path / "studio.mp4"
    subprocess.run(
        [
            ffmpeg,
            "-nostdin",
            "-v",
            "error",
            "-f",
            "lavfi",
            "-i",
            "color=s=32x32:d=2",
            "-f",
            "lavfi",
            "-i",
            "sine=duration=2",
            "-c:v",
            "mpeg4",
            "-c:a",
            "aac",
            "-movflags",
            "+faststart",
            str(source),
        ],
        check=True,
        timeout=15,
    )
    fields = {
        "url": "https://example.test/studio.mp4",
        "format_id": "18",
        "ext": "mp4",
        "acodec": "mp4a.40.2",
        "vcodec": "mp4v",
        "protocol": "https",
    }
    payload = source.read_bytes()
    declared_size = len(payload)

    class Response(io.BytesIO):
        status = 200

        @property
        def headers(self) -> dict[str, str]:
            return {"Content-Length": str(declared_size)}

    with importlib.import_module("yt_dlp").YoutubeDL(options()) as ydl:

        def open_media(request: Any) -> Response:
            assert request.url == fields["url"]
            return Response(payload)

        monkeypatch.setattr(ydl, "urlopen", open_media)
        monkeypatch.setattr(provider_media, "validated_ffmpeg", lambda: ffmpeg)

        def select(formats: list[dict[str, str]]) -> dict[str, Any]:
            result = ydl.process_ie_result(
                {"id": "abcdefghijk", "title": "Studio song", "formats": formats},
                download=False,
            )
            assert isinstance(result, dict)
            return result

        audio = dict(fields, format_id="140", vcodec="none")
        assert select([fields, audio])["format_id"] == "140"
        selected = select([fields])
        assert selected["format_id"] == "18"
        capfdbinary.readouterr()
        stream_format(ydl, selected)
        output = tmp_path / "vault.audio"
        output.write_bytes(capfdbinary.readouterr().out)
        track = FfprobeInspector(ffprobe).inspect(output, single_audio=True)
        assert track.codec == "aac" and 1900 <= track.duration_ms <= 2200
        declared_size += 1
        with pytest.raises(ProviderMediaError, match="provider_download_failed"):
            stream_format(ydl, selected)
        for invalid in (
            dict(fields, has_drm=True),
            dict(fields, acodec="none"),
            dict(fields, fragments=[{}]),
            dict(fields, is_live=True),
        ):
            with pytest.raises(ProviderMediaError, match="provider_format_unsupported"):
                stream_format(ydl, invalid)


def _pinned_windows_media_tools() -> tuple[str, str]:
    try:
        ffmpeg = validated_ffmpeg()
    except ValueError:
        pytest.skip("pinned FFmpeg 8.1.2 is unavailable; the Linux proof image covers it")
    ffprobe = shutil.which("ffprobe")
    if ffprobe is None:
        pytest.skip("pinned ffprobe 8.1.2 is unavailable; the Linux proof image covers it")
    version = subprocess.run(
        [ffprobe, "-version"],
        check=False,
        capture_output=True,
        text=True,
        timeout=5,
    )
    if version.returncode != 0 or not version.stdout.startswith("ffprobe version 8.1.2"):
        pytest.skip("pinned ffprobe 8.1.2 is unavailable; the Linux proof image covers it")
    return ffmpeg, ffprobe


def test_private_po_token_provider_configures_mweb(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("AUTPLAY_MUSIC_PO_TOKEN_URL", "http://music-po-token:4416/")

    assert po_token_url(required=True) == "http://music-po-token:4416"
    assert options(require_token_provider=True)["extractor_args"] == {
        "youtube": {"player_client": ["mweb"]},
        "youtubepot-bgutilhttp": {"base_url": ["http://music-po-token:4416"]},
    }


@pytest.mark.parametrize(
    "value",
    [
        "https://music-po-token:4416",
        "http://example.com:4416",
        "http://user:secret@music-po-token:4416",
        "http://music-po-token:4416/token?unsafe=1",
    ],
)
def test_po_token_provider_refuses_non_private_or_credentialed_urls(
    monkeypatch: pytest.MonkeyPatch, value: str
) -> None:
    monkeypatch.setenv("AUTPLAY_MUSIC_PO_TOKEN_URL", value)

    with pytest.raises(ProviderMediaError, match="provider_token_configuration_invalid"):
        po_token_url(required=True)


@pytest.mark.parametrize(
    "message,code",
    [
        ("Sign in to confirm you're not a bot", "provider_challenge_unresolved"),
        ("Unable to fetch PO token: connection refused", "provider_token_unavailable"),
        ("HTTP Error 429: Too Many Requests", "provider_rate_limited"),
        ("Connection reset by peer", "provider_network_error"),
        ("Video unavailable", "provider_source_unavailable"),
        ("No video formats found", "provider_format_unsupported"),
        ("Unexpected extractor failure", "provider_download_failed"),
    ],
)
def test_provider_errors_are_classified(message: str, code: str) -> None:
    assert classify_download_error(RuntimeError(message)) == code


@pytest.mark.parametrize("fault", ["missing", "protocol", "aes", "codec"])
def test_unsupported_downloader_never_falls_back_or_writes_fragments(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    fault: str,
) -> None:
    ytdlp = importlib.import_module("yt_dlp")
    ffmpeg = importlib.import_module("yt_dlp.downloader.external").FFmpegFD
    info: dict[str, Any] = {
        "url": "http://127.0.0.1:9/no-network",
        "protocol": "m3u8_native",
        "acodec": "aac",
    }
    if fault == "missing":
        monkeypatch.setattr(ffmpeg, "available", classmethod(lambda cls, path=None: False))
    elif fault == "protocol":
        info["protocol"] = "http_dash_segments_generator"
    elif fault == "aes":
        info["hls_aes"] = {"uri": "synthetic"}
    else:
        info["acodec"] = "unknown"
    monkeypatch.chdir(tmp_path)
    with ytdlp.YoutubeDL(options()) as ydl, pytest.raises(ValueError, match="unsupported"):
        stream_format(ydl, info)
    assert list(tmp_path.iterdir()) == []


def test_unsupported_ffmpeg_version_is_rejected_before_media(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    ytdlp = importlib.import_module("yt_dlp")
    ffmpeg = importlib.import_module("yt_dlp.downloader.external").FFmpegFD
    monkeypatch.setattr(ffmpeg, "can_download", classmethod(lambda cls, info: True))
    monkeypatch.setattr(
        ffmpeg, "download", lambda *args: pytest.fail("media began before preflight")
    )
    monkeypatch.setattr(shutil, "which", lambda name: sys.executable)
    monkeypatch.setattr(
        SubprocessExecutableRunner,
        "run",
        lambda *args, **kwargs: ProcessResult(0, b"ffmpeg version 9.0.1\n", b""),
    )
    with ytdlp.YoutubeDL(options()) as ydl, pytest.raises(ValueError, match="runtime_unsupported"):
        stream_format(
            ydl, {"url": "http://127.0.0.1:9/no-media", "protocol": "m3u8_native", "acodec": "aac"}
        )


@contextmanager
def media_server(
    directory: Path,
    *,
    truncated: bool = False,
    framing: str = "normal",
    requests: dict[str, int] | None = None,
) -> Iterator[str]:
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def do_GET(self) -> None:
            if requests is not None:
                requests[self.path] = requests.get(self.path, 0) + 1
            source = directory / self.path.lstrip("/")
            assert source.parent == directory
            payload = source.read_bytes()
            self.send_response(200)
            # Deliberately no Content-Length: the downloader cannot trust a hint.
            if framing == "short_length":
                self.send_header("Content-Length", str(len(payload) + 100))
            else:
                self.send_header("Transfer-Encoding", "chunked")
            self.send_header("Connection", "close")
            self.send_header(
                "Content-Type",
                "application/vnd.apple.mpegurl"
                if source.suffix == ".m3u8"
                else "application/octet-stream",
            )
            self.end_headers()
            with suppress(OSError):
                if framing == "short_length":
                    self.wfile.write(payload)
                    return
                self.wfile.write(f"{len(payload):x}\r\n".encode())
                if truncated and source.suffix not in {".m3u8", ".mpd"}:
                    self.wfile.write(payload[: len(payload) // 2])
                else:
                    self.wfile.write(payload + b"\r\n")
                    if framing != "no_end_chunk":
                        self.wfile.write(b"0\r\n\r\n")

        def log_message(self, format: str, *args: object) -> None:
            pass

    server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    server.daemon_threads = True
    thread = threading.Thread(target=lambda: server.serve_forever(poll_interval=0.05), daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}"
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)
        assert not thread.is_alive()


@pytest.mark.skipif(sys.platform != "linux", reason="ordinary pinned Linux media/IPC proof")
@pytest.mark.parametrize(
    "kind,mode",
    [
        (kind, mode)
        for kind in ("aac", "opus", "hls", "dash")
        for mode in ("success", "overflow", "truncated", "no_end_chunk", "short_length")
        if mode not in {"no_end_chunk", "short_length"} or kind in {"aac", "opus"}
    ],
)
def test_linux_native_ipc_keeps_real_media_bounds_and_optional_sidecar(
    tmp_path: Path,
    kind: str,
    mode: str,
) -> None:
    """Real child/FFmpeg byte proof; delegated cgroup containment has its own gate."""
    ffmpeg, ffprobe = _pinned_windows_media_tools()
    fixture = tmp_path / "fixture"
    fixture.mkdir()
    name = {"aac": "audio.m4a", "opus": "audio.webm", "hls": "audio.m3u8", "dash": "audio.mpd"}[
        kind
    ]
    codec = "opus" if kind == "opus" else "aac"
    arguments = [
        ffmpeg,
        "-v",
        "error",
        "-nostdin",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=997:sample_rate=48000:duration=6",
        "-c:a",
        "libopus" if kind == "opus" else "aac",
        "-b:a",
        "128k",
    ]
    if kind == "hls":
        arguments += ["-f", "hls", "-hls_time", "1", "-hls_list_size", "0"]
    elif kind == "dash":
        arguments += ["-f", "dash", "-seg_duration", "1"]
    subprocess.run([*arguments, name], cwd=fixture, check=True, capture_output=True, timeout=15)
    root = tmp_path / "vault"
    FilesystemVaultStorage(root)
    identity = uuid4()
    maximum = 32768 if mode == "overflow" else 1024**2
    requests: dict[str, int] = {}
    with media_server(
        fixture, truncated=mode == "truncated", framing=mode, requests=requests
    ) as url:
        arguments, environment = provider_child_launch()
        environment.update(
            {
                "AUTPLAY_TEST_MEDIA_URL": f"{url}/{name}",
                "AUTPLAY_TEST_MEDIA_PROTOCOL": {
                    "hls": "m3u8_native",
                    "dash": "http_dash_segments",
                }.get(kind, "http"),
                "AUTPLAY_TEST_MEDIA_CODEC": codec,
                "AUTPLAY_TEST_MEDIA_NATIVE": "1",
            }
        )
        message = command(root, identity)
        message["max_object_bytes"] = maximum
        incoming = io.BytesIO()
        write_frame(incoming, b"G", encode_document(message))
        completed = subprocess.run(
            [
                arguments[0],
                "-I",
                str(Path(__file__).parent / "fixtures" / "provider_ffmpeg_child.py"),
            ],
            input=incoming.getvalue(),
            env=environment,
            cwd=root,
            check=False,
            capture_output=True,
            timeout=30,
        )
        reply = io.BytesIO(completed.stdout)
        assert read_frame(reply)[0] == b"H"
        tag, payload = read_frame(reply, maximum=PROVIDER_RESULT_BYTES)
        result = decode_document(payload, maximum=PROVIDER_RESULT_BYTES)
        source = root / "provider-work" / identity.hex / "audio.media"
        assert reply.read() == b"" and source.stat().st_size <= maximum
        if mode != "success":
            expected = (
                "provider_download_too_large" if mode == "overflow" else "provider_download_failed"
            )
            assert completed.returncode == 2 and tag == b"E" and result["code"] == expected
            assert not (root / "staging" / f"provider-{identity.hex}").exists()
        else:
            assert completed.returncode == 0 and tag == b"R"
            assert result["byte_size"] == source.stat().st_size
            native = result["source_metadata"]
            assert isinstance(native, dict) and native["source_id"] == "abcdefghijk"
            assert native["fields"] == {
                "title": "Song (Live)",
                "artist": "Artist",
                "album": "Native Album",
                "release_date": "2020",
            }
            inspected = ValidatedMediaInspector(
                FfmpegDecodeValidator(ffmpeg), FfprobeInspector(ffprobe)
            ).inspect(source)
            assert inspected.codec == codec and 5500 <= inspected.duration_ms <= 6500
            assert (source.parent / SOURCE_METADATA_FILE).is_file()
        if kind in {"aac", "opus"}:
            assert requests == {f"/{name}": 1}


@pytest.mark.skipif(os.name != "nt", reason="actual Windows FFmpeg process tree")
@pytest.mark.parametrize(
    "kind,mode",
    [
        (kind, mode)
        for kind in ("aac", "opus", "hls", "dash")
        for mode in ("success", "overflow", "truncated", "no_end_chunk", "short_length")
        if mode not in {"no_end_chunk", "short_length"} or kind in {"aac", "opus"}
    ],
)
def test_actual_media_stream_is_bounded_and_vault_compatible(
    tmp_path: Path,
    kind: str,
    mode: str,
) -> None:
    ffmpeg, ffprobe = _pinned_windows_media_tools()
    fixture = tmp_path / "fixture"
    fixture.mkdir()
    name = {"aac": "audio.m4a", "opus": "audio.webm", "hls": "audio.m3u8", "dash": "audio.mpd"}[
        kind
    ]
    codec = "opus" if kind == "opus" else "aac"
    arguments = [
        ffmpeg,
        "-v",
        "error",
        "-nostdin",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=997:sample_rate=48000:duration=6",
        "-c:a",
        "libopus" if kind == "opus" else "aac",
        "-b:a",
        "128k",
    ]
    if kind == "hls":
        arguments += ["-f", "hls", "-hls_time", "1", "-hls_list_size", "0"]
    elif kind == "dash":
        arguments += ["-f", "dash", "-seg_duration", "1"]
    subprocess.run([*arguments, name], cwd=fixture, check=True, capture_output=True, timeout=15)
    if kind == "hls":
        assert len(list(fixture.glob("*.ts"))) >= 5
    root = tmp_path / "vault"
    FilesystemVaultStorage(root)
    maximum = 32768 if mode == "overflow" else 1024**2
    requests: dict[str, int] = {}
    with media_server(
        fixture,
        truncated=mode == "truncated",
        framing=mode,
        requests=requests,
    ) as url:

        def launch() -> tuple[list[str], dict[str, str]]:
            args, env = provider_child_launch()
            env["AUTPLAY_TEST_MEDIA_URL"] = f"{url}/{name}"
            env["AUTPLAY_TEST_MEDIA_PROTOCOL"] = {
                "hls": "m3u8_native",
                "dash": "http_dash_segments",
            }.get(kind, "http")
            env["AUTPLAY_TEST_MEDIA_CODEC"] = codec
            return [
                args[0],
                "-I",
                str(Path(__file__).parent / "fixtures" / "provider_ffmpeg_child.py"),
            ], env

        child = RetainedVaultProcess(
            provider_ticket(),
            ResourceIoDeadline(monotonic()),
            tree_factory=WindowsJobTree,
            launch=launch,
        )
        identity = None
        try:
            identity = child.spawn()
            child.allow_go(
                ExecutionStatus(child.ticket, ExecutionState.RUNNING, None, identity, None)
            )
            document = command(root, child.ticket.execution_id)
            document["max_object_bytes"] = maximum
            child.go(document)
            tag, data = child.read_result()
            workspace = root / "provider-work" / child.ticket.execution_id.hex
            source = workspace / "audio.media"
            if mode != "success":
                expected = (
                    "provider_download_too_large"
                    if mode == "overflow"
                    else "provider_download_failed"
                )
                assert tag == b"E" and decode_document(data)["code"] == expected
                assert source.stat().st_size <= maximum
                assert not (root / "staging" / f"provider-{child.ticket.execution_id.hex}").exists()
            else:
                assert tag == b"R", decode_document(data)
                assert decode_document(data)["byte_size"] == source.stat().st_size
                assert wait_tree_exit(child, identity).exit_code == 0
                metadata = ValidatedMediaInspector(
                    FfmpegDecodeValidator(ffmpeg),
                    FfprobeInspector(ffprobe),
                ).inspect(source)
                assert metadata.codec == codec
                assert 5500 <= metadata.duration_ms <= 6500
            assert [path.name for path in workspace.iterdir()] == ["audio.media"]
            if kind in {"aac", "opus"}:
                assert requests == {f"/{name}": 1}  # No unsafe retry on a non-seekable stdout.
        finally:
            child.request_stop()
            wait_tree_exit(child, identity)
            child.close_pipes_after_worker_exit()
            child.close_tree_after_acknowledgement()

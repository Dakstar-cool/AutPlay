from __future__ import annotations

import hashlib
import json
import subprocess
from dataclasses import replace
from pathlib import Path
from types import SimpleNamespace

import pytest

from local_music_acquisition.models import PlaylistItem, ProviderMiss
from local_music_acquisition.providers import jamendo
from local_music_acquisition.providers.jamendo_provider import JamendoProvider


def _candidate(artist: str, title: str) -> jamendo.TrackCandidate:
    return jamendo.TrackCandidate(
        "1",
        title,
        artist,
        None,
        180,
        "https://creativecommons.org/licenses/by/4.0/",
        "https://www.jamendo.com/track/1",
        "https://prod-1.storage.jamendo.com/download/track/1/mp32/",
    )


def test_mislabeled_storage_audio_requires_full_decode_and_exact_track(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    track = _candidate("Artist", "Title")
    path = tmp_path / "test.mp3.part"
    path.write_bytes(b"ID3" + bytes(2045))
    receipt = jamendo.TransferReceipt("text/html", 2048)
    for bad in (None, replace(track, track_id="9")):
        with pytest.raises(jamendo.JamendoToolError, match="downloaded_content_invalid"):
            jamendo._validate_download(path, receipt, track=bad)
    commands = []

    def run(args, **kwargs):
        commands.append(args[0])
        assert args[args.index("-protocol_whitelist") + 1] == "file"
        if args[0] == "ffmpeg":
            raise subprocess.CalledProcessError(1, args)
        return SimpleNamespace(
            stdout=b'{"streams":[{"codec_type":"audio","codec_name":"mp3"}],"format":{"duration":180}}'
        )

    monkeypatch.setattr(subprocess, "run", run)
    with pytest.raises(jamendo.JamendoToolError, match="downloaded_content_invalid"):
        jamendo._validate_download(path, receipt, track=track)
    assert commands == ["ffprobe", "ffmpeg"]


def _provider() -> JamendoProvider:
    provider = object.__new__(JamendoProvider)
    provider._transport = object()
    provider._limit = 5
    provider._max_bytes = 1024 * 1024
    return provider


def test_jamendo_provider_downloads_ranked_exact_match(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    candidate = _candidate("Artist", "Title")
    audio_path = tmp_path / "Artist - Title.mp3"
    audio_path.write_bytes(b"ID3-jamendo-fixture")
    monkeypatch.setattr(jamendo, "search_tracks", lambda *args, **kwargs: (candidate,))
    captured: dict[str, object] = {}

    def download(ranked, *_args, **_kwargs):
        captured["ranked"] = ranked
        return SimpleNamespace(audio_path=audio_path)

    monkeypatch.setattr(jamendo, "download_track", download)

    artifact = _provider().acquire(PlaylistItem(1, "Artist", "Title"), tmp_path)

    assert isinstance(captured["ranked"], jamendo.RankedTrack)
    assert artifact.provider == "jamendo"
    assert artifact.artifact_ref == (
        "sha256:" + hashlib.sha256(audio_path.read_bytes()).hexdigest()[:12]
    )


def test_jamendo_provider_uses_only_exact_identity(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    monkeypatch.setattr(
        jamendo, "search_tracks", lambda *args, **kwargs: (_candidate("Other", "Title"),)
    )

    with pytest.raises(ProviderMiss, match=r"jamendo\.exact_match_not_found"):
        _provider().acquire(PlaylistItem(1, "Artist", "Title"), tmp_path)


def test_catalogue_recording_selects_the_matching_duration_before_download(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    candidate = _candidate("Artist", "Title")
    other_version = replace(candidate, duration_seconds=200)
    audio_path = tmp_path / "song.mp3"
    audio_path.write_bytes(b"ID3-fixture")
    monkeypatch.setattr(
        jamendo, "search_tracks", lambda *_args, **_kwargs: (other_version, candidate)
    )

    def download(ranked, *_args, **_kwargs):
        assert ranked.candidate == candidate
        return SimpleNamespace(audio_path=audio_path, track=candidate)

    monkeypatch.setattr(jamendo, "download_track", download)
    item = PlaylistItem(1, "Artist", "Title", expected_duration_seconds=180)
    assert _provider().acquire(item, tmp_path).expected_duration_seconds == 180


def test_ambiguous_namesakes_cannot_authorize_the_first_result(monkeypatch, tmp_path):
    song = _candidate("Artist", "Title")
    one = replace(song, source_metadata={"external_ids": {"native_artist_id": "11"}})
    other = replace(
        song, track_id="2", source_metadata={"external_ids": {"native_artist_id": "22"}}
    )
    monkeypatch.setattr(jamendo, "search_tracks", lambda *_a, **_kw: (one, other))
    monkeypatch.setattr(jamendo, "download_track", lambda *_a, **_kw: pytest.fail("audio"))
    item = PlaylistItem(1, "Artist", "Title", expected_duration_seconds=180, catalogue_id="mbid")
    with pytest.raises(ProviderMiss, match="ambiguous_artist"):
        _provider().acquire(item, tmp_path)


@pytest.mark.parametrize("change", ["other", "missing", "duration", "title", "name"])
def test_refreshed_permission_cannot_switch_recording(monkeypatch, tmp_path, change):
    initial = replace(
        _candidate("Artist", "Title"), source_metadata={"external_ids": {"native_artist_id": "11"}}
    )
    refreshed = {
        "other": replace(initial, source_metadata={"external_ids": {"native_artist_id": "22"}}),
        "missing": replace(initial, source_metadata=None),
        "duration": replace(initial, duration_seconds=200),
        "title": replace(initial, title="Another song"),
        "name": replace(initial, artist="Someone else"),
    }[change]
    monkeypatch.setattr(jamendo, "refresh_track_permission", lambda *_a, **_kw: refreshed)
    with pytest.raises(jamendo.JamendoToolError, match="download_identity_changed"):
        jamendo.download_track(jamendo.RankedTrack(initial, 1.0), tmp_path, transport=object())
    assert not list(tmp_path.iterdir())


def test_search_skips_malformed_candidate_without_losing_valid_result() -> None:
    valid = {
        "id": "1",
        "name": "Title",
        "artist_name": "Artist",
        "album_name": "",
        "duration": 180,
        "license_ccurl": "https://creativecommons.org/licenses/by/4.0/",
        "shareurl": "https://www.jamendo.com/track/1",
        "audiodownload": "https://prod-1.storage.jamendo.com/download/track/1/mp32/",
        "audiodownload_allowed": True,
    }
    malformed = dict(valid, id="2", license_ccurl="")
    payload = json.dumps(
        {"headers": {"status": "success", "code": 0}, "results": [malformed, valid]}
    ).encode()

    assert jamendo.parse_search_response(payload, limit=2) == (_candidate("Artist", "Title"),)


def test_permission_refresh_keeps_strict_candidate_validation() -> None:
    payload = json.dumps(
        {
            "headers": {"status": "success", "code": 0},
            "results": [{"id": "1", "audiodownload_allowed": True}],
        }
    ).encode()

    with pytest.raises(jamendo.JamendoToolError, match="search_response_invalid"):
        jamendo.parse_search_response(payload, limit=1, strict_candidates=True)


def test_native_metadata_comes_from_refreshed_download_not_playlist(monkeypatch, tmp_path):
    from local_music_acquisition.source_metadata import native_metadata

    candidate = _candidate("Artist", "Title")
    evidence = native_metadata(
        "jamendo",
        "1",
        {"title": "Title", "album": "Source Album", "release_date": "2020"},
        native_album_id="22",
    )
    refreshed = replace(candidate, album="Source Album", source_metadata=evidence)
    audio_path = tmp_path / "song.mp3"
    audio_path.write_bytes(b"ID3-fixture")
    monkeypatch.setattr(jamendo, "search_tracks", lambda *args, **kwargs: (candidate,))
    monkeypatch.setattr(
        jamendo,
        "download_track",
        lambda *args, **kwargs: SimpleNamespace(audio_path=audio_path, track=refreshed),
    )
    artifact = _provider().acquire(PlaylistItem(1, "Artist", "Title", "TXT Album"), tmp_path)
    assert artifact.source_metadata == evidence
    assert artifact.expected_duration_seconds == 180


def test_jamendo_transport_retries_once_with_bounded_wall_clock(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> None:
    transport = object.__new__(jamendo.CurlTransport)
    transport._client_id = "client-id"
    transport._curl = "curl"
    transport._timeout_seconds = 10
    transport._last_request_started_at = None
    captured: dict[str, object] = {}

    def run(arguments, **options):
        captured["arguments"] = arguments
        captured["timeout"] = options["timeout"]
        Path(arguments[arguments.index("--output") + 1]).write_bytes(b"{}")
        return subprocess.CompletedProcess(arguments, 0, "application/json\n200", "")

    monkeypatch.setattr(subprocess, "run", run)
    destination = tmp_path / "response.json"

    transport._request_to_file(
        "https://api.jamendo.com/v3.0/tracks/",
        destination,
        parameters=(("format", "json"),),
        accept="application/json",
        max_bytes=1024,
        failure_code="search_request_failed",
    )

    arguments = captured["arguments"]
    assert "--http1.1" in arguments
    assert arguments[arguments.index("--retry") + 1] == "1"
    assert captured["timeout"] == 24


def test_search_deadline_bounds_compressed_request(monkeypatch, tmp_path):
    key = tmp_path / "key"
    key.write_text("test-client")
    monkeypatch.setattr(jamendo.shutil, "which", lambda _: "curl")
    monkeypatch.setattr(jamendo.time, "monotonic", lambda: 10.0)
    calls = []

    def run(args, **kw):
        calls.append((args, kw))
        Path(args[args.index("--output") + 1]).write_bytes(b"{}")
        return subprocess.CompletedProcess(args, 0, "application/json\n200", "")

    monkeypatch.setattr(subprocess, "run", run)
    transport = jamendo.CurlTransport(key, search_deadline=12.0)
    transport.fetch_search_response("ambient", limit=10)
    [(args, options)] = calls
    assert "--compressed" in args and args[args.index("--retry") + 1] == "0"
    assert 0 < float(args[args.index("--max-time") + 1]) < options["timeout"] < 2
    assert "test-client" not in args and options["input"] == "test-client"
    with pytest.raises(jamendo.JamendoToolError, match="search_request_failed"):
        jamendo.CurlTransport(key, search_deadline=9.0).fetch_search_response("test", limit=10)
    assert len(calls) == 1


def test_pagination_uses_raw_offsets_and_rejects_bad_later_page(monkeypatch):
    calls = []
    transport = object.__new__(jamendo.CurlTransport)

    def fetch(query, limit, offset):
        calls.append((limit, offset))
        return json.dumps(
            {
                "headers": {"status": "success", "code": 0},
                "results": [{"id": str(i)} for i in range(offset, offset + limit)],
            }
        ).encode()

    monkeypatch.setattr(transport, "_search_page", fetch)
    raw = transport.fetch_search_response("query", limit=25)
    assert calls == [(10, 0), (10, 10), (5, 20)]
    assert [r["id"] for r in json.loads(raw)["results"]] == [str(i) for i in range(25)]
    monkeypatch.setattr(transport, "_search_page", lambda q, n, i: b"{}" if i else fetch(q, n, i))
    with pytest.raises(jamendo.JamendoToolError, match="search_response_invalid"):
        transport.fetch_search_response("query", limit=11)

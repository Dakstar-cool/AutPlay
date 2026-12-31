"""Metadata adapter tests use synthetic public responses and never open sockets."""

import json
import os
import subprocess
import sys
from pathlib import Path
from typing import Any
from unittest.mock import Mock
from urllib.parse import parse_qs, urlsplit

import pytest
from autplay.adapters import preservation_search as adapter
from autplay.adapters.preservation_search import SearchError, public_link, search

TRACK = dict(artist="Example Artist", title="Demo", isrc="XXABC0000001", source="private-path")
MBID = "00000000-0000-0000-0000-000000000001"


@pytest.fixture
def connection(monkeypatch: pytest.MonkeyPatch) -> Mock:
    for source in adapter.PROVIDERS:
        monkeypatch.delenv(f"AUTPLAY_PRESERVATION_{source.upper()}_EXPORT", raising=False)
        monkeypatch.delenv(f"AUTPLAY_PRESERVATION_{source.upper()}_LOADER", raising=False)
        monkeypatch.delenv(f"AUTPLAY_PRESERVATION_{source.upper()}_LOADER_PYTHON", raising=False)
    for key in ("YOUTUBE_API_KEY", "SOUNDCLOUD_TOKEN", "JAMENDO_CLIENT_ID"):
        monkeypatch.setenv("AUTPLAY_PRESERVATION_" + key, "private-credential")
    client = Mock()
    monkeypatch.setattr(adapter, "HTTPSConnection", client)
    monkeypatch.setattr(adapter, "wait_musicbrainz_slot", lambda: None)
    monkeypatch.setattr(adapter, "_BLOCKED", {})
    monkeypatch.setattr(adapter, "_NEXT", {})
    response = client.return_value.getresponse.return_value
    response.status = 200
    response.getheader.side_effect = {"Content-Type": "application/json", "Retry-After": "120"}.get
    return client


def _reply(connection: Mock, data: dict[str, Any]) -> None:
    connection.return_value.getresponse.return_value.read1.side_effect = [
        json.dumps(data).encode(),
        b"",
    ]


def test_youtube_publication_is_not_upload_or_proof_of_artist(connection: Mock) -> None:
    _reply(
        connection,
        dict(
            items=[
                dict(
                    id=dict(videoId="a1234567890"),
                    snippet=dict(
                        title="Demo &amp; Live",
                        channelTitle="Official",
                        publishedAt="2024-01-03T03:00:00+03:00",
                    ),
                )
            ]
        ),
    )
    [hit] = search("youtube", TRACK)
    assert hit == dict(
        source="youtube",
        object_id="a1234567890",
        title="Demo & Live",
        channel="Official",
        published_at="2024-01-03T00:00:00+00:00",
    )
    request = connection.return_value.request.call_args
    assert request.args[0] == "GET"
    assert parse_qs(urlsplit(request.args[1]).query)["q"] == ["Example Artist Demo"]
    assert all(
        value not in request.args[1]
        for value in ("private-credential", "private-path", TRACK["isrc"])
    )
    assert request.kwargs["headers"]["X-Goog-Api-Key"] == "private-credential"
    assert public_link("youtube", hit["object_id"]) == "https://youtu.be/a1234567890"


def test_soundcloud_omits_private_tracks_and_playback_links(connection: Mock) -> None:
    track = dict(
        id=987654321,
        title="Demo",
        permalink_url="https://soundcloud.com/test/demo",
        sharing="public",
        created_at="2023-01-01T12:00:00Z",
        display_date="2023-01-02",
        duration=12345,
        stream_url="https://host.invalid/file",
        publisher_metadata={"artist": "Demo Artist"},
    )
    _reply(
        connection,
        dict(
            collection=[
                track,
                dict(track, sharing="private"),
                dict(track, secret_token="private", id=2),
                dict(track, permalink_url="https://soundcloud.com/foo/demo?token=private"),
            ]
        ),
    )
    [hit] = search("soundcloud", TRACK)
    assert hit == dict(
        source="soundcloud",
        object_id="test/demo",
        publication_id="987654321",
        title="Demo",
        artist="Demo Artist",
        created_at="2023-01-01T12:00:00+00:00",
        displayed_at="2023-01-02",
        duration_ms=12345,
    )
    assert public_link("soundcloud", hit["object_id"]) == track["permalink_url"]
    assert public_link("soundcloud", "../path") is None
    assert public_link("youtube", "a1234567890?key=private") is None


@pytest.mark.parametrize(
    ("provider", "response"),
    [
        (
            "apple",
            dict(
                results=[
                    dict(
                        trackId=12,
                        artistName="A",
                        trackName="T",
                        trackTimeMillis=23000,
                        releaseDate="2021-01-01T00:00:00Z",
                        kind="song",
                    )
                ]
            ),
        ),
        (
            "musicbrainz",
            {
                "recordings": [
                    {
                        "artist-credit": [{"name": "A"}],
                        "title": "T",
                        "id": MBID,
                        "length": 23000,
                        "first-release-date": "2021-01-01",
                    }
                ]
            },
        ),
        (
            "jamendo",
            dict(
                headers=dict(status="success"),
                results=[
                    dict(id="33", name="T", artist_name="A", duration=23, releasedate="2021-01-01")
                ],
            ),
        ),
    ],
)
def test_catalogue_dates_are_release_dates_only(
    provider: str, response: dict[str, Any], connection: Mock
) -> None:
    _reply(connection, response)
    [hit] = search(provider, TRACK)
    assert hit["duration_ms"] == 23000 and hit["release_date"] == "2021-01-01"
    assert hit["artist"] == "A" and hit["title"] == "T"
    assert "uploaded_at" not in hit and "published_at" not in hit
    assert public_link(provider, hit["object_id"])


def test_export_scans_beyond_first_page_without_network(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    path = tmp_path / "local.json"
    monkeypatch.setenv("AUTPLAY_PRESERVATION_YANDEX_EXPORT", str(path))
    rows = [
        dict(
            TRACK,
            object_id=str(i + 1),
            upload_date=f"202302{20 - i:02d}",
            published_at="2023-03-03",
            acoustic_algorithm="spectrum-v1",
            acoustic_hash="a" * 64,
        )
        for i in range(12)
    ]
    rows[0]["acoustic_algorithm"] = "unknown"
    path.write_text(json.dumps([*rows, rows[-1], dict(rows[0], object_id="99", kind="playlist")]))
    hits = search("yandex", TRACK)
    assert len(hits) == 12 and hits[0]["uploaded_at"] == "2023-02-09"
    assert hits[0]["published_at"] == "2023-03-03" and hits[0]["acoustic_hash"] == "a" * 64
    assert "acoustic_hash" not in hits[-1] and "acoustic_algorithm" not in hits[-1]
    assert "private-path" not in str(hits)
    path.write_text(json.dumps([*rows, dict(rows[-1], version="Cover")]))
    with pytest.raises(SearchError, match="invalid_export"):
        search("yandex", TRACK)
    connection.assert_not_called()


def test_rate_limited_search_cannot_retry_early_or_follow_redirects(connection: Mock) -> None:
    response = connection.return_value.getresponse.return_value
    response.status = 429
    for _ in range(2):
        with pytest.raises(SearchError, match="rate_limited") as error:
            search("youtube", TRACK)
        assert error.value.retry_after and error.value.retry_after <= 120
    connection.assert_called_once()
    response.status = 302
    with pytest.raises(SearchError, match="unavailable"):
        search("apple", TRACK)
    assert connection.call_count == 2
    response.read1.assert_not_called()


@pytest.mark.parametrize(("retry", "pause"), [(1, 300), (600, 600)])
def test_unavailable_provider_pauses_other_tracks_until_recovery(
    connection: Mock, monkeypatch: pytest.MonkeyPatch, retry: int, pause: int
) -> None:
    response = connection.return_value.getresponse.return_value
    response.status = 503
    response.getheader.side_effect = {
        "Retry-After": str(retry),
        "Content-Type": "application/json",
    }.get
    now = 100
    monkeypatch.setattr(adapter, "time", Mock(monotonic=lambda: now))
    with pytest.raises(SearchError, match="unavailable") as error:
        search("musicbrainz", TRACK)
    assert error.value.retry_after == pause
    now += pause - 1
    with pytest.raises(SearchError, match="unavailable"):
        search("musicbrainz", dict(TRACK, title="Next"))
    connection.assert_called_once()
    response.status = 200
    _reply(connection, {"results": []})
    assert search("apple", TRACK) == []
    now += 1
    _reply(connection, {"recordings": []})
    assert search("musicbrainz", TRACK) == []
    assert connection.call_count == 3


def test_missing_credentials_and_unsafe_queries_fail_before_io(
    connection: Mock, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv("AUTPLAY_PRESERVATION_YOUTUBE_API_KEY")
    for provider in ("youtube", "yandex"):
        with pytest.raises(SearchError, match="not_configured"):
            search(provider, TRACK)
    with pytest.raises(SearchError, match="invalid_query"):
        search("apple", dict(TRACK, title="C:\\Users\\file"))
    connection.assert_not_called()


def test_search_refuses_non_json_and_redacts_transport_failures(connection: Mock) -> None:
    response = connection.return_value.getresponse.return_value
    response.getheader.side_effect = {"Content-Type": "audio/mpeg"}.get
    with pytest.raises(SearchError, match="invalid_response"):
        search("apple", TRACK)
    response.read1.assert_not_called()
    connection.return_value.request.side_effect = TimeoutError("private-credential")
    with pytest.raises(SearchError) as failure:
        search("jamendo", TRACK)
    assert str(failure.value) == "unavailable"
    assert connection.return_value.close.call_count == 2


def test_export_cannot_substitute_publication_for_an_unknown_upload(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    path = tmp_path / "export.json"
    monkeypatch.setenv("AUTPLAY_PRESERVATION_YOUTUBE_EXPORT", str(path))
    path.write_text(
        json.dumps(
            [
                dict(
                    TRACK,
                    object_id="a1234567890",
                    uploaded_at="2024-01-03T18:20:00",
                    published_at="2024-01-04",
                    release_date="2024",
                )
            ]
        )
    )
    [hit] = search("youtube", TRACK)
    assert hit["published_at"] == "2024-01-04"
    assert "uploaded_at" not in hit and "release_date" not in hit
    path.write_text("invalid")
    with pytest.raises(SearchError, match="invalid_export"):
        search("youtube", TRACK)
    connection.assert_not_called()


_QUERY = {"artist": "Example Artist", "title": "Demo"}
_VIDEO = dict(object_id="a1234567890", channel="Example Channel", title="Video")
_BASIS = "playerMicroformatRenderer.uploadDate"


def _loader(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, provider: str, *queries: dict[str, Any]
) -> Path:
    path = tmp_path / "loader.json"
    monkeypatch.setenv(f"AUTPLAY_PRESERVATION_{provider.upper()}_LOADER", str(path))
    path.write_text(
        json.dumps(dict(schema="watcher-loader-v1", provider=provider, queries=queries))
    )
    return path


def test_loader_selects_the_query_and_keeps_upload_precision(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    rows = [
        dict(_VIDEO, uploaded_at="2024-01-03", upload_basis=_BASIS, published_at="2024-01-06"),
        dict(
            _VIDEO,
            object_id="a1234567891",
            uploaded_at="2024-01-03T01:00:00+02:00",
            upload_basis=_BASIS,
        ),
    ]
    _loader(
        tmp_path,
        monkeypatch,
        "youtube",
        dict(_QUERY, title="Other", error="unavailable"),
        dict(_QUERY, artist="Other", results=[]),
        dict(_QUERY, artist=" Example ARTIST ", results=[*rows, rows[0]]),
    )
    first, second = search("youtube", TRACK)
    assert first == dict(rows[0], source="youtube")
    assert second == dict(rows[1], source="youtube", uploaded_at="2024-01-02T23:00:00+00:00")
    assert search("youtube", dict(TRACK, artist="Other")) == []
    for title in ("Other", "Missing"):
        with pytest.raises(SearchError, match=r"^unavailable$"):
            search("youtube", dict(TRACK, title=title))
    connection.assert_not_called()


@pytest.mark.parametrize(
    ("provider", "object_id", "basis", "stamp"),
    [
        ("soundcloud", "sample/demo", _BASIS, "2023-01-01"),
        ("jamendo", "123", _BASIS, "2023-01-01"),
        ("youtube", "b1234567890", None, "2023-01-01"),
        ("youtube", "b1234567890", "playerMicroformatRenderer.publishDate", "2023-01-01"),
        ("youtube", "b1234567890", _BASIS, "2023-01-01T10:00:00"),
    ],
)
def test_loader_discards_unverified_uploads_only(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    connection: Mock,
    provider: str,
    object_id: str,
    basis: str | None,
    stamp: str,
) -> None:
    row = dict(
        _QUERY,
        object_id=object_id,
        created_at="2023-01-02",
        published_at="2023-01-03",
        release_date="2023-01-04",
        version="Live",
        isrc=TRACK["isrc"],
        duration_ms=12000,
    )
    page = dict(_QUERY, results=[dict(row, upload_basis=basis, uploaded_at=stamp)])
    _loader(tmp_path, monkeypatch, provider, page)
    assert search(provider, TRACK) == [dict(row, source=provider)]
    connection.assert_not_called()


def test_loader_keeps_soundcloud_id_and_public_path_separate(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    row = dict(_QUERY, object_id="sample/demo")
    for identifier in ("987654321", 987654321):
        page = dict(_QUERY, results=[dict(row, publication_id=identifier)])
        _loader(tmp_path, monkeypatch, "soundcloud", page)
        [hit] = search("soundcloud", TRACK)
        assert hit == dict(row, source="soundcloud", publication_id="987654321")
        assert public_link("soundcloud", hit["object_id"]) == "https://soundcloud.com/sample/demo"
    for invalid in ("987/654", "012", "0", -1, True, None, 10**19):
        page = dict(_QUERY, results=[dict(row, publication_id=invalid)])
        _loader(tmp_path, monkeypatch, "soundcloud", page)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search("soundcloud", TRACK)
    for service, identifier in (("youtube", "b1234567890"), ("jamendo", "123")):
        page = dict(_QUERY, results=[dict(_QUERY, object_id=identifier, publication_id="123")])
        _loader(tmp_path, monkeypatch, service, page)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search(service, TRACK)
    connection.assert_not_called()


def test_loader_keeps_soundcloud_display_date_separate_from_publication_and_upload(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    row = dict(_QUERY, object_id="sample/demo", created_at="2024-01-01")
    rows = [
        dict(row, displayed_at="2024-01-04T01:00:00+02:00"),
        dict(row, object_id="sample/other", displayed_at="2024-02-31", published_at="2024-02-01"),
    ]
    _loader(tmp_path, monkeypatch, "soundcloud", dict(_QUERY, results=rows))
    assert search("soundcloud", TRACK) == [
        dict(row, source="soundcloud", displayed_at="2024-01-03T23:00:00+00:00"),
        dict(row, source="soundcloud", object_id="sample/other", published_at="2024-02-01"),
    ]
    for provider, identifier in (("youtube", "b1234567890"), ("jamendo", "123")):
        page = dict(_QUERY, results=[dict(rows[0], object_id=identifier)])
        _loader(tmp_path, monkeypatch, provider, page)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search(provider, TRACK)
    connection.assert_not_called()


@pytest.mark.parametrize(
    "extra",
    [
        dict(stream_url="https://example.invalid/audio"),
        dict(official=True),
        dict(acoustic_hash="a" * 64, acoustic_algorithm="spectrum-v1"),
        dict(api_key="private-credential"),
        dict(version={"url": "https://example.invalid/audio"}),
        dict(channel="https://example.invalid/token"),
        dict(channel="client_id=private-credential"),
        dict(object_id="../foo"),
    ],
)
def test_loader_refuses_extra_or_unsafe_metadata(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock, extra: dict[str, Any]
) -> None:
    _loader(tmp_path, monkeypatch, "youtube", dict(_QUERY, results=[dict(_VIDEO, **extra)]))
    with pytest.raises(SearchError, match=r"^invalid_loader$"):
        search("youtube", TRACK)
    connection.assert_not_called()


def test_loader_rejects_bad_pages_and_duplicates_without_network_fallback(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    good = dict(_QUERY, results=[_VIDEO] * 20)
    _loader(tmp_path, monkeypatch, "youtube", good)
    assert len(search("youtube", TRACK)) == 1
    for queries in (
        [dict(_QUERY, error="private-credential")],
        [dict(_QUERY, results=[], error="unavailable")],
        [dict(_QUERY, results=None)],
        [dict(_QUERY, results=[_VIDEO] * 21)],
        [dict(_QUERY, results=[_VIDEO, dict(_VIDEO, title="Conflicting")])],
        [good, dict(_QUERY, title="demo", error="unavailable")],
    ):
        _loader(tmp_path, monkeypatch, "youtube", *queries)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search("youtube", TRACK)
    connection.assert_not_called()


def test_loader_file_validation_and_export_conflicts_fail_closed(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock
) -> None:
    key = "AUTPLAY_PRESERVATION_YOUTUBE_LOADER"
    for name in ("", "relative.json", str(tmp_path / "missing")):
        monkeypatch.setenv(key, name)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search("youtube", TRACK)
    path = _loader(tmp_path, monkeypatch, "youtube", dict(_QUERY, results=[]))
    for source in ("soundcloud", "apple"):
        monkeypatch.setenv(f"AUTPLAY_PRESERVATION_{source.upper()}_LOADER", str(path))
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search(source, TRACK)
    monkeypatch.setenv("AUTPLAY_PRESERVATION_YOUTUBE_EXPORT", str(path))
    with pytest.raises(SearchError, match=r"^invalid_loader$"):
        search("youtube", TRACK)
    monkeypatch.delenv("AUTPLAY_PRESERVATION_YOUTUBE_EXPORT")
    raw = path.read_text()
    for bad in (
        raw.replace("watcher-loader-v1", "unknown"),
        raw.replace('"results":', '"results": null, "results":'),
        raw + " " * (8 * adapter._MAX),
        "{}",
        "not json",
    ):
        path.write_text(bad)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search("youtube", TRACK)
    connection.assert_not_called()


@pytest.fixture
def loader_run(monkeypatch: pytest.MonkeyPatch) -> Mock:
    for key in (
        "ACQUISITION_JAMENDO_ID",
        "ACQUISITION_SOUNDCLOUD_CLIENT_ID",
        "ACQUISITION_PROXY_PROVIDERS",
        "ACQUISITION_XRAY_PROXY_URL",
    ):
        monkeypatch.delenv(key, raising=False)
    runner = Mock()
    monkeypatch.setattr(subprocess, "run", runner)
    return runner


@pytest.mark.parametrize(
    ("provider", "identifier", "credential", "proxy"),
    [
        ("youtube", "a1234567890", None, "yt_dlp"),
        ("soundcloud", "sample/demo", "ACQUISITION_SOUNDCLOUD_CLIENT_ID", "soundcloud"),
        ("jamendo", "123", "ACQUISITION_JAMENDO_ID", None),
    ],
)
def test_installed_loader_gets_only_the_fixed_command_query_and_its_own_environment(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
    connection: Mock,
    loader_run: Mock,
    provider: str,
    identifier: str,
    credential: str | None,
    proxy: str | None,
) -> None:
    query = dict(_QUERY, title="Песня & --example")
    track = dict(TRACK, **query, command="forbidden")
    row = dict(query, object_id=identifier)
    response = dict(
        schema="watcher-loader-v1", provider=provider, queries=[dict(query, results=[row])]
    )
    loader_run.return_value = Mock(returncode=0, stdout=json.dumps(response).encode())
    prefix = f"AUTPLAY_PRESERVATION_{provider.upper()}"
    monkeypatch.setenv(prefix + "_LOADER_PYTHON", sys.executable)
    monkeypatch.setenv("DATABASE_URL", "private-credential")
    monkeypatch.setenv("ACQUISITION_YANDEX_TOKEN", "private-credential")
    monkeypatch.setenv("ACQUISITION_PROXY_PROVIDERS", "yt_dlp,bandcamp,soundcloud,jamendo")
    proxy_url = "socks5h://127.0.0.1:10808"
    monkeypatch.setenv("ACQUISITION_XRAY_PROXY_URL", proxy_url)
    for key in ("ACQUISITION_JAMENDO_ID", "ACQUISITION_SOUNDCLOUD_CLIENT_ID"):
        (tmp_path / key).write_text("private-credential")
        monkeypatch.setenv(key, str(tmp_path / key))
    env: dict[str, str] = {}
    if os.name == "nt" and "SYSTEMROOT" in os.environ:
        env["SYSTEMROOT"] = os.environ["SYSTEMROOT"]
        if provider == "jamendo":
            env["PATH"] = str(Path(env["SYSTEMROOT"]) / "System32")
    if credential:
        env[credential] = str(tmp_path / credential)
    if proxy:
        env["ACQUISITION_PROXY_PROVIDERS"] = proxy
        env["ACQUISITION_XRAY_PROXY_URL"] = proxy_url
    assert search(provider, track) == [dict(row, source=provider)]
    loader_run.assert_called_once_with(
        [sys.executable, "-I", "-B", "-m", "local_music_acquisition.preservation", provider],
        input=json.dumps([query], ensure_ascii=False).encode("utf-8"),
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        shell=False,
        close_fds=True,
        env=env,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        timeout=90,
        check=False,
    )
    connection.assert_not_called()


def test_installed_loader_never_runs_ambiguous_or_untrusted_commands(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, connection: Mock, loader_run: Mock
) -> None:
    prefix = "AUTPLAY_PRESERVATION_YOUTUBE"
    fake = tmp_path / Path(sys.executable).name
    fake.write_text("#!/bin/sh")
    fake.chmod(0o700)
    for path in ("", "python", sys.executable + " --bad", str(tmp_path), str(fake), __file__):
        monkeypatch.setenv(prefix + "_LOADER_PYTHON", path)
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search("youtube", TRACK)
    monkeypatch.setenv(prefix + "_LOADER_PYTHON", sys.executable)
    for label in ("client_id=private-credential", "www.example.invalid", "one@example.invalid"):
        with pytest.raises(SearchError, match=r"^invalid_query$"):
            search("youtube", dict(TRACK, artist=label))
    for suffix in ("_EXPORT", "_LOADER"):
        monkeypatch.setenv(prefix + suffix, str(tmp_path / "page"))
        with pytest.raises(SearchError, match=r"^invalid_loader$"):
            search("youtube", TRACK)
        monkeypatch.delenv(prefix + suffix)
    monkeypatch.setenv("AUTPLAY_PRESERVATION_APPLE_LOADER_PYTHON", sys.executable)
    with pytest.raises(SearchError, match=r"^invalid_loader$"):
        search("apple", TRACK)
    monkeypatch.setenv("ACQUISITION_PROXY_PROVIDERS", "yt_dlp")
    monkeypatch.setenv("ACQUISITION_XRAY_PROXY_URL", "socks5h://user:pass@127.0.0.1:10808")
    with pytest.raises(SearchError, match=r"^invalid_loader$"):
        search("youtube", TRACK)
    monkeypatch.setenv("AUTPLAY_PRESERVATION_JAMENDO_LOADER_PYTHON", sys.executable)
    monkeypatch.setenv("ACQUISITION_JAMENDO_ID", "private-credential")
    with pytest.raises(SearchError, match=r"^invalid_loader$"):
        search("jamendo", TRACK)
    loader_run.assert_not_called()
    connection.assert_not_called()


def test_installed_loader_redacts_failures_and_validates_stdout_before_returning(
    monkeypatch: pytest.MonkeyPatch, connection: Mock, loader_run: Mock
) -> None:
    monkeypatch.setenv("AUTPLAY_PRESERVATION_YOUTUBE_LOADER_PYTHON", sys.executable)
    doc = dict(schema="watcher-loader-v1", provider="youtube", queries=[])
    unsafe = dict(doc, queries=[dict(_QUERY, results=[dict(_VIDEO, command="bad")])])
    loader_run.side_effect = [
        OSError("private-credential"),
        subprocess.TimeoutExpired("private-credential", 90),
        Mock(returncode=1, stdout=b"private-credential"),
        Mock(returncode=0, stdout=json.dumps(doc).encode()),
        Mock(returncode=0, stdout=b"private-credential"),
        Mock(returncode=0, stdout=json.dumps(unsafe).encode()),
        Mock(returncode=0, stdout=b" " * (8 * adapter._MAX + 1)),
    ]
    for code in ["unavailable"] * 4 + ["invalid_loader"] * 3:
        with pytest.raises(SearchError) as error:
            search("youtube", TRACK)
        assert str(error.value) == code
    assert loader_run.call_count == 7
    connection.assert_not_called()

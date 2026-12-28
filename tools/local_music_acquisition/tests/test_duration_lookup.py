from __future__ import annotations

import json
import threading

import pytest

from local_music_acquisition import duration_lookup as lookup
from local_music_acquisition import queue, queue_cli
from local_music_acquisition.models import PlaylistItem
from local_music_acquisition.orchestrator import PlaylistDownloadError

ITEM = PlaylistItem(1, "Artist", "Song")


def row(i=1, ms=180100, **kw):
    return (
        dict(
            kind="song",
            artistName="Artist",
            trackName="Song",
            collectionName="Album",
            releaseDate="2001-02-01T00:00:00Z",
            collectionId=7,
            trackId=i,
            trackTimeMillis=ms,
            trackExplicitness="notExplicit",
        )
        | kw
    )


@pytest.mark.parametrize(
    "bad",
    [
        {"artistName": "Other"},
        {"trackName": "Song (Remix)"},
        {"trackName": "Song (feat. Guest)"},
        {"collectionName": "Greatest Hits"},
        {"collectionName": "Album (Live)"},
        {"trackExplicitness": "cleaned"},
        {"trackTimeMillis": True},
        {"trackTimeMillis": 7201000},
        {"trackId": "5"},
        {"collectionId": -1},
        {"releaseDate": "bad"},
        {"kind": "music-video"},
    ],
)
def test_bad_references_do_not_set_duration(bad):
    assert lookup.choose(ITEM, [row(**bad)], "us") == {"status": "no_match"}


def test_official_long_track_can_supply_the_reference():
    result = lookup.choose(ITEM, [row(ms=3876270)], "us")
    assert result["duration_ms"] == 3876270
    job = {}
    lookup._apply(job, result)
    assert job["expected_duration_seconds"] == 3876.27
    compilation = row(ms=3876270, collectionName="Best of 2018")
    assert lookup.choose(ITEM, [compilation], "us") == {"status": "no_match"}


def test_agreement_album_and_release_order():
    options = [row(), row(2, 197000, collectionName="Other")]
    assert lookup.choose(ITEM, [*options, row()], "us")["status"] == "ambiguous"
    assert (
        lookup.choose(PlaylistItem(1, "Artist", "Song", "Other"), options, "us")["duration_ms"]
        == 197000
    )
    assert lookup.choose(ITEM, [*options, row(3, 180000)], "us")["duration_ms"] == 180100
    newer = row(3, 160000, releaseDate="2011-06-02T00:00:00Z")
    assert lookup.choose(ITEM, [newer, row()], "us")["duration_ms"] == 180100


class Response:
    def __init__(self, status, body):
        self.status_code = status
        self.body = body

    def __enter__(self):
        return self

    def __exit__(self, *args):
        pass

    def iter_content(self, size):
        yield self.body


@pytest.mark.parametrize(
    ("code", "body", "expected"),
    [
        (302, b"{}", "unavailable"),
        (429, b"{}", "limited"),
        (200, b"bad", "unavailable"),
        (200, b"{}", "unavailable"),
        (200, b'{"results":[]}', "no_match"),
        pytest.param(200, b" " * 1500001, "unavailable", id="oversized"),
    ],
)
def test_bounds_and_no_redirects(monkeypatch, code, body, expected):
    def get(self, url, **kwargs):
        assert url == "https://itunes.apple.com/search" and kwargs["allow_redirects"] is False
        assert kwargs["params"]["term"] == "Артист Song" and kwargs["params"]["country"] == "ru"
        return Response(code, body)

    monkeypatch.setattr(lookup.requests.Session, "get", get)
    assert (
        lookup.lookup(lookup.requests.Session(), PlaylistItem(1, "Артист", "Song"))["status"]
        == expected
    )


def test_new_queue_dedup_manual_precedence_and_offline_resume(tmp_path, monkeypatch):
    src = tmp_path / "playlist.txt"
    src.write_text("Artist - Song\nArtist - Song\nBand - Title\n")
    cat = tmp_path / "catalog.json"
    cat.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "duration_references": [
                    dict(artist="Band", title="Title", duration_seconds=204, evidence="reviewed")
                ],
            }
        )
    )
    calls = []

    def get(self, url, **kwargs):
        calls.append(kwargs["params"]["term"])
        return Response(200, json.dumps({"results": [row()]}).encode())

    monkeypatch.setattr(lookup.requests.Session, "get", get)
    root = tmp_path / "queue"
    out = tmp_path / "music"
    args = [
        "init",
        "--input",
        str(src),
        "--queue-dir",
        str(root),
        "--output-dir",
        str(out),
        "--normalization-catalog",
        str(cat),
        "--auto-durations",
    ]
    assert queue_cli.main(args) == 0
    before = (root / "queue.json").read_bytes()
    jobs = json.loads(before)["jobs"]
    assert sorted(j["expected_duration_seconds"] for j in jobs.values()) == [180.1, 204]
    assert calls == ["Artist Song"]
    assert queue_cli.main(args) == 0
    queue.enqueue(src, root, out, normalization_catalog=cat)
    assert before == (root / "queue.json").read_bytes() and calls == ["Artist Song"]
    queue.enqueue(src, tmp_path / "other", out)
    assert calls == ["Artist Song"]
    next((root / "duration-lookup").glob("*.json")).write_text('{"status":"matched"}')
    with pytest.raises(PlaylistDownloadError, match="duration_snapshot_invalid"):
        queue.enqueue(src, root, out, normalization_catalog=cat, auto_durations=True)


def test_stop_before_contact_and_backoff(tmp_path, monkeypatch):
    calls = []

    def limited(*args):
        calls.append(1)
        return {"status": "limited"}

    monkeypatch.setattr(lookup, "lookup", limited)
    src = tmp_path / "playlist.txt"
    src.write_text("Artist - Song\nArtist - Other\n")
    stop = threading.Event()
    stop.set()
    root = tmp_path / "q"
    with pytest.raises(PlaylistDownloadError, match="duration_lookup_interrupted"):
        queue.enqueue(src, root, tmp_path / "out", auto_durations=True, stop=stop)
    assert not calls and not (root / "queue.json").exists()
    queue.enqueue(src, root, tmp_path / "out", auto_durations=True)
    assert len(calls) == 1
    assert all(
        "expected_duration_seconds" not in j
        for j in json.loads((root / "queue.json").read_text())["jobs"].values()
    )

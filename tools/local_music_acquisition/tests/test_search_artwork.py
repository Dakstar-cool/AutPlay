"""Only image handles may cross the search inbox boundary."""

import json
import threading
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest

from local_music_acquisition import search_artwork, search_catalogues
from local_music_acquisition.queue_store import read_json, write_json
from local_music_acquisition.search_inbox import SearchInbox


def test_cover_lookup_is_grant_scoped_and_separate_from_search(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    inbox = SearchInbox(tmp_path, ["soundcloud", "hitmo"], {}, write_json)
    inbox.root.mkdir()
    path = inbox.root / f"{uuid4()}.cover"
    hit = {"artist": "One", "title": "Track", "duration_ms": 90000, "cover_ref": "b" * 64}
    lookup = Mock(return_value=[hit, {"title": "No artwork"}])
    monkeypatch.setattr("local_music_acquisition.search_inbox.lookup", lookup)
    doc = dict(
        version=1,
        artwork_only=True,
        sources=["soundcloud"],
        query="Track",
        expires=time.time() + 3.8,
    )
    for bad in (dict(sources=["hitmo"]), dict(expires=time.time() - 1), dict(query="")):
        write_json(path, doc | bad)
        inbox._cover(path)
        assert not path.exists()
    lookup.assert_not_called()
    write_json(path, doc)
    inbox._cover(path)
    assert read_json(path.with_suffix(".thumb"))["results"] == {"soundcloud": [hit]}
    assert (
        lookup.call_args.args[-1] is inbox.cover_client
        and inbox.cover_client is not inbox.soundcloud
    )
    assert not inbox.busy and not inbox.pages
    inbox.sources.remove("soundcloud")
    inbox._cover(path)
    assert lookup.call_count == 1


def test_version_cover_uses_only_allowed_lightaudio_metadata(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    inbox = SearchInbox(tmp_path, ["lightaudio", "soundcloud"], {}, write_json)
    inbox.root.mkdir()
    hit = {"artist": "One", "title": "Track (minus)", "duration_ms": 90000, "cover_ref": "b" * 64}
    lookup = Mock(return_value=[hit, {"title": "No artwork"}])
    monkeypatch.setattr("local_music_acquisition.search_inbox.lookup", lookup)
    path = inbox.root / f"{uuid4()}.cover"
    doc = dict(version=1, artwork_only=True, query="Track instrumental", expires=time.time() + 3.8)
    for sites in (["lightaudio", "soundcloud"], ["lightaudio", "lightaudio"], ["hitmo"], []):
        write_json(path, doc | {"sources": sites})
        inbox._cover(path)
        assert not path.exists()
    lookup.assert_not_called()
    write_json(path, doc | {"sources": ["lightaudio"]})
    with inbox.cover_lookup:
        inbox._cover(path)
    assert read_json(path.with_suffix(".thumb"))["results"] == {"lightaudio": [hit]}
    assert lookup.call_args.args[0] == "lightaudio" and lookup.call_args.args[-1] is None
    assert not inbox.busy and not inbox.pages
    inbox.sources.remove("lightaudio")
    inbox._cover(path)
    assert lookup.call_count == 1


@pytest.mark.parametrize("progressive", [True, False])
def test_fast_site_publishes_before_slow_reply(tmp_path: Path, progressive: bool) -> None:
    published = threading.Event()
    release = threading.Event()

    def publish(path: Path, doc: object) -> None:
        write_json(path, doc)
        published.set()

    box = SearchInbox(tmp_path, ["hitmo", "zvyki"], {}, publish)
    box.root.mkdir()
    path = box.root / f"{uuid4()}.query"
    write_json(
        path,
        {
            "version": 1,
            "query": "a",
            "sources": ["hitmo", "zvyki"],
            "expires": time.time() + 5,
            "progressive": progressive,
        },
    )

    def lookup(site: str, *args: object) -> list[dict[str, object]]:
        if site == "zvyki":
            assert release.wait(3)
        return [{"artist": site}]

    with ThreadPoolExecutor(3) as pool, pytest.MonkeyPatch.context() as mp:
        mp.setattr(box, "_lookup", lookup)
        job = pool.submit(box.poll, pool)
        try:
            assert published.wait(1 if progressive else 0.1) is progressive
            if progressive:
                part = json.loads(path.with_suffix(".reply").read_text())
                assert part["pending"] and set(part["results"]) == {"hitmo"}
        finally:
            release.set()
        job.result(timeout=3)
    final = json.loads(path.with_suffix(".reply").read_text())
    assert "pending" not in final and set(final["results"]) == {"hitmo", "zvyki"}


@pytest.mark.parametrize(
    ("site", "url"),
    [
        ("hitmo", "https://static.hitmos.fm/album/000/006/279/351964_large.jpg"),
        ("zvukofon", "https://muz.zvukofon.com/cover/82e/8d4/1863290.jpg"),
        (
            "morsmusic",
            "https://avatars.musmore.com/get-music-content/5718717/26292fb0.a.17577186-2/50x50",
        ),
        ("lightaudio", "https://cover.lightaudio.ru/" + ("f" * 128) + "?size=120x120&sign=private"),
        ("bandcamp", "https://f4.bcbits.com/img/0457213745_3.jpg"),
        ("soundcloud", "https://i1.sndcdn.com/artworks-000123-sample-large.jpg"),
        ("jamendo", "https://usercontent.jamendo.com/?type=album&id=123&width=100"),
    ],
)
def test_handles_never_return_locators(
    site: str, url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(search_catalogues, "_records", lambda *_: [("By", "Track", 107, url)])
    rows = search_catalogues.lookup(site, "Track", {}, time.monotonic() + 3)
    ref = rows[0]["cover_ref"]
    assert isinstance(ref, str) and len(ref) == 64
    assert "private" not in str(rows) and "://" not in str(rows)
    assert not search_artwork.register(site, url.replace("https://", "http://"))
    assert not search_artwork.register(site, url.replace("https://", "https://localhost@"))
    assert not search_artwork.register(site, url + "#x")
    assert not search_artwork.register("zvyki", url)


def test_hitmo_collection_is_not_an_album_and_bandcamp_requires_matching_track() -> None:
    assert not search_artwork.register(
        "hitmo", "https://static.hitmos.fm/collection/000/006/279/351964_large.jpg"
    )
    page = search_catalogues._TrackPage("42")
    url = "https://f4.bcbits.com/img/a0000001234_5.jpg"
    page.feed(f'<meta property="og:image" content="{url}">')
    page.feed(
        """<script data-embed='{"album_title":"Expected","art_id":1234}'
        data-tralbum='{"current":{"id":42},"art_id":1234,
        "trackinfo":[{"track_id":42,"duration":143}]}'></script>"""
    )
    assert page.seconds == 143
    assert page.artwork(None).url == url and page.artwork(None).album == "Expected"
    assert search_artwork.register("bandcamp", url)
    page.art_id = "1235"
    assert page.artwork(None).album is None and page.artwork(None).url is None


def test_inbox_reuses_success_but_not_failures(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    fn = Mock(side_effect=[[], [{"artist": "A"}], [{"artist": "B"}]])
    monkeypatch.setattr("local_music_acquisition.search_inbox.lookup", fn)
    inbox = SearchInbox(tmp_path, ["hitmo", "jamendo"], {}, write_json)
    deadline = time.monotonic() + 3
    assert inbox._lookup("hitmo", "A", deadline) == []
    inbox._lookup("hitmo", "A", deadline)[0]["artist"] = "change"
    assert inbox._lookup("hitmo", "A", deadline) == [{"artist": "A"}]
    assert inbox._lookup("jamendo", "A", deadline) == [{"artist": "B"}]
    assert fn.call_count == 3


def test_handles_require_grant_and_live_entry(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    req = Mock(return_value=b"data")
    monkeypatch.setattr("local_music_acquisition.search_inbox.fetch_cover", req)
    inbox = SearchInbox(tmp_path, ["hitmo"], {}, write_json)
    inbox.root.mkdir()
    path = inbox.root / f"{uuid4()}.cover"
    doc = {"version": 1, "ref": "5" * 64, "source": "hitmo", "expires": time.time() + 4}
    for change in (
        {"source": "bandcamp"},
        {"ref": "https://invalid"},
        {"expires": time.time() - 1},
    ):
        write_json(path, doc | change)
        inbox._cover(path)
        assert not path.exists()
        req.assert_not_called()
    write_json(path, doc)
    inbox._cover(path)
    req.assert_called_once_with("hitmo", "5" * 64, {})
    assert json.loads(path.with_suffix(".thumb").read_bytes())["data"] == "ZGF0YQ=="
    assert search_artwork.fetch_cover("hitmo", "0" * 64, {}) is None

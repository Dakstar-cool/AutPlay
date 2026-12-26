"""Only image handles may cross the search inbox boundary."""

import json
import time
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest

from local_music_acquisition import search_artwork, search_catalogues
from local_music_acquisition.queue_store import write_json
from local_music_acquisition.search_inbox import SearchInbox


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

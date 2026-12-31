"""Metadata-only search must never dispatch a single-video extractor or resolve a stream."""

import json
from unittest.mock import MagicMock

import pytest

from local_music_acquisition import preservation as cli
from local_music_acquisition import preservation_youtube as yt

_VIDEO = "tX0kY105L3M"
_PAIR = {"artist": "Artist", "title": "Title"}


def _html(**metadata: str) -> str:
    player = {
        "videoDetails": {
            "videoId": _VIDEO,
            "lengthSeconds": "181",
            "author": "Channel - Topic",
            "title": "Title",
        },
        "playabilityStatus": {"status": "OK"},
        "microformat": {"playerMicroformatRenderer": metadata},
        "streamingData": {"formats": [{"url": "https://invalid.test/audio"}]},
    }
    return "<script>var ytInitialPlayerResponse = " + json.dumps(player) + ";</script>"


def test_youtube_dates_are_bound_to_video_and_field() -> None:
    html = _html(publishDate="2020-05-01", uploadDate="2020-04-20T13:12:07-07:00")
    row = yt._metadata(html, _VIDEO)
    assert row == {
        "title": "Title",
        "channel": "Channel - Topic",
        "duration_ms": 181000,
        "object_id": _VIDEO,
        "published_at": "2020-05-01",
        "uploaded_at": "2020-04-20T13:12:07-07:00",
        "upload_basis": "playerMicroformatRenderer.uploadDate",
    }
    assert not yt._metadata(html, "00000000000")
    assert not yt._metadata(html.replace('"OK"', '"LOGIN_REQUIRED"'), _VIDEO)
    assert not yt._metadata(html.replace('"author"', '"isLiveContent":true,"author"'), _VIDEO)
    assert not yt._metadata('<meta itemprop="uploadDate" content="2012-01-01">', _VIDEO)
    info = yt._metadata(_html(publishDate="2020-05-01", upload_date="20120402"), _VIDEO)
    assert info["published_at"] == "2020-05-01"
    assert not {"uploaded_at", "upload_basis"} & info.keys()
    for bad in ("2 days ago", "2024-02-31", "2024-02-01T04:30:00", "https://invalid.test"):
        invalid = yt._metadata(_html(uploadDate=bad, publishDate="2023-02-03"), _VIDEO)
        assert not {"uploaded_at", "upload_basis"} & invalid.keys()
        assert invalid["published_at"] == "2023-02-03"


def test_youtube_checks_later_cards_and_limits_per_query(monkeypatch) -> None:
    loader = MagicMock()
    monkeypatch.setattr(yt, "YoutubeDL", loader)
    monkeypatch.setattr(yt.time, "sleep", lambda _: None)
    engine = loader.return_value.__enter__.return_value
    engine.params = {"http_headers": {"User-Agent": "test"}}
    entries = [{"id": f"{n:011d}", "title": "Title", "channel": "C"} for n in range(20)]
    engine.extract_info.side_effect = [{"entries": entries[10:]}, {"entries": entries[:10]}]
    card = MagicMock(return_value={})
    monkeypatch.setattr(yt, "_card", card)
    yt.search("Artist", "Title")
    assert [c.args[1] for c in card.call_args_list] == [e["id"] for e in entries[:10]]


def test_youtube_uses_only_flat_lists_and_deduplicated_html(monkeypatch) -> None:
    loader = MagicMock()
    session = MagicMock()
    monkeypatch.setattr(yt, "YoutubeDL", loader)
    monkeypatch.setattr(yt.requests, "Session", session)
    monkeypatch.setattr(yt.time, "sleep", lambda _: None)
    engine = loader.return_value.__enter__.return_value
    engine.params = {"http_headers": {"User-Agent": "test"}}
    engine.extract_info.return_value = {
        "entries": [
            {"title": "Title", "id": _VIDEO, "url": "https://invalid.test/stream"},
            {"title": "Title", "id": "bad/../../x"},
            {"title": "Other", "id": "abcdefghijk", "timestamp": 1, "channel": "C"},
        ]
    }
    request = session.return_value.__enter__.return_value.get
    reply = request.return_value.__enter__.return_value
    reply.status_code = 200
    reply.headers = {"Content-Type": "text/html; charset=utf-8"}
    reply.raw.read.return_value = _html(uploadDate="2018-01-01").encode()
    [page] = cli.collect("youtube", [_PAIR, _PAIR])["queries"]
    assert page["results"][0]["object_id"] == "abcdefghijk"
    assert "uploaded_at" not in page["results"][0]
    assert page["results"][1]["uploaded_at"] == "2018-01-01"
    assert page["results"][1]["channel"] == "Channel - Topic"
    assert loader.call_args.args[0]["skip_download"] is True
    assert loader.call_args.args[0]["extract_flat"] is True
    assert [c.args[0] for c in engine.extract_info.call_args_list] == [
        "ytsearch10:Artist - Title",
        "https://music.youtube.com/search?q=Artist+-+Title#songs",
    ]
    assert all(c.kwargs == {"download": False} for c in engine.extract_info.call_args_list)
    request.assert_called_once_with(
        "https://www.youtube.com/watch",
        params={"v": _VIDEO},
        stream=True,
        allow_redirects=False,
        timeout=(4, 7),
    )
    reply.raw.read.assert_called_once_with(yt._HTML_LIMIT, decode_content=True)
    reply.headers = {"Content-Type": "audio/mpeg"}
    reply.raw.read.reset_mock()
    assert yt._card(session.return_value.__enter__.return_value, _VIDEO) == {}
    reply.raw.read.assert_not_called()


@pytest.mark.parametrize(
    "bad",
    [
        {"url": "https://invalid.test/track"},
        {**_PAIR, "owner": "example"},
        {**_PAIR, "artist": "client_id=something"},
        {**_PAIR, "title": "a@invalid.test"},
        {**_PAIR, "title": "file://secret"},
        {**_PAIR, "title": "\x00"},
    ],
)
def test_bad_queries_rejected_before_first_lookup(monkeypatch, bad) -> None:
    search = MagicMock()
    monkeypatch.setattr(yt, "search", search)
    with pytest.raises(ValueError):
        cli.collect("youtube", [_PAIR, bad])
    search.assert_not_called()


def test_empty_page_and_error_are_different(monkeypatch) -> None:
    search = MagicMock(side_effect=[[], RuntimeError("secret"), OSError(), ValueError()])
    monkeypatch.setattr(cli.Catalogues, "search", search)
    monkeypatch.setattr(cli.time, "sleep", lambda _: None)
    pairs = [dict(_PAIR, title=str(n)) for n in range(5)]
    data = cli.collect("soundcloud", pairs)
    assert data["schema"] == "watcher-loader-v1"
    assert data["queries"][0] == {**pairs[0], "results": []}
    assert data["queries"][1:] == [{**pair, "error": "unavailable"} for pair in pairs[1:]]
    assert search.call_count == 4
    assert "secret" not in json.dumps(data)

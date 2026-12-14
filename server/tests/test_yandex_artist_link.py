from typing import Any

import pytest
from autplay.adapters.external_collections import CollectionReader
from autplay.domain.external_collections import (
    CollectionError,
    CollectionLink,
    parse_collection_link,
)

LINK = CollectionLink("yandex", "ARTIST", "artist/42")


@pytest.mark.parametrize("suffix", ["", "/", "/tracks", "/tracks/?utm_source=test#share"])
def test_artist_links_have_one_public_playlist_identity(suffix: str) -> None:
    link = parse_collection_link(f"https://music.yandex.ru/artist/42{suffix}")
    assert link == LINK
    assert link.action(False) == "PLAYLIST"
    with pytest.raises(CollectionError, match="artist_is_not_favorites"):
        link.action(True)


@pytest.mark.parametrize(
    "path",
    ["0", "012", "+1", "-1", "1.5", "1" * 18, "%31", "1/tracks/1", "1/albums", "1//tracks"],
)
def test_artist_id_must_be_a_bounded_positive_integer(path: str) -> None:
    with pytest.raises(CollectionError, match="unsupported_link"):
        parse_collection_link(f"https://music.yandex.ru/artist/{path}")


def _result(page: int, total: int) -> dict[str, Any]:
    tracks = [
        {
            "id": str(i + 1),
            "title": "Title",
            "version": f"Version {i}",
            "artists": [{"id": 9, "name": "Guest"}, {"id": 42, "name": "Artist"}],
            "durationMs": 180000,
            "albums": [{"id": 5, "title": "Edition", "trackPosition": {"volume": 2, "index": 1}}],
        }
        for i in range(70 * page, min(70 * (page + 1), total))
    ]
    return {"pager": {"page": page, "perPage": len(tracks), "total": total}, "tracks": tracks}


@pytest.mark.parametrize("total", [6, 70, 71, 840])
def test_artist_reader_checks_pages_without_sending_tokens(total: int) -> None:
    calls: list[int] = []

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        page = len(calls)
        assert provider == "yandex" and token is None
        assert path == f"/artists/42/tracks?page={page}&page-size=70"
        calls.append(page)
        return {"result": _result(page, total)}

    reader = CollectionReader(fetch)
    cursor = None
    for index in range((total + 69) // 70):
        response = reader.page(LINK, False, cursor, "private")
        assert response.expected == total
        assert response.name == "Artist"
        assert len(calls) == index + 1
        track = response.tracks[0]
        assert (track.artist, track.album, track.disc, track.number) == (
            "Guest, Artist",
            "Edition",
            2,
            1,
        )
        assert track.version == f"Version {index * 70}"
        cursor = response.next_cursor
        assert cursor == (str(index + 1) if (index + 1) * 70 < total else None)


@pytest.mark.parametrize("cursor", ["0", "12", "-1", "01", "1&token=x"])
def test_artist_cursor_checked_before_fetch(cursor: str) -> None:
    def fail(*args: object) -> None:
        pytest.fail("Invalid cursor reached the provider")

    with pytest.raises(CollectionError):
        CollectionReader(fail).page(LINK, False, cursor)


@pytest.mark.parametrize(
    "pager",
    [
        {},
        {"total": True, "page": 0, "perPage": 1},
        {"total": 1, "page": False, "perPage": 1},
        {"total": 1, "page": 1, "perPage": 1},
        {"total": 1, "page": 0, "perPage": 2},
        {"total": 2, "page": 0, "perPage": 1},
        {"total": 0, "page": 0, "perPage": 0},
    ],
)
def test_artist_reader_rejects_unproven_pagination(pager: dict[str, int]) -> None:
    result = _result(0, 1)
    result["pager"] = pager
    with pytest.raises(CollectionError, match="invalid_source_response"):
        CollectionReader(lambda *_: {"result": result}).page(LINK, False, None)


@pytest.mark.parametrize(
    "overrides",
    [
        {"id": None},
        {"title": ""},
        {"artists": [{"id": 9, "name": "Artist"}]},
        {"artists": [{"id": 42, "name": None}]},
    ],
)
def test_artist_reader_requires_credited_track_identity(overrides: dict[str, Any]) -> None:
    result = _result(0, 1)
    result["tracks"][0].update(overrides)
    with pytest.raises(CollectionError, match="invalid_source_response"):
        CollectionReader(lambda *_: {"result": result}).page(LINK, False, None)


def test_artist_reader_never_truncates_to_the_page_budget() -> None:
    with pytest.raises(CollectionError, match="collection_too_large") as error:
        CollectionReader(lambda *_: {"result": _result(0, 841)}).page(LINK, False, None)
    assert error.value.status == 413

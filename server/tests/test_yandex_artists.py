"""Isolated API and outbound grant tests for explicit artist suggestions."""

import json
from functools import partial
from io import BytesIO
from unittest.mock import Mock, patch
from uuid import uuid4

import pytest
from autplay.adapters.filesystem.catalog_child import execute
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.web_artwork import BANDCAMP_SEARCH, discography_url, yandex_search_url
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.ports.track_metadata import MetadataProviderError
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from starlette.testclient import TestClient

_PATH = "/api/v1/music/discovery/yandex/artists"
_OWNER = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
_AUTH = {"Authorization": "Bearer fixture"}


def _app(reader: Mock, *, enabled: bool = True, lookup: bool = True) -> FastAPI:
    def authenticate(request: Request) -> None:
        if request.headers.get("authorization") != _AUTH["Authorization"]:
            raise ApiError("auth_invalid", "Authentication is required.", 401)
        request.state.principal = _OWNER

    app = FastAPI()
    install_error_handlers(app)
    build_router = partial(
        create_music_discovery_router,
        MusicDiscoveryService(Mock(), read_public=reader),
        authenticated=authenticate,
        enabled=enabled,
    )
    router = build_router(yandex_artist_lookup=True) if lookup else build_router()
    app.include_router(router, prefix="/api/v1")
    return app


def _page(*rows: object, total: int | None = None) -> bytes:
    tracks = {"total": len(rows) if total is None else total, "results": rows, "perPage": 20}
    return json.dumps({"result": {"page": 0, "tracks": tracks}}).encode()


def test_explicit_matches_use_only_public_fields_and_never_merge_namesakes() -> None:
    first = {"id": 25240370, "name": "ФОКСИН", "extra": "private"}
    second = {"id": "42", "name": "Фоксин"}
    reader = Mock(
        return_value=_page(
            {"title": "Актриса", "artists": [{"id": 10, "name": "Фоксина"}, first]},
            {"title": "актриса", "artists": [dict(first, id="25240370")]},
            {"title": "Город снов", "artists": [first, second], "unwanted": "private"},
            {"title": "Вдохновением", "artists": [first]},
            {"title": "Fourth", "artists": [first]},
        )
    )
    with TestClient(_app(reader)) as client:
        response = client.post(_PATH, json={"name": "  фОкСин "}, headers=_AUTH)
    assert response.status_code == 200 and "no-store" in response.headers["cache-control"]
    assert response.json() == {
        "artists": [
            {
                "id": "25240370",
                "name": "ФОКСИН",
                "tracks": ["Актриса", "Город снов", "Вдохновением"],
            },
            {"id": "42", "name": "Фоксин", "tracks": ["Город снов"]},
        ],
        "truncated": False,
    }
    reader.assert_called_once_with(_OWNER, yandex_search_url("фОкСин"))


def test_normalization_and_partial_search_page() -> None:
    reader = Mock(
        return_value=_page(
            {
                "title": "  Song  A ",
                "artists": [{"id": "12345678901234567", "name": "Café   Club"}],
            },
            total=12,
        )
    )
    with TestClient(_app(reader)) as client:
        response = client.post(_PATH, json={"name": "CAFE\u0301  club"}, headers=_AUTH)
    assert response.json() == {
        "artists": [{"id": "12345678901234567", "name": "Café Club", "tracks": ["Song A"]}],
        "truncated": True,
    }
    reader.assert_called_once_with(_OWNER, yandex_search_url("CAFÉ club"))


def test_candidate_limit_and_rejected_provider_values() -> None:
    invalid = ["0", "012", -1, True, 1.5, None, "1" * 18, "\u0661", "other"]
    artists = [{"id": k, "name": "Artist"} for k in invalid + list(range(1, 12))]
    reader = Mock(
        return_value=_page(
            {"title": "Bad\nTitle", "artists": artists},
            {"title": "https://private.invalid/example", "artists": artists},
            {
                "title": "One",
                "artists": [{"id": "20", "name": "Artist", "various": True}, *artists],
            },
        )
    )
    with TestClient(_app(reader)) as client:
        response = client.post(_PATH, json={"name": "Artist"}, headers=_AUTH)
    assert response.json() == {
        "artists": [{"id": str(i), "name": "Artist", "tracks": ["One"]} for i in range(1, 11)],
        "truncated": True,
    }


@pytest.mark.parametrize(
    "reply",
    [
        b'{"result":{"page":0,"perPage":20,"text":"Empty","type":"track"}}',
        b'{"result":{"tracks":{"total":0}}}',
        _page({"title": "One", "artists": [{"name": "Another", "id": 11}]}),
    ],
)
def test_empty_search(reply: bytes) -> None:
    with TestClient(_app(Mock(return_value=reply))) as client:
        response = client.post(_PATH, json={"name": "Empty"}, headers=_AUTH)
    assert response.json() == {"artists": [], "truncated": False}


def test_only_authenticated_explicit_opt_in_can_contact_provider() -> None:
    reader = Mock()
    body = {"name": "Artist"}
    for app in (_app(reader, lookup=False), _app(reader, enabled=False)):
        with TestClient(app) as client:
            response = client.post(_PATH, json=body, headers=_AUTH)
            assert response.status_code == 503
            assert response.json()["error"]["code"] == "music_discovery_disabled"
    with TestClient(_app(reader)) as client:
        assert client.post(_PATH, json=body).status_code == 401
        assert client.get(_PATH, headers=_AUTH).status_code == 405
        for name in (
            "",
            "  ",
            1,
            None,
            "a" * 161,
            "Artist\n",
            "a\x00b",
            "a\u202eb",
            "https://music.example/track/1",
            "www.example.org",
            "example.org/path",
        ):
            invalid = client.post(_PATH, json={"name": name}, headers=_AUTH)
            assert invalid.status_code == 422 and "example.org" not in invalid.text
        assert client.post(_PATH, json=dict(body, url="private"), headers=_AUTH).status_code == 422
    reader.assert_not_called()


@pytest.mark.parametrize("reply", [None, b"not-json", b"{}", b'{"result":{"tracks":[]}}'])
def test_invalid_response_is_not_an_empty_match(reply: bytes | None) -> None:
    with TestClient(_app(Mock(return_value=reply))) as client:
        response = client.post(_PATH, json={"name": "Artist"}, headers=_AUTH)
    assert response.status_code == 503
    assert response.json()["error"]["code"] == "music_discovery_unavailable"


def test_backoff_is_returned_without_extra_queries() -> None:
    reader = Mock(
        side_effect=MetadataProviderError("metadata_provider_busy", retry_after_seconds=9)
    )
    with TestClient(_app(reader)) as client:
        response = client.post(_PATH, json={"name": "Private"}, headers=_AUTH)
    assert response.status_code == 503 and response.headers["retry-after"] == "9"
    assert "Private" not in response.text
    reader.assert_called_once()


def _execute(url: str) -> None:
    execute(
        {"version": 1, "execution_id": str(uuid4()), "request_id": str(uuid4()), "url": url},
        BytesIO(),
    )


def test_grant_accepts_only_canonical_yandex_search_without_any_credentials(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    monkeypatch.setenv("AUTPLAY_DISCOGS_TOKEN", "test-token")
    search = yandex_search_url("ФОКСИН")
    with patch("autplay.adapters.filesystem.catalog_child.PublicMetadataHttp") as factory:
        http = factory.return_value
        http.client.headers = {}
        http.get.return_value = b"{}"
        for invalid in (
            BANDCAMP_SEARCH,
            discography_url(25, 0),
            search.replace("https:", "http:"),
            search.replace(".net", ".net.example.org"),
            search.replace("track", "artist"),
            search.replace("page=0", "page=1"),
            search + "&token=value",
            search + "&text=one",
            search + "#fragment",
            yandex_search_url("a" * 161),
            yandex_search_url("https://x.test"),
        ):
            with pytest.raises(MetadataProviderError, match="metadata_url_rejected"):
                _execute(invalid)
        factory.assert_not_called()
        _execute(search)
        http.get.assert_called_once_with(search)
        http.cover_hop.assert_not_called()
        assert http.client.headers == {}

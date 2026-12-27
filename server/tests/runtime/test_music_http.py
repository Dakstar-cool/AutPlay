"""Music routes preserve authorization, validation and private error envelopes."""

import json
from threading import Event
from types import SimpleNamespace
from typing import Any, cast
from unittest.mock import Mock
from uuid import UUID, uuid4

from fastapi import FastAPI, Request
from starlette.testclient import TestClient

from autplay.application.internet_music import InternetMusicService
from autplay.application.music_library import MusicError
from autplay.entrypoints.music_http import create_music_router
from autplay.runtime.http import ApiError, install_error_handlers


def client(*, enabled: bool = True, receipts: list[UUID] | None = None) -> TestClient:
    def authenticate(request: Request) -> None:
        if request.headers.get("Authorization") != "Bearer owner":
            raise ApiError("unauthorized", "Authentication required.", 401)
        request.state.principal = "owner"

    def search(
        principal: object,
        query: str,
        operation_id: UUID,
        context: UUID | None = None,
        *,
        search_bar: bool = False,
        progress: Any = None,
    ) -> dict[str, Any]:
        assert principal == "owner"
        assert search_bar == (query == "bar" and context is None)
        if query == "unavailable":
            raise MusicError("music_search_failed", "Search unavailable.", 503, retryable=True)
        if progress is not None:
            row = {
                "artist": "A",
                "title": "B",
                "duration_ms": 123000,
                "candidate_id": "agent-" + "a" * 32,
                "_search_source": "hitmo",
                "_search_art": {"hitmo": "secret"},
                "policy": "private",
            }
            progress([row])
            progress([row, dict(row, title="Second", candidate_id="agent-" + "b" * 32)])
            return {"search_id": str(operation_id), "candidates": [{"title": "B"}]}
        return {"search_id": str(operation_id), "candidates": []}

    def save(
        actor: object, operation_id: UUID, query: str, size: int, rows: list[dict[str, Any]]
    ) -> UUID | None:
        assert actor == "owner" and query == "bar"
        assert len(rows) == 1 and rows[0]["title"] == ("B" if size == 1 else "Second")
        if receipts is None:
            return None
        receipts.append(uuid4())
        return receipts[-1]

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_music_router(
            cast(
                InternetMusicService,
                SimpleNamespace(
                    search=search,
                    search_cover=lambda *_: b"jpeg",
                    save_search_page=save,
                    warm_search_bar=lambda: None,
                    close_search_bar=lambda: None,
                ),
            ),
            authenticated=authenticate,
            internet_enabled=enabled,
        )
    )
    return TestClient(app)


def test_router_starts_public_reader_off_the_request_path_and_reaps_it() -> None:
    provider, agent = Mock(), Mock()
    status = agent.control.catalogue_status.return_value
    status.shared_ready = status.search_bar = True
    status.authorized_sources = ("yt_dlp",)
    service = InternetMusicService(Mock(), Mock(), provider=provider, agent=agent)
    entered, finish, timed_out = Event(), Event(), Event()

    def unavailable() -> None:
        entered.set()
        if not finish.wait(3):
            timed_out.set()
        raise TimeoutError

    provider.warm_interactive.side_effect = unavailable
    for enabled in (False, True):
        app = FastAPI()
        app.include_router(
            create_music_router(service, authenticated=lambda _: None, internet_enabled=enabled)
        )
        with TestClient(app):
            if enabled:
                try:
                    assert entered.wait(1)
                    assert not timed_out.is_set()
                    provider.close_interactive.assert_not_called()
                finally:
                    finish.set()
            else:
                agent.control.catalogue_status.assert_not_called()
    provider.warm_interactive.assert_called_once_with()
    provider.close_interactive.assert_called_once_with()
    provider.search_interactive.assert_not_called()


def test_router_warmup_requires_a_ready_agent_and_youtube_grant() -> None:
    provider, agent = Mock(), Mock()
    service = InternetMusicService(Mock(), Mock(), provider=provider, agent=agent)
    status = agent.control.catalogue_status.return_value
    status.shared_ready, status.search_bar, status.authorized_sources = True, True, ("hitmo",)
    service.warm_search_bar()
    status.authorized_sources, status.search_bar = ("yt_dlp",), False
    service.warm_search_bar()
    status.search_bar, status.shared_ready = True, False
    service.warm_search_bar()
    InternetMusicService(Mock(), Mock(), provider=provider).warm_search_bar()
    provider.warm_interactive.assert_not_called()


def test_search_cover_requires_authentication_and_an_opaque_candidate() -> None:
    base = f"/music/internet/search/{uuid4()}/covers/"
    path = base + "agent-" + "0" * 32
    with client() as http:
        assert http.get(path).status_code == 401
        headers = {"Authorization": "Bearer owner"}
        assert http.get(base + "unknown", headers=headers).status_code == 422
        response = http.get(path, headers=headers)
        assert response.status_code == 200 and response.content == b"jpeg"
        assert response.headers["Content-Type"] == "image/jpeg"
        assert "no-store" in response.headers["Cache-Control"]
    with client(enabled=False) as http:
        assert http.get(path, headers=headers).status_code == 404


def test_music_search_auth_validation_error_and_success_are_private() -> None:
    with client() as http:
        body = {"query": "song", "operation_id": str(uuid4())}
        outcomes = [
            (http.post("/music/internet/search", json=body), 401),
            (
                http.post(
                    "/music/internet/search", json=body, headers={"Authorization": "Bearer owner"}
                ),
                200,
            ),
            (
                http.post(
                    "/music/internet/search",
                    json={**body, "query": ""},
                    headers={"Authorization": "Bearer owner"},
                ),
                422,
            ),
            (
                http.post(
                    "/music/internet/search",
                    json={**body, "query": "unavailable"},
                    headers={"Authorization": "Bearer owner"},
                ),
                503,
            ),
        ]
        for response, status in outcomes:
            assert response.status_code == status
            assert "private" in response.headers["cache-control"]
            assert "no-store" in response.headers["cache-control"]
            assert response.headers["vary"] == "Authorization"
        assert outcomes[-1][0].json()["error"]["retryable"] is True


def test_progressive_search_is_private_bounded_and_opt_in() -> None:
    with client() as http:
        url = "/music/internet/search?search_bar=true&progressive=true&limit=1"
        body = {"query": "bar", "operation_id": str(uuid4())}
        assert http.post(url, json=body).status_code == 401
        auth = {"Authorization": "Bearer owner"}
        result = http.post(url, json=body, headers=auth)
        assert result.headers["content-type"] == "application/x-ndjson"
        assert "no-store" in result.headers["cache-control"]
        assert "secret" not in result.text and "policy" not in result.text
        pages = [json.loads(line) for line in result.text.splitlines()]
        assert [p["complete"] for p in pages] == [False, True]
        assert pages[0]["candidates"][0]["provider"] == "Hitmo"
        assert all(p["search_id"] == body["operation_id"] for p in pages)
        old = http.post("/music/internet/search?search_bar=true", json=body, headers=auth)
        assert old.json()["candidates"] == []
        off = http.post(
            "/music/internet/search?progressive=true", json={**body, "query": "song"}, headers=auth
        )
        assert off.json()["candidates"] == []


def test_early_actions_require_committed_receipts_and_preserve_first_choice() -> None:
    url = "/music/internet/search?search_bar=true&progressive=true"
    body = {"query": "bar", "operation_id": str(uuid4())}
    auth = {"Authorization": "Bearer owner"}
    receipts: list[UUID] = []
    with client(receipts=receipts) as http:
        old = http.post(url, json=body, headers=auth)
        assert not receipts and "action_search_id" not in old.text and "has_cover" not in old.text
        url += "&early_actions=true"
        assert http.post(url, json=body).status_code == 401 and not receipts
        result = http.post(url, json=body, headers=auth)
        assert "secret" not in result.text and "_search_" not in result.text.replace(
            "action_search_id", ""
        )
        one, two, final = [json.loads(line) for line in result.text.splitlines()]
        assert all(p["search_id"] == body["operation_id"] for p in (one, two, final))
        assert one["candidates"] == two["candidates"][:1]
        assert len(receipts) == 2
        for item, receipt in zip(two["candidates"], receipts, strict=True):
            assert item["has_cover"] is True and item["action_search_id"] == str(receipt)
        assert final["complete"] and "action_search_id" not in final["candidates"][0]
    with client() as http:
        denied = http.post(url, json=body, headers=auth)
        assert "action_search_id" not in denied.text and "has_cover" not in denied.text


def test_music_search_disabled_has_no_provider_call() -> None:
    with client(enabled=False) as http:
        result = http.post(
            "/music/internet/search",
            json={"query": "song", "operation_id": str(uuid4())},
            headers={"Authorization": "Bearer owner"},
        )
        assert result.status_code == 503
        assert result.json()["error"]["code"] == "music_search_disabled"


def test_search_bar_opt_in_does_not_change_catalogue_requests() -> None:
    with client() as http:
        for extra in ({}, {"catalogue_context_id": str(uuid4())}):
            response = http.post(
                "/music/internet/search?search_bar=true",
                json={"query": "bar", "operation_id": str(uuid4()), **extra},
                headers={"Authorization": "Bearer owner"},
            )
            assert response.status_code == 200

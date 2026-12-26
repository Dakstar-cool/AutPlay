"""Music routes preserve authorization, validation and private error envelopes."""

from types import SimpleNamespace
from typing import Any, cast
from uuid import UUID, uuid4

from fastapi import FastAPI, Request
from starlette.testclient import TestClient

from autplay.application.internet_music import InternetMusicService
from autplay.application.music_library import MusicError
from autplay.entrypoints.music_http import create_music_router
from autplay.runtime.http import ApiError, install_error_handlers


def client(*, enabled: bool = True) -> TestClient:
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
    ) -> dict[str, Any]:
        assert principal == "owner"
        assert search_bar == (query == "bar" and context is None)
        if query == "unavailable":
            raise MusicError("music_search_failed", "Search unavailable.", 503, retryable=True)
        return {"search_id": str(operation_id), "candidates": []}

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_music_router(
            cast(
                InternetMusicService,
                SimpleNamespace(search=search, search_cover=lambda *_: b"jpeg"),
            ),
            authenticated=authenticate,
            internet_enabled=enabled,
        )
    )
    return TestClient(app)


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

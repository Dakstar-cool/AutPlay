"""P11 recommendation, home, replay and offline-pack HTTP contract tests."""

from __future__ import annotations

import base64
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from threading import Event
from typing import Any, cast
from uuid import UUID, uuid4

import pytest
from autplay.application.recommendations import baseline_pipeline_definition
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.recommendations import (
    CandidateContribution,
    HomeFeed,
    HomeSection,
    OfflinePack,
    RankedRecommendation,
    RecommendationNotFound,
    RecommendationQuery,
    RecommendationRequestTrace,
    RecommendationResponse,
    RecommendationSnapshotRef,
    RecommendationSurface,
    ReplayInputUnavailable,
)
from autplay.entrypoints import recommendation_http
from autplay.entrypoints.api import create_app
from autplay.runtime.settings import ApiSettings
from pydantic import SecretStr
from starlette.requests import Request
from starlette.testclient import TestClient

SETTINGS = ApiSettings(
    database_url=SecretStr("postgresql+psycopg://runtime:runtime@127.0.0.1:1/autplay"),
    auth_signing_secret=SecretStr("runtime-test-signing-secret-at-least-32-bytes"),
    public_access_source_hmac_secret=SecretStr(
        "public-access-source-hmac-secret-at-least-32-bytes"
    ),
)
OWNER = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
NOW = datetime(2026, 8, 17, 12, tzinfo=UTC)


class Auth:
    def authenticate_access(self, token: str) -> Principal:
        if token != "good":
            from autplay.domain.auth import InvalidAccessTokenError

            raise InvalidAccessTokenError()
        return OWNER


class FakeRecommendations:
    def __init__(self, source_key: str = "preferences") -> None:
        self.source_key = source_key
        self.request_id = uuid4()
        self.replay_unavailable = False
        self.last_query: RecommendationQuery | None = None

    def recommend(
        self,
        query: RecommendationQuery,
        *,
        pipeline_key: str,
        pipeline_version: str | None,
    ) -> RecommendationResponse:
        if pipeline_key != "cpu-baseline" or pipeline_version is not None:
            raise ReplayInputUnavailable
        self.last_query = query
        return self._response(query)

    def exact_replay(self, user_id: UUID, request_id: UUID) -> RecommendationResponse:
        if user_id != OWNER.user_id or request_id != self.request_id:
            raise RecommendationNotFound
        return self._response(
            RecommendationQuery(OWNER.user_id, RecommendationSurface.RECOMMENDATIONS)
        )

    def algorithmic_replay(self, user_id: UUID, request_id: UUID) -> RecommendationResponse:
        if self.replay_unavailable:
            raise ReplayInputUnavailable
        return self.exact_replay(user_id, request_id)

    def home(
        self,
        query: RecommendationQuery,
        *,
        pipeline_key: str,
        pipeline_version: str | None,
    ) -> HomeFeed:
        assert pipeline_key == "cpu-baseline" and pipeline_version is None
        response = self._response(query)
        return HomeFeed(
            self.request_id,
            (HomeSection("recommendations", "Recommendations", response.items),),
        )

    def offline_pack(
        self,
        query: RecommendationQuery,
        *,
        device_id: UUID,
        ttl: timedelta,
        pipeline_key: str,
        pipeline_version: str | None,
    ) -> OfflinePack:
        assert query.surface is RecommendationSurface.OFFLINE_PACK
        assert device_id == OWNER.device_id and ttl == timedelta(days=7)
        assert pipeline_key == "cpu-baseline" and pipeline_version is None
        payload = b'{"payload_version":1,"surface":"offline_pack"}'
        return OfflinePack(
            uuid4(),
            self.request_id,
            1,
            "RAW_JSON",
            payload,
            sha256(payload).hexdigest(),
            NOW,
            NOW + ttl,
        )

    def shared_wave(
        self,
        owner: UUID,
        availability: Callable[[tuple[UUID, ...]], Mapping[UUID, bool]],
    ) -> tuple[tuple[UUID, bool], ...]:
        raise AssertionError("ordinary recommendation tests do not open a friend's Wave")

    def _response(self, query: RecommendationQuery) -> RecommendationResponse:
        pipeline = baseline_pipeline_definition()
        trace = RecommendationRequestTrace(
            self.request_id,
            query,
            pipeline,
            RecommendationSnapshotRef(uuid4(), "a" * 64, 0, 0, "b" * 64, "c" * 64),
            "d" * 64,
            {},
            NOW,
        )
        contribution = CandidateContribution(self.source_key, "1", 1, 0.75, {})
        item = RankedRecommendation(
            uuid4(), 1, 0.75, "LIKED_TRACK", ("LIKED_TRACK",), (contribution,), "artist", None
        )
        return RecommendationResponse(trace, (item,))


def _client(service: FakeRecommendations) -> TestClient:
    return TestClient(
        create_app(
            SETTINGS,
            auth_service=Auth(),  # type: ignore[arg-type]
            recommendation_service=service,
        )
    )


@pytest.mark.parametrize("timeout", [False, True])
def test_pack_yields_to_active_wave_without_starvation(
    monkeypatch: pytest.MonkeyPatch, timeout: bool
) -> None:
    wave, release, arrived, pack = Event(), Event(), Event(), Event()
    principal = recommendation_http._principal

    def observe(request: Request) -> Principal:
        if request.url.path.endswith("/recommendation-packs"):
            arrived.set()
        return principal(request)

    class Paused(FakeRecommendations):
        def recommend(
            self, query: RecommendationQuery, **kwargs: str | None
        ) -> RecommendationResponse:
            wave.set()
            assert release.wait(5)
            return self._response(query)

    service = Paused()
    original_pack = service.offline_pack

    def record(*args: Any, **kwargs: Any) -> OfflinePack:
        pack.set()
        return original_pack(*args, **kwargs)

    monkeypatch.setattr(recommendation_http, "_principal", observe)
    monkeypatch.setattr(service, "offline_pack", record)
    if timeout:
        monkeypatch.setattr(recommendation_http, "_PACK_YIELD_SECONDS", 0.05)
    headers = {"Authorization": "Bearer good"}
    with _client(service) as client, ThreadPoolExecutor(2) as pool:
        first = pool.submit(client.post, "/api/v1/recommendations", json={}, headers=headers)
        try:
            assert wave.wait(3)
            second = pool.submit(
                client.post, "/api/v1/recommendation-packs", json={}, headers=headers
            )
            assert arrived.wait(3)
            assert pack.wait(1 if timeout else 0.1) is timeout
        finally:
            release.set()
        assert first.result(timeout=3).status_code == second.result(timeout=3).status_code == 200
        assert pack.is_set()


def test_recommendation_and_home_dtos_are_model_independent_and_lowercase_surface() -> None:
    service = FakeRecommendations()
    with _client(service) as client:
        recommendation = client.post(
            "/api/v1/recommendations",
            headers={"Authorization": "Bearer good"},
            json={"seed": 9, "limit": 10},
        )
        home = client.post(
            "/api/v1/home",
            headers={"Authorization": "Bearer good"},
            json={"seed": 9, "limit": 10},
        )

    body = recommendation.json()
    assert recommendation.status_code == 200
    assert recommendation.headers["cache-control"] == "no-store"
    assert body["surface"] == "recommendations"
    assert body["items"][0]["score_kind"] == "heuristic"
    assert not ({"tensor", "cuda", "semantic_id", "probability"} & set(body["items"][0]))
    assert home.status_code == 200
    assert home.json()["sections"][0]["items"][0]["source_rank"] == 1


def test_p11_accepts_signed_wave_seeds_and_rejects_noncanonical_values() -> None:
    service = FakeRecommendations()
    headers = {"Authorization": "Bearer good"}
    maximum = (1 << 53) - 1
    with _client(service) as client:
        for seed in (-maximum, -(1 << 31), -2040805797, 0, (1 << 31) - 1, maximum):
            body = {
                "context": "SLEEP",
                "limit": 50,
                "exploration": 0.2,
                "seed": seed,
                "pipeline_key": "cpu-baseline",
                "pipeline_version": None,
                "shadow": False,
            }
            response = client.post("/api/v1/recommendations", headers=headers, json=body)
            assert response.status_code == 200
            assert service.last_query is not None and service.last_query.seed == seed
        for invalid in (-maximum - 1, maximum + 1, True, 1.0, "0"):
            response = client.post(
                "/api/v1/recommendations", headers=headers, json={"seed": invalid}
            )
            assert response.status_code == 422
        unsupported = client.post(
            "/api/v1/recommendations", headers=headers, json={"wave_session": {"version": 1}}
        )
        assert unsupported.status_code == 422


def test_recommendation_continuation_parses_and_validates_recording_exclusions() -> None:
    service = FakeRecommendations()
    recording = uuid4()
    with _client(service) as client:
        response = client.post(
            "/api/v1/recommendations",
            headers={"Authorization": "Bearer good"},
            json={"exclude_recording_ids": [str(recording), str(recording)]},
        )
        invalid = client.post(
            "/api/v1/recommendations",
            headers={"Authorization": "Bearer good"},
            json={"exclude_recording_ids": ["invalid-id"]},
        )
    assert response.status_code == 200
    assert service.last_query is not None
    assert service.last_query.excluded_recording_ids == (recording,)
    assert invalid.status_code == 422


def test_unfamiliar_filter_is_opt_in_for_general_ranked_requests_only() -> None:
    service = FakeRecommendations()
    headers = {"Authorization": "Bearer good"}
    path = "/api/v1/recommendations"
    with _client(service) as client:
        ordinary = client.post(path, headers=headers, json={})
        assert "unfamiliar_only" not in ordinary.json()
        body = {"unfamiliar_only": True, "exclude_recording_ids": [str(uuid4())]}
        result = client.post(path, headers=headers, json=body)
        assert result.status_code == 200 and result.json()["unfamiliar_only"] is True
        assert service.last_query is not None and service.last_query.unfamiliar_only
        for invalid in ("true", 1, None):
            rejected = client.post(path, headers=headers, json={"unfamiliar_only": invalid})
            assert rejected.status_code == 422
        special = client.post(path, headers=headers, json={**body, "context": "SLEEP"})
        assert special.status_code == 422
        for endpoint in ("home", "recommendation-packs"):
            rejected = client.post(
                f"/api/v1/{endpoint}", headers=headers, json={"unfamiliar_only": True}
            )
            assert rejected.status_code == 422


def test_swapping_candidate_generator_preserves_public_dto_shape() -> None:
    bodies: list[dict[str, object]] = []
    for source in ("preferences", "exploration"):
        with _client(FakeRecommendations(source)) as client:
            response = client.post(
                "/api/v1/recommendations",
                headers={"Authorization": "Bearer good"},
                json={},
            )
        bodies.append(response.json())

    assert set(bodies[0]) == set(bodies[1])
    first_item = cast(list[dict[str, object]], bodies[0]["items"])
    second_item = cast(list[dict[str, object]], bodies[1]["items"])
    assert set(first_item[0]) == set(second_item[0])


def test_exact_algorithmic_replay_errors_and_offline_pack_integrity_contract() -> None:
    service = FakeRecommendations()
    with _client(service) as client:
        exact = client.get(
            f"/api/v1/recommendations/{service.request_id}",
            headers={"Authorization": "Bearer good"},
        )
        service.replay_unavailable = True
        replay = client.post(
            f"/api/v1/recommendations/{service.request_id}/replay",
            headers={"Authorization": "Bearer good"},
        )
        pack = client.post(
            "/api/v1/recommendation-packs",
            headers={"Authorization": "Bearer good"},
            json={},
        )
        unauthorized = client.post("/api/v1/recommendations", json={})

    assert exact.status_code == 200 and exact.json()["replay"] == "exact"
    assert replay.status_code == 409
    assert replay.json()["error"]["code"] == "REPLAY_INPUT_UNAVAILABLE"
    pack_body = pack.json()
    payload = base64.b64decode(pack_body["payload_base64"])
    assert pack_body["payload_encoding"] == "RAW_JSON"
    assert sha256(payload).hexdigest() == pack_body["payload_sha256"]
    assert b'"surface":"offline_pack"' in payload
    assert unauthorized.status_code == 401


def test_unknown_pipeline_is_a_stable_client_error() -> None:
    with _client(FakeRecommendations()) as client:
        response = client.post(
            "/api/v1/recommendations",
            headers={"Authorization": "Bearer good"},
            json={"pipeline_key": "unknown"},
        )

    assert response.status_code == 409
    assert response.json()["error"]["code"] == "recommendation_pipeline_unavailable"

"""Loopback HTTP contract over isolated PostgreSQL. Never contact an external catalogue."""

import hashlib
import json
from contextlib import nullcontext
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock, patch
from urllib.parse import urlencode
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.catalog_execution import PostgresCatalogExecutionRepository
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.models import CatalogBrowsePageRow, UserSessionRow
from autplay.adapters.postgresql.runtime_database import (
    create_resource_control_engine,
    create_runtime_engine,
)
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.domain.auth import Principal
from autplay.domain.music_discovery import (
    MusicDiscoveryCard,
    MusicDiscoveryEntity,
    MusicDiscoveryPage,
)
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.ports.track_metadata import MetadataProviderError
from autplay.runtime.catalog_io import CatalogProcessCoordinator
from autplay.runtime.http import RequestRuntimeMiddleware, install_error_handlers
from autplay.runtime.metrics import RuntimeMetrics
from autplay.runtime.request_context import current_request_id
from autplay.runtime.settings import ApiSettings
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from pydantic import SecretStr
from sqlalchemy import Engine, event, func, select
from sqlalchemy.engine import ExceptionContext
from sqlalchemy.orm import sessionmaker

from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]

ROOT = "/music/discovery"
NAME = "Amber"


def _client(
    actor: Principal, discovery: MusicDiscoveryService, follows: ArtistSubscriptions | None
) -> TestClient:
    def authenticate(request: Request) -> None:
        request.state.principal = actor

    app = FastAPI()
    install_error_handlers(app)
    app.add_middleware(RequestRuntimeMiddleware, metrics=RuntimeMetrics())
    app.include_router(
        create_music_discovery_router(
            discovery, authenticated=authenticate, enabled=True, subscriptions=follows
        )
    )
    return TestClient(app)


def _release(identity: UUID) -> MusicDiscoveryCard:
    return MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE,
        identity,
        "North",
        artist=NAME,
        release_id=identity,
        release_date=datetime.now(UTC).date().isoformat(),
    )


def _database_errors(engine: Engine) -> list[tuple[str | None, str | None]]:
    errors: list[tuple[str | None, str | None]] = []

    @event.listens_for(engine, "handle_error")
    def observe(ctx: ExceptionContext) -> None:
        errors.append((current_request_id(), getattr(ctx.original_exception, "sqlstate", None)))

    return errors


def _settings(admission: AdmissionHarness) -> ApiSettings:
    return ApiSettings(
        database_url=SecretStr(admission.engine.url.render_as_string(hide_password=False)),
        auth_signing_secret=SecretStr("local-artist-metadata-test-only-key-32bytes"),
        auth_issuer="test",
        auth_audience="test",
        public_access_source_hmac_secret=SecretStr("local-artist-metadata-test-source-32bytes"),
    )


@pytest.mark.parametrize("runtime", [False, True], ids=["lock-timeout", "api-default"])
@pytest.mark.parametrize("lookup", [False, True], ids=["overview", "identity"])
def test_cold_artist_page_contention_is_retryable_then_recovers(
    admission: AdmissionHarness, runtime: bool, lookup: bool
) -> None:
    # Use both the unmodified disposable database and the API's actual settings.
    # A shorter statement deadline may cancel the lock wait before lock_timeout.
    engine = create_runtime_engine(_settings(admission)) if runtime else admission.engine
    try:
        actor, artist, release = admission.actor(), uuid4(), uuid4()
        follows = ArtistSubscriptions(admission.sessions)
        subscription = follows.state(actor, artist, subscribe=True)
        cache = CatalogPageCache(sessionmaker(engine))
        provider = Mock()
        provider.artist_tracks.return_value = MusicDiscoveryPage((), 25, 0, 0, 0)
        provider.artist_releases.return_value = MusicDiscoveryPage(
            (_release(release),), 25, 0, 1, 1
        )
        reader = Mock(
            return_value=json.dumps(
                {"count": 1, "artists": [{"name": NAME, "id": str(artist)}]}
            ).encode()
        )
        service = MusicDiscoveryService(
            lambda _: nullcontext(provider), cache, read_public=reader if lookup else None
        )
        if lookup:
            path = f"{ROOT}/artist-identity?name={NAME}"
            expected_code = "music_discovery_unavailable"
            params = urlencode({"query": f'artist:"{NAME}"', "limit": 50, "fmt": "json"})
            key = "musicbrainz:query-v1:artist-name:" + hashlib.sha256(params.encode()).hexdigest()
        else:
            path = f"{ROOT}/artists/{artist}/overview"
            expected_code = "music_discovery_busy"
            key = f"musicbrainz:artist-overview-v1:{artist}"
        errors = _database_errors(engine)
        with _client(actor, service, follows) as client:
            request_id = str(uuid4())
            with admission.sessions.begin() as writer:
                writer.execute(select(func.pg_advisory_xact_lock(func.hashtextextended(key, 0))))
                failed = client.get(path, headers={"X-Request-ID": request_id})
                assert errors == [(request_id, "57014" if runtime else "55P03")]
                assert failed.status_code == 503, failed.json()
                error = failed.json()["error"]
                assert error["retryable"] and error["code"] == expected_code
                assert error["request_id"] == failed.headers["X-Request-ID"] == request_id
                assert int(failed.headers["Retry-After"]) > 0
                assert cache.saved(key) is None
                reader.assert_not_called()
                provider.artist_tracks.assert_not_called()
                assert client.get(f"{ROOT}/artist-subscriptions/{artist}").json() == subscription
            updated = client.get(path)
            assert updated.status_code == 200 and updated.json()["artist_mbid"] == str(artist)
            if not lookup:
                assert updated.json()["latest"]["items"][0]["release_id"] == str(release)
            assert client.get(f"{ROOT}/artist-subscriptions/{artist}").json() == subscription
    finally:
        if runtime:
            engine.dispose()


def test_catalogue_authority_lock_can_return_503_without_subscriptions_or_provider_io(
    admission: AdmissionHarness,
) -> None:
    actor = admission.actor()
    control = create_resource_control_engine(_settings(admission))
    errors = _database_errors(control)
    forbidden = Mock(side_effect=AssertionError("No provider process may start"))
    coordinator = CatalogProcessCoordinator(
        PostgresCatalogExecutionRepository(sessionmaker(control)),
        tree_factory=forbidden,
        launch=forbidden,
    )
    try:
        cache = CatalogPageCache(admission.sessions)
        service = MusicDiscoveryService(
            lambda principal: nullcontext(
                MusicBrainzDiscoveryProvider(coordinator.http(principal))
            ),
            cache,
            coordinator.get,
        )
        with _client(actor, service, None) as client, admission.sessions.begin() as writer:
            assert client.get(f"{ROOT}/artist-subscriptions").status_code == 404
            writer.get_one(UserSessionRow, actor.session_id, with_for_update=True)
            for path in (
                f"{ROOT}/artist-identity?name={NAME}",
                f"{ROOT}/artists/{uuid4()}/overview",
                f"{ROOT}/library-artists/{uuid4()}/ranking?name=Other",
            ):
                failed = client.get(path)
                assert failed.status_code == 503
                assert failed.json()["error"]["retryable"]
                assert errors.pop() == (failed.headers["X-Request-ID"], "55P03")
            # Same HTTP outcome during the name cache's backoff without another SQL failure.
            assert client.get(f"{ROOT}/artist-identity?name={NAME}").status_code == 503
            assert not errors
            forbidden.assert_not_called()
    finally:
        assert coordinator.shutdown() == ()
        control.dispose()


def test_provider_outage_needs_no_db_timeout_or_subscription_and_respects_backoff(
    admission: AdmissionHarness,
) -> None:
    actor, artist = admission.actor(), uuid4()
    errors = _database_errors(admission.engine)
    reader = Mock(
        side_effect=[
            MetadataProviderError("metadata_provider_unavailable", retry_after_seconds=60),
            json.dumps({"count": 1, "artists": [{"name": NAME, "id": str(artist)}]}).encode(),
            MetadataProviderError("metadata_ranking_unavailable"),
        ]
    )
    service = MusicDiscoveryService(Mock(), CatalogPageCache(admission.sessions), reader)
    path = f"{ROOT}/artist-identity?name={NAME}"
    ranking = f"{ROOT}/library-artists/{uuid4()}/ranking?name={NAME}"
    with (
        _client(actor, service, None) as client,
        patch("autplay.adapters.postgresql.catalog_pages.monotonic", return_value=100) as clock,
    ):
        assert client.get(f"{ROOT}/artist-subscriptions").status_code == 404
        for route in (path, ranking):
            failure = client.get(route)
            assert failure.status_code == 503 and failure.json()["error"]["retryable"]
            assert failure.headers["Retry-After"] == "60"
        reader.assert_called_once()
        clock.return_value += 61
        assert client.get(path).json() == {"artist_mbid": str(artist)}
        degraded = client.get(ranking)
        assert degraded.status_code == 200 and degraded.json()["ranking_available"] is False
        assert not errors


def test_failed_stale_overview_refresh_keeps_the_release_and_subscription_until_recovery(
    admission: AdmissionHarness,
) -> None:
    actor, artist, old, new = admission.actor(), uuid4(), uuid4(), uuid4()
    follows = ArtistSubscriptions(admission.sessions)
    subscription = follows.state(actor, artist, subscribe=True)
    provider = Mock()
    provider.artist_tracks.return_value = MusicDiscoveryPage((), 25, 0, 0, 0)
    provider.artist_releases.side_effect = [
        MusicDiscoveryPage((_release(old),), 25, 0, 1, 1),
        MetadataProviderError("metadata_provider_unavailable", retry_after_seconds=60),
        MusicDiscoveryPage((_release(new),), 25, 0, 1, 1),
    ]
    service = MusicDiscoveryService(
        lambda _: nullcontext(provider), CatalogPageCache(admission.sessions)
    )
    path = f"{ROOT}/artists/{artist}/overview"
    key = f"musicbrainz:artist-overview-v1:{artist}"
    with _client(actor, service, follows) as client:
        initial = client.get(path).json()
        assert initial["latest"]["items"][0]["release_id"] == str(old)
        now = datetime.now(UTC)
        with admission.sessions.begin() as session:
            page = session.get_one(CatalogBrowsePageRow, key)
            page.observed_at = now - timedelta(days=31)
            page.document = {**page.document, "baseline_day": page.observed_at.date().isoformat()}
        assert client.get(path).json()["refreshing"]
        stale = client.get(path).json()
        assert stale["refreshing"] and stale["latest"] == initial["latest"]
        assert provider.artist_releases.call_count == 2
        with patch("autplay.application.music_discovery.datetime", wraps=datetime) as clock:
            clock.now.return_value = now + timedelta(minutes=2)
            assert client.get(path).json()["refreshing"]
        ready = client.get(path).json()
        assert not ready["refreshing"] and ready["latest"]["items"][0]["release_id"] == str(new)
        assert client.get(f"{ROOT}/artist-subscriptions/{artist}").json() == subscription

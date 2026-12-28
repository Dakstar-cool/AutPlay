"""Account-scoped explicit follows on two device sessions and a distinct owner."""

from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import ArtistSubscriptionRow, FollowPolicyRow, JobRow
from autplay.adapters.postgresql.readiness import EXPECTED_MIGRATION_HEAD
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.music_account_reset import MusicAccountReset
from autplay.application.music_library import MusicError
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from sqlalchemy import select
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


def test_artist_subscription_devices_and_reset(admission: AdmissionHarness) -> None:
    first = admission.actor()
    second = admission.actor(first.user_id)
    other = admission.actor()
    identity = {"one": first, "two": second, "other": other}

    def authenticate(request: Request) -> None:
        request.state.principal = identity[request.headers["authorization"]]

    subscriptions = ArtistSubscriptions(admission.sessions)
    from autplay.runtime.http import install_error_handlers

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_music_discovery_router(
            None, enabled=True, authenticated=authenticate, subscriptions=subscriptions
        )
    )
    root = "/music/discovery/artist-subscriptions"
    artist = UUID(int=101)
    url = f"{root}/{artist}"
    one, two, foreign = ({"Authorization": name} for name in identity)
    with TestClient(app) as client:
        for headers in (one, two, foreign):
            assert client.get(root, headers=headers).json() == {"artists": [], "next": None}
        assert (
            client.put(url, json={"subscribed": True, "priority": 1}, headers=one).status_code
            == 422
        )
        result = client.put(url, json={"subscribed": True}, headers=one)
        assert result.status_code == 200 and "no-store" in result.headers["cache-control"]
        original = result.json()
        assert client.get(url, headers=two).json() == original
        assert client.put(url, json={"subscribed": True}, headers=two).json() == original
        assert client.get(url, headers=foreign).json()["subscription_id"] is None
        with admission.sessions.begin() as s:
            s.add_all(
                ArtistSubscriptionRow(user_id=first.user_id, artist_mbid=UUID(int=i))
                for i in range(1, 101)
            )
        page = client.get(root, headers=two).json()
        assert len(page["artists"]) == 100 and page["artists"][10] == str(UUID(int=11))
        assert client.get(root, params={"after": page["next"]}, headers=one).json() == {
            "artists": [str(artist)],
            "next": None,
        }
        stop = {"subscribed": False, "expected": original["subscription_id"]}
        assert client.put(url, json=stop, headers=two).json()["subscription_id"] is None
        assert client.get(url, headers=one).json()["subscription_id"] is None
        again = client.put(url, json={"subscribed": True}, headers=one).json()
        assert again["subscription_id"] != original["subscription_id"]
        with pytest.raises(MusicError) as rejected:
            subscriptions.state(
                second, artist, subscribe=False, expected=UUID(original["subscription_id"])
            )
        assert rejected.value.status_code == 409
        assert client.get(url, headers=two).json() == again
        assert client.get(root, headers=foreign).json()["artists"] == []
        with admission.sessions() as s:
            assert s.scalar(select(JobRow)) is None
        subscriptions.state(other, artist, subscribe=True)
        with admission.sessions.begin() as s:
            for owner in (first.user_id, other.user_id):
                s.add(FollowPolicyRow(user_id=owner, enabled=True, provider="YouTube"))
        MusicAccountReset(admission.sessions).start(first, uuid4(), None)
        with admission.sessions() as s:
            assert s.scalars(select(ArtistSubscriptionRow.user_id)).all() == [other.user_id]
            assert s.scalars(select(FollowPolicyRow.user_id)).all() == [other.user_id]


def test_artist_subscription_upgrade_guard(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    previous = "0094_dispatch_pending"
    database_harness.upgrade(empty_database_name, previous)
    with database_harness.connect(empty_database_name) as conn:
        user = conn.execute(
            "INSERT INTO account.user_account(display_name) VALUES ('QA') RETURNING user_id"
        ).fetchone()
        assert user
        conn.commit()
    database_harness.upgrade(empty_database_name)
    with database_harness.connect(empty_database_name) as conn:
        assert not conn.execute("SELECT FROM discovery.artist_subscription").fetchall()
        conn.execute(
            "INSERT INTO discovery.artist_subscription(user_id,artist_mbid) VALUES (%s,%s)",
            (user[0], uuid4()),
        )
        conn.commit()
    with pytest.raises(DBAPIError, match="artist subscriptions exist"):
        database_harness.downgrade(empty_database_name, previous)
    with database_harness.connect(empty_database_name) as conn:
        # Refusal at 0095 must roll back the preceding DROP in 0096, too.
        assert conn.execute("SELECT version_num FROM alembic_version").fetchone() == (
            EXPECTED_MIGRATION_HEAD,
        )
        assert conn.execute("SELECT count(*) FROM playlist.wave_analysis").fetchone() == (0,)
        assert conn.execute("SELECT user_id FROM discovery.artist_subscription").fetchall() == [
            user
        ]
        conn.execute("DELETE FROM discovery.artist_subscription WHERE user_id=%s", (user[0],))
        conn.commit()
    database_harness.downgrade(empty_database_name, previous)
    database_harness.upgrade(empty_database_name)

"""Exercise recipient-bound personal Wave links against PostgreSQL and HTTP."""

from dataclasses import replace
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import (
    FriendshipRow,
    LibraryEntryRow,
    UserTrackRefRow,
    WaveShareRow,
)
from autplay.adapters.postgresql.models.catalog import RecordingRow
from autplay.adapters.postgresql.recommendations import SqlAlchemyRecommendationRuntime
from autplay.application.music_library import MusicLibraryService
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.application.social import SocialService
from autplay.domain.auth import Principal
from autplay.domain.recommendations import RecommendationInputSnapshot
from autplay.entrypoints.wave_share_http import create_wave_share_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from sqlalchemy import create_engine, delete, text
from sqlalchemy.orm import Session, sessionmaker
from starlette.testclient import TestClient

from .test_social_s1c import _principal

BASE = "/api/v1/social/wave-shares"


def _friend(session: Session, a: Principal, b: Principal, now: datetime) -> None:
    lower, higher = sorted((a.user_id, b.user_id))
    session.add(FriendshipRow(lower_user_id=lower, higher_user_id=higher, created_at=now))


def _recording(session: Session, user: Principal, title: str) -> UUID:
    track = UserTrackRefRow(user_id=user.user_id, raw_title=title, raw_artist=title)
    session.add(track)
    session.flush()
    session.add(
        LibraryEntryRow(
            user_id=user.user_id,
            user_track_ref_id=track.user_track_ref_id,
            source="SEARCH",
            availability_status="LOCAL",
        )
    )
    session.flush()
    recording = MusicLibraryService.prepare_in_transaction(
        session, user.user_id, track.user_track_ref_id
    )
    row = session.get(RecordingRow, recording)
    assert row is not None
    row.identity_status = "ACTIVE"
    return recording


@pytest.mark.parametrize("ending", ["revoke", "expire", "unfriend"])
def test_wave_link_approval_playback_and_revocation(database_url: str, ending: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    now = datetime.now(UTC)
    try:
        with sessions.begin() as session:
            owner = _principal(session, "Author", now)
            listener = _principal(session, "Invited friend", now)
            outsider = _principal(session, "Other friend", now)
            _friend(session, owner, listener, now)
            _friend(session, owner, outsider, now)
            private = _recording(session, owner, "Owner-exclusive")
            allowed = _recording(session, listener, "Listener library")

        runtime = SqlAlchemyRecommendationRuntime(sessions, snapshot_policy_version="3")

        def snapshot(user: UUID, at: datetime) -> RecommendationInputSnapshot:
            assert user == owner.user_id
            owner_inputs = runtime.preview_snapshot(user, at)
            listener_inputs = runtime.preview_snapshot(listener.user_id, at)
            assert [track.recording_id for track in owner_inputs.tracks] == [private]
            assert [track.recording_id for track in listener_inputs.tracks] == [allowed]
            # Model a common recording in the author's ranked catalogue while exercising
            # the real recipient library and the real CPU ranker.
            return replace(owner_inputs, tracks=owner_inputs.tracks + listener_inputs.tracks)

        ranker = RecommendationService(
            snapshots=runtime,
            traces=runtime,
            registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition("3")),
            ids=uuid4,
            clock=lambda: datetime.now(UTC),
            preview_snapshot=snapshot,
        )
        roles = {"owner": owner, "listener": listener, "outsider": outsider}

        def authenticate(request: Request) -> None:
            actor = roles.get(request.headers.get("Authorization", "").removeprefix("Bearer "))
            if actor is None:
                raise ApiError("invalid_access", "Sign in.", 401)
            request.state.principal = actor

        app = FastAPI()
        install_error_handlers(app)
        app.include_router(
            create_wave_share_router(
                SocialService(sessions, None), ranker.shared_wave, authenticated=authenticate
            ),
            prefix="/api/v1",
        )
        as_owner = {"Authorization": "Bearer owner"}
        as_listener = {"Authorization": "Bearer listener"}
        as_outsider = {"Authorization": "Bearer outsider"}
        with TestClient(app) as client:
            assert client.get(BASE).status_code == 401
            request = client.post(
                BASE,
                headers=as_listener,
                json={"friend_account_id": str(owner.user_id), "action": "request"},
            )
            assert request.status_code == 200
            result = request.json()
            assert result["state"] == "REQUESTED" and result["owner"] is False
            assert client.get(BASE, headers=as_owner).json()["shares"][0]["owner"] is True
            share_id = result["share_id"]
            resource = f"{BASE}/{share_id}"
            assert client.post(f"{resource}/play", headers=as_listener).status_code == 404
            assert (
                client.post(
                    f"{resource}/change", headers=as_listener, json={"action": "approve"}
                ).status_code
                == 404
            )

            approved = client.post(
                f"{resource}/change", headers=as_owner, json={"action": "approve"}
            ).json()
            assert approved["state"] == "ACTIVE"
            assert approved["share_id"] == share_id
            expiry = datetime.fromisoformat(approved["expires_at"])
            assert now + timedelta(days=7) <= expiry <= datetime.now(UTC) + timedelta(days=7)
            landing = client.get(f"{BASE}/open/{share_id}")
            assert landing.status_code == 200 and "Author" not in landing.text
            assert f"autplay://wave-share/{share_id}" in landing.text
            assert landing.headers["Referrer-Policy"] == "no-referrer"
            assert client.get(resource, headers=as_outsider).status_code == 404
            assert client.post(f"{resource}/play", headers=as_outsider).status_code == 404
            assert client.get(resource, headers=as_listener).json() == {
                "owner_display_name": "Author"
            }
            served = client.post(f"{resource}/play", headers=as_listener)
            assert served.headers["Cache-Control"] == "no-store"
            assert served.json() == {"items": [{"recording_id": str(allowed), "vault": False}]}
            with sessions.begin() as session:
                assert (
                    session.scalar(text("SELECT count(*) FROM ml.recommendation_input_snapshot"))
                    == 0
                )
                assert session.scalar(text("SELECT count(*) FROM ml.recommendation_request")) == 0

            if ending == "revoke":
                assert (
                    client.post(
                        f"{resource}/change", headers=as_owner, json={"action": "revoke"}
                    ).status_code
                    == 200
                )
            elif ending == "expire":
                with sessions.begin() as session:
                    row = session.get(WaveShareRow, UUID(share_id))
                    assert row is not None
                    row.created_at = now - timedelta(days=8)
                    row.expires_at = now - timedelta(days=1)
            else:
                with sessions.begin() as session:
                    session.execute(
                        delete(FriendshipRow).where(
                            FriendshipRow.lower_user_id == min(owner.user_id, listener.user_id),
                            FriendshipRow.higher_user_id == max(owner.user_id, listener.user_id),
                        )
                    )
                with sessions.begin() as session:
                    _friend(session, owner, listener, now)

            assert client.get(resource, headers=as_listener).status_code == 404
            assert client.post(f"{resource}/play", headers=as_listener).status_code == 404
            fresh = client.post(
                BASE,
                headers=as_owner,
                json={"friend_account_id": str(listener.user_id), "action": "share"},
            )
            assert fresh.status_code == 200
            assert fresh.json()["share_id"] != share_id
            assert client.post(f"{resource}/play", headers=as_listener).status_code == 404
    finally:
        engine.dispose()

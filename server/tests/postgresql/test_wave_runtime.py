"""Focused real PostgreSQL evidence for the durable Wave lifecycle."""

from __future__ import annotations

import base64
from datetime import UTC, datetime, timedelta
from typing import cast
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.models import (
    ArtistCreditRow,
    DeviceRow,
    RecordingRow,
    UserAccountRow,
)
from autplay.adapters.postgresql.shared_catalog import enable_bridge_catalog
from autplay.adapters.postgresql.wave import SqlAlchemyWaveService
from autplay.application.auth import AuthService
from autplay.domain.auth import AccountRole, InvalidAccessTokenError, Principal
from autplay.domain.wave import Availability, WaveConflict, WaveForbidden
from autplay.entrypoints.auth_http import bearer_authentication
from autplay.entrypoints.wave_http import create_wave_router
from autplay.runtime.http import install_error_handlers
from fastapi import FastAPI
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker
from starlette.testclient import TestClient

from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def _principal(session: Session, name: str) -> Principal:
    user_id, device_id = uuid4(), uuid4()
    session.add(UserAccountRow(user_id=user_id, display_name=name, role="USER", status="ACTIVE"))
    session.flush()
    session.add(
        DeviceRow(
            device_id=device_id,
            user_id=user_id,
            device_name=name,
            platform="ANDROID",
            app_version="p13",
        )
    )
    session.flush()
    return Principal(user_id, device_id, uuid4(), AccountRole.USER)


def test_wave_seeds_published_audio_and_keeps_manual_requests_in_order(database_url: str) -> None:
    engine, sessions, owner, track, _ = setup(database_url)
    try:
        variant = publish_audio(sessions, owner, track)
        with sessions.begin() as s:
            published = s.scalar(
                text("SELECT recording_id FROM vault.audio_variant WHERE audio_variant_id=:id"),
                {"id": variant},
            )
            assert published is not None
            s.execute(
                text(
                    "UPDATE vault.recording_canonical_variant "
                    "SET policy_version='acquisition-verified-upload-v1' "
                    "WHERE audio_variant_id=:id"
                ),
                {"id": variant},
            )
            assert enable_bridge_catalog(s) >= 1
            credit = ArtistCreditRow(display_name="Requests", normalized_name="requests")
            s.add(credit)
            s.flush()
            requests = [
                RecordingRow(
                    artist_credit_id=credit.artist_credit_id, title=title, normalized_title=title
                )
                for title in ("private", "programmed", "first", "second")
            ]
            s.add_all(requests)
            s.flush()
            private, programmed, first, second = [recording.recording_id for recording in requests]

        now = datetime.now(UTC)
        service = SqlAlchemyWaveService(sessions)
        room = service.create(owner, now, initial_recordings=(private, published, published))
        assert room.code
        assert [entry.recording_id for entry in room.queue] == [published]

        entry = room.queue[0]
        service.timing(room.room_id, owner, 0, 60, 25, 30, now)
        service.preflight(
            room.room_id,
            owner,
            entry.queue_entry_id,
            published,
            room.version,
            Availability.LOCAL,
            True,
            now,
        )
        assert service.start(
            room.room_id, owner, entry.queue_entry_id, published, room.version, 0, now
        )["started"]
        for kind, recording in (
            ("QUEUE", programmed),
            ("QUEUE_NEXT", first),
            ("QUEUE_NEXT", second),
        ):
            snapshot = service.snapshot(room.room_id, owner, now)
            service.command(
                room.room_id,
                owner,
                kind,
                str(recording),
                b"q" * 32,
                snapshot.version,
                snapshot.command_sequence,
                recording,
                now,
            )
        snapshot = service.snapshot(room.room_id, owner, now)
        assert [entry.recording_id for entry in snapshot.queue] == [
            published,
            first,
            second,
            programmed,
        ]
        assert [entry.position for entry in snapshot.queue] == [0, 1, 2, 3]
    finally:
        engine.dispose()


def test_wave_code_acl_and_idempotency(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    now = datetime(2026, 8, 17, tzinfo=UTC)
    try:
        with sessions.begin() as session:
            owner, member, stranger = (
                _principal(session, "wave-owner"),
                _principal(session, "wave-member"),
                _principal(session, "wave-stranger"),
            )
            credit = ArtistCreditRow(display_name="Wave Fixture", normalized_name="wave fixture")
            session.add(credit)
            session.flush()
            recording = RecordingRow(
                artist_credit_id=credit.artist_credit_id,
                title="Wave Recording",
                normalized_title="wave recording",
            )
            session.add(recording)
            session.flush()
            recording_id = recording.recording_id
        service = SqlAlchemyWaveService(sessions)
        room = service.create(owner, now, (member.user_id,))
        with pytest.raises(WaveForbidden):
            service.join(room.code, stranger, now)
        service.join(room.code, member, now)
        code_room = service.create(owner, now, allow_code_join=True)
        assert service.join(code_room.code, stranger, now).self_role == "MEMBER"
        assert service.snapshot(room.room_id, owner, now).host_user_id == owner.user_id
        queued = service.command(
            room.room_id,
            owner,
            "QUEUE",
            "queue-1",
            b"q" * 32,
            1,
            0,
            recording_id,
            now,
        )
        assert queued["sequence"] == 1
        assert (
            service.command(
                room.room_id,
                owner,
                "QUEUE",
                "queue-1",
                b"q" * 32,
                1,
                0,
                recording_id,
                now,
            )["idempotent"]
            is True
        )
        entry = service.snapshot(room.room_id, owner, now).queue[0]
        for principal in (owner, member):
            service.timing(room.room_id, principal, 1, 60, 25, 30, now)
        service.preflight(
            room.room_id,
            owner,
            entry.queue_entry_id,
            recording_id,
            2,
            Availability.LOCAL,
            True,
            now,
        )
        service.preflight(
            room.room_id,
            member,
            entry.queue_entry_id,
            recording_id,
            2,
            Availability.UNAVAILABLE,
            False,
            now,
        )
        assert (
            service.start(
                room.room_id,
                owner,
                entry.queue_entry_id,
                recording_id,
                2,
                1,
                now,
            )["started"]
            is False
        )
        for principal, availability in (
            (owner, Availability.LOCAL),
            (member, Availability.VAULT_STREAMABLE),
        ):
            service.timing(room.room_id, principal, 2, 60, 25, 30, now)
            service.preflight(
                room.room_id,
                principal,
                entry.queue_entry_id,
                recording_id,
                2,
                availability,
                True,
                now,
            )
        started = service.start(
            room.room_id,
            owner,
            entry.queue_entry_id,
            recording_id,
            2,
            2,
            now,
        )
        assert started["started"] is True
        assert started["effective_at"] is not None
        recovered_play = service.snapshot(room.room_id, member, now).playback_command
        assert recovered_play is not None
        assert recovered_play["kind"] == "PLAY"
        assert recovered_play["sequence"] == 3
        recovered_payload = recovered_play["payload"]
        assert isinstance(recovered_payload, dict)
        assert recovered_payload["effective_at"] == started["effective_at"]

        service.command(room.room_id, owner, "PAUSE", "pause-1", b"p" * 32, 2, 3, None, now)
        paused = service.snapshot(room.room_id, member, now)
        assert paused.playback_state == "PAUSED"
        assert paused.playback_command == {
            "sequence": 4,
            "kind": "PAUSE",
            "payload": {
                "queue_entry_id": str(entry.queue_entry_id),
                "recording_id": str(recording_id),
            },
        }

        service.command(room.room_id, owner, "QUEUE", "queue-2", b"r" * 32, 2, 4, recording_id, now)
        second_entry = service.snapshot(room.room_id, owner, now).queue[1]
        service.command(room.room_id, owner, "SKIP", "skip-1", b"s" * 32, 3, 5, None, now)
        next_intent = service.snapshot(room.room_id, member, now).playback_command
        assert next_intent is not None
        assert next_intent["payload"] == {
            "queue_entry_id": str(second_entry.queue_entry_id),
            "recording_id": str(recording_id),
        }
        # Preparing the next entry must not reuse the first entry's readiness.
        assert (
            service.start(
                room.room_id, owner, second_entry.queue_entry_id, recording_id, 3, 6, now
            )["started"]
            is False
        )
        for principal in (owner, member):
            service.timing(room.room_id, principal, 7, 60, 25, 30, now)
            service.preflight(
                room.room_id,
                principal,
                second_entry.queue_entry_id,
                recording_id,
                3,
                Availability.LOCAL,
                True,
                now,
            )
        assert (
            service.start(
                room.room_id, owner, second_entry.queue_entry_id, recording_id, 3, 7, now
            )["started"]
            is True
        )

        service.transfer_host(room.room_id, owner, member.device_id, now)
        with pytest.raises(WaveForbidden):
            service.close(room.room_id, owner, now)
        service.close(room.room_id, member, now)
        with sessions.begin() as session:
            lifecycle = list(
                session.execute(
                    text(
                        "SELECT command_sequence,command_kind FROM wave.command "
                        "WHERE room_id=:room AND command_kind IN ('TRANSFER','CLOSE') "
                        "ORDER BY command_sequence"
                    ),
                    {"room": room.room_id},
                ).tuples()
            )
        assert lifecycle == [(9, "TRANSFER"), (10, "CLOSE")]
    finally:
        engine.dispose()


def test_wave_host_loss_leave_policy_and_expiry(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    now = datetime(2026, 8, 17, tzinfo=UTC)
    try:
        with sessions.begin() as session:
            owner = _principal(session, "wave-recovery-owner")
            member = _principal(session, "wave-recovery-member")
        service = SqlAlchemyWaveService(sessions)
        room = service.create(owner, now, (member.user_id,))
        service.join(room.code, member, now)
        with pytest.raises(WaveConflict):
            service.leave(room.room_id, owner, now)

        with sessions.begin() as session:
            session.execute(
                text(
                    "UPDATE wave.member SET last_present_at=:stale "
                    "WHERE room_id=:room AND device_id=:device"
                ),
                {
                    "stale": now,
                    "room": room.room_id,
                    "device": owner.device_id,
                },
            )
        service.snapshot(room.room_id, member, now + timedelta(seconds=31))
        recovered = service.snapshot(room.room_id, member, now + timedelta(seconds=62))
        assert recovered.host_user_id == member.user_id
        assert recovered.room_epoch == 2

        expiring = service.create(owner, now)
        assert service.expire_due(now + timedelta(hours=6, seconds=1)) >= 1
        with sessions.begin() as session:
            terminal = session.execute(
                text("SELECT state,command_sequence FROM wave.room WHERE room_id=:room"),
                {"room": expiring.room_id},
            ).one()
            command = session.execute(
                text(
                    "SELECT command_kind FROM wave.command WHERE room_id=:room "
                    "ORDER BY command_sequence DESC LIMIT 1"
                ),
                {"room": expiring.room_id},
            ).scalar_one()
        assert terminal == ("EXPIRED", 1)
        assert command == "EXPIRE"
    finally:
        engine.dispose()


def test_wave_transfer_targets_exclude_stale_and_revoked_devices(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    now = datetime(2026, 8, 17, tzinfo=UTC)
    try:
        with sessions.begin() as session:
            owner = _principal(session, "wave-transfer-owner")
            member = _principal(session, "wave-transfer-member")
            revoked = _principal(session, "wave-transfer-revoked")
        service = SqlAlchemyWaveService(sessions)
        room = service.create(owner, now, (member.user_id, revoked.user_id))
        service.join(room.code, member, now)
        service.join(room.code, revoked, now)

        targets = service.snapshot(room.room_id, owner, now).host_transfer_targets
        assert {(target.device_id, target.device_name) for target in targets} == {
            (member.device_id, "wave-transfer-member"),
            (revoked.device_id, "wave-transfer-revoked"),
        }

        observed_after_presence_timeout = now + timedelta(seconds=31)
        with sessions.begin() as session:
            session.execute(
                text("UPDATE account.device SET revoked_at=:now WHERE device_id=:device"),
                {"now": now, "device": revoked.device_id},
            )

        assert (
            service.snapshot(
                room.room_id, owner, observed_after_presence_timeout
            ).host_transfer_targets
            == ()
        )
        with pytest.raises(WaveForbidden):
            service.transfer_host(
                room.room_id, owner, member.device_id, observed_after_presence_timeout
            )
        with pytest.raises(WaveForbidden):
            service.transfer_host(
                room.room_id, owner, revoked.device_id, observed_after_presence_timeout
            )
    finally:
        engine.dispose()


JPEG_A = (
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwg"
    "JC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAADAAQBAREA/8QAFAABAAAAAAAAAAAAAAAA"
    "AAAAB//EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AF3//2Q=="
)


JPEG_B = (
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAgGBgcGBQgHBwcJCQgKDBQNDAsLDBkSEw8UHRofHh0aHBwg"
    "JC4nICIsIxwcKDcpLDAxNDQ0Hyc5PTgyPC4zNDL/wAALCAADAAQBAREA/8QAFAABAAAAAAAAAAAAAAAA"
    "AAAABv/EABQQAQAAAAAAAAAAAAAAAAAAAAD/2gAIAQEAAD8AcP/Z"
)


def test_room_photo_http_requires_joined_account_and_removes_shared_copy(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    now = datetime.now(UTC)
    with sessions.begin() as s:
        accounts = {name: _principal(s, name) for name in ("owner", "member", "outsider")}

    class Auth:
        def authenticate_access(self, token: str) -> Principal:
            if token not in accounts:
                raise InvalidAccessTokenError()
            return accounts[token]

    auth = Auth()
    service = SqlAlchemyWaveService(sessions)
    room = service.create(accounts["owner"], now, (accounts["member"].user_id,))
    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_wave_router(
            service, authenticated=bearer_authentication(cast(AuthService, auth)), auth_service=auth
        )
    )
    base = f"/wave/rooms/{room.room_id}"
    url, listing = base + "/profile-photo", base + "/profile-photos"
    owner = {"Authorization": "Bearer owner", "Content-Type": "image/jpeg"}
    member = {"Authorization": "Bearer member", "Content-Type": "image/jpeg"}
    outsider = {"Authorization": "Bearer outsider", "Content-Type": "image/jpeg"}
    guest = {"X-AutPlay-Guest-Capability": "fixture"}
    first = base64.b64decode(JPEG_A)
    replacement = base64.b64decode(JPEG_B)
    try:
        with TestClient(app) as client:
            assert client.get(listing, headers=owner).json()["photos"] == []
            assert client.put(url, headers=member, content=first).status_code == 404
            assert client.get(listing, headers=guest).status_code == 401
            assert (
                client.get(listing.replace("/wave/", "/wave/guest/"), headers=guest).status_code
                == 404
            )
            assert client.put(url, headers=owner, content=first).status_code == 204
            service.join(room.code, accounts["member"], now)
            fetched = client.get(listing, headers=member)
            assert fetched.json()["photos"] == [
                {
                    "device_id": str(accounts["owner"].device_id),
                    "display_name": "owner",
                    "jpeg_base64": JPEG_A,
                }
            ]
            assert "no-store" in fetched.headers["cache-control"]
            conditional = {"If-None-Match": fetched.headers["etag"]}
            assert client.get(listing, headers=member | conditional).status_code == 304
            assert client.get(listing, headers=outsider | conditional).status_code == 404
            assert client.delete(url, headers=outsider).status_code == 404
            assert client.put(url, headers=owner, content=replacement).status_code == 204
            changed = client.get(listing, headers=member | conditional)
            assert changed.json()["photos"][0]["jpeg_base64"] == JPEG_B
            assert changed.headers["etag"] != fetched.headers["etag"]
            assert client.put(url, headers=owner, content=b"x" * 32769).status_code == 413
            assert client.put(url, headers=owner, content=first[:-2]).status_code == 422
            with sessions.begin() as s:
                s.execute(
                    text(
                        "INSERT INTO social.user_block(blocker_user_id,blocked_user_id) "
                        "VALUES(:a,:b)"
                    ),
                    {"a": accounts["owner"].user_id, "b": accounts["member"].user_id},
                )
            assert client.get(listing, headers=member).json()["photos"] == []
            assert client.delete(url, headers=owner).status_code == 204
            assert client.put(url, headers=member, content=first).status_code == 204
            service.leave(room.room_id, accounts["member"], now)
            assert client.get(listing, headers=member | conditional).status_code == 404
            with sessions.begin() as s:
                s.execute(
                    text(
                        "UPDATE social.user_block SET unblocked_at=:now WHERE blocker_user_id=:id"
                    ),
                    {"now": now, "id": accounts["owner"].user_id},
                )
            service.join(room.code, accounts["member"], now)
            assert client.get(listing, headers=member).json()["photos"] == []
            assert client.put(url, headers=owner, content=first).status_code == 204
            service.close(room.room_id, accounts["owner"], now)
            assert client.get(listing, headers=owner | conditional).status_code == 404
            another = service.create(accounts["owner"], now)
            service.set_profile_photo(another.room_id, accounts["owner"], first, now)
            assert service.expire_due(now + timedelta(hours=7)) >= 1
            assert (
                client.get(
                    f"/wave/rooms/{another.room_id}/profile-photos", headers=owner
                ).status_code
                == 404
            )
    finally:
        engine.dispose()

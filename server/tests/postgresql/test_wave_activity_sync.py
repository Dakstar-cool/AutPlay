"""Owner-scoped wave outcomes shared by the listening journal and portable account history."""

import hashlib
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import FastAPI, Request
from psycopg.types.json import Jsonb
from sqlalchemy import func, select
from sqlalchemy.exc import DBAPIError
from starlette.testclient import TestClient

from autplay.adapters.postgresql.models import (
    DeviceEventInboxRow,
    ListeningEventRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.variation_skips import variation_counts
from autplay.application.portable_account import PortableAccountService
from autplay.application.portable_account_data import (
    PortableAccountDataService,
    validate_portable_record,
)
from autplay.application.sync import SyncService
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.profile_pairing import ProfilePairingError
from autplay.entrypoints.portable_account_http import create_portable_account_router

from .conftest import DatabaseHarness
from .test_portable_account_data import EPOCH, _listening
from .test_portable_accounts import binding_body, passport, proof, services
from .test_sync_runtime import _bind, _event, _rehash


def _devices(account: PortableAccountService) -> tuple[Principal, Principal]:
    root = ec.generate_private_key(ec.SECP256R1())
    owner = uuid4()

    def bind(kind: str, **credentials: Any) -> Principal:
        command = binding_body(
            account.challenge(kind, "test-source", **credentials),
            ec.generate_private_key(ec.SECP256R1()),
        )
        result = account.complete(command, proof(root, command))
        return Principal(
            owner, UUID(str(result["device_id"])), UUID(str(result["session_id"])), AccountRole.USER
        )

    return bind("REGISTER", document=passport(root, owner)), bind("LOGIN", login="portable_test")


@pytest.mark.parametrize(
    ("origin", "category"),
    [
        ("WAVE", "happy"),
        ("RECOMMENDED", "happy"),
        ("WAVE", "mix_reading_one"),
        ("WAVE", "rock"),
        ("RECOMMENDED", "genre_other"),
    ],
)
def test_portable_wave_outcome_is_opt_in_replay_safe_and_excludable(
    database_url: str, tmp_path: Path, origin: str, category: str
) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        sender, receiver = _devices(account)
        assert sender.device_id != receiver.device_id
        data = PortableAccountDataService(account.sessions)
        activity = {
            "id": category,
            "session_id": str(uuid4()),
            "metadata_revision": None,
            "end_reason": "AUTO",
        }
        original = _listening(uuid4(), uuid4(), datetime.now(UTC) - timedelta(minutes=5))
        original["document"].update(event_origin=origin, wave_activity=activity)
        owner = str(sender.user_id)
        batch = {"account_id": owner, "records": [original]}

        def authenticated(request: Request) -> None:
            request.state.principal = sender if request.method == "POST" else receiver

        app = FastAPI()
        app.include_router(create_portable_account_router(account, authenticated=authenticated))
        path = "/portable-accounts/records"
        capability = "X-AutPlay-Wave-Activity"
        modern = {capability: "1", "X-AutPlay-Wave-Mixes": "1", "X-AutPlay-Wave-Contexts": "1"}
        with TestClient(app) as client:
            empty = client.get(path, headers={capability: "1"})
            assert empty.headers[capability] == "1" and empty.json()["records"] == []
            assert client.post(path, json=batch).status_code == 200
            for source in ("records", "history"):
                old = client.get(
                    path, params={"source": source}, headers={"X-AutPlay-Liked-At-Ms": "1"}
                )
                previous = client.get(path, params={"source": source}, headers={capability: "1"})
                new = client.get(path, params={"source": source}, headers=modern)
                assert previous.json() == (new.json() if category == "happy" else old.json())
                assert old.status_code == new.status_code == 200
                assert capability not in old.headers and new.headers[capability] == "1"
                assert old.json()["cursor"] == new.json()["cursor"]
                (legacy,) = old.json()["records"]
                assert "wave_activity" not in legacy["document"]
                assert new.json()["records"] == [original]
                # An old receiver may relay the same listen without its new field.
                data.put(receiver, {"account_id": owner, "records": [legacy]})
                assert client.post(path, json=batch).status_code == 200
                assert (
                    client.get(path, params={"source": source}, headers=modern).json() == new.json()
                )

            changed = dict(original["document"], wave_activity=dict(activity, id="sad"))
            with pytest.raises(ProfilePairingError, match="account_record_identity_conflict"):
                data.put(
                    receiver, {"account_id": owner, "records": [dict(original, document=changed)]}
                )
            legacy["document"]["excluded_from_taste"] = True
            data.put(receiver, {"account_id": owner, "records": [legacy]})
            data.put(sender, batch)
            for source in ("records", "history"):
                assert data.get(receiver, source, EPOCH, UUID(int=0))["records"] == [legacy]
    finally:
        engine.dispose()


@pytest.mark.parametrize("portable_first", [False, True])
@pytest.mark.parametrize(
    ("reason", "category"),
    [
        ("MANUAL_NEXT", "sleep"),
        ("SLEEP_TIMER", "sleep"),
        ("AUTO", "sleep"),
        ("AUTO", "electronic"),
        ("MANUAL_NEXT", "mix_groove_one"),
    ],
)
def test_journal_and_portable_copies_share_the_same_skip(
    database_url: str, tmp_path: Path, portable_first: bool, reason: str, category: str
) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        sender, receiver = _devices(account)
        sync = SyncService(engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
        body = _bind(sync, sender, uuid4())
        peer_body = _bind(sync, receiver, uuid4())
        track, event_id = uuid4(), uuid4()
        data = PortableAccountDataService(account.sessions)
        with data.sessions.begin() as session:
            session.add(
                UserTrackRefRow(user_track_ref_id=track, user_id=sender.user_id, raw_title="Wave")
            )
        activity = {
            "id": category,
            "session_id": str(uuid4()),
            "metadata_revision": 23,
            "end_reason": reason,
        }
        original = _listening(event_id, track, datetime.now(UTC) - timedelta(minutes=1))
        played = 180000 if reason == "AUTO" else 2000
        original["document"].update(event_origin="WAVE", wave_activity=activity, played_ms=played)
        # A local import can use its adopted UUID. A projected track has a profile-local UUID.
        local_id = (
            UUID(
                bytes=hashlib.md5(
                    f"{body['server_profile_id']}:{track}".encode(), usedforsecurity=False
                ).digest(),
                version=3,
            )
            if portable_first
            else track
        )
        payload: dict[str, object] = {
            "interaction_type": "LISTENING_EVENT_RECORDED",
            "local_user_track_ref_id": str(local_id),
            "server_user_track_ref_id": None,
            "recording_id": None,
            "played_ms": played,
            "completion_ratio": played / 180000,
            "track_duration_ms": 180000,
            "started_at_ms": original["document"]["started_at_ms"],
            "event_origin": "WAVE",
            "wave_activity": activity,
            "variation_surface": "personal_wave",
            "variation_kind": "REMIX",
            "explicit_feedback": "NONE",
            "context": "GENERAL",
            "excluded_from_taste": False,
        }

        def push(sequence: int, identity: UUID, fields: dict[str, object]) -> str:
            event = _event(
                sender, identity, sequence, "LISTENING_EVENT_RECORDED", "LISTENING_EVENT", fields
            )
            event["server_profile_id"] = body["server_profile_id"]
            _rehash(event)
            command = dict(body, events=[event])
            ack = sync.push(sender, command, uuid4())["acks"][0]
            assert sync.push(sender, command, uuid4())["acks"][0]["outcome"] == "DUPLICATE"
            return str(ack["outcome"])

        batch = {"account_id": str(sender.user_id), "records": [original]}
        if portable_first:
            data.put(sender, batch)
        assert push(1, event_id, payload) == "APPLIED"
        assert push(2, uuid4(), dict(payload, excluded_from_taste=True)) == "REJECTED"
        assert push(3, uuid4(), dict(payload, event_origin="ORGANIC")) == "REJECTED"
        assert (
            push(4, uuid4(), dict(payload, wave_activity=dict(activity, id="bedtime")))
            == "REJECTED"
        )
        page = sync.pull(receiver, peer_body)
        (received,) = page["events"]
        assert received["payload"] == dict(payload, server_user_track_ref_id=str(track))
        assert not sync.pull(receiver, dict(peer_body, cursor=page["next_cursor"]))["events"]

        def one_record(source: str) -> dict[str, Any]:
            records = data.get(receiver, source, EPOCH, UUID(int=0))["records"]
            assert isinstance(records, list) and len(records) == 1
            (item,) = records
            assert isinstance(item, dict)
            return item

        assert data.get(receiver, "tastes", EPOCH, UUID(int=0))["records"] == []
        record = one_record("history")
        assert record["document"]["wave_activity"] == activity
        if not portable_first:
            # A legacy relay is the first device to normalize journal-only history.
            del record["document"]["wave_activity"]
            data.put(receiver, {"account_id": str(sender.user_id), "records": [record]})
            assert one_record("records")["document"]["wave_activity"] == activity
        data.put(sender, batch)
        for source in ("history", "records"):
            record = one_record(source)
            assert record["record_id"] == str(event_id)
            assert record["document"]["wave_activity"] == activity
        with data.sessions() as session:
            assert variation_counts(session, sender.user_id, datetime.now(UTC)) == []
            assert session.scalar(select(func.count()).select_from(ListeningEventRow)) == 1
            inbox = session.get(DeviceEventInboxRow, event_id)
            assert inbox is not None and inbox.payload == payload
            assert payload["server_user_track_ref_id"] is None
    finally:
        engine.dispose()


@pytest.mark.parametrize("with_activity", [False, True])
def test_downgrade_protects_portable_wave(
    database_harness: DatabaseHarness, database_name: str, with_activity: bool
) -> None:
    owner = uuid4()
    record = _listening(uuid4(), uuid4(), datetime.now(UTC) - timedelta(minutes=5))
    record["document"]["event_origin"] = "WAVE"
    if with_activity:
        record["document"]["wave_activity"] = {
            "id": "happy",
            "session_id": str(uuid4()),
            "metadata_revision": None,
            "end_reason": "AUTO",
        }
    record_id, kind, document, digest = validate_portable_record(record)
    with database_harness.connect(database_name) as connection:
        connection.execute(
            "INSERT INTO account.user_account (user_id,display_name,role) "
            "VALUES (%s,'Wave fixture','OWNER')",
            (owner,),
        )
        connection.execute(
            "INSERT INTO account.portable_record "
            "(user_id,record_id,kind,document,content_hash,created_at,updated_at) "
            "VALUES (%s,%s,%s,%s,%s,now(),now())",
            (owner, record_id, kind, Jsonb(document), digest),
        )
        connection.commit()

    previous = "0089_account_music_reset"
    if with_activity:
        with pytest.raises(DBAPIError, match="portable wave activity exists") as error:
            database_harness.downgrade(database_name, previous)
        assert getattr(error.value.orig, "sqlstate", None) == "23514"
    else:
        database_harness.downgrade(database_name, previous)
    with database_harness.connect(database_name) as connection:
        head = connection.execute("SELECT version_num FROM public.alembic_version").fetchone()
        assert head == (("0095_artist_subscription" if with_activity else previous),)
        saved = connection.execute(
            "SELECT document,content_hash FROM account.portable_record "
            "WHERE user_id=%s AND record_id=%s",
            (owner, record_id),
        ).fetchone()
        assert saved == (document, digest)

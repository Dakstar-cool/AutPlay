"""F01 uses its own cursor, never a playable projection on legacy devices."""

import json
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.models import PlaylistEntryRow, PlaylistRow, UserTrackRefRow
from autplay.application.portable_account_data import validate_portable_record
from autplay.entrypoints.portable_account_http import create_portable_account_router
from fastapi import FastAPI, Request
from psycopg.types.json import Jsonb
from sqlalchemy import func, select
from sqlalchemy.exc import DBAPIError
from starlette.testclient import TestClient

from .conftest import DatabaseHarness
from .test_portable_accounts import services
from .test_wave_activity_sync import _devices

CASES = (
    Path(__file__).resolve().parents[3]
    / "tests/fixtures/portable-account/v1/moment-record-cases.json"
)


def test_two_clients_keep_moments_out_of_legacy_lists(database_url: str, tmp_path: Path) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        sender, receiver = _devices(account)
        assert sender.device_id != receiver.device_id

        def authenticate(request: Request) -> None:
            request.state.principal = sender if request.method == "POST" else receiver

        app = FastAPI()
        app.include_router(create_portable_account_router(account, authenticated=authenticate))
        path = "/portable-accounts/records"
        moments = {"source": "moments_v1"}
        playlist, first, second, vault = json.loads(CASES.read_text(encoding="utf-8"))["valid"]
        owner = str(sender.user_id)
        ordinary = {
            "record_id": str(uuid4()),
            "kind": "PLAYLIST",
            "document": {
                "version": 1,
                "updated_at_ms": 12500,
                "name": "Ordinary",
                "description": None,
                "deleted": False,
            },
        }
        with TestClient(app) as client:
            response = client.get(path)
            assert response.headers["X-AutPlay-Moments"] == "1"
            # Child before parent, two ranges of the same version, and a Vault reference.
            batch = {"account_id": owner, "records": [first, ordinary, playlist, second, vault]}
            assert client.post(path, json=batch).status_code == 200
            assert client.get(path).json()["records"] == [ordinary]
            for source in ("playlist_entries", "artist_preferences"):
                assert client.get(path, params={"source": source}).json()["records"] == []
            native = client.get(path, params={"source": "playlists"}).json()["records"]
            assert len(native) == 1 and native[0]["document"]["name"] == "Ordinary"
            page = client.get(path, params=moments).json()
            assert page["records"] == [first, playlist, second, vault]
            cursor = page["cursor"]
            edited = dict(
                first, document=dict(first["document"], start_ms=76000, updated_at_ms=99_000)
            )
            removed = dict(
                second, document=dict(second["document"], deleted=True, updated_at_ms=98_000)
            )
            renamed = dict(
                playlist,
                document=dict(
                    playlist["document"], name="Rock", mode="INTERVAL", updated_at_ms=99_000
                ),
            )
            updates = [renamed, removed, edited]
            assert (
                client.post(path, json={"account_id": owner, "records": updates}).status_code == 200
            )
            # A stale retry must not restore a tombstone or roll back independent edits.
            assert client.post(path, json=batch).status_code == 200
            after = dict(moments, after_time=cursor["time"], after_id=cursor["id"])
            assert client.get(path, params=after).json()["records"] == updates
            assert client.get(path).json()["records"] == [ordinary]
        with account.sessions() as session:
            assert session.scalar(select(func.count()).select_from(PlaylistRow)) == 1
            assert session.scalar(select(func.count()).select_from(PlaylistEntryRow)) == 0
            assert session.scalar(select(func.count()).select_from(UserTrackRefRow)) == 0
    finally:
        engine.dispose()


def test_upgrade_preserves_ordinary_record_and_refuses_lossy_downgrade(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    name = empty_database_name
    previous = "0097_wave_answers"
    database_harness.upgrade(name, previous)
    owner = uuid4()
    ordinary = {
        "record_id": str(uuid4()),
        "kind": "PLAYLIST",
        "document": {
            "version": 1,
            "updated_at_ms": 12500,
            "name": "Ordinary",
            "description": None,
            "deleted": False,
        },
    }
    insert = (
        "INSERT INTO account.portable_record "
        "(user_id,record_id,kind,document,content_hash,created_at,updated_at) "
        "VALUES (%s,%s,%s,%s,%s,now(),now())"
    )
    with database_harness.connect(name) as conn:
        conn.execute(
            "INSERT INTO account.user_account (user_id,display_name) VALUES (%s,'Owner')", (owner,)
        )
        identifier, kind, document, digest = validate_portable_record(ordinary)
        conn.execute(insert, (owner, identifier, kind, Jsonb(document), digest))
        conn.commit()
    database_harness.upgrade(name)
    with database_harness.connect(name) as conn:
        row = conn.execute("SELECT document FROM account.portable_record").fetchone()
        assert row == (ordinary["document"],)
        for record in json.loads(CASES.read_text(encoding="utf-8"))["valid"]:
            identifier, kind, document, digest = validate_portable_record(record)
            conn.execute(insert, (owner, identifier, kind, Jsonb(document), digest))
        conn.commit()
    with pytest.raises(DBAPIError, match="portable_record_kind_check"):
        database_harness.downgrade(name, previous)
    with database_harness.connect(name) as conn:
        row = conn.execute("SELECT count(*) FROM account.portable_record").fetchone()
        assert row == (5,)

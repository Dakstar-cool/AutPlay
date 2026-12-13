"""Downgrade safety and wire compatibility for the optional time of a like."""

from __future__ import annotations

from pathlib import Path
from typing import Any
from uuid import UUID, uuid4, uuid5

import pytest
from autplay.application.portable_account_data import validate_portable_record
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.portable_account_http import create_portable_account_router
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi import FastAPI, Request
from psycopg.errors import CheckViolation
from psycopg.types.json import Jsonb
from sqlalchemy.exc import DBAPIError
from starlette.testclient import TestClient

from .conftest import DatabaseHarness
from .test_portable_accounts import binding_body, passport, proof, services

LIKED_AT_MS = 1_577_836_800_000


def _like(owner: UUID, track: UUID) -> dict[str, Any]:
    return {
        "record_id": str(uuid5(owner, f"autplay:portable-preference:v1:{track}")),
        "kind": "PREFERENCE",
        "document": {
            "version": 1,
            "track_key": str(track),
            "title": "Favorite",
            "artist": None,
            "preference": "LIKED",
            "excluded_from_taste": False,
            "rating": None,
            "liked_at_ms": LIKED_AT_MS,
            "updated_at_ms": LIKED_AT_MS + 1000,
        },
    }


def test_legacy_like_upgrade_keeps_unknown_date_and_guards_future_edits(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    database_harness.downgrade(database_name, "0089_account_music_reset")
    owner, track = uuid4(), uuid4()
    with database_harness.connect(database_name) as connection:
        connection.execute(
            "INSERT INTO account.user_account (user_id,display_name,role) "
            "VALUES (%s,'Upgrade fixture','OWNER')",
            (owner,),
        )
        connection.execute(
            "INSERT INTO library.user_track_ref (user_track_ref_id,user_id,raw_title) "
            "VALUES (%s,%s,'Existing track')",
            (track, owner),
        )
        connection.execute(
            "INSERT INTO library.user_track_preference "
            "(user_track_ref_id,preference,rating,excluded_from_taste) VALUES (%s,'LIKED',4,true)",
            (track,),
        )
        connection.commit()
    database_harness.upgrade(database_name, "0090_track_liked_at")
    with database_harness.connect(database_name) as connection:
        row = connection.execute(
            "SELECT preference,rating,excluded_from_taste,liked_at_ms "
            "FROM library.user_track_preference WHERE user_track_ref_id=%s",
            (track,),
        ).fetchone()
        assert row == ("LIKED", 4, True, None)
        change = (
            "UPDATE library.user_track_preference SET preference=%s,liked_at_ms=%s "
            "WHERE user_track_ref_id=%s"
        )
        for preference, value in (
            ("NEUTRAL", 0),
            ("DISLIKED", LIKED_AT_MS),
            ("LIKED", -1),
            ("LIKED", 8_640_000_000_000_001),
        ):
            with pytest.raises(CheckViolation) as failure, connection.transaction():
                connection.execute(change, (preference, value, track))
            assert failure.value.diag.constraint_name == "user_track_preference_check"
        for value in (0, 8_640_000_000_000_000):
            assert connection.execute(change, ("LIKED", value, track)).rowcount == 1
        assert connection.execute(change, ("NEUTRAL", None, track)).rowcount == 1


@pytest.mark.parametrize("storage", ["library", "portable"])
def test_downgrade_refuses_saved_like_dates(
    database_harness: DatabaseHarness, database_name: str, storage: str
) -> None:
    owner, track = uuid4(), uuid4()
    with database_harness.connect(database_name) as connection:
        before = connection.execute("SELECT version_num FROM public.alembic_version").fetchone()
        connection.execute(
            "INSERT INTO account.user_account (user_id,display_name,role) "
            "VALUES (%s,'Like fixture','OWNER')",
            (owner,),
        )
        if storage == "library":
            connection.execute(
                "INSERT INTO library.user_track_ref (user_track_ref_id,user_id,raw_title) "
                "VALUES (%s,%s,'Favorite')",
                (track, owner),
            )
            connection.execute(
                "INSERT INTO library.user_track_preference "
                "(user_track_ref_id,preference,liked_at_ms) VALUES (%s,'LIKED',%s)",
                (track, LIKED_AT_MS),
            )
        else:
            record_id, kind, document, digest = validate_portable_record(_like(owner, track))
            connection.execute(
                "INSERT INTO account.portable_record "
                "(user_id,record_id,kind,document,content_hash,created_at,updated_at) "
                "VALUES (%s,%s,%s,%s,%s,now(),now())",
                (owner, record_id, kind, Jsonb(document), digest),
            )
        connection.commit()

    with pytest.raises(DBAPIError, match="track like dates exist"):
        database_harness.downgrade(database_name, "0089_account_music_reset")
    with database_harness.connect(database_name) as connection:
        after = connection.execute("SELECT version_num FROM public.alembic_version").fetchone()
        assert before is not None and after == before
        if storage == "library":
            saved = connection.execute(
                "SELECT liked_at_ms FROM library.user_track_preference WHERE user_track_ref_id=%s",
                (track,),
            ).fetchone()
        else:
            saved = connection.execute(
                "SELECT (document->>'liked_at_ms')::bigint FROM account.portable_record "
                "WHERE user_id=%s",
                (owner,),
            ).fetchone()
        assert saved == (LIKED_AT_MS,)


def test_http_like_date_is_opt_in_for_legacy_clients(database_url: str, tmp_path: Path) -> None:
    engine, account, _ = services(database_url, tmp_path)
    try:
        owner = uuid4()
        root = ec.generate_private_key(ec.SECP256R1())
        command = binding_body(
            account.challenge("REGISTER", "test-source", document=passport(root, owner)),
            ec.generate_private_key(ec.SECP256R1()),
        )
        result = account.complete(command, proof(root, command))
        actor = Principal(
            owner, UUID(str(result["device_id"])), UUID(str(result["session_id"])), AccountRole.USER
        )

        def authenticated(request: Request) -> None:
            request.state.principal = actor

        app = FastAPI()
        app.include_router(create_portable_account_router(account, authenticated=authenticated))
        path = "/portable-accounts/records"
        supports_dates = {"X-AutPlay-Liked-At-Ms": "1"}
        original = _like(owner, uuid4())
        with TestClient(app) as client:
            batch = {"account_id": str(owner), "records": [original]}
            assert client.post(path, json=batch).status_code == 200
            for source in ("records", "preferences"):
                legacy = client.get(path, params={"source": source})
                current = client.get(path, params={"source": source}, headers=supports_dates)
                assert legacy.status_code == current.status_code == 200
                assert legacy.headers["cache-control"] == "no-store"
                assert legacy.json()["cursor"] == current.json()["cursor"]
                (old_record,) = legacy.json()["records"]
                (new_record,) = current.json()["records"]
                assert new_record["document"].pop("liked_at_ms") == LIKED_AT_MS
                assert new_record == old_record

            # Editing a taste setting with the old strict codec must not erase the date.
            edit = client.get(path).json()["records"][0]
            edit["document"]["updated_at_ms"] += 1
            edit["document"]["excluded_from_taste"] = True
            response = client.post(path, json={"account_id": str(owner), "records": [edit]})
            assert response.status_code == 200
            synced = client.get(path, headers=supports_dates).json()["records"][0]["document"]
            assert synced["excluded_from_taste"] is True
            assert synced["liked_at_ms"] == LIKED_AT_MS
    finally:
        engine.dispose()

"""Upgrade populated metadata and deliver exclusions independently of both legacy streams."""

from __future__ import annotations

from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, cast
from uuid import UUID, uuid4, uuid5

import pytest
from autplay.application.music_account_reset import MusicAccountReset, music_reset_journal_epoch
from autplay.application.portable_account_data import PortableAccountDataService
from autplay.domain.profile_pairing import ProfilePairingError
from cryptography.hazmat.primitives.asymmetric import ec
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .test_portable_account_data import EPOCH, _register
from .test_portable_account_privacy import _identity
from .test_social_s1c import _device_principal, _principal

PREVIOUS = "0097_wave_answers"


def test_exclusion_upgrade_preserves_cursors_and_rejects_lossy_downgrade(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    name = empty_database_name
    database_harness.upgrade(name, PREVIOUS)
    query = "SELECT * FROM account.portable_record ORDER BY updated_at, record_id"
    with database_harness.connect(name) as conn:
        conn.execute("""
            WITH owner AS (
                INSERT INTO account.user_account (display_name, role)
                VALUES ('Exclusion owner', 'OWNER') RETURNING user_id
            )
            INSERT INTO account.portable_record
                (user_id,record_id,kind,document,content_hash,created_at,updated_at)
            SELECT user_id, uuidv7(), kind, '{}', sha256('test'), now(), now()
            FROM owner CROSS JOIN (VALUES ('ARTIST_PREFERENCE'), ('PLAYLIST')) kinds(kind)
        """)
        before = conn.execute(query).fetchall()
        conn.commit()
    database_harness.upgrade(name)
    with database_harness.connect(name) as conn:
        assert conn.execute(query).fetchall() == before
        conn.execute(
            "INSERT INTO account.portable_record "
            "(user_id,record_id,kind,document,content_hash,created_at,updated_at) "
            "VALUES (%s,uuidv7(),'ARTIST_EXCLUSION','{}',sha256('test'),now(),now())",
            (before[0][0],),
        )
        after = conn.execute(query).fetchall()
        conn.commit()
    with pytest.raises(DBAPIError, match="portable_record_kind_check"):
        database_harness.downgrade(name, PREVIOUS)
    with database_harness.connect(name) as conn:
        assert conn.execute(query).fetchall() == after


def test_conflict_echo_replay_cursor_and_old_pages(database_url: str, tmp_path: Path) -> None:
    owner, artist = uuid4(), f"mb:{uuid4()}"
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), owner, tmp_path
    )
    record_id = str(uuid5(owner, "artist-exclusion:" + artist))

    def exclusion(counter: int, excluded: bool) -> dict[str, Any]:
        return {
            "kind": "ARTIST_EXCLUSION",
            "record_id": record_id,
            "document": {
                "version": 1,
                "artist_id": artist,
                "excluded": excluded,
                "counter": counter,
            },
        }

    def send(record: dict[str, Any]) -> dict[str, object]:
        return data.put(actor, {"account_id": str(owner), "records": [record]})

    try:
        now = datetime.now(UTC)
        with data.sessions.begin() as session:
            second = _device_principal(session, owner, "Second device", now)
            other = _principal(session, "Other account", now)
            _identity(session, other.user_id, now)
        playlist = {
            "kind": "PLAYLIST",
            "record_id": str(uuid4()),
            "document": {
                "version": 1,
                "name": "A",
                "description": None,
                "updated_at_ms": 1,
                "deleted": False,
            },
        }
        assert "artist_exclusions" not in send(playlist)
        baseline = data.get(actor, "records", EPOCH, UUID(int=0))
        hearts = data.get(actor, "artist_preferences", EPOCH, UUID(int=0))
        first = exclusion(1, True)
        assert send(first)["artist_exclusions"] == [first]
        page = data.get(second, "artist_exclusions", EPOCH, UUID(int=0))
        assert page["records"] == [first]
        assert data.get(other, "artist_exclusions", EPOCH, UUID(int=0))["records"] == []
        with pytest.raises(ProfilePairingError, match="account_record_identity_conflict"):
            data.put(other, {"account_id": str(other.user_id), "records": [first]})
        with pytest.raises(ProfilePairingError, match="account_identity_conflict"):
            data.put(other, {"account_id": str(owner), "records": [first]})
        cursor = cast(dict[str, str], page["cursor"])
        assert send(exclusion(1, False))["artist_exclusions"] == [first]
        assert send(first)["artist_exclusions"] == [first]
        assert data.get(actor, "artist_exclusions", EPOCH, UUID(int=0)) == page
        removed = exclusion(2, False)
        reply = data.put(second, {"account_id": str(owner), "records": [removed]})
        assert reply["artist_exclusions"] == [removed]
        assert send(first)["artist_exclusions"] == [removed]
        read_only = PortableAccountDataService(data.sessions, exclusion_writes=False)
        assert read_only.get(
            actor, "artist_exclusions", datetime.fromisoformat(cursor["time"]), UUID(cursor["id"])
        )["records"] == [removed]
        assert data.get(actor, "records", EPOCH, UUID(int=0)) == baseline
        assert data.get(actor, "artist_preferences", EPOCH, UUID(int=0)) == hearts
        batch = []
        for _ in range(32):
            key = f"mb:{uuid4()}"
            batch.append(
                {
                    "record_id": str(uuid5(owner, "artist-exclusion:" + key)),
                    "kind": "ARTIST_EXCLUSION",
                    "document": {"version": 1, "artist_id": key, "counter": 1, "excluded": True},
                }
            )
        assert (
            data.put(actor, {"account_id": str(owner), "records": batch})["artist_exclusions"]
            == batch
        )
        initial = data.get(second, "artist_exclusions", EPOCH, UUID(int=0))
        after = cast(dict[str, str], initial["next"])
        last = data.get(
            second, "artist_exclusions", datetime.fromisoformat(after["time"]), UUID(after["id"])
        )
        assert initial["records"] == [removed, *batch[:31]]
        assert last["records"] == batch[31:] and last["next"] is None
        assert data.get(second, "records", EPOCH, UUID(int=0)) == baseline
    finally:
        engine.dispose()


def test_delayed_exclusion_post_cannot_restore_reset_music(
    database_url: str, tmp_path: Path
) -> None:
    owner, artist = uuid4(), f"mb:{uuid4()}"
    engine, data, actor = _register(
        database_url, ec.generate_private_key(ec.SECP256R1()), owner, tmp_path
    )
    exclusion = {
        "kind": "ARTIST_EXCLUSION",
        "record_id": str(uuid5(owner, "artist-exclusion:" + artist)),
        "document": {"version": 1, "artist_id": artist, "counter": 1, "excluded": True},
    }
    body = {"account_id": str(owner), "records": [exclusion]}
    try:
        reset = MusicAccountReset(data.sessions)
        operation = uuid4()
        with pytest.raises(ProfilePairingError, match="account_music_reset_required"):
            data.put(actor, body, exclusion_reset=str(operation))
        assert data.put(actor, body)["artist_exclusions"] == [exclusion]
        reset.start(actor, operation, None)
        reset.acknowledge(actor, operation, music_reset_journal_epoch(operation, actor.device_id))
        # A delayed request can authenticate with this same login after the reset ACK.
        current = replace(actor, music_reset_id=operation)
        for stale in (None, "", str(uuid4())):
            with pytest.raises(ProfilePairingError, match="account_music_reset_required"):
                data.put(current, body, exclusion_reset=stale)
        assert data.get(current, "artist_exclusions", EPOCH, UUID(int=0))["records"] == []
        preference = {
            "kind": "ARTIST_PREFERENCE",
            "record_id": str(uuid5(owner, "autplay:portable-artist-preference:v1:" + artist)),
            "document": {
                "version": 1,
                "updated_at_ms": 1,
                "artist_key": artist,
                "name": None,
                "liked": True,
            },
        }
        ordinary = {"account_id": str(owner), "records": [preference]}
        assert data.put(current, ordinary)["accepted"] == [preference["record_id"]]
        assert data.put(current, body, exclusion_reset=str(operation))["artist_exclusions"] == [
            exclusion
        ]
    finally:
        engine.dispose()

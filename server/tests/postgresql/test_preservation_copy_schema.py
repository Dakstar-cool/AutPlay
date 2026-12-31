"""Verify the file-bound evidence added between Watcher 2.1 and 2.2."""

from uuid import uuid4

import pytest
from psycopg import Connection
from psycopg.errors import CheckViolation, ForeignKeyViolation, UniqueViolation
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .schema_contract import snapshot_schema

_PREVIOUS = "0106_preservation_origin"
_REVISION = "0107_preservation_copy"
_DIGEST = "a" * 64
_INSERT = """
    INSERT INTO discovery.preservation_copy
        (owner, provider, publication_id, digest, byte_size, duration_ms, proof)
    VALUES (%s, %s, %s, %s, 1024, 75000, 'receipt')
"""


def test_archived_copy_key_and_evidence_bounds(database_connection: Connection[object]) -> None:
    conn, owner = database_connection, uuid4()
    conn.execute(
        "INSERT INTO account.user_account (user_id, display_name, role) VALUES (%s, 'A', 'OWNER')",
        (owner,),
    )
    initial = (owner, "youtube", "ABC_-012345", _DIGEST)
    conn.execute(_INSERT, initial)
    conn.execute(_INSERT, (*initial[:3], "b" * 64))
    conn.execute(_INSERT, (owner, "soundcloud", "123", _DIGEST))
    conn.execute(_INSERT, (owner, "youtube", "xyz_-012345", _DIGEST))
    with pytest.raises(UniqueViolation), conn.transaction():
        conn.execute(_INSERT, initial)
    with pytest.raises(ForeignKeyViolation), conn.transaction():
        conn.execute(_INSERT, (uuid4(), *initial[1:]))
    for service, publication, digest in (
        ("other", "", _DIGEST),
        ("youtube", "short", _DIGEST),
        ("youtube", "https://youtu.be/ABC_-012345", _DIGEST),
        ("soundcloud", "artist/track", _DIGEST),
        ("soundcloud", "0123", _DIGEST),
        ("soundcloud", "1" * 20, _DIGEST),
        ("soundcloud", "1", "A" * 64),
        ("soundcloud", "1", "a" * 63),
    ):
        with pytest.raises(CheckViolation), conn.transaction():
            conn.execute(_INSERT, (owner, service, publication, digest))
    for size, duration, proof, algorithm in (
        (0, 75000, "receipt", "chromaprint-1"),
        (1024, 0, "receipt", "chromaprint-1"),
        (1024, 75000, "search", "chromaprint-1"),
        (1024, 75000, "receipt", "chromaprint-1-120s"),
    ):
        with pytest.raises(CheckViolation), conn.transaction():
            conn.execute(
                """UPDATE discovery.preservation_copy
                   SET byte_size=%s, duration_ms=%s, proof=%s, algorithm=%s WHERE owner=%s""",
                (size, duration, proof, algorithm, owner),
            )
    for payload, stamped in (
        (None, True),
        (b"x" * 20, False),
        (b"x" * 19, True),
        (b"x" * 262145, True),
    ):
        with pytest.raises(CheckViolation), conn.transaction():
            conn.execute(
                """UPDATE discovery.preservation_copy SET fingerprint_payload=%s,
                   fingerprint_at=CASE WHEN %s THEN now() END WHERE owner=%s""",
                (payload, stamped, owner),
            )
    assert conn.execute(
        """UPDATE discovery.preservation_copy SET fingerprint_payload=%s, fingerprint_at=now()
           WHERE owner=%s AND provider='soundcloud' RETURNING fingerprint_payload""",
        (b"x" * 20, owner),
    ).fetchall() == [(b"x" * 20,)]


def test_copy_migration_round_trip_and_guard_even_with_gaps(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    db, name, owner = database_harness, database_name, uuid4()
    db.downgrade(name, _PREVIOUS)
    with db.connect(name) as conn:
        before = snapshot_schema(conn)
        conn.execute(
            "INSERT INTO account.user_account(user_id, display_name, role) VALUES (%s,'A','OWNER')",
            (owner,),
        )
    db.upgrade(name, _REVISION)
    with db.connect(name) as conn:
        assert conn.execute("SELECT COUNT(*) FROM discovery.preservation_copy").fetchone() == (0,)
    db.downgrade(name, _PREVIOUS)
    with db.connect(name) as conn:
        assert snapshot_schema(conn) == before
    db.upgrade(name, _REVISION)
    with db.connect(name) as conn:
        conn.execute(
            """INSERT INTO discovery.preservation_copy
               (owner, provider, digest, byte_size, duration_ms, proof)
               VALUES (%s, 'youtube', %s, 2048, 82000, 'registry')""",
            (owner, _DIGEST),
        )
    with pytest.raises(DBAPIError, match="Refusing to erase archived copy evidence"):
        db.downgrade(name, _PREVIOUS)
    with db.connect(name) as conn:
        assert conn.execute("SELECT version_num FROM alembic_version").fetchone() == (_REVISION,)
        assert conn.execute(
            """SELECT publication_id, algorithm, fingerprint_payload, fingerprint_at
               FROM discovery.preservation_copy WHERE owner=%s""",
            (owner,),
        ).fetchone() == ("", "chromaprint-1", None, None)

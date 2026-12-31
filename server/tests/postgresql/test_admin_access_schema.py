"""Passkey domain evidence across the 0102 to 0103 migration boundary."""

from uuid import UUID, uuid4

import pytest
from psycopg import Connection
from psycopg.errors import CheckViolation
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .historical_guard_support import CURRENT_HEAD
from .schema_contract import snapshot_schema
from .test_web_admin_m6 import _seed_owner

_PREVIOUS = "0102_vault_integrity"
_REVISION = "0103_admin_access"
_RP = b"r" * 32
_ORIGIN = b"o" * 32


def _insert(
    conn: Connection[object], owner: UUID, server: UUID, *, used: bool, revoked: bool = False
) -> UUID:
    key = uuid4()
    conn.execute(
        """INSERT INTO account.web_passkey (
             passkey_id, server_instance_id, user_id, user_handle, credential_id,
             public_key, sign_count, backup_eligible, backed_up, label, created_at,
             last_used_at, revoked_at)
           VALUES (%s, %s, %s, %s, %s, %s, 4, true, true, 'Test', now(),
                   CASE WHEN %s THEN now() END, CASE WHEN %s THEN now() END)""",
        (key, server, owner, b"h" * 32, key.bytes, b"public", used, revoked),
    )
    return key


def test_upgrade_never_infers_a_domain_from_a_legacy_key_or_login_time(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    db, name = database_harness, database_name
    db.downgrade(name, _PREVIOUS)
    with db.connect(name) as conn:
        owner, server = _seed_owner(conn)
        _insert(conn, owner, server, used=False)
        _insert(conn, owner, server, used=True)
        _insert(conn, owner, server, used=True, revoked=True)
        before = snapshot_schema(conn)
        keys = conn.execute("SELECT * FROM account.web_passkey ORDER BY passkey_id").fetchall()

    db.upgrade(name, _REVISION)
    with db.connect(name) as conn:
        upgraded = conn.execute("SELECT * FROM account.web_passkey ORDER BY passkey_id").fetchall()
        assert upgraded == [(*key, None, None) for key in keys]

    db.downgrade(name, _PREVIOUS)
    with db.connect(name) as conn:
        assert (
            conn.execute("SELECT * FROM account.web_passkey ORDER BY passkey_id").fetchall() == keys
        )
        assert snapshot_schema(conn) == before


def test_verified_origin_requires_two_digests_and_a_successful_login(
    database_connection: Connection[object],
) -> None:
    conn = database_connection
    owner, server = _seed_owner(conn)
    key = _insert(conn, owner, server, used=False)
    for rp, origin, used, check in (
        (_RP[:-1], None, False, "rp_id_sha256"),
        (_RP + b"x", None, False, "rp_id_sha256"),
        (_RP, _ORIGIN[:-1], True, "verified_origin_sha256"),
        (_RP, _ORIGIN + b"x", True, "verified_origin_sha256"),
        (None, _ORIGIN, True, "verified_origin_binding"),
        (_RP, _ORIGIN, False, "verified_origin_binding"),
    ):
        with pytest.raises(CheckViolation) as error, conn.transaction():
            conn.execute(
                """UPDATE account.web_passkey
                   SET rp_id_sha256=%s, verified_origin_sha256=%s,
                       last_used_at=CASE WHEN %s THEN now() END
                   WHERE passkey_id=%s""",
                (rp, origin, used, key),
            )
        assert error.value.diag.constraint_name == f"web_passkey_{check}_check"
    conn.execute("UPDATE account.web_passkey SET rp_id_sha256=%s WHERE passkey_id=%s", (_RP, key))
    conn.execute(
        """UPDATE account.web_passkey SET last_used_at=now(), verified_origin_sha256=%s
           WHERE passkey_id=%s""",
        (_ORIGIN, key),
    )
    assert conn.execute(
        "SELECT rp_id_sha256, verified_origin_sha256 FROM account.web_passkey WHERE passkey_id=%s",
        (key,),
    ).fetchone() == (_RP, _ORIGIN)


@pytest.mark.parametrize("verified", [False, True])
def test_downgrade_refuses_to_erase_registered_or_verified_domain_evidence(
    database_harness: DatabaseHarness, database_name: str, verified: bool
) -> None:
    db, name = database_harness, database_name
    origin = _ORIGIN if verified else None
    with db.connect(name) as conn:
        owner, server = _seed_owner(conn)
        key = _insert(conn, owner, server, used=verified, revoked=verified)
        conn.execute(
            """UPDATE account.web_passkey SET rp_id_sha256=%s, verified_origin_sha256=%s
               WHERE passkey_id=%s""",
            (_RP, origin, key),
        )
    with pytest.raises(DBAPIError, match="Refusing to discard passkey domain evidence"):
        db.downgrade(name, _PREVIOUS)
    with db.connect(name) as conn:
        assert conn.execute("SELECT version_num FROM alembic_version").fetchone() == (CURRENT_HEAD,)
        assert conn.execute(
            """SELECT rp_id_sha256, verified_origin_sha256 FROM account.web_passkey
               WHERE passkey_id=%s""",
            (key,),
        ).fetchone() == (_RP, origin)

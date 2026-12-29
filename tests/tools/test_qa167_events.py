"""Exercise the actual trigger filters locally and mock only the PostgreSQL boundary."""

import json
import sqlite3
from collections.abc import Callable, Iterator
from contextlib import closing
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import pytest

pytest.importorskip("sqlalchemy")

from scripts import qa167_events as events


@pytest.fixture
def session(monkeypatch: pytest.MonkeyPatch) -> Iterator[MagicMock]:
    monkeypatch.setenv("AUTPLAY_DATABASE_URL", "postgresql+psycopg://synthetic")
    monkeypatch.delenv("AUTPLAY_DATABASE_URL_FILE", raising=False)
    with patch.object(events, "create_engine"), patch.object(events, "Session") as sessions:
        db = sessions.return_value.__enter__.return_value
        db.scalar.return_value = None
        db.execute.return_value.one_or_none.return_value = None
        yield db


def statements(session: MagicMock) -> list[str]:
    return [" ".join(str(call.args[0]).split()) for call in session.execute.call_args_list]


def test_wakeups(session: MagicMock) -> None:
    events.install(session)
    sql = statements(session)
    assert sql[0] == "SET LOCAL lock_timeout = '650ms'"
    function = next(line for line in sql if line.startswith("CREATE FUNCTION"))
    assert (
        "BEGIN PERFORM pg_catalog.pg_notify('autplay_qa167_vault', ''); RETURN NULL; END;"
        in function
    )
    assert "SECURITY DEFINER" not in function
    session.commit.assert_not_called()

    # SQLite accepts the same row-level WHEN expressions. Substitute a local
    # counter for the PostgreSQL-only trigger function and use synthetic rows.
    with closing(sqlite3.connect(":memory:")) as db:
        db.executescript("""
            CREATE TABLE library_entry(
                availability_status, removed_at, user_track_ref_id, row_version
            );
            CREATE TABLE recording_canonical_variant(
                recording_id, audio_variant_id, policy_version
            );
            CREATE TABLE wakeups(n);
        """)
        for line in sql:
            if line.startswith("CREATE TRIGGER"):
                trigger = line.partition(" EXECUTE FUNCTION ")[0]
                trigger = trigger.replace(" ON library.", " ON ").replace(" ON vault.", " ON ")
                db.execute(trigger + " BEGIN INSERT INTO wakeups VALUES(1); END")

        def wakes(query: str) -> int:
            db.execute("DELETE FROM wakeups")
            db.execute(query)
            return int(db.execute("SELECT COUNT(*) FROM wakeups").fetchone()[0])

        assert wakes("INSERT INTO library_entry VALUES('LOCAL',NULL,1,1)") == 0
        assert wakes("INSERT INTO library_entry VALUES('VAULT',1,2,1)") == 0
        assert wakes("INSERT INTO library_entry VALUES('VAULT',NULL,3,1)") == 1
        assert wakes("UPDATE library_entry SET availability_status='VAULT'") == 1
        assert wakes("UPDATE library_entry SET removed_at=NULL") == 1
        assert wakes("UPDATE library_entry SET user_track_ref_id=4 WHERE user_track_ref_id=1") == 1
        assert wakes("UPDATE library_entry SET row_version=2, availability_status='VAULT'") == 0
        assert wakes("UPDATE library_entry SET removed_at=1") == 0
        assert wakes("INSERT INTO recording_canonical_variant VALUES(1,1,1)") == 1
        assert wakes("UPDATE recording_canonical_variant SET policy_version=2") == 0
        assert wakes("UPDATE recording_canonical_variant SET audio_variant_id=1") == 0
        assert wakes("UPDATE recording_canonical_variant SET audio_variant_id=2") == 1


def test_idempotent_install_repair_and_restricted_removal(session: MagicMock) -> None:
    assert not events.installed(session)
    events.remove(session)
    assert not any(line.startswith("DROP") for line in statements(session))
    session.scalar.return_value = events._BODY
    row = SimpleNamespace(ours=True, enabled=True)
    session.execute.return_value.one_or_none.return_value = row
    assert events.installed(session)
    events.install(session)
    assert not any(line.startswith(("CREATE", "ALTER")) for line in statements(session))
    row.enabled = False
    assert not events.installed(session)
    events.install(session)
    assert sum(" ENABLE TRIGGER " in line for line in statements(session)) == 4
    events.remove(session)
    sql = statements(session)
    assert sum(line.startswith("DROP TRIGGER qa167_") for line in sql) == 4
    assert sql[-1] == "DROP FUNCTION vault.autplay_qa167_notify() RESTRICT"
    session.commit.assert_not_called()


@pytest.mark.parametrize("operation", [events.install, events.remove])
@pytest.mark.parametrize("collision", ["function", "trigger"])
def test_name_collision(
    session: MagicMock, operation: Callable[[MagicMock], None], collision: str
) -> None:
    if collision == "function":
        session.scalar.return_value = "other function"
    else:
        session.execute.return_value.one_or_none.return_value = SimpleNamespace(ours=False)
    with pytest.raises(RuntimeError, match="already in use"):
        operation(session)
    assert not any(line.startswith(("DROP", "CREATE", "ALTER")) for line in statements(session))


def test_status_is_read_only(session: MagicMock, capsys: pytest.CaptureFixture[str]) -> None:
    events.main([])
    assert statements(session)[0] == "SET TRANSACTION READ ONLY"
    assert json.loads(capsys.readouterr().out) == {
        "installed": False,
        "channel": "autplay_qa167_vault",
    }


def test_install_failure_rolls_back_without_printing_dsn(
    session: MagicMock, capsys: pytest.CaptureFixture[str]
) -> None:
    def fail_trigger(sql: object, *_: object) -> object:
        if "CREATE TRIGGER" in str(sql):
            raise RuntimeError("private connection details")
        return session.execute.return_value

    session.execute.side_effect = fail_trigger
    with pytest.raises(SystemExit) as error:
        events.main(["--install"])
    assert error.value.code == 1
    assert session.begin.return_value.__exit__.call_args.args[0] is RuntimeError
    captured = capsys.readouterr()
    assert not captured.out and "private" not in captured.err

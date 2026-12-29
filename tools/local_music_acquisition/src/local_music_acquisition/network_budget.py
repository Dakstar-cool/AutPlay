"""Opt-in pacing of received media bytes on one host. No provider or track data."""

from __future__ import annotations

import os
import sqlite3
import stat
import sys
import time
from collections.abc import Iterator
from contextlib import ExitStack, closing, contextmanager
from datetime import datetime, timedelta, timezone
from functools import cache
from pathlib import Path
from typing import NamedTuple

ENV = "ACQUISITION_NETWORK_BUDGET"
QUANTUM = 64 * 1024
_SECOND = 1_000_000_000
_MAX_WAIT = 12 * _SECOND
_MAX_HOLD = 86400
_MSK = timezone(timedelta(hours=3), "MSK")
_HOME_DAY = 1024
_HOME_NIGHT = 2048
_HOME_GAME = 512


def _home_rate() -> int:
    # Containers can have different local time zones. Only the schedule uses wall time.
    hour = datetime.fromtimestamp(time.time(), _MSK).hour
    return _HOME_NIGHT if 2 <= hour < 8 else _HOME_DAY


class BudgetUnavailable(Exception):
    """Stop the transfer and defer locally. Never retry through another provider."""


def enabled() -> bool:
    return ENV in os.environ


@cache
def _boot() -> str:
    # Linux deployment: all readers must share a host and clock namespace.
    # On development hosts without this kernel interface use a per-run directory.
    if sys.platform == "linux":
        return Path("/proc/sys/kernel/random/boot_id").read_text(encoding="ascii").strip()
    return ""


def _database(directory: Path) -> Path:
    if (
        not directory.is_absolute()
        or directory == directory.parent
        or directory.resolve(strict=True) != directory
        or not directory.is_dir()
    ):
        raise BudgetUnavailable()
    _private(directory, 0o700)
    return directory / "budget.sqlite3"


def _private(path: Path, mode: int) -> None:
    info = path.lstat()
    if sys.platform != "win32" and (
        info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != mode
    ):
        raise BudgetUnavailable()
    if mode == 0o600 and (not stat.S_ISREG(info.st_mode) or info.st_nlink != 1):
        raise BudgetUnavailable()


def _validate_rates(kib_s: int, quiet_kib_s: int) -> None:
    if not 128 <= quiet_kib_s <= kib_s <= 1048576:
        raise ValueError("require 128 <= quiet-kib-s <= kib-s <= 1048576")


def initialize(directory: Path, kib_s: int, quiet_kib_s: int) -> None:
    _validate_rates(kib_s, quiet_kib_s)
    _initialize(directory, kib_s, quiet_kib_s, home=False)


def initialize_home(directory: Path) -> None:
    _initialize(directory, _HOME_DAY, _HOME_GAME, home=True)


def _initialize(directory: Path, kib_s: int, quiet_kib_s: int, *, home: bool) -> None:
    table = "home_budget" if home else "budget"
    if not directory.is_absolute():
        raise BudgetUnavailable()
    try:
        directory.mkdir(mode=0o700, exist_ok=True)
        path = _database(directory)
        if any(directory.iterdir()):
            raise BudgetUnavailable()
        os.close(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600))
        with closing(sqlite3.connect(path, isolation_level=None)) as db:
            if db.execute("PRAGMA journal_mode=WAL").fetchone() != ("wal",):
                raise BudgetUnavailable()
            db.execute(
                f"""CREATE TABLE {table} (
                  id INTEGER PRIMARY KEY CHECK(id=1),
                  normal INTEGER NOT NULL CHECK(normal BETWEEN 128 AND 1048576),
                  quiet INTEGER NOT NULL CHECK(quiet BETWEEN 128 AND normal),
                  until_ns INTEGER NOT NULL, next_ns INTEGER NOT NULL,
                  charged INTEGER NOT NULL CHECK(charged>=0),
                  boot TEXT NOT NULL
                ) STRICT"""
            )
            db.execute(
                f"INSERT INTO {table} VALUES(1, ?, ?, 0, 0, 0, ?)", (kib_s, quiet_kib_s, _boot())
            )
    except (OSError, sqlite3.Error) as exc:
        raise BudgetUnavailable() from exc


def _connect(directory: Path) -> sqlite3.Connection:
    path = _database(directory)
    _private(path, 0o600)
    # mode=rw is important: a lost mount must not start a second budget.
    return sqlite3.connect(path.as_uri() + "?mode=rw", uri=True, timeout=1.0, isolation_level=None)


@contextmanager
def session() -> Iterator[None]:
    """Keep the WAL open for the queue lifetime. No long-lived read transaction."""
    with ExitStack() as stack:
        if enabled():
            directory = Path(os.environ[ENV])
            try:
                db = stack.enter_context(closing(_connect(directory)))
                if db.execute("PRAGMA journal_mode").fetchone() != ("wal",):
                    raise BudgetUnavailable()
                configure(directory)
            except (OSError, sqlite3.Error) as exc:
                raise BudgetUnavailable() from exc
        yield


@contextmanager
def _transaction(directory: Path) -> Iterator[sqlite3.Connection]:
    try:
        with closing(_connect(directory)) as db:
            db.execute("PRAGMA synchronous=NORMAL")
            db.execute("BEGIN IMMEDIATE")
            yield db
            db.commit()
    except (OSError, sqlite3.Error, OverflowError) as exc:
        raise BudgetUnavailable() from exc


def _table(db: sqlite3.Connection) -> str:
    # A legacy worker only knows "budget". It must fail closed on a scheduled database
    # instead of silently enforcing a fixed rate. Never accept two independent timelines.
    rows = db.execute(
        "SELECT name FROM sqlite_schema WHERE name IN ('budget','home_budget') AND type='table'"
    ).fetchall()
    if rows == [("budget",)]:
        return "budget"
    if rows == [("home_budget",)]:
        return "home_budget"
    raise BudgetUnavailable()


def _state(db: sqlite3.Connection, table: str, now: int) -> tuple[int, int, int, int, int]:
    # Discard monotonic deadlines from the previous boot, preserving rates and counters.
    db.execute(f"UPDATE {table} SET until_ns=0,next_ns=0,boot=? WHERE boot<>?", (_boot(), _boot()))
    row = db.execute(
        f"SELECT normal,quiet,until_ns,next_ns,charged FROM {table} WHERE id=1"
    ).fetchone()
    if row is None or any(type(n) is not int or n < 0 for n in row):
        raise BudgetUnavailable()
    normal, quiet, until, end, total = row
    if not 128 <= quiet <= normal <= 1048576 or until > now + _MAX_HOLD * _SECOND:
        raise BudgetUnavailable()
    if table == "home_budget" and (normal, quiet) != (_HOME_DAY, _HOME_GAME):
        raise BudgetUnavailable()
    return normal, quiet, until, end, total


def configure(
    directory: Path,
    *,
    rates: tuple[int, int] | None = None,
    protect: int | None = None,
    home: bool = False,
    observer: bool = False,
) -> dict[str, int]:
    """With no arguments, also serves as a writable-state preflight."""
    if home and rates is not None:
        raise ValueError("choose a single profile")
    if rates is not None:
        _validate_rates(*rates)
    if protect is not None and not 0 <= protect <= _MAX_HOLD:
        raise ValueError("invalid protection duration")
    with _transaction(directory) as db:
        now = time.monotonic_ns()
        table = _table(db)
        normal, quiet, until, end, total = _state(db, table, now)
        if end > now + _MAX_WAIT:
            raise BudgetUnavailable()
        if observer and (table == "home_budget" or home):
            raise ValueError("the home profile only supports manual protection")
        # Switch in the same transaction, keeping reservations, manual holds and counters.
        if home and table == "budget":
            db.execute("ALTER TABLE budget RENAME TO home_budget")
            table = "home_budget"
            normal, quiet = _HOME_DAY, _HOME_GAME
            db.execute("UPDATE home_budget SET normal=?, quiet=?", (normal, quiet))
        if rates is not None:
            if table == "home_budget":
                db.execute("ALTER TABLE home_budget RENAME TO budget")
                table = "budget"
            normal, quiet = rates
            db.execute("UPDATE budget SET normal=?, quiet=?", rates)
        if protect is not None:
            until = max(until, now + protect * _SECOND) if protect else 0
            db.execute(f"UPDATE {table} SET until_ns=?", (until,))
        if table == "home_budget":
            normal = _home_rate()
    result = {
        "kib_s": normal,
        "quiet_kib_s": quiet,
        "effective_kib_s": quiet if until > now else normal,
        "protect_ms": max(0, until - now) // 1_000_000,
        "pending_ms": max(0, end - now) // 1_000_000,
        "charged_bytes": total,
    }
    if table == "home_budget":
        result.update(day_kib_s=_HOME_DAY, night_kib_s=_HOME_NIGHT)
    return result


class GameRequest(NamedTuple):
    operation_id: str
    issued_at: int
    minutes: int


def admin_game(directory: Path, request: GameRequest | None) -> dict[str, object] | None:
    """Apply one manual command and record its receipt in the same home budget transaction."""
    with _transaction(directory) as db:
        if _table(db) != "home_budget":
            return None
        now = time.monotonic_ns()
        _, _, until, end, _ = _state(db, "home_budget", now)
        if end > now + _MAX_WAIT:
            raise BudgetUnavailable()
        # A crash can leave a committed command in the inbox. Remember every operation
        # throughout its delivery window, including a start followed by an early stop.
        db.execute(
            """CREATE TABLE IF NOT EXISTS game_receipts (
              operation_id TEXT PRIMARY KEY, issued_at INTEGER NOT NULL,
              minutes INTEGER NOT NULL, received INTEGER NOT NULL, applied INTEGER NOT NULL
            ) STRICT"""
        )
        last = db.execute(
            "SELECT operation_id,applied FROM game_receipts ORDER BY rowid DESC LIMIT 1"
        ).fetchone()
        if request is not None:
            wall = time.time()
            age = wall - request.issued_at
            prior = db.execute(
                "SELECT issued_at,minutes,applied FROM game_receipts WHERE operation_id=?",
                (request.operation_id,),
            ).fetchone()
            if prior is not None:
                # Never reapply, even when a CLI operator has since changed the hold.
                applied = prior == (request.issued_at, request.minutes, 1)
            else:
                applied = (
                    0 <= age < 30
                    and 0 <= request.minutes <= 1440
                    and (not request.minutes or until <= now)
                )
                if applied:
                    # Measure duration from submission. Keep the existing monotonic timer
                    # independent of subsequent changes to the host's wall clock.
                    until = (
                        now + int((request.minutes * 60 - age) * _SECOND) if request.minutes else 0
                    )
                    db.execute("UPDATE home_budget SET until_ns=?", (until,))
                db.execute("DELETE FROM game_receipts WHERE received < ?", (int(wall) - 30,))
                db.execute(
                    "INSERT INTO game_receipts VALUES(?, ?, ?, ?, ?)",
                    (*request, int(wall), int(applied)),
                )
            last = (request.operation_id, applied)

        return {
            "version": 1,
            "base_kib_s": _home_rate(),
            "remaining_ms": max(0, until - now) // 1_000_000,
            "operation_id": last[0] if last else None,
            "result": ("applied" if last[1] else "rejected") if last else None,
        }


def _reserve(directory: Path, size: int) -> int:
    with _transaction(directory) as db:
        now = time.monotonic_ns()
        table = _table(db)
        normal, quiet, until, end, _ = _state(db, table, now)
        if table == "home_budget":
            normal = _home_rate()
        speed = (quiet if until > now else normal) * 1024
        # The first block also pays. Idle periods never accumulate credit.
        deadline = max(now, end) + (size * _SECOND + speed - 1) // speed
        if deadline > now + _MAX_WAIT:
            raise BudgetUnavailable()
        db.execute(f"UPDATE {table} SET next_ns=?, charged=charged+?", (deadline, size))
    return deadline


def charge(byte_count: int) -> None:
    """Pace at the read boundary. At most one outstanding reservation per caller."""
    if byte_count <= 0 or not enabled():
        return
    directory = Path(os.environ[ENV])
    while byte_count:
        size = min(byte_count, QUANTUM)
        deadline = _reserve(directory, size)
        # No sleeping under SQLite's lock, even when a progress delta spans many blocks.
        remaining = deadline - time.monotonic_ns()
        if remaining > 0:
            time.sleep(remaining / _SECOND)
        byte_count -= size

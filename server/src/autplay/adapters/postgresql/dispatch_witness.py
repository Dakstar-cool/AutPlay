"""Live proof for an additional slot. No durable or per-replica allowance."""

import secrets
import threading
import time

from sqlalchemy import text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session, sessionmaker

from autplay.domain.resource_admission import ResourceAdmissionError

# While C is applied, one dedicated backend rotates a two-integer advisory
# lock. It takes no application row locks. Never return session locks to a pool.
_INTERVAL = 0.04
PROGRESS_WINDOW = 0.12
_POLL = 0.012
_MAX_SILENCE = 4.0
_TURN = text("""
WITH next AS MATERIALIZED (
 SELECT pg_backend_pid() AS pid, pg_try_advisory_lock(:channel, :seq) AS held
)
SELECT pid, CASE WHEN NOT held THEN false WHEN :seq = 1 THEN true
                 ELSE pg_advisory_unlock(:channel, :seq - 1) END FROM next
""")
_SAMPLE = text("""
SELECT max(objid::bigint) FROM pg_catalog.pg_locks
WHERE locktype='advisory' AND database=(SELECT oid FROM pg_catalog.pg_database
                                      WHERE datname=current_database())
 AND pid=:pid AND classid=CAST(:channel AS oid) AND objsubid=2
 AND mode='ExclusiveLock' AND granted
""")


class WriterPulse:
    """Bound to a single watch process and a single uninterrupted session."""

    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions
        self.channel = secrets.randbelow(2**31 - 1) + 1
        self.pid = 0
        self._stop = threading.Event()
        self._ready = threading.Event()
        self._expires = time.monotonic() + _MAX_SILENCE
        self._reply_until = self._expires
        self._worker = threading.Thread(target=self._run, daemon=True)
        self._worker.start()

    @property
    def stale(self) -> bool:
        # The watch loop and the DB connection must each make progress.
        return self._stop.is_set() or time.monotonic() >= min(self._expires, self._reply_until)

    def _run(self) -> None:
        try:
            with self.sessions() as session:
                conn = session.connection(execution_options={"isolation_level": "AUTOCOMMIT"})
                try:
                    seq = 0
                    while not self.stale:
                        seq += 1
                        started = time.monotonic()
                        pid, ok = conn.execute(_TURN, {"channel": self.channel, "seq": seq}).one()
                        if self.stale or not ok or (self.pid and self.pid != pid):
                            return
                        self.pid = pid
                        # A delayed reply cannot extend the previous silence budget.
                        self._reply_until = started + _MAX_SILENCE
                        self._ready.set()
                        if self._stop.wait(_INTERVAL):
                            return
                finally:
                    # Count the writer against the bounded pool until shutdown.
                    if not conn.invalidated:
                        conn.detach()
        except SQLAlchemyError:
            return
        finally:
            self._stop.set()
            self._ready.set()

    def renew(self) -> tuple[int, int]:
        if not self._ready.wait(1) or not self.pid or self.stale:
            raise ResourceAdmissionError("host_unconfirmed")
        self._expires = time.monotonic() + _MAX_SILENCE
        return self.pid, self.channel

    def close(self) -> bool:
        """Report whether the dedicated connection has finished shutting down."""
        self._stop.set()
        self._worker.join(0.25)
        return not self._worker.is_alive()


def sample(session: Session, pid: int, channel: int) -> int | None:
    if not all(type(v) is int and 0 < v < 2**31 for v in (pid, channel)):
        return None
    value = session.scalar(_SAMPLE, {"pid": pid, "channel": channel})
    return value if type(value) is int and 0 < value < 2**31 else None


def progressed(session: Session, pid: int, channel: int) -> int | None:
    """Only for a new second slot. A stationary or vanished session never suffices."""
    end = time.monotonic() + PROGRESS_WINDOW
    first = sample(session, pid, channel)
    while first is not None and time.monotonic() < end:
        time.sleep(_POLL)
        current = sample(session, pid, channel)
        if current is None or current < first:
            return None
        # One rotation may have already been in flight when the writer died.
        # The writer waits for each reply before it sends its next statement.
        if current >= first + 2:
            return current if time.monotonic() < end else None
    return None

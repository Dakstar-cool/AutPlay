"""Classify transient PostgreSQL failures without inspecting SQL or driver messages."""

from typing import Final

from psycopg import Error as PostgresError
from sqlalchemy.exc import DBAPIError
from sqlalchemy.exc import TimeoutError as PoolTimeout

_TEMPORARY: Final = {
    "25P03": "idle_transaction_timeout",
    "25P04": "transaction_timeout",
    "55P03": "lock_wait",
    "57014": "query_canceled",
    "40P01": "deadlock",
    "40001": "serialization_failure",
}


def transient_database_failure(error: Exception) -> tuple[str, str | None] | None:
    """Return only allowlisted labels. A canceled statement need not be a timeout."""
    if isinstance(error, PoolTimeout):
        return "pool_timeout", None
    if isinstance(error, DBAPIError):
        state = getattr(error.orig, "sqlstate", None)
    elif isinstance(error, PostgresError):
        state = error.sqlstate
    else:
        return None
    if isinstance(state, str) and state in _TEMPORARY:
        return _TEMPORARY[state], state
    return None

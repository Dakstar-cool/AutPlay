"""Rotation before the audio limit. No owner fixtures are needed for these draws."""

from hashlib import sha256
from typing import Any
from uuid import UUID

from autplay.adapters.postgresql.recommendation_rotation import LIKED_ROUNDS, SEEDED_ROUNDS
from psycopg import Connection
from psycopg.rows import dict_row

_INPUT = """
WITH rotation_inputs AS (
    SELECT lpad(to_hex(i),32,'0')::uuid AS recording_id, false AS queued,
           CASE WHEN i<=56 THEN 'shared' ELSE i::text END AS artist,
           CASE WHEN i<=15 THEN 'large'
                WHEN i<=31 THEN 'other-' || mod(i,8)::text END AS rotation_release,
           %(preference)s::text AS preference
    FROM generate_series(1,72) i
)
"""


def _draw(
    db: Connection[Any], rounds: str, seed: int, preference: str
) -> list[tuple[UUID, str, int]]:
    date_sql = "(now() AT TIME ZONE 'UTC')::date - DATE '2000-01-01'"
    assert date_sql in rounds
    order = rounds.replace(date_sql, "9000").replace(":seed", "%(seed)s")
    with db.cursor(row_factory=dict_row) as cursor:
        rows = cursor.execute(
            _INPUT + order + " ORDER BY lane",
            {"seed": seed, "preference": preference},
        ).fetchall()
    return [(r["recording_id"], r["artist"], r["turn"]) for r in rows]


def test_v10_liked_representative_and_admission_use_the_first_recording_draw(
    database_connection: Connection[Any],
) -> None:
    db = database_connection
    representatives: set[int] = set()
    for seed in range(-128, 128):
        rows = _draw(db, LIKED_ROUNDS, seed, "LIKED")
        first = rows[:17]
        assert len({artist for _, artist, _ in first}) == 17
        assert all(turn == 1 for _, _, turn in first)
        expected = sorted(
            (UUID(int=i) for i in range(1, 73)),
            key=lambda k: sha256(f"{seed}/9000/t/{k}".encode()).digest(),
        )
        winner = next(k for k in expected if k.int <= 56)
        assert [k for k, _, _ in first] == [k for k in expected if k == winner or k.int > 56]
        representatives.add(winner.int)
    assert representatives == set(range(1, 57))


def test_v10_unchanged_neutral_order_including_old_release_limits(
    database_connection: Connection[Any],
) -> None:
    for seed in (-(2**31), -1, 0, 7, 2**31 - 1):
        assert _draw(database_connection, LIKED_ROUNDS, seed, "NEUTRAL") == _draw(
            database_connection, SEEDED_ROUNDS, seed, "NEUTRAL"
        )

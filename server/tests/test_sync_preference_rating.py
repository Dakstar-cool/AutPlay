"""Account ratings across legacy sync events and complete portable preferences."""

from datetime import UTC, datetime
from uuid import UUID

import pytest
from autplay.adapters.postgresql.models.sync import SyncEventRow
from autplay.application.portable_account_data import validate_portable_record
from autplay.application.sync import _aggregate, _server_event


@pytest.mark.parametrize(
    ("kind", "fields"),
    [
        ("USER_TRACK_PREFERENCE_SET", {}),
        ("USER_TRACK_PREFERENCE_SET", {"rating": 5}),
        ("USER_TRACK_PREFERENCE_SET", {"rating": None}),
        ("PORTABLE_TRACK_PREFERENCE_PROJECTED", {"rating": 4}),
        ("PORTABLE_TRACK_PREFERENCE_PROJECTED", {"rating": None}),
    ],
)
def test_rating_presence_is_preserved_in_sync_history(
    kind: str, fields: dict[str, int | None]
) -> None:
    track = UUID(int=1)
    expected = {"server_user_track_ref_id": str(track), "preference": "LIKED", **fields}
    stored = dict(expected)
    if kind == "USER_TRACK_PREFERENCE_SET" and fields:
        stored["accepted_recording_id"] = str(UUID(int=2))
    row = SyncEventRow(
        event_id=UUID(int=3),
        user_id=UUID(int=4),
        server_sequence=1,
        event_type=kind,
        schema_version=1,
        aggregate_type="USER_TRACK_PREFERENCE",
        aggregate_id=track,
        payload=stored,
        operation="UPSERT",
        created_at=datetime(2026, 12, 1, tzinfo=UTC),
    )
    assert _server_event(row)["payload"] == expected
    assert _aggregate(row)["payload"] == expected


def test_portable_preferences_require_an_explicit_rating_or_null() -> None:
    document = {
        "version": 1,
        "updated_at_ms": 1000,
        "track_key": str(UUID(int=1)),
        "title": None,
        "artist": None,
        "preference": "LIKED",
        "excluded_from_taste": False,
    }
    record = {"record_id": str(UUID(int=2)), "kind": "PREFERENCE", "document": document}
    with pytest.raises(ValueError, match="record document members"):
        validate_portable_record(record)
    for score in (None, 1, 5):
        document["rating"] = score
        assert validate_portable_record(record)[2]["rating"] == score
    for invalid in (False, 0, 6, 4_294_967_297, "5", 1.5):
        document["rating"] = invalid
        with pytest.raises(ValueError, match="record integer"):
            validate_portable_record(record)

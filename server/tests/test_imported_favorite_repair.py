"""Historical taste corrections require corroboration on both sides of the link."""

import hashlib
from typing import Any
from uuid import UUID, uuid4

import pytest
import rfc8785
from autplay.application.imported_favorite_repair import _plan, _revisions


def _row(recording: UUID, *, direct: bool) -> dict[str, Any]:
    ref = uuid4()
    return {
        "ref": ref,
        "row_version": 2,
        "server_row_version": 1,
        "event_count": 1,
        "event_type": (
            "EXTERNAL_COLLECTION_PROJECTED" if direct else "PORTABLE_TRACK_PREFERENCE_PROJECTED"
        ),
        "event_id": uuid4(),
        "origin_device_id": None if direct else uuid4(),
        "confirmed": direct,
        "recording_id": None if direct else recording,
        "source_recording_id": recording if direct else None,
        "current_ms": 200,
        "operation": "UPSERT",
        "preference": "LIKED",
        "excluded_from_taste": True,
        "rating": None,
        "liked_at_ms": 40,
        "device_edit": False,
        "updated_by_event_id": None,
        "payload": {
            "server_user_track_ref_id": str(ref),
            "preference": "LIKED",
            "excluded_from_taste": True,
            "liked_at_ms": 40,
            "updated_at_ms": 100,
        },
    }


def _copy(row: dict[str, Any]) -> dict[str, Any]:
    return {
        "track_key": str(row["recording_id"] or row["ref"]),
        "preference": row["preference"],
        "excluded_from_taste": row["excluded_from_taste"],
        "liked_at_ms": row["liked_at_ms"],
        "updated_at_ms": row["current_ms"],
    }


def test_linked_copy_requires_proven_source_and_matching_current_revision() -> None:
    recording, owner, operation = uuid4(), uuid4(), uuid4()
    first, second = _row(recording, direct=True), _row(recording, direct=False)
    rows = [first, second]
    portable = {doc["track_key"]: [doc] for doc in map(_copy, rows)}

    def selected() -> list[str]:
        return [change["ref"] for change in _plan(rows, portable, owner, operation, False)]

    assert selected() == [str(first["ref"]), str(second["ref"])]
    portable[str(first["ref"])][0]["updated_at_ms"] = 100
    assert selected() == [str(first["ref"]), str(second["ref"])]
    second["payload"]["updated_at_ms"] = 200
    assert selected() == [str(first["ref"]), str(second["ref"])]
    second["payload"]["updated_at_ms"] = 150
    assert selected() == [str(first["ref"])]
    second["payload"]["updated_at_ms"] = 100
    second["row_version"] = 3
    assert selected() == [str(first["ref"])]
    second["row_version"] = 2
    second["payload"]["excluded_from_taste"] = False
    assert selected() == [str(first["ref"])]
    second["payload"]["excluded_from_taste"] = True
    second["current_ms"] += 1
    assert selected() == [str(first["ref"])]
    second["current_ms"] -= 1
    first["confirmed"] = False
    assert selected() == []
    first["confirmed"] = True
    first["source_recording_id"] = uuid4()
    assert selected() == [str(first["ref"])]
    portable.clear()
    assert selected() == []
    first["row_version"] = 1
    assert selected() == [str(first["ref"])]


def test_corrected_account_copy_wins_replay_and_preserves_original_like_date() -> None:
    row = _row(uuid4(), direct=True)
    key = str(row["ref"])
    previous = _copy(row)
    payload = {"excluded_from_taste": False, "updated_at_ms": 201}
    changes = _plan([row], {key: [previous]}, uuid4(), uuid4(), False)
    revision = _revisions({key: payload}, changes, {key: [previous]})[0]
    assert revision["document"] == previous | payload
    assert revision["digest"] == hashlib.sha256(rfc8785.dumps(previous | payload)).hexdigest()
    assert previous["excluded_from_taste"] is True
    with pytest.raises(RuntimeError, match="clock"):
        _revisions({key: previous}, changes, {key: [previous]})


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("device_edit", True),
        ("rating", 4),
        ("event_count", 2),
        ("preference", "DISLIKED"),
        ("row_version", 5),
        ("event_type", "USER_TRACK_PREFERENCE_SET"),
        ("updated_by_event_id", uuid4()),
    ],
)
def test_manual_or_uncertain_history_never_enables_linked_track(field: str, value: Any) -> None:
    recording = uuid4()
    rows = [_row(recording, direct=True), _row(recording, direct=False)]
    portable = {doc["track_key"]: [doc] for doc in map(_copy, rows)}
    for row in rows:
        row[field] = value
    assert _plan(rows, portable, uuid4(), uuid4(), False) == []


def test_rollback_only_reverts_own_unchanged_version() -> None:
    owner, operation = uuid4(), uuid4()
    row = _row(uuid4(), direct=True)
    row["row_version"] = 1
    change = _plan([row], {}, owner, operation, False)[0]
    row.update(
        event_id=UUID(change["event_id"]),
        event_count=2,
        row_version=2,
        server_row_version=2,
        excluded_from_taste=False,
    )
    row["payload"]["excluded_from_taste"] = False
    assert _plan([row], {}, owner, operation, False) == []
    assert _plan([row], {}, owner, uuid4(), True) == []
    assert len(_plan([row], {}, owner, operation, True)) == 1
    row["row_version"] += 1
    assert _plan([row], {}, owner, operation, True) == []

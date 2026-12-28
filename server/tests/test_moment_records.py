"""F01 account wire format. Keep the fixtures independent of legacy Android codecs."""

import json
from pathlib import Path
from typing import Any

import pytest
from autplay.application.portable_account_data import validate_portable_record

CASES = (
    Path(__file__).resolve().parents[2]
    / "tests/fixtures/portable-account/v1/moment-record-cases.json"
)


def test_moment_record_contract() -> None:
    cases: dict[str, Any] = json.loads(CASES.read_text(encoding="utf-8"))
    for record in cases["valid"]:
        record_id, kind, document, _ = validate_portable_record(record)
        assert str(record_id) == record["record_id"]
        assert kind == record["kind"]
        assert document == record["document"]
        for change in cases["invalid_updates"]:
            with pytest.raises(ValueError):
                validate_portable_record(dict(record, document=document | change))
        for field in document:
            incomplete = document.copy()
            del incomplete[field]
            with pytest.raises(ValueError):
                validate_portable_record(dict(record, document=incomplete))


@pytest.mark.parametrize(
    ("start", "end"),
    [(1, 1), (12, 9), (3_600_000, 3_600_001), (120.0, 130), (0, True)],
)
def test_moment_requires_ordered_integer_bounds(start: int | float, end: int) -> None:
    entry = json.loads(CASES.read_text(encoding="utf-8"))["valid"][1]
    entry["document"].update(start_ms=start, end_ms=end)
    with pytest.raises(ValueError):
        validate_portable_record(entry)

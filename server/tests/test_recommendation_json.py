"""Snapshot and original-history bytes remain compatible with stored hashes."""

import pytest
import rfc8785
from autplay.adapters.postgresql.recommendation_json import canonical_records
from autplay.domain.recommendations import JsonValue


@pytest.mark.parametrize(
    "document",
    [
        {
            "tracks": [
                {"title": 'Привет 🎧\n\t"\\\u0000', "rating": 0, "flags": [None, False, True]}
            ]
        },
        {"values": [-(2**53) + 1, 2**53 - 1, 3, 10, 0]},
        {"values": [0.0, -0.0, 0.000001, 1e20, 1.234567890123]},
        {"order": {"\ue000": "private", "🎵": "music"}},
        [{"source": {"id": 32, "timestamp": 1_798_575_279_242}, "nested": [[], {}]}],
    ],
)
def test_snapshot_encoding_matches_rfc8785(document: JsonValue) -> None:
    assert canonical_records(document) == rfc8785.dumps(document)


@pytest.mark.parametrize("item", [2**53, -(2**53), float("inf"), float("nan"), "\ud800"])
def test_reject_invalid_values(item: JsonValue) -> None:
    with pytest.raises(ValueError):
        canonical_records({"facts": [item]})

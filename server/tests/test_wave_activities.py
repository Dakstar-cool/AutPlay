"""Explicit source tags share stable IDs with the Android wheel."""

from uuid import uuid4

import pytest

from autplay.domain.track_metadata import validate_fields
from autplay.domain.wave_activities import (
    CHILD_MOOD_IDS,
    WAVE_HISTORY_IDS,
    WAVE_SOURCES,
    validate_wave_activity,
)


def test_explicit_activity_ids_survive_without_becoming_audio_predictions() -> None:
    assert {key for key, source in WAVE_SOURCES.items() if source == "analysis"} == {
        "energy",
        "running",
        "calm",
    }
    assert set(WAVE_SOURCES) - CHILD_MOOD_IDS == {"wake_up", "workout", "happy", "sad"}
    assert {"energy", "running", "calm", "focus", "evening", "sleep"} == CHILD_MOOD_IDS
    assert validate_fields({"moods": list(WAVE_SOURCES)}, manual=True)["moods"] == list(
        WAVE_SOURCES
    )


@pytest.mark.parametrize("reason", ["MANUAL_NEXT", "AUTO", "EXIT", "SLEEP_TIMER", "ERROR"])
def test_activity_uses_only_exact_catalog_ids_and_queue_identity(reason: str) -> None:
    for key in WAVE_HISTORY_IDS:
        for revision in (None, 0, 2**53 - 1):
            fact = {
                "id": key,
                "session_id": str(uuid4()),
                "metadata_revision": revision,
                "end_reason": reason,
            }
            validate_wave_activity(fact, "WAVE", False)
            validate_wave_activity(fact, "RECOMMENDED", False)
            with pytest.raises(ValueError):
                validate_wave_activity(fact, "SEARCH", False)
            with pytest.raises(ValueError):
                validate_wave_activity(fact, "WAVE", True)


@pytest.mark.parametrize(
    "patch",
    [
        {"id": "bedtime"},
        {"id": []},
        {"session_id": "not-a-session"},
        {"session_id": "AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA"},
        {"end_reason": "NEXT"},
        {"metadata_revision": -1},
        {"metadata_revision": 2**53},
        {"metadata_revision": True},
        {"metadata_revision": "4"},
        {"extra": "not portable"},
    ],
)
def test_invalid_activity_does_not_enter_the_record(patch: dict[str, object]) -> None:
    fact = {"id": "sleep", "session_id": str(uuid4()), "metadata_revision": 4, "end_reason": "AUTO"}
    with pytest.raises(ValueError):
        validate_wave_activity({**fact, **patch}, "WAVE", False)

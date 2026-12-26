"""Synthetic cross-client cases for private suitability answers."""

import json
from dataclasses import replace
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.domain.wave_answer import (
    WAVE_ANSWER_THEMES,
    WaveAnswer,
    WaveAnswerState,
    WaveAnswerStatus,
    decide_wave_answer,
)

_VECTOR = (
    b'{"event_id":"00000000-0000-4000-8000-000000000001",'
    b'"recording_id":"00000000-0000-4000-8000-000000000002",'
    b'"theme":"running","base_revision":0,"choice":"STRONG","answered_at_ms":2000,'
    b'"shown_at_ms":1000,"algorithm_version":"playlist-indirect-v1","position":8}'
)
_FIRST = WaveAnswer.decode(_VECTOR)


def test_same_catalog_and_wire_vector_as_android() -> None:
    root = Path(__file__).resolve().parents[2]
    name = "autplay-qa167-waves.tsv"
    catalog = root / "apps/android/src/main/resources" / name
    mirror = root / "server/src/autplay/domain/labels" / name
    assert catalog.read_text("utf-8") == mirror.read_text("utf-8")
    assert WaveAnswerState(1, _FIRST).encode() == b'{"revision":1,"mutation":' + _VECTOR + b"}"
    assert WaveAnswer.decode(json.dumps(json.loads(_VECTOR), sort_keys=True).encode()) == _FIRST
    for theme in ("running", "tag:ambient", "mue:aggressive+genre:rock"):
        assert theme in WAVE_ANSWER_THEMES
        for choice in ("STRONG", "PARTIAL", "NO", "UNSURE"):
            assert replace(_FIRST, theme=theme, choice=choice).choice == choice
    for obj in (_FIRST, WaveAnswerState(1, _FIRST)):
        assert _FIRST.event_id not in repr(obj)
        assert _FIRST.theme not in repr(obj)


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("event_id", "00000000-0000-0000-0000-000000000000"),
        ("recording_id", "l:" + _FIRST.recording_id),
        ("recording_id", None),
        ("theme", "Running"),
        ("theme", "genre_other"),
        ("theme", ["running"]),
        ("theme", "personal title"),
        ("profile_id", "foreign"),
        ("owner_id", "untrusted"),
        ("base_revision", False),
        ("base_revision", 0.0),
        ("base_revision", -1),
        ("choice", "LIKE"),
        ("choice", None),
        ("position", 8.0),
        ("position", 7),
        ("position", 11),
        ("position", 2**32 + 8),
        ("shown_at_ms", True),
        ("shown_at_ms", 0),
        ("shown_at_ms", 2001),
        ("algorithm_version", "other"),
        ("answered_at_ms", 2**63),
        ("answered_at_ms", "2000"),
    ],
)
def test_strict_mutation(field: str, value: object) -> None:
    raw = json.dumps({**json.loads(_VECTOR), field: value}).encode()
    with pytest.raises(ValueError, match=r"^WAVE_ANSWER_INVALID$") as caught:
        WaveAnswer.decode(raw)
    assert caught.value.__context__ is None


@pytest.mark.parametrize(
    "raw",
    [
        b"null",
        b"{}",
        b"\xff",
        b"[" * 3000 + b"]" * 3000,
        b" " * 8192 + _VECTOR,
        _VECTOR.replace(b'"choice"', b'"choice":"NO","choice"'),
        _VECTOR.replace(b'"base_revision":0', b'"base_revision":-0'),
        _VECTOR.replace(b"2000", b"NaN"),
        _VECTOR.replace(b'"position":8', b'"position":true'),
        _VECTOR.replace(b',"position":8', b""),
    ],
)
def test_invalid_document(raw: bytes) -> None:
    with pytest.raises(ValueError, match=r"^WAVE_ANSWER_INVALID$"):
        WaveAnswer.decode(raw)


def test_lost_reply_offline_conflict_correction_undo_and_stale_replay() -> None:
    applied, first = decide_wave_answer(_FIRST, current=None, accepted_digest=None)
    assert applied == WaveAnswerStatus.APPLIED and first is not None
    other = replace(_FIRST, choice="NO", event_id=str(uuid4()), answered_at_ms=1900)
    assert decide_wave_answer(other, current=first, accepted_digest=None) == (
        WaveAnswerStatus.CONFLICT,
        first,
    )
    correction = replace(other, base_revision=1, event_id=str(uuid4()))
    applied, second = decide_wave_answer(correction, current=first, accepted_digest=None)
    assert applied == WaveAnswerStatus.APPLIED and second is not None
    assert second.revision == 2 and second.mutation.choice == "NO"
    undo = replace(
        correction,
        event_id=str(uuid4()),
        base_revision=2,
        choice=None,
        shown_at_ms=None,
        algorithm_version=None,
        position=None,
    )
    applied, deleted = decide_wave_answer(undo, current=second, accepted_digest=None)
    assert applied == WaveAnswerStatus.APPLIED and deleted is not None
    assert deleted.revision == 3 and deleted.mutation.choice is None
    for event in (_FIRST, correction, undo):
        assert decide_wave_answer(event, current=deleted, accepted_digest=event.receipt()) == (
            WaveAnswerStatus.REPLAY,
            deleted,
        )
    with pytest.raises(ValueError, match="WAVE_ANSWER_INVALID"):
        decide_wave_answer(
            replace(_FIRST, choice="NO"), current=deleted, accepted_digest=_FIRST.receipt()
        )
    with pytest.raises(ValueError, match="WAVE_ANSWER_INVALID"):
        replace(undo, position=8)


def test_wrong_scope_missing_receipt_and_revision_overflow_fail_closed() -> None:
    state = WaveAnswerState(1, _FIRST)
    for invalid in (
        replace(_FIRST, recording_id=str(uuid4())),
        replace(_FIRST, theme="calm"),
        _FIRST,
    ):
        with pytest.raises(ValueError, match="WAVE_ANSWER_INVALID"):
            decide_wave_answer(invalid, current=state, accepted_digest=None)
    last = replace(_FIRST, base_revision=2**63 - 2)
    tip = WaveAnswerState(2**63 - 1, last)
    assert WaveAnswer.decode(json.dumps(json.loads(tip.encode())["mutation"]).encode()) == last
    with pytest.raises(ValueError, match="WAVE_ANSWER_INVALID"):
        decide_wave_answer(
            replace(last, event_id=str(uuid4()), base_revision=tip.revision),
            current=tip,
            accepted_digest=None,
        )

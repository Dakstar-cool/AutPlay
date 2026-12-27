"""Personal wave suitability, version 1. Never a play, like or training event."""

import json
from dataclasses import asdict, dataclass, fields
from enum import StrEnum
from hashlib import sha256
from pathlib import Path
from typing import Any, Never
from uuid import UUID

_LIMIT = 2**63 - 1
_CATALOG = Path(__file__).with_name("labels") / "autplay-qa167-waves.tsv"


def _catalog() -> frozenset[str]:
    rows = (line.split("\t") for line in _CATALOG.read_text("utf-8").splitlines())
    axes = set(next(rows)[1:])
    branches = {"mue:" + name for name, *terms in rows if len(set(terms)) > 1}
    return frozenset(axes | branches)


WAVE_ANSWER_THEMES = _catalog()


def _reject(*_: object) -> Never:
    raise ValueError("WAVE_ANSWER_INVALID")


def _number(raw: str) -> int:
    result = int(raw)
    if str(result) != raw or not 0 <= result <= _LIMIT:
        _reject()
    return result


def _unique(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result = dict(pairs)
    if len(result) != len(pairs):
        _reject()
    return result


def _positive(value: object) -> bool:
    return type(value) is int and 0 < value <= _LIMIT


def _uuid(value: str) -> bool:
    if not isinstance(value, str) or len(value) != 36:
        return False
    try:
        parsed = UUID(value)
    except ValueError:
        return False
    return parsed.int != 0 and str(parsed) == value


def _document(raw: bytes) -> dict[str, Any]:
    if len(raw) > 8192:
        _reject()
    try:
        obj = json.loads(
            raw.decode("utf-8"),
            object_pairs_hook=_unique,
            parse_int=_number,
            parse_constant=_reject,
            parse_float=_reject,
        )
        if isinstance(obj, dict):
            return obj
    except ValueError, RecursionError, TypeError:
        pass
    # Do not keep a parser traceback carrying the submitted JSON.
    _reject()


def wave_answer_offset(raw: bytes) -> int:
    obj = _document(raw)
    offset = obj.get("offset")
    if set(obj) != {"offset"} or type(offset) is not int or not 0 <= offset < 2**31 - 8:
        _reject()
    return offset


@dataclass(frozen=True, slots=True, repr=False)
class WaveAnswerTarget:
    recording_id: str
    theme: str

    def __post_init__(self) -> None:
        if (
            not _uuid(self.recording_id)
            or not isinstance(self.theme, str)
            or self.theme not in WAVE_ANSWER_THEMES
        ):
            _reject()

    @classmethod
    def decode(cls, raw: bytes) -> WaveAnswerTarget:
        obj = _document(raw)
        if set(obj) != {"recording_id", "theme"}:
            _reject()
        recording, theme = obj["recording_id"], obj["theme"]
        if not isinstance(recording, str) or not isinstance(theme, str):
            _reject()
        return cls(recording, theme)


@dataclass(frozen=True, slots=True, repr=False)
class WaveAnswer:
    event_id: str
    recording_id: str
    theme: str
    base_revision: int
    choice: str | None
    answered_at_ms: int
    shown_at_ms: int | None
    algorithm_version: str | None
    position: int | None

    def __post_init__(self) -> None:
        WaveAnswerTarget(self.recording_id, self.theme)
        if (
            not _uuid(self.event_id)
            or type(self.base_revision) is not int
            or not 0 <= self.base_revision <= _LIMIT
            or not _positive(self.answered_at_ms)
        ):
            _reject()
        if self.choice is None:
            if any(
                v is not None for v in (self.shown_at_ms, self.algorithm_version, self.position)
            ):
                _reject()
        elif (
            self.choice not in ("STRONG", "PARTIAL", "NO", "UNSURE")
            or self.algorithm_version != "playlist-indirect-v1"
            or self.shown_at_ms is None
            or not _positive(self.shown_at_ms)
            or self.shown_at_ms > self.answered_at_ms
            or type(self.position) is not int
            or self.position not in (8, 9, 10)
        ):
            _reject()

    @classmethod
    def decode(cls, raw: bytes) -> WaveAnswer:
        """Reject ambiguous JSON before any adapter can collapse duplicate fields."""
        obj = _document(raw)
        if set(obj) != {f.name for f in fields(cls)}:
            _reject()
        return cls(**obj)

    def receipt(self) -> bytes:
        """Store only an idempotency digest alongside the owner's event ID."""
        return sha256(json.dumps(asdict(self), separators=(",", ":")).encode()).digest()


@dataclass(frozen=True, slots=True, repr=False)
class WaveAnswerState:
    revision: int
    mutation: WaveAnswer

    def __post_init__(self) -> None:
        if not _positive(self.revision) or self.revision != self.mutation.base_revision + 1:
            _reject()

    def encode(self) -> bytes:
        return json.dumps(asdict(self), separators=(",", ":")).encode()


class WaveAnswerStatus(StrEnum):
    APPLIED = "APPLIED"
    REPLAY = "REPLAY"
    CONFLICT = "CONFLICT"


def decide_wave_answer(
    request: WaveAnswer,
    *,
    current: WaveAnswerState | None,
    accepted_digest: bytes | None,
) -> tuple[WaveAnswerStatus, WaveAnswerState | None]:
    """Pure decision inside one owner's transaction, after recording access checks.

    Lock the event and (recording, theme) keys in that scope. Only APPLIED writes
    the current state and receipt atomically. Keep a tombstone for explicit undo.
    """
    if current is not None and (
        current.mutation.recording_id != request.recording_id
        or current.mutation.theme != request.theme
    ):
        _reject()
    if accepted_digest is not None:
        if (
            accepted_digest != request.receipt()
            or current is None
            or current.revision <= request.base_revision
            or (current.revision == request.base_revision + 1 and current.mutation != request)
        ):
            _reject()
        return WaveAnswerStatus.REPLAY, current
    if current is not None and current.mutation.event_id == request.event_id:
        _reject()
    revision = current.revision if current is not None else 0
    if request.base_revision != revision:
        return WaveAnswerStatus.CONFLICT, current
    return WaveAnswerStatus.APPLIED, WaveAnswerState(revision + 1, request)

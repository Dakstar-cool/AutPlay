"""Personal answers over HTTP, durable receipts, rollback and two live DB sessions."""

import json
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict, replace
from threading import Barrier
from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import (
    DeviceSyncCursorRow,
    LibraryEntryRow,
    UserTrackRefRow,
    WaveAnswerReceiptRow,
    WaveAnswerRow,
)
from autplay.adapters.postgresql.wave_answer_authority import WaveAnswerAccessDenied
from autplay.adapters.postgresql.wave_answers import WaveAnswers
from autplay.application.music_account_reset import MusicAccountReset, music_reset_journal_epoch
from autplay.domain.auth import Principal
from autplay.domain.wave_answer import (
    WAVE_ANSWER_THEMES,
    WaveAnswer,
    WaveAnswerState,
    WaveAnswerStatus,
    WaveAnswerTarget,
)
from autplay.entrypoints.wave_answers_http import wave_answers_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from psycopg import Connection
from sqlalchemy import select, text
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness
from .test_core_invariants import (
    _append_applied_auto_match,
    _insert_recording,
    _insert_user,
    _insert_user_track_ref,
    _prepare_active_policy,
)
from .test_resource_admission_runtime import AdmissionHarness, admission
from .test_wave_answer_authority import _library

__all__ = ["admission"]
_ROOT = "/api/v1/wave-answers/v1"
_EPOCH = "AutPlay-Journal-Epoch"


def _bind(admission: AdmissionHarness, actor: Principal) -> UUID:
    epoch = uuid4()
    with admission.sessions.begin() as s:
        s.add(
            DeviceSyncCursorRow(
                user_id=actor.user_id, device_id=actor.device_id, journal_epoch=epoch
            )
        )
    return epoch


def _answer(recording: UUID) -> WaveAnswer:
    return WaveAnswer(
        str(uuid4()), str(recording), "running", 0, "NO", 5100, 1300, "playlist-indirect-v1", 8
    )


def test_two_devices_read_modify_undo_then_replay_after_restart(
    admission: AdmissionHarness,
) -> None:
    owner, recording, ref = _library(admission)
    actors = {"one": owner, "two": admission.actor(owner.user_id), "foreign": admission.actor()}

    def authenticate(request: Request) -> None:
        actor = actors.get(request.headers.get("authorization", ""))
        if actor is None:
            raise ApiError("access", "Sign in.", 401)
        request.state.principal = actor

    def app() -> FastAPI:
        result = FastAPI()
        install_error_handlers(result)
        result.include_router(
            wave_answers_router(WaveAnswers(admission.sessions), authenticate), prefix="/api/v1"
        )
        return result

    first = _answer(recording)
    target = {"recording_id": str(recording), "theme": first.theme}
    one, two, foreign = (
        {"authorization": key, _EPOCH: str(_bind(admission, actor))}
        for key, actor in actors.items()
    )
    read, write = f"{_ROOT}/read", f"{_ROOT}/write"
    with TestClient(app()) as client:
        assert client.get(_ROOT).status_code == 401
        assert client.get(_ROOT, headers=one).json() == {"version": 1}
        assert client.post(read, json=target, headers=two).content == b"null"
        result = client.post(write, json=asdict(first), headers=one)
        assert result.status_code == 200 and result.headers["AutPlay-Wave-Result"] == "APPLIED"
        assert result.content == WaveAnswerState(1, first).encode()
        assert "no-store" in result.headers["Cache-Control"]

    with TestClient(app()) as client:
        replay = client.post(write, json=asdict(first), headers=one)
        assert replay.headers["AutPlay-Wave-Result"] == "REPLAY"
        assert replay.content == client.post(read, json=target, headers=two).content
        stale = replace(first, choice="PARTIAL", event_id=str(uuid4()))
        conflict = client.post(write, json=asdict(stale), headers=two)
        assert conflict.status_code == 409 and conflict.headers["AutPlay-Wave-Result"] == "CONFLICT"
        assert conflict.content == replay.content
        undo = WaveAnswer(
            str(uuid4()), str(recording), first.theme, 1, None, 5200, None, None, None
        )
        assert client.post(write, json=asdict(undo), headers=two).status_code == 200
        again = client.post(write, json=asdict(first), headers=one)
        assert again.headers["AutPlay-Wave-Result"] == "REPLAY"
        assert again.content == WaveAnswerState(2, undo).encode()
        page = f"{_ROOT}/page"
        blank: dict[str, object] = {"states": [], "next": None}
        assert client.post(page, json={"offset": 0}, headers=foreign).json() == blank
        assert client.post(page, json={"offset": 0}, headers=two).json() == {
            "states": [asdict(WaveAnswerState(2, undo))],
            "next": None,
        }
        edited = replace(first, choice="PARTIAL")
        assert client.post(write, json=asdict(edited), headers=one).status_code == 400
        for path, body in ((write, asdict(first)), (read, target)):
            denied = client.post(path, headers=foreign, json=body)
            assert denied.status_code == 403
            assert first.event_id not in denied.text and first.theme not in denied.text
        with admission.sessions.begin() as s:
            assert len(s.scalars(select(WaveAnswerReceiptRow)).all()) == 2
            assert s.scalars(select(WaveAnswerRow)).one().choice is None
            for table in (
                "library.listening_event",
                "library.user_interaction_event",
                "library.user_track_preference",
                "library.portable_taste_signal",
            ):
                assert s.scalar(text(f"SELECT count(*) FROM {table}")) == 0
            s.execute(
                text(
                    "INSERT INTO library.user_track_preference"
                    "(user_track_ref_id, preference) VALUES (:ref,'DISLIKED')"
                ),
                {"ref": ref},
            )
        # Revocation must be checked before either returning a receipt or a conflict.
        for path, body in ((write, asdict(first)), (write, asdict(stale)), (read, target)):
            denied = client.post(path, headers=one, json=body)
            assert denied.status_code == 403 and "AutPlay-Wave-Result" not in denied.headers
            assert undo.event_id not in denied.text and str(recording) not in denied.text
        assert client.post(page, json={"offset": 0}, headers=one).json() == blank


def test_second_device_discovers_more_than_one_page(admission: AdmissionHarness) -> None:
    owner, recording, _ = _library(admission)
    phone = admission.actor(owner.user_id)
    store = WaveAnswers(admission.sessions)
    epoch = _bind(admission, owner)
    themes = sorted(WAVE_ANSWER_THEMES)[:10]
    for theme in themes:
        store.write(owner, replace(_answer(recording), theme=theme), epoch)
    first, cursor = store.page(phone, 0)
    assert cursor == 8 and len(first) == 8
    last, end = store.page(phone, cursor)
    assert end is None and len(last) == 2
    assert {state.mutation.theme for state in first + last} == set(themes)
    with admission.sessions.begin() as s:
        s.execute(text("UPDATE account.device SET revoked_at=now()"))
    with pytest.raises(WaveAnswerAccessDenied):
        store.page(phone, cursor)


def test_reject_ambiguous_or_private_inputs_before_write(admission: AdmissionHarness) -> None:
    owner, recording, _ = _library(admission)

    def authenticated(request: Request) -> None:
        request.state.principal = owner

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        wave_answers_router(WaveAnswers(admission.sessions), authenticated), prefix="/api/v1"
    )
    mutation = asdict(_answer(recording))
    epoch = str(_bind(admission, owner))
    headers = {"Content-Type": "application/json", _EPOCH: epoch}
    with TestClient(app) as client:
        page = f"{_ROOT}/page"
        for invalid in (
            client.request("GET", _ROOT, content=b"{}"),
            client.get(_ROOT + "?profile=private"),
            client.get(_ROOT, headers={"Content-Encoding": "gzip"}),
            client.post(page + "?profile=private", json={"offset": 0}),
            client.post(
                page,
                json={"offset": 0},
                headers={"Content-Type": "application/json;charset=latin1"},
            ),
            client.post(
                page,
                json={"offset": 0},
                headers={"Content-Type": "application/json;charset=utf-8;charset=utf-8"},
            ),
        ):
            assert invalid.status_code == 400
            assert "no-store" in invalid.headers["Cache-Control"]
            assert "AutPlay-Wave-Result" not in invalid.headers and "private" not in invalid.text
        assert (
            client.post(
                page,
                content=b'{"offset":0}'.ljust(8192),
                headers={"Content-Type": 'application/json; charset="UTF-8"'},
            ).status_code
            == 200
        )
        for values in (
            (),
            (epoch, epoch),
            (epoch, str(uuid4())),
            (f"{epoch},{epoch}",),
            ("bad",),
            (str(UUID(int=0)),),
            (epoch.replace("-", ""),),
        ):
            response = client.post(
                f"{_ROOT}/write", json=mutation, headers=[(_EPOCH, value) for value in values]
            )
            assert response.status_code == 400
            assert "AutPlay-Wave-Result" not in response.headers and epoch not in response.text
        for offset in (-1, True, 2**31, "1", None, 1.0):
            assert client.post(f"{_ROOT}/page", json={"offset": offset}).status_code == 400
        for path in ("read", "write"):
            url = f"{_ROOT}/{path}"
            body = {
                k: v
                for k, v in mutation.items()
                if path == "write" or k in ("recording_id", "theme")
            }
            raw = json.dumps(body)
            assert client.post(url, content=raw).status_code == 400
            assert client.post(url, headers=headers, content=" " * 8193).status_code == 413
            for bad in (
                raw[:-1] + ',"theme":"running"}',
                json.dumps(dict(body, owner_id=str(owner.user_id))),
                json.dumps(dict(body, theme=["running"])),
                json.dumps(dict(body, recording_id="l:123")),
                json.dumps(dict(body, theme="private-playlist")),
                "{",
            ):
                response = client.post(url, headers=headers, content=bad)
                assert response.status_code == 400 and "private-playlist" not in response.text
                assert str(owner.user_id) not in response.text
    with admission.sessions() as s:
        assert not s.scalar(select(WaveAnswerRow)) and not s.scalar(select(WaveAnswerReceiptRow))


@pytest.mark.parametrize("concurrent", ["retry", "edit", "different_theme"])
def test_concurrent_first_writes(admission: AdmissionHarness, concurrent: str) -> None:
    owner, recording, _ = _library(admission)
    second = admission.actor(owner.user_id)
    epochs = _bind(admission, owner), _bind(admission, second)
    first = _answer(recording)
    competing = {
        "retry": first,
        "edit": replace(first, event_id=str(uuid4()), choice="UNSURE"),
        "different_theme": replace(first, theme="tag:ambient"),
    }[concurrent]
    barrier = Barrier(2)

    def race(index: int) -> str:
        service = WaveAnswers(admission.sessions)
        barrier.wait(timeout=10)
        try:
            status, state = service.write(
                (owner, second)[index], (first, competing)[index], epochs[index]
            )
        except ValueError as exc:
            assert str(exc) == "WAVE_ANSWER_INVALID"
            return "invalid"
        assert state is not None and state.revision == 1
        return status.value

    with ThreadPoolExecutor(max_workers=2) as pool:
        outcomes = list(pool.map(race, (0, 1)))
    expected = {"retry": "REPLAY", "edit": "CONFLICT", "different_theme": "invalid"}
    assert sorted(outcomes) == ["APPLIED", expected[concurrent]]
    with admission.sessions() as s:
        accepted = s.scalars(select(WaveAnswerRow)).one()
        assert s.scalars(select(WaveAnswerReceiptRow)).one().event_id == accepted.event_id


def test_failed_receipt_rolls_back_state(admission: AdmissionHarness) -> None:
    owner, recording, _ = _library(admission)
    epoch = _bind(admission, owner)
    service = WaveAnswers(admission.sessions)
    request = _answer(recording)
    with admission.sessions.begin() as s:
        s.execute(text("ALTER TABLE wave.answer_receipt ADD CONSTRAINT test_reject CHECK(false)"))
    with pytest.raises(DBAPIError):
        service.write(owner, request, epoch)
    assert service.read(owner, WaveAnswerTarget(str(recording), request.theme)) is None
    with admission.sessions.begin() as s:
        s.execute(text("ALTER TABLE wave.answer_receipt DROP CONSTRAINT test_reject"))
    assert service.write(owner, request, epoch)[0] is WaveAnswerStatus.APPLIED


def test_reset_is_scoped_including_shared_recording_and_event_ids(
    admission: AdmissionHarness, database_connection: Connection[Any]
) -> None:
    first, recording, _ = _library(admission)
    other = admission.actor()
    # Give both profiles legitimate access to the exact same recording and theme.
    db = database_connection
    matcher, calibrator, threshold = _prepare_active_policy(db, _insert_user(db, role="OWNER"))
    ref = _insert_user_track_ref(db, other.user_id)
    _append_applied_auto_match(
        db,
        user_id=other.user_id,
        user_track_ref_id=ref,
        selected_recording_id=recording,
        second_recording_id=_insert_recording(db, "Alternative"),
        matcher=matcher,
        calibrator=calibrator,
        threshold=threshold,
    )
    db.execute(
        "INSERT INTO library.library_entry (user_id,user_track_ref_id,source,availability_status) "
        "VALUES (%s,%s,'LOCAL','LOCAL')",
        (other.user_id, ref),
    )
    db.commit()
    service = WaveAnswers(admission.sessions)
    original = _answer(recording)
    another = replace(original, choice="PARTIAL")
    target = WaveAnswerTarget(str(recording), original.theme)
    first_epoch, other_epoch = _bind(admission, first), _bind(admission, other)
    assert service.write(first, original, first_epoch)[0] is WaveAnswerStatus.APPLIED
    assert service.read(other, target) is None
    assert service.page(other, 0) == ([], None)
    assert service.write(other, another, other_epoch)[0] is WaveAnswerStatus.APPLIED
    for actor, expected in ((first, original), (other, another)):
        state = WaveAnswerState(1, expected)
        assert service.read(actor, target) == state
        assert service.page(actor, 0) == ([state], None)
    MusicAccountReset(admission.sessions).start(first, uuid4(), None)
    with pytest.raises(WaveAnswerAccessDenied):
        service.write(first, original, first_epoch)
    with admission.sessions() as s:
        assert s.scalars(select(WaveAnswerRow.user_id)).all() == [other.user_id]
        assert s.scalars(select(WaveAnswerReceiptRow.user_id)).all() == [other.user_id]
    assert service.write(other, another, other_epoch) == (
        WaveAnswerStatus.REPLAY,
        WaveAnswerState(1, another),
    )


def test_write_requires_this_devices_current_bound_journal(admission: AdmissionHarness) -> None:
    actor, recording, _ = _library(admission)
    other_epoch = _bind(admission, admission.actor(actor.user_id))
    store = WaveAnswers(admission.sessions)
    event = _answer(recording)
    with pytest.raises(WaveAnswerAccessDenied):
        store.write(actor, event, other_epoch)
    epoch = _bind(admission, actor)
    with pytest.raises(WaveAnswerAccessDenied):
        store.write(actor, event, other_epoch)
    with admission.sessions.begin() as s:
        s.get_one(DeviceSyncCursorRow, actor.device_id).journal_epoch = None
    with pytest.raises(WaveAnswerAccessDenied):
        store.write(actor, event, epoch)
    with admission.sessions() as s:
        assert not s.scalar(select(WaveAnswerRow)) and not s.scalar(select(WaveAnswerReceiptRow))


def test_delayed_first_write_after_ack_and_readding_recording(admission: AdmissionHarness) -> None:
    actor, recording, ref = _library(admission)
    old_epoch = _bind(admission, actor)

    def authenticated(request: Request) -> None:
        request.state.principal = actor

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        wave_answers_router(WaveAnswers(admission.sessions), authenticated), prefix="/api/v1"
    )
    old = _answer(recording)
    url = f"{_ROOT}/write"
    with TestClient(app) as client:
        sent = client.post(url, json=asdict(old), headers={_EPOCH: str(old_epoch)})
        assert sent.status_code == 200 and sent.headers["AutPlay-Wave-Result"] == "APPLIED"

        reset = MusicAccountReset(admission.sessions)
        operation = uuid4()
        reset.start(actor, operation, None)
        epoch = music_reset_journal_epoch(operation, actor.device_id)
        reset.acknowledge(replace(actor, pending_music_reset_id=operation), operation, epoch)
        # A fresh Bearer check after acknowledgement returns the same session with the new reset.
        actor = replace(actor, music_reset_id=operation)
        with admission.sessions.begin() as s:
            track = s.get_one(UserTrackRefRow, ref)
            assert track.deleted_at is not None
            track.deleted_at = None
            track.row_version += 1
            s.add(
                LibraryEntryRow(
                    user_id=actor.user_id,
                    user_track_ref_id=ref,
                    source="LOCAL",
                    availability_status="LOCAL",
                )
            )
        delayed = client.post(url, json=asdict(old), headers={_EPOCH: str(old_epoch)})
        assert delayed.status_code == 403 and "AutPlay-Wave-Result" not in delayed.headers
        assert old.event_id not in delayed.text and str(epoch) not in delayed.text
        with admission.sessions() as s:
            assert not s.scalar(select(WaveAnswerRow))
            assert not s.scalar(select(WaveAnswerReceiptRow))
        fresh = _answer(recording)
        applied = client.post(url, json=asdict(fresh), headers={_EPOCH: str(epoch)})
        assert applied.status_code == 200 and applied.content == WaveAnswerState(1, fresh).encode()

        # A later journal replacement supersedes even the epoch computed at reset.
        replacement = uuid4()
        with admission.sessions.begin() as s:
            s.get_one(DeviceSyncCursorRow, actor.device_id).journal_epoch = replacement
        for event in (old, fresh):
            denied = client.post(url, json=asdict(event), headers={_EPOCH: str(epoch)})
            assert denied.status_code == 403 and "AutPlay-Wave-Result" not in denied.headers
            assert fresh.event_id not in denied.text
        retry = client.post(url, json=asdict(fresh), headers={_EPOCH: str(replacement)})
        assert retry.status_code == 200 and retry.headers["AutPlay-Wave-Result"] == "REPLAY"


def test_guard_receipt_and_cascade_on_account_deletion(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    previous = "0096_playlist_themes"
    name = empty_database_name
    database_harness.upgrade(name, previous)
    database_harness.upgrade(name)
    with database_harness.connect(name) as conn:
        user = conn.execute(
            "INSERT INTO account.user_account(display_name) VALUES ('QA') RETURNING user_id"
        ).fetchone()
        assert user
        conn.execute(
            "INSERT INTO wave.answer_receipt VALUES (%s,uuidv7(),sha256('unit'))", (user[0],)
        )
        conn.commit()
    with pytest.raises(DBAPIError, match="personal wave answers exist") as failure:
        database_harness.downgrade(name, previous)
    assert getattr(failure.value.orig, "sqlstate", None) == "23514"
    with database_harness.connect(name) as conn:
        assert conn.execute("SELECT user_id FROM wave.answer_receipt").fetchall() == [user]
        conn.execute("DELETE FROM account.user_account WHERE user_id=%s", (user[0],))
        assert not conn.execute("SELECT FROM wave.answer_receipt").fetchall()
        conn.commit()
    database_harness.downgrade(name, previous)
    database_harness.upgrade(name)

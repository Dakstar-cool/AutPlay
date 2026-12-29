"""Synthetic personal-wave authorization with real session and library locks."""

from dataclasses import replace
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import AudioVariantRow, RecordingRow, UserTrackRefRow
from autplay.adapters.postgresql.wave_answer_authority import (
    WaveAnswerAccessDenied,
    require_wave_answer_access,
)
from autplay.application.music_library import MusicError
from autplay.domain.auth import Principal
from sqlalchemy import select, text
from sqlalchemy.exc import OperationalError
from sqlalchemy.orm import Session

from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


def _library(harness: AdmissionHarness) -> tuple[Principal, UUID, UUID]:
    actor = harness.actor()
    recording = harness.recording(actor)
    with harness.sessions.begin() as session:
        session.get_one(RecordingRow, recording).identity_status = "ACTIVE"
        ref = session.scalars(
            select(UserTrackRefRow.user_track_ref_id).where(
                UserTrackRefRow.user_id == actor.user_id, UserTrackRefRow.recording_id == recording
            )
        ).one()
    return actor, recording, ref


def _denied(session: Session, actor: Principal, recording: UUID) -> None:
    with pytest.raises(WaveAnswerAccessDenied) as failure:
        require_wave_answer_access(session, actor, recording)
    assert failure.value.args == ("WAVE_ANSWER_ACCESS_DENIED",)


def test_answer_requires_current_session_and_owner_recording(admission: AdmissionHarness) -> None:
    actor, recording, ref = _library(admission)
    second = admission.actor(actor.user_id, legacy=True)
    foreign = admission.actor()
    with admission.sessions.begin() as session:
        require_wave_answer_access(session, actor, recording)
        require_wave_answer_access(session, second, recording)
        _denied(session, actor, ref)
        _denied(session, actor, uuid4())
        _denied(session, foreign, recording)
        _denied(session, replace(actor, device_id=second.device_id), recording)
        _denied(session, replace(actor, session_id=foreign.session_id), recording)
        _denied(session, replace(actor, session_id=uuid4()), recording)
        _denied(session, replace(actor, music_reset_id=uuid4()), recording)
        _denied(session, replace(actor, pending_music_reset_id=uuid4()), recording)


def test_answer_revalidates_authority_after_bearer(admission: AdmissionHarness) -> None:
    actor, recording, _ = _library(admission)
    for change in (
        "UPDATE account.user_session SET revoked_at=now()",
        "UPDATE account.user_session SET issued_at=now()-interval '2 days',"
        " expires_at=now()-interval '1 day'",
        "UPDATE account.device SET revoked_at=now()",
        "UPDATE account.user_account SET status='DISABLED'",
        "UPDATE account.user_account SET deleted_at=now()",
        "UPDATE account.device SET music_reset_id=uuidv7()",
        "UPDATE account.user_account SET music_reset_id=uuidv7()",
    ):
        # Roll back each independent transition on the isolated fixture database.
        with admission.sessions() as session:
            session.execute(text(change))
            _denied(session, actor, recording)
    with admission.sessions() as session:
        reset = uuid4()
        session.execute(text("UPDATE account.user_account SET music_reset_id=:id"), {"id": reset})
        session.execute(text("UPDATE account.device SET music_reset_id=:id"), {"id": reset})
        _denied(session, actor, recording)
        require_wave_answer_access(session, replace(actor, music_reset_id=reset), recording)


def test_answer_requires_live_available_library_binding(admission: AdmissionHarness) -> None:
    actor, recording, _ = _library(admission)
    for change in (
        "UPDATE library.library_entry SET removed_at=now()",
        "UPDATE library.library_entry SET availability_status='PENDING'",
        "UPDATE library.library_entry SET availability_status='NOT_FOUND'",
        "UPDATE library.library_entry SET availability_status='AMBIGUOUS'",
        "UPDATE library.library_entry SET availability_status='VAULT'",
        "UPDATE library.user_track_ref SET deleted_at=now()",
        "UPDATE catalog.recording SET identity_status='PROVISIONAL'",
        "UPDATE catalog.recording SET deleted_at=now()",
    ):
        with admission.sessions() as session:
            session.execute(text(change))
            _denied(session, actor, recording)
    with admission.sessions() as session:
        session.execute(text("UPDATE library.library_entry SET availability_status='EXTERNAL'"))
        require_wave_answer_access(session, actor, recording)


def test_answer_requires_playable_vault_replica(admission: AdmissionHarness) -> None:
    actor = admission.actor()
    variant = admission.variant(actor)
    with admission.sessions.begin() as session:
        recording = session.get_one(AudioVariantRow, variant).recording_id
        session.get_one(RecordingRow, recording).identity_status = "ACTIVE"
        session.execute(text("UPDATE library.library_entry SET availability_status='VAULT'"))
        require_wave_answer_access(session, actor, recording)
        session.execute(text("UPDATE vault.vault_replica SET replica_status='MISSING'"))
        _denied(session, actor, recording)


def test_answer_respects_owner_preference_and_portable_veto(admission: AdmissionHarness) -> None:
    actor, recording, ref = _library(admission)
    for preference, excluded in (("DISLIKED", False), ("NEUTRAL", True)):
        with admission.sessions() as session:
            session.execute(
                text(
                    "INSERT INTO library.user_track_preference "
                    "(user_track_ref_id, preference, excluded_from_taste) VALUES (:id,:p,:x)"
                ),
                {"id": ref, "p": preference, "x": excluded},
            )
            _denied(session, actor, recording)
            session.execute(
                text(
                    "UPDATE library.user_track_preference SET preference='NEUTRAL',"
                    " excluded_from_taste=false WHERE user_track_ref_id=:id"
                ),
                {"id": ref},
            )
            require_wave_answer_access(session, actor, recording)
    for signal in ("DISLIKE", "EXCLUDE", "SKIP", "COMPLETE"):
        with admission.sessions() as session:
            session.execute(
                text(
                    "INSERT INTO library.portable_taste_signal "
                    "(user_id,record_id,user_track_ref_id,interaction,weight,"
                    "occurred_at_ms,updated_at) "
                    "VALUES (:owner,uuidv7(),:ref,:signal,:weight,1,now())"
                ),
                {
                    "owner": actor.user_id,
                    "ref": ref,
                    "signal": signal,
                    "weight": 1000 if signal == "COMPLETE" else -1,
                },
            )
            if signal in ("SKIP", "COMPLETE"):
                require_wave_answer_access(session, actor, recording)
            else:
                _denied(session, actor, recording)


def test_answer_holds_authority_and_target_until_commit(admission: AdmissionHarness) -> None:
    actor, recording, _ = _library(admission)
    with admission.sessions.begin() as session:
        require_wave_answer_access(session, actor, recording)
        for table in (
            "account.user_account",
            "account.device",
            "account.user_session",
            "library.library_entry",
            "library.user_track_ref",
            "catalog.recording",
        ):
            with pytest.raises(OperationalError) as blocked, admission.sessions.begin() as other:
                other.execute(text(f"SELECT 1 FROM {table} FOR UPDATE NOWAIT"))
            assert getattr(blocked.value.orig, "sqlstate", None) == "55P03"
    with admission.sessions.begin() as other:
        other.execute(text("UPDATE account.device SET revoked_at=now()"))
    with admission.sessions.begin() as session:
        _denied(session, actor, recording)


def test_answer_distinguishes_transient_contention_from_denial(admission: AdmissionHarness) -> None:
    actor, recording, _ = _library(admission)
    with admission.sessions.begin() as other:
        other.execute(text("SELECT 1 FROM account.user_session FOR UPDATE"))
        with pytest.raises(MusicError) as failed, admission.sessions.begin() as session:
            require_wave_answer_access(session, actor, recording)
        assert failed.value.code == "music_authority_busy" and failed.value.retryable

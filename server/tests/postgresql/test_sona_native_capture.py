"""Original-request collection, consent fences and atomicity on real PostgreSQL."""

from __future__ import annotations

import json
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from hashlib import sha256
from threading import Barrier, Event
from types import SimpleNamespace
from typing import Any
from uuid import UUID, uuid4, uuid7

import pytest
import rfc8785
from autplay.adapters.postgresql import sona_native_capture
from autplay.adapters.postgresql.models.library import UserTrackRefRow
from autplay.adapters.postgresql.models.sync import DeviceEventInboxRow, SyncEventRow
from autplay.adapters.postgresql.recommendations import (
    SqlAlchemyOfflinePackRepository,
    SqlAlchemyRecommendationRuntime,
)
from autplay.adapters.postgresql.sona_native_capture import (
    SqlAlchemySonaNativeCapture,
    cleanup_native_capture,
)
from autplay.adapters.postgresql.sona_native_dataset import audit_native_dataset
from autplay.application.recommendations import (
    RecommendationService,
    StaticRecommendationVersionRegistry,
    baseline_pipeline_definition,
)
from autplay.application.sona_shadow import recommendation_ranking_document
from autplay.application.sync import SyncService, _aggregate, _server_event
from autplay.domain.auth import AccountRole
from autplay.domain.recommendations import JsonValue, RecommendationQuery, RecommendationSurface
from autplay.domain.training_consent import TrainingConsentEvidenceError, TrainingConsentHistory
from autplay.entrypoints import sona_native_dataset as native_cli
from psycopg import Connection
from sqlalchemy import text
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import Session, sessionmaker

from .conftest import DatabaseHarness
from .test_adaptive_recommendation_runtime import _recording
from .test_core_invariants import (
    _append_applied_auto_match,
    _insert_recording,
    _insert_user,
    _insert_user_track_ref,
    _prepare_active_policy,
)
from .test_recommendation_runtime import _seed_many_candidates, _vault_recording
from .test_social_s1c import _device_principal, _principal
from .test_sync_runtime import _bind, _event, _rehash
from .test_training_consent import PairingHarness, command, service
from .test_training_consent import base_pair as base_pair
from .test_training_consent import pair as pair
from .test_web_passkeys import _assertion, _finish, _register, web_harness


def _runtime(
    pair: PairingHarness,
    *,
    enabled: bool = True,
    history_start: datetime | None = None,
    cpu_version: str = "1",
    policy: str = "1",
) -> tuple[RecommendationService, SqlAlchemySonaNativeCapture]:
    sessions = sessionmaker(pair.engine, expire_on_commit=False)
    capture = SqlAlchemySonaNativeCapture(service(pair), history_start=history_start)
    runtime = SqlAlchemyRecommendationRuntime(
        sessions,
        native_capture=capture if enabled else None,
        snapshot_policy_version=policy,
    )
    return RecommendationService(
        snapshots=runtime,
        traces=runtime,
        registry=StaticRecommendationVersionRegistry(baseline_pipeline_definition(cpu_version)),
        ids=uuid7,
        clock=lambda: datetime.now(UTC),
        packs=SqlAlchemyOfflinePackRepository(runtime),
        atomic_writer=runtime if enabled else None,
    ), capture


def _track(pair: PairingHarness) -> UUID:
    with Session(pair.engine) as session, session.begin():
        provider = uuid4()
        session.execute(
            text(
                "INSERT INTO identity.source_provider "
                "(provider_id,provider_key,display_name,adapter_id,adapter_version) "
                "VALUES (:id,'capture.fixture','Capture fixture','fixture','1')"
            ),
            {"id": provider},
        )
        recording = _vault_recording(session, pair.actor.user_id, index=0, provider_id=provider)
        return recording


def _fact(
    pair: PairingHarness,
    *,
    sequence: int = 1,
    proven: bool = True,
    recording_id: UUID | None = None,
) -> UUID:
    identifier = uuid4()
    with Session(pair.engine) as session, session.begin():
        values = {
            "event_id": identifier,
            "user_id": pair.actor.user_id,
            "event_type": "LISTENING_EVENT_RECORDED",
            "schema_version": 1,
            "aggregate_type": "LISTENING_EVENT",
            "aggregate_id": identifier,
            "payload": {
                "interaction_type": "LISTENING_EVENT_RECORDED",
                "played_ms": 1000,
                "recording_id": str(recording_id) if recording_id is not None else None,
            },
        }
        session.add(SyncEventRow(**values, origin_device_id=pair.actor.device_id))
        if proven:
            session.add(
                DeviceEventInboxRow(
                    **values,
                    device_id=pair.actor.device_id,
                    device_sequence=sequence,
                    occurred_at=datetime.now(UTC),
                    apply_status="APPLIED",
                    request_hash=b"s" * 32,
                    terminal_ack={
                        "event_id": str(identifier),
                        "device_sequence": sequence,
                        "outcome": "APPLIED",
                        "aggregate_server_id": str(identifier),
                    },
                )
            )
    return identifier


def test_current_reference_cannot_repair_a_missing_preference_binding(pair: PairingHarness) -> None:
    owner = pair.actor.user_id
    local, server, foreign = uuid4(), uuid4(), uuid4()
    with Session(pair.engine) as session, session.begin():
        other = _principal(session, "Another owner", datetime.now(UTC))
        for ref, user in ((local, owner), (server, owner), (foreign, other.user_id)):
            session.add(UserTrackRefRow(user_track_ref_id=ref, user_id=user))
        session.flush()
        for explicit in (server, None, foreign, uuid4()):
            payload = {"local_user_track_ref_id": str(local), "preference": "LIKED"}
            if explicit is not None:
                payload["server_user_track_ref_id"] = str(explicit)
            session.add(
                SyncEventRow(
                    event_id=uuid4(),
                    user_id=owner,
                    origin_device_id=pair.actor.device_id,
                    event_type="USER_TRACK_PREFERENCE_SET",
                    schema_version=1,
                    aggregate_type="USER_TRACK_PREFERENCE",
                    aggregate_id=local,
                    payload=payload,
                )
            )
        session.flush()
        documents = session.scalars(
            text(sona_native_capture._SOURCES), {"owner": owner, "watermark": 2**63 - 1}
        ).all()
        assert len(documents) == 4
        for document in documents:
            # Binding alone cannot replace a missing inbox event.
            assert document["provenance_matches"] is False
            assert document["preference_binding"] is None


def _documents(pair: PairingHarness) -> list[dict[str, Any]]:
    with Session(pair.engine) as session:
        rows = session.execute(text("SELECT payload,payload_sha256 FROM ml.sona_native_capture"))
        result = []
        for payload, digest in rows:
            assert sha256(payload).digest() == digest
            document = json.loads(payload)
            assert rfc8785.dumps(document) == payload
            result.append(document)
        return result


@pytest.mark.parametrize("surface", list(RecommendationSurface))
def test_original_inputs_and_all_surfaces_are_collected(
    pair: PairingHarness, surface: RecommendationSurface
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recording = _track(pair)
    event_id = _fact(pair)
    recommendations, _ = _runtime(pair)
    response = recommendations.recommend(RecommendationQuery(pair.actor.user_id, surface, limit=3))
    [document] = _documents(pair)
    assert document["collection_status"] == "COLLECTED"
    assert document["schema"] == "AUTPLAY_P11_NATIVE_COLLECTION_V2"
    assert "history_scope" not in document
    assert document["surface"] == surface.value
    assert document["quality_eligible"] is False
    assert document["candidate_count"] == 1
    assert (
        document["input_snapshot_sha256"]
        == sha256(rfc8785.dumps(document["input_snapshot"])).hexdigest()
    )
    assert document["request_sha256"] == response.request.request_sha256
    assert document["ranking"] == recommendation_ranking_document(response.items)
    # This fixture has a Vault copy only: offline P11 correctly excludes it.
    expected = [] if surface is RecommendationSurface.OFFLINE_PACK else [recording]
    assert [item.recording_id for item in response.items] == expected
    assert [score["recording_id"] for score in document["candidate_scores"]] == [
        str(item) for item in expected
    ]
    assert document["source_facts"][0]["event_id"] == str(event_id)
    assert (
        recommendations.exact_replay(
            pair.actor.user_id, response.request.recommendation_request_id
        ).items
        == response.items
    )
    assert len(_documents(pair)) == 1


def test_history_start_is_inclusive_and_never_rewrites_prior_facts(pair: PairingHarness) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    _track(pair)
    prior = _fact(pair, proven=False)
    current = _fact(pair, sequence=2)
    with Session(pair.engine) as db, db.begin():
        start: datetime = db.execute(text("SELECT date_trunc('second', now())")).scalar_one()
        db.execute(
            text("UPDATE sync.sync_event SET created_at=:ts WHERE event_id=:event"),
            [
                {"ts": start - timedelta(microseconds=1), "event": prior},
                {"ts": start, "event": current},
            ],
        )
    query = RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
    future, _ = _runtime(pair, history_start=start + timedelta(days=1))
    future.recommend(query)
    [original] = _documents(pair)
    assert "history_scope" not in original
    assert original["collection_status"] == "SOURCE_PROVENANCE_GAP"
    assert len(original["source_facts"]) == 2
    scoped, _ = _runtime(pair, history_start=start)
    scoped.recommend(query)
    docs = _documents(pair)
    assert original in docs
    [document] = [doc for doc in docs if "history_scope" in doc]
    assert document["history_scope"] == {
        "policy": "SERVER_ACCEPTANCE_UTC_V1",
        "start_utc": start.astimezone(UTC).isoformat().replace("+00:00", "Z"),
        "prior_sync": 1,
        "prior_portable": 0,
    }
    assert document["admission_blocker"] == "SCOPED_HISTORY_REVIEW_REQUIRED"
    assert document["quality_eligible"] is False
    assert document["collection_status"] == "COLLECTED"
    assert [fact["event_id"] for fact in document["source_facts"]] == [str(current)]
    assert document["ranking"] == original["ranking"]
    with Session(pair.engine) as session:
        session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
        report = audit_native_dataset(
            session,
            consent=service(pair),
            history=pair.consent_ledger.read(),
            train_end_ms=1,
            validation_end_ms=2,
        )
    assert report["capture_count"] == 2
    assert report["capture_decode_rejections"] == {}
    counts = report["rejection_counts"]
    assert isinstance(counts, dict) and counts["SCOPED_HISTORY_REVIEW_REQUIRED"] == 1
    assert report["training_started"] is False
    with Session(pair.engine) as session:
        session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
        restricted = audit_native_dataset(
            session,
            consent=service(pair),
            history=pair.consent_ledger.read(),
            train_end_ms=int((start + timedelta(days=10)).timestamp() * 1000),
            validation_end_ms=int((start + timedelta(days=20)).timestamp() * 1000),
            history_start=start,
        )
    assert restricted["scope_verified"] == restricted["capture_count"] == 1
    assert restricted["closed_test_windows"] == 0
    assert restricted["capture_decode_rejections"] == {"HISTORY_SCOPE_MISMATCH": 1}
    assert restricted["rejection_counts"] == {"SCOPED_HISTORY_REVIEW_REQUIRED": 1}
    assert restricted["model_comparison_started"] is restricted["quality_eligible"] is False
    assert str(pair.actor.user_id) not in str(restricted)
    assert _documents(pair) == docs


@pytest.mark.parametrize(
    ("cpu", "policy"),
    [("5", "6"), ("6", "7"), ("7", "8"), ("8", "9"), ("8", "10"), ("9", "11"), ("10", "11")],
)
def test_r15_cli_counts_scoped_baseline_and_discards_report_if_consent_changes(
    pair: PairingHarness,
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    cpu: str,
    policy: str,
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    _track(pair)
    start = datetime.now(UTC).replace(microsecond=0) - timedelta(days=30)
    recommendations, _ = _runtime(pair, history_start=start, cpu_version=cpu, policy=policy)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    before = _documents(pair)
    assert before[0]["input_snapshot"]["schema_version"] == int(policy)
    if policy in {"9", "10", "11"}:
        assert (
            before[0]["input_snapshot"]["selection_policy"]
            == {
                "9": "related_likes_v9",
                "10": "balanced_liked_rotation_v10",
                "11": "audio_similarity_v11",
            }[policy]
        )
    if cpu != "5":
        assert before[0]["input_snapshot"]["owner_organic_play_count"] == 0
    [track] = before[0]["input_snapshot"]["tracks"]
    for field in ("other_artist_likes", "other_release_likes"):
        if policy in {"9", "10", "11"}:
            assert track[field] == 0
        else:
            assert field not in track
    for field in ("audio_similarity_ppm", "audio_profile"):
        if policy == "11":
            assert track[field] is None
        else:
            assert field not in track
    settings = SimpleNamespace(
        native_history_start_utc=start.isoformat().replace("+00:00", "Z"),
        database_url=SimpleNamespace(get_secret_value=lambda: pair.engine.url),
    )
    monkeypatch.setattr(native_cli, "load_api_settings", lambda: settings)
    monkeypatch.setattr(native_cli, "build_training_consent_ledger", lambda _: pair.consent_ledger)
    args = [
        "--r15",
        "--train-end",
        (start + timedelta(days=10)).isoformat(),
        "--validation-end",
        (start + timedelta(days=20)).isoformat(),
    ]
    capsys.readouterr()
    assert native_cli.main(args) == 0
    output = capsys.readouterr()
    assert str(pair.actor.user_id) not in output.out and str(pair.actor.device_id) not in output.out
    report = json.loads(output.out)
    assert report["scope_verified"] == report[f"cpu{cpu}_snapshot{policy}_count"] == 1
    assert (
        report["cpu5_snapshot6_count"]
        + report["cpu5_snapshot7_count"]
        + report["cpu6_snapshot7_count"]
        + report["cpu7_snapshot8_count"]
        + report["cpu8_snapshot9_count"]
        + report["cpu8_snapshot10_count"]
        + report["cpu9_snapshot11_count"]
        + report["cpu10_snapshot11_count"]
        == 1
    )
    assert report["closed_test_windows"] == report["structurally_valid_cases"] == 0
    assert report["quality_eligible"] is report["model_comparison_started"] is False

    reads = iter((pair.consent_ledger.read(), TrainingConsentHistory({}, {})))
    monkeypatch.setattr(pair.consent_ledger, "read", lambda: next(reads))
    assert native_cli.main(args) == 2
    blocked = capsys.readouterr()
    assert not blocked.out
    assert json.loads(blocked.err)["code"] == "CONSENT_CHANGED_DURING_AUDIT"
    assert _documents(pair) == before


@pytest.mark.parametrize(("cpu", "policy"), [("8", "9"), ("8", "10"), ("9", "11"), ("10", "11")])
def test_related_likes_are_frozen_before_the_queued_recording_leaves_the_snapshot(
    pair: PairingHarness, database_connection: Connection[Any], cpu: str, policy: str
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    owner = pair.actor.user_id
    with Session(pair.engine) as session, session.begin():
        liked = _seed_many_candidates(session, pair.actor, 1025)
    db = database_connection
    ref = _insert_user_track_ref(db, owner)
    matcher, calibrator, threshold = _prepare_active_policy(db, _insert_user(db, role="OWNER"))
    _append_applied_auto_match(
        db,
        user_id=owner,
        user_track_ref_id=ref,
        selected_recording_id=liked,
        second_recording_id=_insert_recording(db, "other"),
        matcher=matcher,
        calibrator=calibrator,
        threshold=threshold,
    )
    db.execute(
        "INSERT INTO library.user_track_preference (user_track_ref_id, preference) "
        "VALUES (%s, 'LIKED')",
        (ref,),
    )
    db.commit()
    recommendations, _ = _runtime(pair, cpu_version=cpu, policy=policy)
    response = recommendations.recommend(
        RecommendationQuery(
            owner, RecommendationSurface.RECOMMENDATIONS, excluded_recording_ids=(liked,)
        )
    )
    [document] = _documents(pair)
    tracks = document["input_snapshot"]["tracks"]
    assert len(tracks) == 1024
    assert all(t["recording_id"] != str(liked) for t in tracks)
    assert all(t["other_artist_likes"] == 1 and t["other_release_likes"] == 0 for t in tracks)
    assert document["input_snapshot_sha256"] == response.request.snapshot.input_snapshot_sha256
    assert document["ranking"] == recommendation_ranking_document(response.items)
    assert any(
        c.source_key == "related_likes" for item in response.items for c in item.contributions
    )


def test_preference_binding_is_server_only_and_survives_ref_deletion(
    pair: PairingHarness, database_connection: Connection[Any]
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    owner = pair.actor.user_id
    recording = _track(pair)
    db = database_connection
    ref = _insert_user_track_ref(db, owner)
    matcher, calibrator, threshold = _prepare_active_policy(db, _insert_user(db, role="OWNER"))
    _append_applied_auto_match(
        db,
        user_id=owner,
        user_track_ref_id=ref,
        selected_recording_id=recording,
        second_recording_id=_insert_recording(db, "other"),
        matcher=matcher,
        calibrator=calibrator,
        threshold=threshold,
    )
    db.commit()
    sync = SyncService(pair.engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
    binding = _bind(sync, pair.actor, uuid4())

    def push(sequence: int, **extra: str) -> dict[str, Any]:
        event = _event(
            pair.actor,
            uuid4(),
            sequence,
            "USER_TRACK_PREFERENCE_SET",
            "USER_TRACK_PREFERENCE",
            {
                "local_user_track_ref_id": str(ref),
                "preference": "LIKED",
                "excluded_from_taste": False,
                **extra,
            },
        )
        event["server_profile_id"] = binding["server_profile_id"]
        _rehash(event)
        ack: dict[str, Any] = sync.push(pair.actor, {**binding, "events": [event]}, uuid4())[
            "acks"
        ][0]
        return ack

    assert push(1, accepted_recording_id=str(recording))["outcome"] == "REJECTED"
    ack = push(2)
    assert ack["outcome"] == "APPLIED"
    with Session(pair.engine) as session, session.begin():
        row = session.query(SyncEventRow).filter_by(event_id=UUID(ack["event_id"])).one()
        assert "accepted_recording_id" not in _server_event(row)["payload"]
        assert "accepted_recording_id" not in _aggregate(row)["payload"]
        assert isinstance(row.payload, dict)
        assert row.payload["accepted_recording_id"] == str(recording)
        reference = session.get(UserTrackRefRow, ref)
        assert reference is not None
        reference.deleted_at = datetime.now(UTC)
    recommendations, _ = _runtime(pair)
    recommendations.recommend(RecommendationQuery(owner, RecommendationSurface.HOME))
    [document] = _documents(pair)
    [fact] = document["source_facts"]
    assert fact["provenance_matches"] is True
    assert fact["command_receipt"]["ack"] == ack
    assert fact["preference_binding"]["recording_id"] == str(recording)
    assert fact["preference_binding"]["user_track_ref_id"] == str(ref)


@pytest.mark.parametrize("decision", [None, "DENIED", "WITHDRAWN"])
def test_no_collection_without_current_grant(pair: PairingHarness, decision: str | None) -> None:
    if decision is not None:
        service(pair).decide(pair.actor, command(pair, decision))
    recommendations, _ = _runtime(pair)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    assert not _documents(pair)


def test_disabled_collection_preserves_existing_path(pair: PairingHarness) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair, enabled=False)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    assert not _documents(pair)


def test_unconsented_recommendation_can_finish_during_device_read(pair: PairingHarness) -> None:
    recommendations, _ = _runtime(pair)
    owner = pair.actor.user_id
    with Session(pair.engine) as reader:
        reader.execute(
            text("SELECT user_id FROM account.user_account WHERE user_id=:id FOR SHARE"),
            {"id": owner},
        )
        recommendations.recommend(RecommendationQuery(owner, RecommendationSurface.HOME))
    assert not _documents(pair)


def test_capture_failure_rolls_back_snapshot_trace_and_items(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    _track(pair)
    recommendations, capture = _runtime(pair)
    original = capture.save

    def fail(*args: Any, **kwargs: Any) -> None:
        original(*args, **kwargs)
        raise RuntimeError("injected_capture_failure")

    monkeypatch.setattr(capture, "save", fail)
    with pytest.raises(RuntimeError, match="injected_capture_failure"):
        recommendations.recommend(
            RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
        )
    with Session(pair.engine) as session:
        for table in (
            "sona_native_capture",
            "recommendation_request",
            "recommendation_item",
            "recommendation_input_snapshot",
        ):
            assert session.scalar(text(f"SELECT count(*) FROM ml.{table}")) == 0


def test_independent_evidence_is_required(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)

    def unavailable() -> None:
        raise TrainingConsentEvidenceError

    monkeypatch.setattr(pair.consent_ledger, "read", unavailable)
    with pytest.raises(TrainingConsentEvidenceError):
        recommendations.recommend(
            RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
        )
    assert not _documents(pair)


def test_independent_evidence_is_rechecked_before_writing(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    payload = sona_native_capture._capture_payload

    def unavailable() -> None:
        raise TrainingConsentEvidenceError

    def lose_evidence(*args: Any, **kwargs: Any) -> bytes:
        prepared = payload(*args, **kwargs)
        monkeypatch.setattr(pair.consent_ledger, "read", unavailable)
        return prepared

    monkeypatch.setattr(sona_native_capture, "_capture_payload", lose_evidence)
    with pytest.raises(TrainingConsentEvidenceError):
        recommendations.recommend(
            RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
        )
    assert not _documents(pair)


def test_withdrawal_erases_and_prevents_recollection(pair: PairingHarness) -> None:
    policy = service(pair)
    policy.decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    query = RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
    recommendations.recommend(query)
    assert len(_documents(pair)) == 1
    policy.decide(pair.actor, command(pair, "WITHDRAWN", 1))
    assert not _documents(pair)
    recommendations.recommend(query)
    assert not _documents(pair)


@pytest.mark.parametrize("granted", [False, True])
def test_slow_recommendation_leaves_account_available_to_other_devices(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch, granted: bool
) -> None:
    if granted:
        service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    owner = pair.actor.user_id
    original = SqlAlchemyRecommendationRuntime._capture_in_session
    payload = sona_native_capture._capture_payload
    checked: list[str] = []

    def check_available(phase: str) -> None:
        # A separate transaction must even be able to take the stronger lock
        # used by account mutations while the original request is in flight.
        with Session(pair.engine) as other, other.begin():
            assert (
                other.scalar(
                    text("SELECT 1 FROM account.user_account WHERE user_id=:id FOR UPDATE NOWAIT"),
                    {"id": owner},
                )
                == 1
            )
        checked.append(phase)

    def snapshot(*args: Any, **kwargs: Any) -> Any:
        check_available("snapshot")
        result = original(*args, **kwargs)
        check_available("ranking")
        return result

    def encode(*args: Any, **kwargs: Any) -> bytes:
        check_available("payload")
        return payload(*args, **kwargs)

    monkeypatch.setattr(SqlAlchemyRecommendationRuntime, "_capture_in_session", snapshot)
    monkeypatch.setattr(sona_native_capture, "_capture_payload", encode)
    recommendations.recommend(RecommendationQuery(owner, RecommendationSurface.HOME))
    assert checked == ["snapshot", "ranking"] + (["payload"] if granted else [])
    assert len(_documents(pair)) == int(granted)


def test_admin_login_and_history_during_online_and_offline_ranking(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    owner = pair.actor.user_id
    with Session(pair.engine) as s, s.begin():
        s.execute(
            text("UPDATE account.user_account SET role='OWNER' WHERE user_id=:id"), {"id": owner}
        )
        phone = _device_principal(s, owner, "Second", datetime.now(UTC))
    pair = replace(pair, actor=replace(pair.actor, role=AccountRole.OWNER))
    second = replace(pair, actor=replace(phone, role=AccountRole.OWNER))
    admin = web_harness(pair.engine, owner)
    _, key, handle = _register(admin)
    options, assertion = _assertion(admin, key, handle)
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    before = _fact(pair)
    recommendations, _ = _runtime(pair)
    ready = Barrier(3)
    release = Event()
    payload = sona_native_capture._capture_payload

    def pause(*args: Any, **kwargs: Any) -> bytes:
        ready.wait(timeout=10)
        assert release.wait(10)
        return payload(*args, **kwargs)

    monkeypatch.setattr(sona_native_capture, "_capture_payload", pause)
    surfaces = (RecommendationSurface.RECOMMENDATIONS, RecommendationSurface.OFFLINE_PACK)
    with ThreadPoolExecutor(max_workers=2) as pool:
        requests = [
            pool.submit(recommendations.recommend, RecommendationQuery(owner, surface))
            for surface in surfaces
        ]
        try:
            ready.wait(timeout=10)
            # Both requests stay in flight until the other phone and the
            # browser have committed. They must retain the original history.
            login = _finish(admin, options, assertion)
            assert login.actor.user_id == owner
            assert service(second).get(second.actor)["decision"] == "GRANTED"
            late = _fact(second)
        finally:
            release.set()
        for request in requests:
            request.result(timeout=10)
    documents = _documents(pair)
    assert {doc["surface"] for doc in documents} == {s.value for s in surfaces}
    for doc in documents:
        assert [fact["event_id"] for fact in doc["source_facts"]] == [str(before)]
    with Session(pair.engine) as s:
        device = s.scalar(
            text("SELECT origin_device_id FROM sync.sync_event WHERE event_id=:id"), {"id": late}
        )
        assert device == phone.device_id


def test_wave_and_offline_pack_prepare_concurrently_and_keep_original_history(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    owner = pair.actor.user_id
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    before = _fact(pair)
    recommendations, _ = _runtime(pair, cpu_version="10", policy="11")
    ready = Barrier(3)
    release = Event()
    payload = sona_native_capture._capture_payload

    def pause(*args: Any, **kwargs: Any) -> bytes:
        ready.wait(timeout=10)
        assert release.wait(10)
        return payload(*args, **kwargs)

    monkeypatch.setattr(sona_native_capture, "_capture_payload", pause)
    with ThreadPoolExecutor(max_workers=2) as pool:
        wave = pool.submit(
            recommendations.recommend,
            RecommendationQuery(owner, RecommendationSurface.RECOMMENDATIONS, limit=50),
        )
        pack = pool.submit(
            recommendations.offline_pack,
            RecommendationQuery(owner, RecommendationSurface.OFFLINE_PACK),
            device_id=pair.actor.device_id,
        )
        try:
            ready.wait(timeout=10)
            # Both snapshots precede this event. Neither calculation should block it.
            late = _fact(pair, sequence=2)
        finally:
            release.set()
        wave.result(timeout=10)
        pack.result(timeout=10)
    documents = _documents(pair)
    assert sorted(doc["surface"] for doc in documents) == ["offline_pack", "recommendations"]
    for doc in documents:
        assert [fact["event_id"] for fact in doc["source_facts"]] == [str(before)]
    with Session(pair.engine) as session:
        assert session.scalar(
            text("SELECT EXISTS(SELECT FROM sync.sync_event WHERE event_id=:event)"),
            {"event": late},
        )


def test_withdrawal_during_preparation_prevents_stale_capture(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    policy = service(pair)
    policy.decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    payload = sona_native_capture._capture_payload

    def withdraw(*args: Any, **kwargs: Any) -> bytes:
        prepared = payload(*args, **kwargs)
        policy.decide(pair.actor, command(pair, "WITHDRAWN", 1))
        return prepared

    monkeypatch.setattr(sona_native_capture, "_capture_payload", withdraw)
    with pytest.raises(DBAPIError) as error:
        recommendations.recommend(
            RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
        )
    assert getattr(error.value.orig, "sqlstate", None) == "40001"
    with Session(pair.engine) as session:
        assert session.scalar(text("SELECT count(*) FROM ml.recommendation_input_snapshot")) == 0
        assert session.scalar(text("SELECT count(*) FROM ml.recommendation_request")) == 0
    assert not _documents(pair)


def test_concurrent_withdrawal_waits_then_erases_original_capture(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    policy = service(pair)
    policy.decide(pair.actor, command(pair, "GRANTED"))
    recommendations, capture = _runtime(pair)
    entered, release = Event(), Event()
    original = capture.save

    def wait(*args: Any, **kwargs: Any) -> None:
        original(*args, **kwargs)
        entered.set()
        assert release.wait(10)

    monkeypatch.setattr(capture, "save", wait)
    with ThreadPoolExecutor(max_workers=2) as pool:
        serving = pool.submit(
            recommendations.recommend,
            RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME),
        )
        assert entered.wait(10)
        withdrawal = pool.submit(policy.decide, pair.actor, command(pair, "WITHDRAWN", 1))
        try:
            assert not withdrawal.done()
        finally:
            release.set()
        serving.result(timeout=15)
        withdrawal.result(timeout=15)
    assert not _documents(pair)


def test_limits_and_missing_provenance_are_explicit(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    policy = service(pair)
    policy.decide(pair.actor, command(pair, "GRANTED"))
    _fact(pair, proven=False)
    recommendations, _ = _runtime(pair)
    query = RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
    recommendations.recommend(query)
    assert _documents(pair)[0]["collection_status"] == "SOURCE_PROVENANCE_GAP"
    monkeypatch.setattr("autplay.adapters.postgresql.sona_native_capture.MAX_SOURCE_FACTS", 1)
    _fact(pair, sequence=2)
    recommendations.recommend(query)
    limited = next(doc for doc in _documents(pair) if doc["collection_status"] == "SOURCE_LIMIT")
    assert limited["source_facts"] == []
    assert limited["source_count_lower_bound"] == 2


def test_payload_limit_retry_reuses_canonical_input(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    with Session(pair.engine) as session, session.begin():
        _seed_many_candidates(session, pair.actor, 6)
    _fact(pair)
    recommendations, _ = _runtime(pair)
    query = RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
    recommendations.recommend(query)
    [baseline] = _documents(pair)
    reduced = {**baseline, "source_facts": [], "collection_status": "SOURCE_LIMIT"}
    cap = len(rfc8785.dumps(reduced)) + 32
    assert cap < len(rfc8785.dumps(baseline))
    monkeypatch.setattr(sona_native_capture, "MAX_CAPTURE_BYTES", cap)
    original = sona_native_capture._capture_payload
    encoded_inputs: list[bytes] = []

    def record(document: dict[str, JsonValue], canonical_input: bytes) -> bytes:
        encoded_inputs.append(canonical_input)
        return original(document, canonical_input)

    monkeypatch.setattr(sona_native_capture, "_capture_payload", record)
    response = recommendations.recommend(query)
    assert len(encoded_inputs) == 2
    assert encoded_inputs[0] is encoded_inputs[1]
    capped = next(doc for doc in _documents(pair) if doc["collection_status"] == "SOURCE_LIMIT")
    assert capped["source_facts"] == []
    assert capped["input_snapshot"] == baseline["input_snapshot"]
    assert sha256(encoded_inputs[0]).hexdigest() == response.request.snapshot.input_snapshot_sha256


def test_payload_is_immutable_and_account_disable_erases(pair: PairingHarness) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    with Session(pair.engine) as session:
        with pytest.raises(DBAPIError, match="immutable"):
            session.execute(text("UPDATE ml.sona_native_capture SET payload=payload"))
        session.rollback()
        session.execute(
            text("UPDATE account.user_account SET status='DISABLED' WHERE user_id=:u"),
            {"u": pair.actor.user_id},
        )
        session.commit()
    assert not _documents(pair)


def test_15001_available_tracks_preserve_the_entire_p11_5000_snapshot(pair: PairingHarness) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    with Session(pair.engine) as session, session.begin():
        _seed_many_candidates(session, pair.actor, 15_001)
    recommendations, _ = _runtime(pair)
    response = recommendations.recommend(
        RecommendationQuery(pair.actor.user_id, RecommendationSurface.OFFLINE_PACK, limit=30)
    )
    [document] = _documents(pair)
    assert document["collection_status"] == "COLLECTED"
    assert document["candidate_count"] == 5_000
    assert len(document["input_snapshot"]["tracks"]) == 5_000
    assert document["input_snapshot_sha256"] == response.request.snapshot.input_snapshot_sha256
    assert document["ranking"] == recommendation_ranking_document(response.items)


def test_late_commits_do_not_enter_original_mvcc_capture(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    before = _fact(pair)
    recommendations, capture = _runtime(pair)
    original = capture.save

    def commit_late(*args: Any, **kwargs: Any) -> None:
        _fact(pair, sequence=2)
        original(*args, **kwargs)

    monkeypatch.setattr(capture, "save", commit_late)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    [document] = _documents(pair)
    assert [fact["event_id"] for fact in document["source_facts"]] == [str(before)]


def test_cleanup_runs_without_new_serving_requests(pair: PairingHarness) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    response = recommendations.recommend(
        RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME)
    )
    # Seed an expired immutable row through its normal INSERT guard, instead of
    # disabling immutability or changing a production clock.
    with Session(pair.engine) as session, session.begin():
        row = session.execute(text("SELECT * FROM ml.sona_native_capture")).mappings().one()
        session.execute(text("DELETE FROM ml.sona_native_capture"))
        created = datetime.now(UTC) - timedelta(days=181)
        session.execute(
            text(
                "INSERT INTO ml.sona_native_capture "
                "(request_id,user_id,consent_revision,surface,collection_status,created_at,"
                "retained_until,payload,payload_sha256) "
                "VALUES (:r,:u,1,'home','COLLECTED',:c,:e,:p,:h)"
            ),
            {
                "r": response.request.recommendation_request_id,
                "u": pair.actor.user_id,
                "c": created,
                "e": created + timedelta(days=180),
                "p": row["payload"],
                "h": row["payload_sha256"],
            },
        )
    assert cleanup_native_capture(sessionmaker(pair.engine)) == 1
    assert cleanup_native_capture(sessionmaker(pair.engine)) == 0


def test_deployed_head_upgrade_preserves_existing_requests(
    pair: PairingHarness, database_harness: DatabaseHarness, database_name: str
) -> None:
    policy = service(pair)
    policy.decide(pair.actor, command(pair, "GRANTED"))
    database_harness.downgrade(database_name, "0066_portable_local_account")
    recommendations, _ = _runtime(pair, enabled=False)
    _track(pair)
    query = RecommendationQuery(pair.actor.user_id, RecommendationSurface.RECOMMENDATIONS)
    before = recommendations.recommend(query)
    database_harness.upgrade(database_name)
    enabled, _ = _runtime(pair)
    after = enabled.exact_replay(pair.actor.user_id, before.request.recommendation_request_id)
    assert after == before
    assert not _documents(pair)
    enabled.recommend(query)
    assert len(_documents(pair)) == 1
    assert policy.get(pair.actor)["revision"] == 1


def test_rollback_refuses_to_discard_collected_data(
    pair: PairingHarness, database_harness: DatabaseHarness, database_name: str
) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    recommendations, _ = _runtime(pair)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    before = _documents(pair)
    with Session(pair.engine) as session:
        before_revision = session.scalar(text("SELECT version_num FROM alembic_version"))
    with pytest.raises(DBAPIError, match="requires an empty collection"):
        database_harness.downgrade(database_name, "0066_portable_local_account")
    assert _documents(pair) == before
    with Session(pair.engine) as session:
        assert session.scalar(text("SELECT version_num FROM alembic_version")) == before_revision


def test_history_identity_is_frozen_outside_the_p11_candidate_list(pair: PairingHarness) -> None:
    service(pair).decide(pair.actor, command(pair, "GRANTED"))
    with Session(pair.engine) as session, session.begin():
        artist_id, recording_id = _recording(session)
        track_ref = session.scalar(
            text(
                "INSERT INTO library.user_track_ref(user_id,raw_title) "
                "VALUES (:u,'History fixture') RETURNING user_track_ref_id"
            ),
            {"u": pair.actor.user_id},
        )
    event_id = _fact(pair, recording_id=recording_id)
    with Session(pair.engine) as session, session.begin():
        session.execute(
            text(
                "INSERT INTO library.listening_event(listening_event_id,user_id,device_id,"
                "user_track_ref_id,recording_id,started_at,played_ms) "
                "VALUES (:e,:u,:d,:ref,:r,now(),1000)"
            ),
            {
                "e": event_id,
                "u": pair.actor.user_id,
                "d": pair.actor.device_id,
                "ref": track_ref,
                "r": recording_id,
            },
        )
    recommendations, _ = _runtime(pair)
    recommendations.recommend(RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME))
    [document] = _documents(pair)
    assert document["candidate_count"] == 0
    [fact] = document["source_facts"]
    assert fact["listening_projection"]["played_ms"] == 1000
    assert fact["recording_context"]["recording_id"] == str(recording_id)
    assert fact["recording_context"]["artist_key"] == str(artist_id)


def test_read_only_audit_isolates_broken_event_without_exporting_its_payload(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch
) -> None:
    _assert_isolated_fact_rejection(pair, monkeypatch, portable_id=None)


@pytest.mark.parametrize("portable_id", [[], {}], ids=["array", "object"])
def test_read_only_audit_isolates_malformed_portable_event_id(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch, portable_id: JsonValue
) -> None:
    _assert_isolated_fact_rejection(pair, monkeypatch, portable_id=portable_id)


def _assert_isolated_fact_rejection(
    pair: PairingHarness, monkeypatch: pytest.MonkeyPatch, *, portable_id: JsonValue
) -> None:
    consent = service(pair)
    consent.decide(pair.actor, command(pair, "GRANTED"))
    _track(pair)
    event = _fact(pair)
    recommendations, _ = _runtime(pair)
    query = RecommendationQuery(pair.actor.user_id, RecommendationSurface.HOME, seed=-17)
    recommendations.recommend(query)
    original = sona_native_capture._capture_payload

    def corrupt(document: dict[str, JsonValue], canonical_input: bytes) -> bytes:
        doc = json.loads(original(document, canonical_input))
        facts = doc["source_facts"]
        if portable_id is None:
            facts[0].pop("device_sequence")
        else:
            facts.append({"kind": "PORTABLE", "record_id": str(uuid4()), "event_id": portable_id})
            doc["source_count_lower_bound"] = len(facts)
        facts[-1]["private"] = "never print this"
        return rfc8785.dumps(doc)

    monkeypatch.setattr(sona_native_capture, "_capture_payload", corrupt)
    recommendations.recommend(query)
    before = _documents(pair)
    with Session(pair.engine) as session:
        session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
        report = audit_native_dataset(
            session,
            consent=consent,
            history=pair.consent_ledger.read(),
            train_end_ms=1,
            validation_end_ms=2,
            excluded_event_ids=frozenset({event}),
        )
    assert _documents(pair) == before
    assert report["stored_capture_count"] == 2
    assert report["capture_count"] == 1
    assert report["unique_excluded_listens"] == 1
    assert report["capture_decode_rejections"] == {"INVALID_CAPTURE_DOCUMENT": 1}
    version = before[0]["input_snapshot"]["schema_version"]
    field = "device_sequence" if portable_id is None else "event_id"
    assert report["capture_decode_diagnostics"] == {
        f"v{version}/facts/{field}/INVALID_CAPTURE_DOCUMENT": 1
    }
    encoded = json.dumps(report)
    for secret in ("never print this", str(event), str(pair.actor.user_id)):
        assert secret not in encoded
    assert report["training_started"] is False
    assert report["owner_payload_exported"] is False

"""Real-PostgreSQL M5B enrollment, receipt, lifecycle, and replay gates."""

from __future__ import annotations

import base64
import hashlib
import sys
from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Barrier
from typing import Any, cast
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.deletion_ledger import FilesystemDeletionLedger
from autplay.adapters.postgresql.readiness import ReadinessResult
from autplay.adapters.security.tokens import Hs256AccessTokenCodec
from autplay.application.auth import BootstrapOwnerCommand
from autplay.application.profile_pairing import ProfilePairingService
from autplay.domain.auth import AccountRole, DeviceDescription, DevicePlatform, Principal
from autplay.domain.profile_pairing import (
    ProfilePairingError,
    canonical_sha256,
    public_key_thumbprint,
    public_spki,
    sign_p1363,
)
from autplay.domain.resource_admission import AdmissionState, ResourceAdmissionError
from autplay.entrypoints.api import create_app
from autplay.entrypoints.composition import build_auth_service
from autplay.entrypoints.privacy_deletion import DeletionEvidenceRuntime
from autplay.runtime.settings import ApiSettings, RuntimeProfile
from cryptography.hazmat.primitives.asymmetric import ec
from fastapi.testclient import TestClient
from psycopg import Connection
from pydantic import SecretStr
from sqlalchemy import create_engine
from sqlalchemy.orm import Session, sessionmaker

from .deletion_evidence import configured_sessions
from .test_resource_admission_runtime import AdmissionHarness, fence, play
from .test_resource_admission_runtime import admission as admission

NOW = datetime.now(UTC)
HTTP_AUTH_SECRET = "m5b-http-retry-signing-secret-at-least-thirty-two-bytes"


@dataclass(frozen=True, slots=True)
class _ReadyProbe:
    def check(self) -> ReadinessResult:
        return ReadinessResult(ready=True, component="postgresql")


@pytest.fixture
def pairing_service(
    database_url: str, monkeypatch: pytest.MonkeyPatch, tmp_path: Path
) -> Iterator[ProfilePairingService]:
    engine = create_engine(database_url, pool_pre_ping=True)
    monkeypatch.setattr(sys.modules[__name__], "NOW", datetime.now(UTC))
    monkeypatch.setattr("autplay.application.profile_pairing._now", lambda: NOW)
    service = ProfilePairingService(
        configured_sessions(engine, tmp_path),
        private_key=ec.generate_private_key(ec.SECP256R1()),
        label_hint="M5B test server",
        api_origin="https://api.test.invalid",
        stream_origin="https://stream.test.invalid",
        access_tokens=Hs256AccessTokenCodec(
            b"m5b-test-access-secret-at-least-thirty-two-bytes", issuer="m5b", audience="m5b"
        ),
        access_ttl=timedelta(minutes=10),
    )
    yield service
    engine.dispose()


def _owner(connection: Connection[Any]) -> Principal:
    row = connection.execute(
        "INSERT INTO account.user_account (display_name, role) "
        "VALUES ('M5B owner', 'OWNER') RETURNING user_id"
    ).fetchone()
    assert row is not None
    device_id, session_id = uuid4(), uuid4()
    connection.execute(
        "INSERT INTO account.device (device_id,user_id,device_name,platform,app_version) "
        "VALUES (%s,%s,'Owner phone','ANDROID','m5b-test')",
        (device_id, row[0]),
    )
    connection.execute(
        "INSERT INTO account.user_session "
        "(session_id,user_id,device_id,refresh_token_hash,issued_at,expires_at) "
        "VALUES (%s,%s,%s,%s,%s,%s)",
        (
            session_id,
            row[0],
            device_id,
            hashlib.sha256(session_id.bytes).digest(),
            NOW,
            NOW + timedelta(days=90),
        ),
    )
    connection.commit()
    return Principal(UUID(str(row[0])), device_id, session_id, AccountRole.OWNER)


def test_live_profile_rows_survive_newer_revocations_and_expiry(
    pairing_service: ProfilePairingService, database_connection: Connection[Any]
) -> None:
    db = database_connection
    current = _owner(db)
    peer, live = uuid4(), uuid4()
    with db.cursor() as cursor:
        cursor.executemany(
            "INSERT INTO account.device "
            "(device_id,user_id,device_name,platform,app_version,created_at,revoked_at) "
            "VALUES (%s,%s,'Owner phone','ANDROID','test',%s,%s)",
            [
                (peer, current.user_id, NOW - timedelta(days=2), None),
                *[(uuid4(), current.user_id, NOW - timedelta(days=1), NOW) for _ in range(100)],
            ],
        )
        cursor.executemany(
            "INSERT INTO account.user_session "
            "(session_id,user_id,device_id,refresh_token_hash,issued_at,expires_at,revoked_at) "
            "VALUES (%s,%s,%s,%s,%s,%s,%s)",
            [
                (
                    sid,
                    current.user_id,
                    peer,
                    hashlib.sha256(sid.bytes).digest(),
                    NOW - timedelta(days=2 if i == 0 else 1),
                    NOW if i % 2 else NOW + timedelta(days=1),
                    NOW if i and i % 2 == 0 else None,
                )
                for i, sid in enumerate([live, *(uuid4() for _ in range(200))])
            ],
        )
    db.commit()

    devices = cast(list[dict[str, object]], pairing_service.list_devices(current)["devices"])
    sessions = cast(list[dict[str, object]], pairing_service.list_sessions(current)["sessions"])
    assert len(devices) == 100
    assert len(sessions) == 200
    assert [row["device_id"] for row in devices[:2]] == [str(current.device_id), str(peer)]
    assert [row["session_id"] for row in sessions[:2]] == [str(current.session_id), str(live)]
    assert [row["current"] for row in sessions[:2]] == [True, False]
    assert pairing_service.list_sessions(current)["sessions"] == sessions


def _exchange_request(
    invitation: dict[str, object],
    *,
    exchange_id: UUID | None = None,
    key: ec.EllipticCurvePrivateKey | None = None,
    refresh: str = "M5B_REFRESH_TOKEN_012345678901234567890123456",
) -> tuple[dict[str, object], ec.EllipticCurvePrivateKey, str]:
    device_key = key or ec.generate_private_key(ec.SECP256R1())
    spki = public_spki(device_key)
    request: dict[str, object] = {
        "contract_version": "v1",
        "schema_version": 1,
        "exchange_id": str(exchange_id or uuid4()),
        "binding_commit_id": str(uuid4()),
        "invitation_id": invitation["invitation_id"],
        "invitation_secret": invitation["invitation_secret"],
        "expected_server_instance_id": invitation["server_instance_id"],
        "expected_identity_epoch": invitation["identity_epoch"],
        "expected_identity_thumbprint_sha256": invitation["identity_thumbprint_sha256"],
        "expected_api_origin": invitation["api_origin"],
        "expected_stream_origin": invitation["stream_origin"],
        "expected_user_id": invitation["user_id"],
        "device_name": "M5B Android",
        "platform": "ANDROID",
        "app_version": "m5b-test",
        "device_public_key_spki_b64": base64.b64encode(spki).decode("ascii"),
        "device_key_thumbprint_sha256": public_key_thumbprint(spki).hex(),
        "next_refresh_token_sha256": hashlib.sha256(refresh.encode("ascii")).hexdigest(),
        "client_nonce_b64url": "0123456789abcdefghijkl",
        "signature_algorithm": "ES256-P1363",
    }
    digest = canonical_sha256(request)
    request["request_sha256"] = digest.hex()
    request["device_signature_b64url"] = sign_p1363(
        device_key, "AutPlay enrollment exchange v1\n", digest
    )
    return request, device_key, refresh


def _rotation_request(
    exchange: dict[str, object],
    key: ec.EllipticCurvePrivateKey,
    refresh: str,
    *,
    rotation_id: UUID | None = None,
) -> dict[str, object]:
    request: dict[str, object] = {
        "contract_version": "v1",
        "schema_version": 1,
        "rotation_id": str(rotation_id or uuid4()),
        "expected_server_instance_id": exchange["server_instance_id"],
        "expected_identity_epoch": 1,
        "device_id": exchange["device_id"],
        "parent_session_id": exchange["session_id"],
        "current_generation": 0,
        "current_refresh_token": refresh,
        "next_refresh_token_sha256": hashlib.sha256(b"replacement-refresh").hexdigest(),
        "signature_algorithm": "ES256-P1363",
    }
    digest = canonical_sha256(request)
    request["request_sha256"] = digest.hex()
    request["device_signature_b64url"] = sign_p1363(key, "AutPlay session rotation v1\n", digest)
    return request


@pytest.mark.parametrize("stage", ["new", "exchange_replay", "rotation", "rotation_replay"])
def test_v1_issuers_reject_persisted_mac_without_changing_sessions(
    pairing_service: ProfilePairingService, database_connection: Connection[Any], stage: str
) -> None:
    owner = _owner(database_connection)
    invitation = pairing_service.issue_invitation(owner, uuid4(), 60)
    request, key, refresh = _exchange_request(invitation)
    enrolled, _ = pairing_service.exchange(request)
    rotation = _rotation_request(enrolled, key, refresh)
    if stage == "rotation_replay":
        pairing_service.rotate(rotation)
    if stage == "new":
        request, _, _ = _exchange_request(
            pairing_service.issue_invitation(owner, uuid4(), 60), key=key, refresh="another-refresh"
        )
    database_connection.execute(
        "UPDATE account.device SET platform='MACOS' WHERE device_id=%s",
        (UUID(str(enrolled["device_id"])),),
    )
    database_connection.commit()
    before = database_connection.execute(
        "SELECT * FROM account.user_session ORDER BY session_id"
    ).fetchall()
    database_connection.commit()
    with pytest.raises(ProfilePairingError):
        if stage in {"new", "exchange_replay"}:
            pairing_service.exchange(request)
        else:
            pairing_service.rotate(rotation)
    assert (
        database_connection.execute(
            "SELECT * FROM account.user_session ORDER BY session_id"
        ).fetchall()
        == before
    )
    assert database_connection.execute(
        "SELECT platform FROM account.device WHERE device_id=%s",
        (UUID(str(enrolled["device_id"])),),
    ).fetchone() == ("MACOS",)


def test_concurrent_first_discovery_creates_one_server_identity(
    pairing_service: ProfilePairingService, database_connection: Connection[object]
) -> None:
    gate = Barrier(2)

    def discover() -> dict[str, object]:
        gate.wait(timeout=5)
        return pairing_service.discovery()

    with ThreadPoolExecutor(max_workers=2, thread_name_prefix="profile-discovery") as executor:
        attempts = (executor.submit(discover), executor.submit(discover))
        discoveries = [future.result(timeout=10) for future in attempts]

    first_payload = discoveries[0]["payload"]
    second_payload = discoveries[1]["payload"]
    assert isinstance(first_payload, dict)
    assert isinstance(second_payload, dict)
    assert first_payload["server_instance_id"] == second_payload["server_instance_id"]
    assert database_connection.execute(
        "SELECT count(*) FROM account.server_instance"
    ).fetchone() == (1,)


@pytest.mark.parametrize("enabled", [False, True])
def test_self_pairing_capability_requires_feature_flag_for_user(
    pairing_service: ProfilePairingService, monkeypatch: pytest.MonkeyPatch, enabled: bool
) -> None:
    monkeypatch.setattr(pairing_service, "_self_device_pairing_enabled", enabled)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    signed = pairing_service.capabilities(actor)
    payload = signed["payload"]
    assert isinstance(payload, dict)
    assert ("self_device_pairing" in payload["operations"]) is enabled


@pytest.mark.parametrize("enabled", [False, True])
@pytest.mark.parametrize("role", [AccountRole.OWNER, AccountRole.ADMIN, AccountRole.USER])
def test_deletion_capability_requires_feature_flag_for_all_roles(
    pairing_service: ProfilePairingService,
    monkeypatch: pytest.MonkeyPatch,
    enabled: bool,
    role: AccountRole,
) -> None:
    monkeypatch.setattr(pairing_service, "_account_deletion_enabled", enabled)
    payload = pairing_service.capabilities(Principal(uuid4(), uuid4(), uuid4(), role))["payload"]
    assert isinstance(payload, dict)
    assert ("account_deletion" in payload["operations"]) is enabled


@pytest.mark.parametrize("enabled", [False, True])
@pytest.mark.parametrize("role", [AccountRole.OWNER, AccountRole.ADMIN, AccountRole.USER])
def test_training_consent_capability_requires_feature_flag_for_all_roles(
    pairing_service: ProfilePairingService,
    monkeypatch: pytest.MonkeyPatch,
    enabled: bool,
    role: AccountRole,
) -> None:
    monkeypatch.setattr(pairing_service, "_shared_training_consent_enabled", enabled)
    payload = pairing_service.capabilities(Principal(uuid4(), uuid4(), uuid4(), role))["payload"]
    assert isinstance(payload, dict)
    assert ("shared_training_consent" in payload["operations"]) is enabled


def test_discovery_reconciles_configured_origins_without_rotating_identity(
    database_url: str,
    database_connection: Connection[object],
    monkeypatch: pytest.MonkeyPatch,
    tmp_path: Path,
) -> None:
    now = datetime.now(UTC)
    monkeypatch.setattr("autplay.application.profile_pairing._now", lambda: now)
    engine = create_engine(database_url, pool_pre_ping=True)
    key = ec.generate_private_key(ec.SECP256R1())
    sessions = configured_sessions(engine, tmp_path)

    def service(api_origin: str, stream_origin: str) -> ProfilePairingService:
        return ProfilePairingService(
            sessions,
            private_key=key,
            label_hint="M5B configured server",
            api_origin=api_origin,
            stream_origin=stream_origin,
            access_tokens=Hs256AccessTokenCodec(
                b"m5b-test-access-secret-at-least-thirty-two-bytes",
                issuer="m5b",
                audience="m5b",
            ),
            access_ttl=timedelta(minutes=10),
        )

    try:
        initial_service = service("http://127.0.0.1:18787", "http://127.0.0.1:18788")
        initial = initial_service.discovery()
        owner = _owner(database_connection)
        old_invitation = initial_service.issue_invitation(owner, uuid4(), 60)
        initial_service.cancel_invitation(
            owner,
            UUID(str(old_invitation["invitation_id"])),
            uuid4(),
            "server_origin_changed",
        )
        configured = service("http://10.20.30.40:18787", "http://10.20.30.40:18788")
        changed = configured.discovery()
        configured.discovery()
        with pytest.raises(ProfilePairingError, match="enrollment_invitation_unavailable"):
            configured.exchange(_exchange_request(old_invitation)[0])
        new_invitation = configured.issue_invitation(owner, uuid4(), 60)
    finally:
        engine.dispose()

    initial_payload = initial["payload"]
    changed_payload = changed["payload"]
    assert isinstance(initial_payload, dict)
    assert isinstance(changed_payload, dict)
    assert changed_payload["server_instance_id"] == initial_payload["server_instance_id"]
    assert changed_payload["identity_epoch"] == initial_payload["identity_epoch"] == 1
    assert (
        changed_payload["identity_thumbprint_sha256"]
        == initial_payload["identity_thumbprint_sha256"]
    )
    assert changed_payload["api_origin"] == "http://10.20.30.40:18787"
    assert changed_payload["stream_origin"] == "http://10.20.30.40:18788"
    assert new_invitation["api_origin"] == "http://10.20.30.40:18787"
    assert new_invitation["stream_origin"] == "http://10.20.30.40:18788"
    assert database_connection.execute(
        "SELECT api_origin, stream_origin, capability_revision FROM account.server_instance"
    ).fetchone() == ("http://10.20.30.40:18787", "http://10.20.30.40:18788", 2)


def test_invitation_role_ttl_rate_cancel_and_lifecycle_idempotency(
    pairing_service: ProfilePairingService, database_connection: Connection[object]
) -> None:
    owner = _owner(database_connection)
    with pytest.raises(ProfilePairingError, match="unauthorized"):
        pairing_service.issue_invitation(
            Principal(owner.user_id, owner.device_id, owner.session_id, AccountRole.USER),
            uuid4(),
            60,
        )
    with pytest.raises(ProfilePairingError, match="enrollment_rate_limited"):
        pairing_service.issue_invitation(owner, uuid4(), 1801)
    invitation = pairing_service.issue_invitation(owner, uuid4(), 60)
    operation_id = uuid4()
    first = pairing_service.cancel_invitation(
        owner, UUID(str(invitation["invitation_id"])), operation_id, "owner_cancelled"
    )
    second = pairing_service.cancel_invitation(
        owner, UUID(str(invitation["invitation_id"])), operation_id, "owner_cancelled"
    )
    assert first["outcome"] == "APPLIED"
    assert second == first
    audit = database_connection.execute(
        "SELECT action, target_id, request_id, reason_code FROM audit.audit_event "
        "WHERE request_id = %s",
        (operation_id,),
    ).fetchone()
    assert audit == (
        "profile.invitation_cancelled",
        UUID(str(invitation["invitation_id"])),
        operation_id,
        "owner_cancelled",
    )
    for _ in range(5):
        pairing_service.issue_invitation(owner, uuid4(), 60)
    with pytest.raises(ProfilePairingError, match="enrollment_rate_limited"):
        pairing_service.issue_invitation(owner, uuid4(), 60)


def test_expired_exchange_and_rotation_receipts_are_deleted_in_bounded_real_pg_batches(
    pairing_service: ProfilePairingService, database_connection: Connection[object]
) -> None:
    invitation = pairing_service.issue_invitation(_owner(database_connection), uuid4(), 60)
    exchange_request, key, refresh = _exchange_request(invitation)
    exchange, _ = pairing_service.exchange(exchange_request)
    pairing_service.rotate(_rotation_request(exchange, key, refresh))
    database_connection.execute(
        "UPDATE account.enrollment_exchange_receipt SET receipt_expires_at = %s",
        (NOW - timedelta(hours=24),),
    )
    database_connection.execute(
        "UPDATE account.session_rotation_receipt SET receipt_expires_at = %s",
        (NOW - timedelta(hours=24),),
    )
    database_connection.commit()

    assert pairing_service.cleanup_expired_receipts(limit=1) == 1
    assert pairing_service.cleanup_expired_receipts(limit=10_000) == 1
    assert database_connection.execute(
        "SELECT count(*) FROM account.enrollment_exchange_receipt"
    ).fetchone() == (0,)
    assert database_connection.execute(
        "SELECT count(*) FROM account.session_rotation_receipt"
    ).fetchone() == (0,)


def test_concurrent_exchange_has_one_create_and_exact_replay_only(
    pairing_service: ProfilePairingService, database_connection: Connection[object]
) -> None:
    invitation = pairing_service.issue_invitation(_owner(database_connection), uuid4(), 60)
    request, _key, _refresh = _exchange_request(invitation)
    gate = Barrier(2)

    def exchange() -> tuple[str, object]:
        gate.wait(timeout=5)
        try:
            return "success", pairing_service.exchange(request)
        except ProfilePairingError as error:
            return "error", error.code

    with ThreadPoolExecutor(max_workers=2) as executor:
        outcomes = [
            future.result(timeout=15)
            for future in (executor.submit(exchange), executor.submit(exchange))
        ]
    # The creator always succeeds. The simultaneous identical caller may either observe the
    # committed receipt as an exact replay or lose the pre-commit race and receive the same
    # non-disclosing unavailable result; neither outcome may create a second binding.
    assert sum(kind == "success" for kind, _ in outcomes) in {1, 2}
    assert all(
        kind == "success" or value == "enrollment_invitation_unavailable"
        for kind, value in outcomes
    )
    assert database_connection.execute("SELECT count(*) FROM account.device").fetchone() == (2,)
    assert database_connection.execute("SELECT count(*) FROM account.user_session").fetchone() == (
        2,
    )
    replay, replayed = pairing_service.exchange(request)
    assert replayed is True
    assert replay["exchange_id"] == request["exchange_id"]
    changed, _other_key, _ = _exchange_request(
        invitation, exchange_id=UUID(str(request["exchange_id"]))
    )
    with pytest.raises(ProfilePairingError, match="enrollment_invitation_unavailable"):
        pairing_service.exchange(changed)


def test_rotation_exact_replay_then_changed_replay_must_revoke_device(
    pairing_service: ProfilePairingService, database_connection: Connection[object]
) -> None:
    invitation = pairing_service.issue_invitation(_owner(database_connection), uuid4(), 60)
    request, key, refresh = _exchange_request(invitation)
    exchanged, _ = pairing_service.exchange(request)
    rotation = _rotation_request(exchanged, key, refresh)
    first, replayed = pairing_service.rotate(rotation)
    replay, replayed_again = pairing_service.rotate(rotation)
    assert replayed is False and replayed_again is True
    assert first["session_id"] == replay["session_id"]
    changed = dict(rotation)
    changed["next_refresh_token_sha256"] = hashlib.sha256(b"changed").hexdigest()
    digest = canonical_sha256(
        {k: v for k, v in changed.items() if k not in {"request_sha256", "device_signature_b64url"}}
    )
    changed["request_sha256"] = digest.hex()
    changed["device_signature_b64url"] = sign_p1363(key, "AutPlay session rotation v1\n", digest)
    with pytest.raises(ProfilePairingError, match="session_revoked"):
        pairing_service.rotate(changed)
    assert database_connection.execute(
        "SELECT count(*) FROM account.user_session WHERE device_id = %s AND revoked_at IS NULL",
        (UUID(str(exchanged["device_id"])),),
    ).fetchone() == (0,)


@pytest.mark.parametrize("terminal", ["logout_current", "logout_all", "rotation_replay"])
def test_real_m5_rotation_keeps_admission_until_terminal_revocation(
    pairing_service: ProfilePairingService,
    database_connection: Connection[object],
    admission: AdmissionHarness,
    monkeypatch: pytest.MonkeyPatch,
    terminal: str,
) -> None:
    monkeypatch.setattr("autplay.application.profile_pairing._now", lambda: datetime.now(UTC))
    owner = _owner(database_connection)
    invitation = pairing_service.issue_invitation(owner, uuid4(), 60)
    request, key, refresh = _exchange_request(invitation)
    exchanged, _ = pairing_service.exchange(request)
    original = Principal(
        owner.user_id,
        UUID(str(exchanged["device_id"])),
        UUID(str(exchanged["session_id"])),
        AccountRole.OWNER,
    )
    admission.budget(playbacks=1)
    active = admission.service.acquire(original, play())
    recording = admission.recording(original)
    admission.service.attach(original, fence(active), 0, recording, None)
    permit = admission.service.open_io(original, fence(active), recording)
    rotation = _rotation_request(exchanged, key, refresh)
    rotated, _ = pairing_service.rotate(rotation)
    successor = Principal(
        original.user_id, original.device_id, UUID(str(rotated["session_id"])), AccountRole.OWNER
    )
    assert admission.service.renew(successor, fence(active)).operation.fence == fence(active)
    permit = admission.service.renew_io(successor, permit)
    # A delayed terminal action on the retired ancestor must not kill the live family.
    with pytest.raises(ProfilePairingError, match="session_revoked"):
        pairing_service.logout_current(original, uuid4())
    assert admission.service.renew(successor, fence(active)).operation.fence == fence(active)
    other = admission.actor()
    waiting = admission.service.acquire(other, play())
    if terminal == "rotation_replay":
        changed = dict(rotation)
        changed["next_refresh_token_sha256"] = hashlib.sha256(b"different-replay").hexdigest()
        digest = canonical_sha256(
            {
                k: v
                for k, v in changed.items()
                if k not in {"request_sha256", "device_signature_b64url"}
            }
        )
        changed["request_sha256"] = digest.hex()
        changed["device_signature_b64url"] = sign_p1363(
            key, "AutPlay session rotation v1\n", digest
        )
        with pytest.raises(ProfilePairingError, match="session_revoked"):
            pairing_service.rotate(changed)
    else:
        getattr(pairing_service, terminal)(successor, uuid4())
    with pytest.raises(ResourceAdmissionError):
        admission.service.renew_io(successor, permit)
    blocked = admission.service.poll(other, waiting.operation.request.operation_id)
    assert blocked.operation.state == AdmissionState.WAITING and blocked.usage.server == 1
    admission.service.close_io(permit)
    assert admission.service.poll(
        other, waiting.operation.request.operation_id
    ).operation.state == (AdmissionState.ACTIVE)


@pytest.mark.parametrize("action", ["logout_current", "logout_all", "revoke_current"])
def test_http_terminal_lifecycle_exact_retry_uses_only_original_revoked_jwt_receipt(
    action: str,
    database_url: str,
    database_connection: Connection[object],
    tmp_path: Path,
) -> None:
    settings = ApiSettings(
        profile=RuntimeProfile.TEST,
        database_url=SecretStr(database_url),
        auth_signing_secret=SecretStr(HTTP_AUTH_SECRET),
        public_access_source_hmac_secret=SecretStr(
            "public-access-source-hmac-secret-at-least-32-bytes"
        ),
        auth_issuer="autplay-m5b-http-test",
        auth_audience="autplay-m5b-http-client",
        access_token_ttl_seconds=600,
        privacy_ledger_path=tmp_path / "http-ledger.sqlite3",
        privacy_ledger_key=SecretStr("http-retry-deletion-ledger-secret-32bytes"),
        privacy_ledger_key_id="fixture-v1",
    )
    FilesystemDeletionLedger(
        tmp_path / "http-ledger.sqlite3", b"http-retry-deletion-ledger-secret-32bytes", "fixture-v1"
    ).initialize(coverage_started_at=datetime.now(UTC) - timedelta(days=1))
    engine = create_engine(database_url, pool_pre_ping=True)
    evidence = DeletionEvidenceRuntime(settings, engine)
    evidence.restore_guard()
    auth = build_auth_service(settings, engine, deletion_evidence=evidence)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    evidence.configure(sessions)
    pairing = ProfilePairingService(
        sessions,
        private_key=ec.generate_private_key(ec.SECP256R1()),
        label_hint="M5B HTTP test server",
        api_origin="https://api.test.invalid",
        stream_origin="https://stream.test.invalid",
        access_tokens=Hs256AccessTokenCodec(
            HTTP_AUTH_SECRET.encode("ascii"),
            issuer=settings.auth_issuer,
            audience=settings.auth_audience,
        ),
        access_ttl=timedelta(seconds=settings.access_token_ttl_seconds),
    )
    owner = auth.bootstrap_owner(
        BootstrapOwnerCommand(
            display_name="M5B HTTP owner",
            device=DeviceDescription(
                name="M5B bootstrap device",
                platform=DevicePlatform.ANDROID,
                app_version="m5b-http-test",
            ),
        )
    )
    owner_principal = Principal(
        owner.user_id,
        owner.device_id,
        owner.session_id,
        AccountRole.OWNER,
    )
    invitation = pairing.issue_invitation(owner_principal, uuid4(), 600)
    exchange_request, _key, _refresh = _exchange_request(invitation)
    exchanged, _ = pairing.exchange(exchange_request)
    access_token = str(exchanged["access_token"])
    device_id = UUID(str(exchanged["device_id"]))
    operation_id = uuid4()
    path = {
        "logout_current": "/api/v1/account/sessions/current/logout",
        "logout_all": "/api/v1/account/sessions/logout-all",
        "revoke_current": f"/api/v1/account/devices/{device_id}/revoke",
    }[action]
    body = {
        "contract_version": "v1",
        "schema_version": 1,
        "operation_id": str(operation_id),
        "reason_code": "user_requested",
    }
    app = create_app(
        settings,
        readiness_probe=_ReadyProbe(),
        auth_service=auth,
        profile_pairing_service=pairing,
    )
    try:
        with TestClient(app) as client:
            first = client.post(
                path,
                json=body,
                headers={"Authorization": f"Bearer {access_token}"},
            )
            exact_retry = client.post(
                path,
                json=body,
                headers={"Authorization": f"Bearer {access_token}"},
            )
            changed_retry = client.post(
                path,
                json={**body, "reason_code": "changed_reason"},
                headers={"Authorization": f"Bearer {access_token}"},
            )
            unrelated_token = client.post(
                path,
                json=body,
                headers={"Authorization": f"Bearer {owner.access_token}"},
            )
    finally:
        engine.dispose()

    assert first.status_code == 200
    assert exact_retry.status_code == 200
    assert exact_retry.json() == first.json()
    assert exact_retry.headers["cache-control"] == "no-store"
    assert exact_retry.headers["pragma"] == "no-cache"
    assert changed_retry.status_code == 401
    assert unrelated_token.status_code in {401, 403}
    claims = auth.decode_access(access_token)
    assert database_connection.execute(
        "SELECT actor_access_token_id, reason_code, outcome, terminal_at "
        "FROM account.profile_lifecycle_command WHERE operation_id = %s",
        (operation_id,),
    ).fetchone() == (
        claims.token_id,
        "user_requested",
        first.json()["outcome"],
        datetime.fromisoformat(first.json()["terminal_at"].replace("Z", "+00:00")),
    )

"""The offline command can end one historical sign-in, never a later one."""

from __future__ import annotations

import hashlib
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import AuditEventRow, UserSessionRow
from autplay.domain.profile_pairing import ProfilePairingError
from cryptography.hazmat.primitives.asymmetric import ec
from runtime.test_deferred_logout import signed_logout
from sqlalchemy import select

from .test_portable_accounts import binding_body, passport, proof, services
from .test_profile_pairing_m5b import _rotation_request


@pytest.mark.parametrize("scenario", ["offline", "rotated", "signed_in_again"])
def test_deferred_logout_targets_only_the_original_sign_in(
    database_url: str, tmp_path: Path, scenario: str
) -> None:
    engine, account, pairing = services(database_url, tmp_path)
    root = ec.generate_private_key(ec.SECP256R1())
    device = ec.generate_private_key(ec.SECP256R1())
    refresh = "M5B_REFRESH_TOKEN_012345678901234567890123456"

    def login(key: ec.EllipticCurvePrivateKey) -> dict[str, object]:
        challenge = account.challenge("LOGIN", "source", login="portable_test")
        command = binding_body(challenge, key)
        return account.complete(command, proof(root, command))

    def active() -> set[str]:
        with account.sessions() as session:
            return {
                str(value)
                for value in session.scalars(
                    select(UserSessionRow.session_id).where(UserSessionRow.revoked_at.is_(None))
                )
            }

    try:
        enrollment = binding_body(
            account.challenge("REGISTER", "source", document=passport(root)), device
        )
        enrollment["next_refresh_token_sha256"] = hashlib.sha256(refresh.encode()).hexdigest()
        old = account.complete(enrollment, proof(root, enrollment))
        peer = login(ec.generate_private_key(ec.SECP256R1()))
        identity = enrollment["challenge"]
        request: dict[str, Any] = {
            "contract_version": "v1",
            "schema_version": 1,
            "action": "LOGOUT_DEFERRED",
            "operation_id": str(uuid4()),
            "server_instance_id": identity["server_instance_id"],
            "identity_epoch": identity["identity_epoch"],
            "identity_thumbprint_sha256": identity["identity_thumbprint_sha256"],
            "account_id": old["account_id"],
            "device_id": old["device_id"],
            "session_id": old["session_id"],
            "family_id": old["session_family_id"],
        }
        queued = signed_logout(request, root, device)
        surviving = {str(peer["session_id"])}
        if scenario == "rotated":
            exchange = {**old, "server_instance_id": identity["server_instance_id"]}
            rotated, _ = pairing.rotate(_rotation_request(exchange, device, refresh))
            assert rotated["family_id"] == old["session_family_id"]
            assert active() == surviving | {str(rotated["session_id"])}
        elif scenario == "signed_in_again":
            newer = login(device)
            assert newer["device_id"] == old["device_id"]
            assert newer["session_family_id"] != old["session_family_id"]
            surviving.add(str(newer["session_id"]))
            assert active() == surviving
        else:
            assert active() == surviving | {str(old["session_id"])}
            other_key = ec.generate_private_key(ec.SECP256R1())
            for invalid in (
                signed_logout(request, other_key, device),
                signed_logout(request, root, other_key),
            ):
                with pytest.raises(ProfilePairingError, match="session_revoked"):
                    pairing.deferred_logout(invalid)
            # Even valid signatures may not authorize a mismatched server or session.
            for field, value in (
                ("server_instance_id", str(uuid4())),
                ("identity_epoch", identity["identity_epoch"] + 1),
                ("identity_thumbprint_sha256", "0" * 64),
                ("account_id", str(uuid4())),
                ("device_id", peer["device_id"]),
                ("session_id", peer["session_id"]),
                ("family_id", peer["session_family_id"]),
            ):
                changed = signed_logout({**request, field: value}, root, device)
                with pytest.raises(ProfilePairingError, match="session_revoked"):
                    pairing.deferred_logout(changed)
            assert active() == surviving | {str(old["session_id"])}

        result = pairing.deferred_logout(queued)
        expected = "ALREADY_TERMINAL" if scenario == "signed_in_again" else "APPLIED"
        assert result["outcome"] == expected
        assert result["operation_id"] == request["operation_id"]
        assert active() == surviving
        if scenario != "signed_in_again":
            surviving.add(str(login(device)["session_id"]))
        # A late retry after a new sign-in must return the old receipt without touching it.
        assert pairing.deferred_logout(queued) == result
        wrong_device = signed_logout(request, root, ec.generate_private_key(ec.SECP256R1()))
        with pytest.raises(ProfilePairingError, match="session_revoked"):
            pairing.deferred_logout(wrong_device)
        repeated = signed_logout({**request, "operation_id": str(uuid4())}, root, device)
        assert pairing.deferred_logout(repeated)["outcome"] == "ALREADY_TERMINAL"
        assert active() == surviving
        with account.sessions() as session:
            event = session.scalars(
                select(AuditEventRow).where(
                    AuditEventRow.request_id == UUID(request["operation_id"])
                )
            ).one()
            assert event.actor_user_id == UUID(request["account_id"])
            assert event.actor_device_id == UUID(request["device_id"])
            assert event.action == "profile.session_logged_out_deferred"
            assert event.target_type == "USER_SESSION"
            assert event.target_id == UUID(request["session_id"])
            assert event.reason_code == "server_change"
            assert event.metadata_sanitized == {}
    finally:
        engine.dispose()

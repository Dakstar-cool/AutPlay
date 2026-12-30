"""The v1 Android pairing contract requires UTC even for non-UTC database sessions."""

from datetime import datetime, timedelta, timezone
from unittest.mock import Mock
from uuid import uuid4

import pytest

from autplay.application.self_device_pairing import SelfDevicePairingService
from autplay.domain.auth import AccountRole
from autplay.domain.self_device_pairing import PairingAccount, PairingBinding, SelfDevicePairing


@pytest.mark.parametrize("offset_minutes", [0, 180, -210])
def test_pairing_deadlines_preserve_the_instant_and_use_z(offset_minutes: int) -> None:
    zone = timezone(timedelta(minutes=offset_minutes))
    now = datetime.fromisoformat("2026-12-30T23:59:00.123456Z").astimezone(zone)
    account = PairingAccount(uuid4(), 1, "Listener", AccountRole.USER)
    ceremony = SelfDevicePairing(
        ceremony_id=uuid4(),
        server_instance_id=uuid4(),
        user_id=account.user_id,
        authority_generation=1,
        source_device_id=uuid4(),
        source_family_id=uuid4(),
        start_operation_id=uuid4(),
        start_document={},
        state="OPEN",
        revision=1,
        created_at=now,
        expires_at=now + timedelta(minutes=10),
    )
    codec = Mock()
    codec.issue.return_value = "fixture"
    service = SelfDevicePairingService(Mock(), codec, timedelta(minutes=5), bytes(32))
    status = service._status(ceremony, account, source=True)
    assert status["expires_at"] == "2026-12-31T00:09:00.123456Z"

    binding = PairingBinding(uuid4(), uuid4(), now + timedelta(days=1))
    ceremony.state = "EXCHANGED"
    ceremony.exchange_id = uuid4()
    ceremony.exchange_document = {"binding_commit_id": str(uuid4())}
    ceremony.receipt_expires_at = binding.expires_at + timedelta(minutes=5)
    for replayed in (False, True):
        reply = service._exchange_response(ceremony, account, binding, now, replayed)
        assert reply["refresh_absolute_expires_at"] == "2026-12-31T23:59:00.123456Z"
        assert reply["receipt_expires_at"] == "2027-01-01T00:04:00.123456Z"
        assert reply["access_expires_at"] == "2026-12-31T00:04:00.123456Z"

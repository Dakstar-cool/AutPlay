"""Only an advancing writer can authorize a second shared resource slot."""

import json
import threading
from dataclasses import replace
from unittest.mock import MagicMock, Mock, patch

import pytest
from autplay.adapters.postgresql import dispatch_limits as limits
from autplay.adapters.postgresql import dispatch_witness as witness
from autplay.adapters.postgresql.models.resource_admission import DispatchControlRow
from autplay.domain.dispatch_control import Control
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.runtime import dispatch_host
from sqlalchemy.orm import Session


def decision() -> limits.View:
    state = Control(
        budget="same",
        checked=145,
        applied="C",
        requested="C",
        sample=100,
        evaluated=100,
        deadline=160,
        level=4,
        writer_pid=9,
        writer_channel=123,
    )
    return limits.View(DispatchControlRow(selected="C", serial=7), state, 149, "same", 42)


def test_missing_writer_restricts_both_slots_before_host_ttl() -> None:
    view = decision()
    assert view.limits.transfer == view.limits.internal == 2
    lost = replace(view, sequence=None)
    assert lost.limits.transfer == lost.limits.internal == 1
    assert lost.limits.mode == "partial" and lost.limits.reason == "writer_missing"
    assert not limits.allow_extra(Mock(spec=Session), lost, None)
    stopped = view.state.stop(149, "host_restart")
    assert not stopped.writer_channel and not stopped.writer_pid


@pytest.mark.parametrize("value", [0, -1, 2**31, True])
def test_invalid_or_legacy_identity_never_proves_liveness(value: int) -> None:
    session = Mock(spec=Session)
    assert witness.sample(session, value, 1) is None
    assert witness.sample(session, 1, value) is None
    session.scalar.assert_not_called()


@pytest.mark.parametrize(
    ("readings", "accepted"),
    [
        ([None], False),
        ([30, None], False),
        ([30, 29], False),
        ([30, 31, None], False),
        ([30, 31, 32], True),
    ],
)
def test_positive_progress_only(readings: list[int | None], accepted: bool) -> None:
    with patch.object(witness, "sample", side_effect=readings):
        assert witness.progressed(Mock(spec=Session), 1, 2) == (32 if accepted else None)


def test_open_but_frozen_backend_never_approves() -> None:
    with patch.object(witness, "sample", return_value=9):
        assert not witness.progressed(Mock(spec=Session), 1, 2)


def test_watch_renewal_cannot_keep_a_stalled_writer_alive() -> None:
    sessions = MagicMock()
    conn = sessions.return_value.__enter__.return_value.connection.return_value
    stalled = threading.Event()
    resume = threading.Event()
    detached = threading.Event()

    def reply() -> tuple[int, bool]:
        if conn.execute.call_count == 2:
            stalled.set()
            assert resume.wait(5)
        return 42, True

    conn.execute.return_value.one.side_effect = reply
    conn.invalidated = False
    conn.detach.side_effect = detached.set
    with patch.object(witness, "time") as clock:
        clock.monotonic.return_value = 10.0
        pulse = witness.WriterPulse(sessions)
        try:
            assert stalled.wait(2)
            clock.monotonic.return_value = 12.0
            assert pulse.renew() == (42, pulse.channel)
            clock.monotonic.return_value = 14.0
            with pytest.raises(ResourceAdmissionError, match="host_unconfirmed"):
                pulse.renew()
            resume.set()
            assert detached.wait(2)
            assert conn.execute.call_count == 2
            with pytest.raises(ResourceAdmissionError, match="host_unconfirmed"):
                pulse.renew()
        finally:
            resume.set()
            assert pulse.close()


def test_blocked_shutdown_keeps_static_quota_and_resets_recovery() -> None:
    groups = Mock()
    groups.apply.return_value = dict.fromkeys(dispatch_host.PROFILE, "ok")
    watch = dispatch_host.Watchdog(MagicMock(), groups)
    with (
        patch.object(dispatch_host, "WriterPulse") as writer,
        patch.object(dispatch_host, "plan") as plan,
        patch.object(dispatch_host, "confirm", return_value=True),
    ):
        plan.return_value.mode = "C"
        pulse = writer.return_value
        pulse.stale = False
        assert watch.tick() == "C"
        pulse.stale = True
        pulse.close.side_effect = [False, True]
        plan.return_value.mode = "B"
        for _ in range(2):
            assert watch.tick() == "B"
            assert plan.call_args.kwargs["reset_reason"] == "writer_missing"
            groups.apply.assert_called_with("B")
        writer.assert_called_once()
        assert watch.tick() == "B"
        assert plan.call_args.kwargs["reset_reason"] is None


def test_late_or_foreign_decision_cannot_approve() -> None:
    view = decision()
    session = Mock(spec=Session)
    check = limits.ExtraCheck(session.get_transaction(), 7, "same", 160, (9, 123), 99.95, 42)
    with (
        patch.object(limits, "monotonic", return_value=100.0),
        patch.object(limits, "admission_acquired_at", return_value=99.99) as held,
        patch.object(limits, "progressed", side_effect=AssertionError("wait under lock")),
        patch.object(limits, "read_control") as current,
    ):
        current.return_value = view
        for stale in (
            None,
            replace(check, transaction=Mock()),
            replace(check, completed=99.86),
            replace(check, completed=101.0),
            replace(check, serial=6),
            replace(check, writer=(10, 123)),
            replace(check, writer=(9, 124)),
            replace(check, budget="old"),
            replace(check, deadline=161),
        ):
            assert not limits.allow_extra(session, view, stale)
        held.return_value = None
        assert not limits.allow_extra(session, view, check)
        current.assert_not_called()
        session.scalar.assert_not_called()
        held.return_value = 99.99
        session.scalar.return_value = None
        assert not limits.allow_extra(session, view, check)
        session.scalar.side_effect = lambda stmt, args: args["proof"]
        assert limits.allow_extra(session, view, check)
        armed = json.loads(session.scalar.call_args.args[1]["proof"])
        assert armed == {"serial": 7, "pid": 9, "channel": 123, "until": 150}
        for changed in (
            None,
            replace(view, now=150),
            replace(view, sequence=41),
            replace(view, budget="other"),
            replace(view, row=DispatchControlRow(selected="B", serial=8)),
            replace(view, row=DispatchControlRow(selected="C", serial=8)),
            replace(view, sequence=None),
            replace(view, state=replace(view.state, writer_channel=124)),
            replace(view, state=replace(view.state, writer_pid=10)),
        ):
            current.return_value = changed
            assert not limits.allow_extra(session, view, check)


def test_long_validation_requires_two_more_rotations_without_waiting() -> None:
    session = Mock(spec=Session)
    view = decision()
    check = limits.ExtraCheck(session.get_transaction(), 7, "same", 160, (9, 123), 99.8, 40)
    with (
        patch.object(limits, "monotonic", return_value=100.0),
        patch.object(limits, "admission_acquired_at", return_value=99.81),
        patch.object(limits, "progressed", side_effect=AssertionError("wait under lock")),
        patch.object(limits, "read_control") as current,
    ):
        session.scalar.side_effect = lambda stmt, args: args["proof"]
        for sequence in (40, 41, 42):
            current.return_value = replace(view, sequence=sequence)
            assert limits.allow_extra(session, view, check) is (sequence == 42)

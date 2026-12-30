"""Exercise the actual broker protocol over isolated, connected stream sockets."""

import json
import socket
from collections.abc import Iterator
from concurrent.futures import Future, ThreadPoolExecutor
from contextlib import contextmanager, suppress
from dataclasses import dataclass
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock, call
from uuid import UUID

import pytest
from autplay.runtime import service_broker
from autplay.runtime.service_broker import Broker, Targets
from autplay.runtime.service_docker import DockerServices, ServiceError
from autplay.runtime.service_gate import GATE_FILE, GateError

_STATES = {
    "postgres": "healthy",
    "api": "starting",
    "admin": "running",
    "stream": "stopped",
    "worker": "unhealthy",
}
_TARGETS = Targets(
    instance=UUID(int=1),
    containers={name: char * 64 for name, char in zip(_STATES, "abcde", strict=True)},
)
_LOCK = (11, 42)
_GENERATION = "0123456789abcdef" * 2
_RECOVERY = ("api", "admin", "stream", "worker")


@dataclass
class _Lab:
    client: Broker
    docker: Mock
    gate: MagicMock
    acquire: Mock
    permitted: Mock


@pytest.fixture
def lab(monkeypatch: pytest.MonkeyPatch) -> _Lab:
    docker = Mock(spec_set=DockerServices)
    docker.snapshot.return_value = _STATES
    docker.snapshot_with_gate.return_value = (_STATES, True)
    gate = MagicMock()
    gate.__enter__.return_value = _LOCK
    acquire = Mock(return_value=gate)
    permitted = Mock(return_value=frozenset())
    monkeypatch.setattr(service_broker, "DockerServices", Mock(return_value=docker))
    monkeypatch.setattr(service_broker, "restart_gate", acquire)
    monkeypatch.setattr(service_broker, "permitted_services", permitted)
    return _Lab(Broker(_TARGETS), docker, gate, acquire, permitted)


@contextmanager
def _exchange(
    patch: pytest.MonkeyPatch,
    *,
    targets: Targets = _TARGETS,
    reply: bytes | None = None,
    query: bytes = b"gated",
    short_wait: bool = False,
) -> Iterator[tuple[Mock, Future[None]]]:
    # Redirect only the dial step to the already connected peer. The wire,
    # framing, protocol dispatch, timeouts and EOF are real on Linux and Windows.
    left, right = socket.socketpair()
    peer = Mock(spec=socket.socket, wraps=left)
    peer.connect = Mock()
    opening = MagicMock()
    opening.__enter__.return_value = peer
    opening.__exit__.side_effect = lambda *_: left.close()
    local = SimpleNamespace(
        AF_UNIX=getattr(socket, "AF_UNIX", -1),
        SOCK_STREAM=socket.SOCK_STREAM,
        socket=Mock(return_value=opening),
    )
    patch.setattr(service_broker, "socket", local)
    left.settimeout(3)

    def serve() -> None:
        # Match socket activation: the helper closes this connection on exit.
        with right, suppress(OSError):
            if reply is not None:
                right.settimeout(3)
                with right.makefile("rb") as stream:
                    assert stream.readline(128) == _TARGETS.fingerprint() + b" " + query + b"\n"
                right.sendall(reply)
                return
            server = Mock(spec=socket.socket, wraps=right)
            if short_wait:
                server.settimeout.side_effect = lambda seconds: right.settimeout(
                    0.15 if seconds == 20 else seconds
                )
            service_broker.handle(server, targets)

    with ThreadPoolExecutor(max_workers=1) as pool:
        finished = pool.submit(serve)
        try:
            yield peer, finished
        finally:
            left.close()
            finished.result(timeout=3)


@pytest.mark.parametrize("gated", [True, False])
def test_snapshot_sends_only_manifest_fingerprint_and_fixed_operation(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    gated: bool,
) -> None:
    with _exchange(monkeypatch) as (peer, _):
        if gated:
            assert lab.client.snapshot_with_gate() == (_STATES, True)
            assert lab.docker.mock_calls == [call.snapshot_with_gate()]
        else:
            assert lab.client.snapshot() == _STATES
            assert lab.docker.mock_calls == [call.snapshot()]
    peer.connect.assert_called_once_with("/run/autplay-control/docker.sock")
    peer.sendall.assert_called_once_with(
        _TARGETS.fingerprint() + (b" gated\n" if gated else b" status\n")
    )
    lab.acquire.assert_not_called()


@pytest.mark.parametrize("name", tuple(_STATES))
def test_start_uses_pinned_service_name_no_gate(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    name: str,
) -> None:
    with _exchange(monkeypatch) as (peer, _):
        lab.client.start(name)
    peer.sendall.assert_called_once_with(
        _TARGETS.fingerprint() + b" start_" + name.encode() + b"\n"
    )
    assert lab.docker.mock_calls == [call.start(name)]
    lab.acquire.assert_not_called()


def test_reserve_is_two_phase_and_restart_receives_locked_inode(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lab.docker.restart_worker.side_effect = lambda **_: lab.gate.__exit__.assert_not_called()
    with _exchange(monkeypatch) as (peer, _), lab.client.reserve() as restart:
        lab.acquire.assert_called_once_with(GATE_FILE)
        lab.gate.__enter__.assert_called_once()
        lab.gate.__exit__.assert_not_called()
        lab.docker.restart_worker.assert_not_called()
        restart()
    assert peer.sendall.call_args_list == [
        call(_TARGETS.fingerprint() + b" reserve\n"),
        call(b"restart\n"),
    ]
    lab.docker.restart_worker.assert_called_once_with(expected_gate=_LOCK)
    lab.gate.__exit__.assert_called_once()


def test_dropped_reservation_releases_gate_without_sending_restart(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    with _exchange(monkeypatch) as (peer, finished):
        with lab.client.reserve():
            lab.gate.__exit__.assert_not_called()
        finished.result(timeout=2)
    peer.sendall.assert_called_once_with(_TARGETS.fingerprint() + b" reserve\n")
    lab.gate.__exit__.assert_called_once()
    lab.docker.restart_worker.assert_not_called()


def test_idle_reservation_times_out_and_never_restarts(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    with _exchange(monkeypatch, short_wait=True) as (_, finished), lab.client.reserve():
        finished.result(timeout=2)
        lab.gate.__exit__.assert_called_once()
    lab.docker.restart_worker.assert_not_called()


def test_slow_command_cannot_renew_the_reservation_per_byte(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    # Keep the actual byte stream. Advance the server's clock between reads
    # of the second line, with each individual delay below the 20s timeout.
    clock = Mock(return_value=0.0)
    monkeypatch.setattr(service_broker, "time", SimpleNamespace(monotonic=clock))

    def acquired() -> tuple[int, int]:
        clock.side_effect = (0.0, 0.0, 11.0, 21.0)
        return _LOCK

    lab.gate.__enter__.side_effect = acquired
    with _exchange(monkeypatch) as (peer, finished):
        peer.sendall(_TARGETS.fingerprint() + b" reserve\nrestart\n")
        finished.result(timeout=2)
    lab.gate.__exit__.assert_called_once()
    assert isinstance(lab.gate.__exit__.call_args.args[1], TimeoutError)
    lab.docker.restart_worker.assert_not_called()


def test_busy_gate_returns_refusal_before_any_restart(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lab.gate.__enter__.side_effect = GateError("busy")
    with _exchange(monkeypatch), pytest.raises(GateError, match="busy"), lab.client.reserve():
        pytest.fail("busy gate admitted the command")
    lab.docker.restart_worker.assert_not_called()


@pytest.mark.parametrize(
    "error",
    [
        ServiceError("timeout"),
        ServiceError("stop_failed"),
        ServiceError("start_failed"),
        ServiceError("unhealthy"),
        ServiceError("changed"),
        ServiceError("unavailable"),
    ],
)
def test_restart_refusal_closes_gate_and_preserves_safe_error_code(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    error: ServiceError,
) -> None:
    lab.docker.restart_worker.side_effect = error
    with (
        _exchange(monkeypatch),
        lab.client.reserve() as restart,
        pytest.raises(ServiceError) as failure,
    ):
        restart()
    assert failure.value.code == error.code
    lab.gate.__exit__.assert_called_once()
    lab.docker.restart_worker.assert_called_once_with(expected_gate=_LOCK)


@pytest.mark.parametrize("operation", ["snapshot", "start", "reserve", "failures", "recovery"])
def test_stale_manifest_prevents_reads_writes_and_lock_acquisition(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    operation: str,
) -> None:
    other = _TARGETS.model_copy(update={"containers": _TARGETS.containers | {"api": "f" * 64}})
    with _exchange(monkeypatch, targets=other), pytest.raises(ServiceError, match="changed"):
        if operation == "snapshot":
            lab.client.snapshot()
        elif operation == "start":
            lab.client.start("api")
        elif operation == "failures":
            lab.client.failures()
        elif operation == "recovery":
            with lab.client.recovery("worker", _GENERATION, automatic=True):
                pytest.fail("accepted a recovery for an outdated manifest")
        else:
            with lab.client.reserve():
                pytest.fail("locked using a different manifest")
    assert not lab.docker.mock_calls
    lab.acquire.assert_not_called()


@pytest.mark.parametrize(
    "payload",
    [
        b"restart\n",
        b"start_undefined\n",
        b"start_worker extra\n",
        b"start_api\x00\n",
        b"start_worker" + b"x" * 51,
        b"recover automatic postgres " + _GENERATION.encode() + b"\n",
        b"recover manual unknown " + _GENERATION.encode() + b"\n",
        b"recover manual api " + _GENERATION.upper().encode() + b"\n",
        b"recover automatic worker bad\n",
        b"recover invalid admin " + _GENERATION.encode() + b"\n",
        b"recover manual worker " + _GENERATION.encode() + b" x\n",
    ],
)
def test_unrecognized_or_overlong_first_line_refused_without_waiting_for_more(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    payload: bytes,
) -> None:
    with _exchange(monkeypatch) as (peer, _):
        peer.sendall(_TARGETS.fingerprint() + b" " + payload)
        with peer.makefile("rb") as stream:
            assert stream.readline(128) == b"unavailable\n"
    assert not lab.docker.mock_calls
    lab.acquire.assert_not_called()
    lab.permitted.assert_not_called()


@pytest.mark.parametrize(
    ("payload", "failure"), [(b"cancel\n", b"changed\n"), (b"x" * 16, b"unavailable\n")]
)
def test_bad_second_line_releases_gate_immediately(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    payload: bytes,
    failure: bytes,
) -> None:
    with _exchange(monkeypatch) as (peer, _), peer.makefile("rb") as stream:
        peer.sendall(_TARGETS.fingerprint() + b" reserve\n")
        assert stream.readline(128) == b"locked\n"
        peer.sendall(payload)
        assert stream.readline(128) == failure
    lab.gate.__exit__.assert_called_once()
    lab.docker.restart_worker.assert_not_called()


@pytest.mark.parametrize(
    "reply",
    [
        b"private details\n",
        b"x" * 512,
        b"truncated",
        b"[{},true]\n",
        json.dumps([_STATES, 1]).encode() + b"\n",
        json.dumps([_STATES | {"admin": "unexpected"}, True]).encode() + b"\n",
    ],
)
def test_bad_snapshot_response_is_not_forwarded(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    reply: bytes,
) -> None:
    with _exchange(monkeypatch, reply=reply), pytest.raises(ServiceError) as failure:
        lab.client.snapshot_with_gate()
    assert str(failure.value) == "unavailable"


def test_invalid_service_or_failed_dial_does_not_fall_back_to_docker(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    connect = Mock(side_effect=[TimeoutError("private"), PermissionError("private")])
    monkeypatch.setattr(service_broker, "socket", SimpleNamespace(socket=connect, SOCK_STREAM=1))
    with pytest.raises(ServiceError, match="unavailable"):
        lab.client.start("api\nrestart")
    connect.assert_not_called()
    for code in ("timeout", "unavailable"):
        with pytest.raises(ServiceError) as failure:
            lab.client.start("api")
        assert str(failure.value) == code
    assert not lab.docker.mock_calls


@pytest.mark.parametrize(
    "entries", [{}, {name: char * 32 for name, char in zip(_RECOVERY, "abcd", strict=True)}]
)
def test_failures_returns_only_verified_generation_markers(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    entries: dict[str, str],
) -> None:
    lab.docker.failures.return_value = entries
    with _exchange(monkeypatch) as (peer, _):
        assert lab.client.failures() == entries
    peer.sendall.assert_called_once_with(_TARGETS.fingerprint() + b" failures\n")
    assert lab.docker.mock_calls == [call.failures()]
    lab.acquire.assert_not_called()


@pytest.mark.parametrize(
    "reply",
    [
        b"[]\n",
        b"x" * 256,
        b'{"api":123}\n',
        b'{"worker":"secret"}\n',
        json.dumps({"postgres": _GENERATION}).encode() + b"\n",
        json.dumps({"api": _GENERATION.upper()}).encode() + b"\n",
        f'{{"api":"{_GENERATION}","api":"{_GENERATION}"}}\n'.encode(),
    ],
)
def test_malformed_failures_cannot_be_reported_as_healthy(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    reply: bytes,
) -> None:
    with (
        _exchange(monkeypatch, reply=reply, query=b"failures"),
        pytest.raises(ServiceError) as error,
    ):
        lab.client.failures()
    assert str(error.value) == "unavailable"


def test_helper_refuses_to_emit_nonrecoverable_targets_and_preserves_timeout(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lab.docker.failures.side_effect = [{"postgres": _GENERATION}, ServiceError("timeout")]
    with _exchange(monkeypatch) as (peer, _), peer.makefile("rb") as stream:
        peer.sendall(_TARGETS.fingerprint() + b" failures\n")
        assert stream.readline(256) == b"unavailable\n"
    with _exchange(monkeypatch), pytest.raises(ServiceError, match="timeout"):
        lab.client.failures()


@pytest.mark.parametrize("automatic", [True, False])
@pytest.mark.parametrize("service", _RECOVERY)
def test_recovery_waits_for_confirmation_and_consumes_one_generation(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    service: str,
    automatic: bool,
) -> None:
    lab.docker.failures.return_value = {service: _GENERATION}
    order = Mock()
    order.attach_mock(lab.docker.failures, "inspect")
    order.attach_mock(lab.permitted, "permit")
    order.attach_mock(lab.docker.restart_unhealthy, "restart")
    lab.docker.restart_unhealthy.side_effect = lambda *args, **kwargs: (
        lab.gate.__exit__.assert_not_called()
    )
    with _exchange(monkeypatch) as (peer, _):
        with lab.client.recovery(service, _GENERATION, automatic=automatic) as commit:
            if service == "worker":
                lab.acquire.assert_called_once_with(GATE_FILE)
                lab.gate.__enter__.assert_called_once()
            assert order.mock_calls == [call.inspect()]
            if automatic:
                lab.permitted.return_value = frozenset({service})
            commit()
            with pytest.raises(ServiceError, match="changed"):
                commit()
        with pytest.raises(ServiceError, match="changed"):
            commit()
    expected = [call.inspect(), call.inspect()]
    if automatic:
        expected.append(call.permit(_TARGETS.containers))
    expected.append(
        call.restart(service, _GENERATION, expected_gate=_LOCK if service == "worker" else None)
    )
    assert order.mock_calls == expected
    mode = "automatic" if automatic else "manual"
    assert peer.sendall.call_args_list == [
        call(_TARGETS.fingerprint() + f" recover {mode} {service} {_GENERATION}\n".encode()),
        call(b"restart\n"),
    ]
    if service == "worker":
        lab.gate.__exit__.assert_called_once()
    else:
        lab.acquire.assert_not_called()


def test_automatic_recovery_rechecks_local_permission_after_confirmation(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lab.docker.failures.return_value = {"worker": _GENERATION}
    lab.permitted.return_value = frozenset({"worker"})
    with (
        _exchange(monkeypatch),
        lab.client.recovery("worker", _GENERATION, automatic=True) as commit,
    ):
        lab.permitted.return_value = frozenset({"api"})
        with pytest.raises(ServiceError, match="changed"):
            commit()
    lab.permitted.assert_called_once_with(_TARGETS.containers)
    lab.docker.restart_unhealthy.assert_not_called()
    lab.gate.__exit__.assert_called_once()


@pytest.mark.parametrize("stale_at_entry", [True, False])
def test_generation_changed_before_or_during_owner_checks_cancels_recovery(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    stale_at_entry: bool,
) -> None:
    lab.docker.failures.return_value = {} if stale_at_entry else {"worker": _GENERATION}
    with (
        _exchange(monkeypatch),
        pytest.raises(ServiceError, match="changed"),
        lab.client.recovery(
            "worker",
            _GENERATION,
            automatic=True,
        ) as commit,
    ):
        assert not stale_at_entry
        lab.docker.failures.return_value = {"worker": "a" * 32}
        commit()
    lab.permitted.assert_not_called()
    lab.docker.restart_unhealthy.assert_not_called()
    lab.gate.__exit__.assert_called_once()


def test_cancelled_recovery_cannot_be_committed_later(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lab.docker.failures.return_value = {"worker": _GENERATION}
    with _exchange(monkeypatch) as (_, finished):
        with lab.client.recovery("worker", _GENERATION, automatic=False) as commit:
            lab.gate.__exit__.assert_not_called()
        finished.result(timeout=2)
    with pytest.raises(ServiceError, match="changed"):
        commit()
    lab.gate.__exit__.assert_called_once()
    lab.docker.restart_unhealthy.assert_not_called()


def test_failed_recovery_is_also_consumed_and_releases_gate(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    lab.docker.failures.return_value = {"worker": _GENERATION}
    lab.docker.restart_unhealthy.side_effect = ServiceError("stop_failed")
    with (
        _exchange(monkeypatch),
        lab.client.recovery("worker", _GENERATION, automatic=False) as commit,
    ):
        with pytest.raises(ServiceError, match="stop_failed"):
            commit()
        with pytest.raises(ServiceError, match="changed"):
            commit()
    lab.gate.__exit__.assert_called_once()
    lab.docker.restart_unhealthy.assert_called_once()


@pytest.mark.parametrize(
    ("service", "generation"),
    [
        ("postgres", _GENERATION),
        ("other", _GENERATION),
        ("worker\nrestart", _GENERATION),
        ("admin", _GENERATION.upper()),
        ("api", _GENERATION[:-1]),
        ("stream", _GENERATION + "\n"),
    ],
)
def test_invalid_recovery_never_connects(
    lab: _Lab,
    monkeypatch: pytest.MonkeyPatch,
    service: str,
    generation: str,
) -> None:
    connect = Mock(side_effect=AssertionError("unexpected socket"))
    monkeypatch.setattr(service_broker, "socket", SimpleNamespace(socket=connect, SOCK_STREAM=1))
    with (
        pytest.raises(ServiceError, match="unavailable"),
        lab.client.recovery(service, generation, automatic=False),
    ):
        pytest.fail("invalid recovery request")
    connect.assert_not_called()

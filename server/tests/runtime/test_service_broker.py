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


@dataclass
class _Lab:
    client: Broker
    docker: Mock
    gate: MagicMock
    acquire: Mock


@pytest.fixture
def lab(monkeypatch: pytest.MonkeyPatch) -> _Lab:
    docker = Mock(spec_set=DockerServices)
    docker.snapshot.return_value = _STATES
    docker.snapshot_with_gate.return_value = (_STATES, True)
    gate = MagicMock()
    gate.__enter__.return_value = _LOCK
    acquire = Mock(return_value=gate)
    monkeypatch.setattr(service_broker, "DockerServices", Mock(return_value=docker))
    monkeypatch.setattr(service_broker, "restart_gate", acquire)
    return _Lab(Broker(_TARGETS), docker, gate, acquire)


@contextmanager
def _exchange(
    patch: pytest.MonkeyPatch,
    *,
    targets: Targets = _TARGETS,
    reply: bytes | None = None,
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
                    assert stream.readline(128) == _TARGETS.fingerprint() + b" gated\n"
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


@pytest.mark.parametrize("operation", ["snapshot", "start", "reserve"])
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

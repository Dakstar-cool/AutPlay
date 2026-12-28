"""Drive each side of the Vault startup handshake without scheduler timing."""

from concurrent.futures import Future
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters.filesystem.vault_process import RetainedVaultProcess
from autplay.application.resource_admission import ResourceAdmissionService
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.resource_admission import ActivationFence
from autplay.domain.resource_execution import ExecutionTicket, ProcessIdentity
from autplay.runtime import vault_io
from autplay.runtime.resource_io_deadline import IoStopped


@pytest.mark.parametrize("side", ["control", "worker"])
def test_startup_waits_on_the_peer_future(monkeypatch: pytest.MonkeyPatch, side: str) -> None:
    service = Mock(spec=ResourceAdmissionService)
    coordinator = Mock(spec=vault_io.VaultIoCoordinator, service=service)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    fence = ActivationFence(uuid4(), uuid4(), 1)
    session = vault_io.VaultIoSession(coordinator, actor, fence, "PLAY_INSTANCE", uuid4())
    child = Mock(spec=RetainedVaultProcess, ticket=Mock(spec=ExecutionTicket))
    identity = ProcessIdentity(123, b"x" * 32)
    child.spawn.return_value = identity
    registration = service.start_execution.return_value
    monkeypatch.setattr(session, "_child", child)

    # Deliver the peer's reply inside the wait. Sleeping on the stop event
    # instead ends the scenario immediately, so the former polling loop fails.
    def reply(futures: tuple[object], *, timeout: float) -> None:
        assert timeout == 0.05
        if side == "control":
            assert futures == (session._identity,)
            session._identity.set_result(identity)
        else:
            assert futures == (session._registered,)
            session._registered.set_result(registration)

    monkeypatch.setattr(vault_io, "wait", reply)
    monkeypatch.setattr(session._stop, "wait", lambda timeout: session.finish())
    if side == "control":
        monkeypatch.setattr(session, "_prepare", lambda: None)
        session._control()
        session._ready.result(timeout=0)
        service.start_execution.assert_called_once_with(actor, child.ticket, identity)
        child.allow_go.assert_called_once_with(registration)
    else:
        completed: Future[object] = Future()
        session._commands.put_nowait(vault_io._Command(session.finish, completed))
        session._work()
        assert session._worker_error is None
        assert session._identity.result(timeout=0) == identity
        completed.result(timeout=0)
    assert session.registered is registration


@pytest.mark.parametrize("kind", ["PLAY_INSTANCE", "UPLOAD_INTENT", "DOWNLOAD_INTENT"])
def test_only_download_waits_for_admitted_startup(
    monkeypatch: pytest.MonkeyPatch, kind: str
) -> None:
    service = Mock(spec=ResourceAdmissionService)
    owner = vault_io.VaultIoCoordinator(service, maximum=8)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    fence = ActivationFence(uuid4(), uuid4(), 1)

    def session(resource_type: str) -> vault_io.VaultIoSession:
        return vault_io.VaultIoSession(owner, actor, fence, resource_type, uuid4())

    request = session(kind)
    playing = session("PLAY_INSTANCE")
    starting = session("PLAY_INSTANCE")
    stopped = session("PLAY_INSTANCE")
    for entry in (playing, starting, stopped):
        entry._permit = service.open_io.return_value
    playing._ready.set_result(None)
    stopped.finish()
    entries = (request, playing, stopped, starting, session("PLAY_INSTANCE"))
    snapshot = Mock(return_value=entries)
    launch = Mock()
    monkeypatch.setattr(owner, "pending", snapshot)
    monkeypatch.setattr(vault_io, "_launch", launch)

    def reply(
        futures: set[Future[None]], *, timeout: float
    ) -> tuple[set[Future[None]], set[Future[None]]]:
        assert futures == {starting._ready}
        assert 0 < timeout <= 0.025
        service.prepare_execution.assert_called_once()
        launch.assert_not_called()
        starting._ready.set_exception(IoStopped())
        return futures, set()

    monkeypatch.setattr(vault_io, "wait", reply)
    request._prepare()
    assert starting._ready.done() == (kind == "DOWNLOAD_INTENT")
    assert snapshot.call_count == int(kind == "DOWNLOAD_INTENT")
    launch.assert_called_once_with(request._work, "vault-io-worker")


@pytest.mark.parametrize("outcome", ["timeout", "cancel", "deadline", "ready"])
def test_download_grace_is_bounded_and_cancellable(
    monkeypatch: pytest.MonkeyPatch, outcome: str
) -> None:
    service = Mock(spec=ResourceAdmissionService)
    owner = vault_io.VaultIoCoordinator(service, maximum=4)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    fence = ActivationFence(uuid4(), uuid4(), 1)
    download = vault_io.VaultIoSession(owner, actor, fence, "DOWNLOAD_INTENT", uuid4())
    playback = vault_io.VaultIoSession(owner, actor, fence, "PLAY_INSTANCE", uuid4())
    playback._permit = service.open_io.return_value
    clock = 0.0
    snapshot = Mock(return_value=(download, playback))
    launch = Mock()
    monkeypatch.setattr(owner, "pending", snapshot)
    monkeypatch.setattr(vault_io, "_launch", launch)
    monkeypatch.setattr(vault_io, "monotonic", lambda: clock)
    if outcome == "deadline":
        monkeypatch.setattr(download.deadline, "_deadline", 0.012)
        monkeypatch.setattr(download.deadline, "_clock", lambda: clock)

    def tick(
        futures: set[Future[None]], *, timeout: float
    ) -> tuple[set[Future[None]], set[Future[None]]]:
        nonlocal clock
        assert 0 < timeout <= 0.025 and clock < 0.2
        clock += timeout
        if outcome == "cancel":
            download.finish()
        if outcome == "ready":
            playback._ready.set_result(None)
            return futures, set()
        return set(), futures

    monkeypatch.setattr(vault_io, "wait", tick)
    if outcome in {"cancel", "deadline"}:
        with pytest.raises(IoStopped):
            download._prepare()
        launch.assert_not_called()
        assert clock == pytest.approx(0.012 if outcome == "deadline" else 0.025)
    else:
        download._prepare()
        launch.assert_called_once_with(download._work, "vault-io-worker")
        assert clock == pytest.approx(0.2 if outcome == "timeout" else 0.025)
    snapshot.assert_called_once_with()

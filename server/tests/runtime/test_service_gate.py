"""Cooperative worker/restart exclusion, including Linux flock on separate descriptors."""

import os
import signal
import stat
import sys
from datetime import timedelta
from pathlib import Path
from threading import Event
from types import SimpleNamespace
from unittest.mock import Mock, call

import pytest
from autplay.application.job_worker import WorkerOutcome, WorkerProgress, WorkerTick
from autplay.entrypoints import worker_cpu
from autplay.runtime import service_gate
from autplay.runtime.service_gate import GateError, restart_gate, worker_gate
from autplay.runtime.settings import SettingsLoadError, load_worker_settings

from .test_settings import DATABASE_URL


def test_service_gate_setting_is_optional_and_never_opens_arbitrary_files(tmp_path: Path) -> None:
    env = {"AUTPLAY_DATABASE_URL": DATABASE_URL}
    assert load_worker_settings(environ=env).service_gate_file is None
    with pytest.raises(SettingsLoadError):
        load_worker_settings(environ=env | {"AUTPLAY_SERVICE_GATE_FILE": "../other"})
    path = tmp_path / "worker.lock"
    settings = load_worker_settings(environ=env | {"AUTPLAY_SERVICE_GATE_FILE": str(path)})
    assert settings.service_gate_file == path
    with pytest.raises(GateError, match="unavailable"), restart_gate(path):
        pytest.fail("unexpected path accepted")
    with pytest.raises(GateError, match="unavailable"), worker_gate(path, Event()):
        pytest.fail("invalid gate disabled protection")
    assert not path.exists()
    with worker_gate(None, Event()) as acquired:
        assert acquired


@pytest.fixture
def kernel(monkeypatch: pytest.MonkeyPatch) -> tuple[Mock, Mock, Mock]:
    path = Mock(spec=Path)
    path.parent.lstat.return_value = SimpleNamespace(
        st_mode=stat.S_IFDIR | 0o755, st_uid=0, st_gid=0
    )
    entry = SimpleNamespace(
        st_mode=stat.S_IFREG | 0o644, st_uid=0, st_gid=0, st_nlink=1, st_ino=8, st_dev=2
    )
    path.lstat.return_value = entry
    path.resolve.return_value = path
    fs = Mock(O_RDONLY=0, O_NOFOLLOW=4, O_NONBLOCK=8, O_CLOEXEC=16, path=os.path)
    fs.open.return_value = 47
    fs.fstat.return_value = entry
    flock = Mock()
    monkeypatch.setattr(service_gate, "os", fs)
    monkeypatch.setattr(service_gate, "sys", SimpleNamespace(platform="linux"))
    monkeypatch.setattr(service_gate, "GATE_FILE", path)
    monkeypatch.setitem(
        sys.modules, "fcntl", SimpleNamespace(flock=flock, LOCK_SH=1, LOCK_EX=2, LOCK_NB=4)
    )
    return path, fs, flock


@pytest.mark.parametrize("problem", ("link", "writable", "owner", "parent", "alias", "missing"))
def test_unsafe_gate_fails_before_open(kernel: tuple[Mock, Mock, Mock], problem: str) -> None:
    path, fs, _ = kernel
    entry = path.lstat.return_value
    if problem == "link":
        entry.st_mode = stat.S_IFLNK | 0o644
    elif problem == "writable":
        entry.st_mode = stat.S_IFREG | 0o666
    elif problem == "owner":
        entry.st_uid = 10
    elif problem == "parent":
        path.parent.lstat.return_value.st_mode = stat.S_IFDIR | 0o775
    elif problem == "alias":
        entry.st_nlink = 2
    else:
        path.lstat.side_effect = FileNotFoundError("private path")
    with pytest.raises(GateError) as failure, restart_gate(path):
        pytest.fail("unsafe lock entered")
    assert failure.value.code == "unavailable"
    fs.open.assert_not_called()


def test_file_replaced_after_open_is_rejected(kernel: tuple[Mock, Mock, Mock]) -> None:
    path, fs, flock = kernel
    entry = path.lstat.return_value
    path.lstat.side_effect = [entry, SimpleNamespace(**(vars(entry) | {"st_ino": 10}))]
    with pytest.raises(GateError, match="unavailable"), restart_gate(path):
        pytest.fail("replacement passed identity check")
    fs.open.assert_called_once_with(path, 4 | 8 | 16)
    flock.assert_called_once_with(47, 2 | 4)
    fs.close.assert_called_once_with(47)


def test_restart_is_nonblocking_and_does_not_mask_body_errors(
    kernel: tuple[Mock, Mock, Mock],
) -> None:
    path, fs, flock = kernel
    flock.side_effect = [BlockingIOError(), None]
    with pytest.raises(GateError) as failure, restart_gate(path):
        pytest.fail("restart acquired a busy gate")
    assert failure.value.code == "busy"
    with pytest.raises(OSError, match="agent failed"), restart_gate(path) as locked:
        assert locked == (2, 8)
        fs.close.assert_called_once_with(47)
        raise OSError("agent failed")
    assert fs.close.call_count == 2


@pytest.mark.parametrize("with_progress", [True, False])
def test_worker_holds_one_shared_lock_across_cleanup_dispatch_and_claim(
    kernel: tuple[Mock, Mock, Mock], with_progress: bool, monkeypatch: pytest.MonkeyPatch
) -> None:
    path, fs, flock = kernel
    flock.side_effect = [BlockingIOError(), None]
    stop = Event()
    worker = Mock(idle_poll_interval=timedelta(seconds=2))
    callbacks: list[str] = []

    def wait(delay: float) -> None:
        if delay == 0.25:
            assert not callbacks
            fs.close.assert_called_once_with(47)
        else:
            assert delay == 2 and fs.close.call_count == 2
            stop.set()

    def observe(name: str) -> int:
        assert flock.call_count == 2 and fs.close.call_count == 1
        callbacks.append(name)
        return 0

    def poll(*, progress: WorkerProgress | None = None) -> WorkerTick:
        assert (progress is not None) == with_progress
        observe("claim")
        return WorkerTick(WorkerOutcome.IDLE, 0)

    monkeypatch.setattr(stop, "wait", wait)
    worker.run_once.side_effect = poll
    worker_cpu.run_cpu_worker(
        worker,
        stop,
        service_gate_file=path,
        account_purge=lambda: observe("purge"),
        profile_receipt_cleanup=lambda: observe("pairing"),
        web_admin_cleanup=lambda: observe("web"),
        sync_bootstrap_cleanup=lambda: observe("sync"),
        discovery_cleanup=lambda: observe("discovery"),
        native_capture_cleanup=lambda: observe("capture"),
        discovery_dispatch=lambda: observe("dispatch"),
        ingest_cleanup=lambda: observe("ingest"),
        poll_progress=WorkerProgress() if with_progress else None,
    )
    assert callbacks == [
        "purge",
        "pairing",
        "web",
        "sync",
        "discovery",
        "capture",
        "dispatch",
        "ingest",
        "claim",
    ]
    assert flock.call_args_list == [call(47, 1 | 4), call(47, 1 | 4)]


def test_sigterm_while_restart_holds_gate_never_starts_cleanup_or_claim(
    kernel: tuple[Mock, Mock, Mock], monkeypatch: pytest.MonkeyPatch
) -> None:
    path, fs, flock = kernel
    flock.side_effect = BlockingIOError()
    stop, worker, cleanup = Event(), Mock(), Mock()
    previous = signal.getsignal(signal.SIGTERM)

    def interrupt(delay: float) -> None:
        assert delay == 0.25
        handler = signal.getsignal(signal.SIGTERM)
        assert callable(handler)
        handler(signal.SIGTERM, None)

    monkeypatch.setattr(stop, "wait", interrupt)
    worker_cpu.run_cpu_worker(worker, stop, service_gate_file=path, account_purge=cleanup)
    assert stop.is_set() and signal.getsignal(signal.SIGTERM) is previous
    fs.close.assert_called_once_with(47)
    cleanup.assert_not_called()
    worker.run_once.assert_not_called()


@pytest.mark.parametrize(("code", "status"), (("busy", 0), ("unavailable", 3)))
def test_once_never_starts_cleanup_or_claim_when_restart_is_in_progress_or_gate_invalid(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, code: str, status: int
) -> None:
    from autplay.entrypoints import privacy_deletion

    path = tmp_path / "worker.lock"
    settings = load_worker_settings(
        environ={"AUTPLAY_DATABASE_URL": DATABASE_URL, "AUTPLAY_SERVICE_GATE_FILE": str(path)}
    )
    monkeypatch.setattr(worker_cpu, "load_worker_settings", lambda: settings)
    monkeypatch.setattr(privacy_deletion, "enforce_privacy_restore_guard", Mock())
    monkeypatch.setattr(privacy_deletion, "build_privacy_deletion_service", Mock(return_value=None))
    for name in (
        "configure_json_logging",
        "create_runtime_engine",
        "create_resource_control_engine",
        "event",
        "sessionmaker",
        "WorkerHealthReporter",
        "PostgreSQLReadinessProbe",
        "VaultIntegrityHandler",
    ):
        fake = Mock()
        fake.return_value.shutdown.return_value = ()
        monkeypatch.setattr(worker_cpu, name, fake)
    ingest, worker, cleanup = Mock(), Mock(), Mock()
    ingest.shutdown.return_value = ()
    monkeypatch.setattr(worker_cpu, "IngestWorkerRuntime", Mock(return_value=ingest))
    monkeypatch.setattr(worker_cpu, "build_cpu_worker", Mock(return_value=worker))
    monkeypatch.setattr(worker_cpu, "cleanup_expired_pairing_receipts", cleanup)

    def refuse(value: Path, *, exclusive: bool) -> int:
        assert value == path and not exclusive
        if code == "busy":
            handler = signal.getsignal(signal.SIGTERM)
            assert callable(handler)
            handler(signal.SIGTERM, None)
            raise GateError("busy")
        raise GateError("unavailable")

    lock = Mock(side_effect=refuse)
    monkeypatch.setattr(service_gate, "_acquire", lock)
    assert worker_cpu.main(["--once"]) == status
    lock.assert_called_once_with(path, exclusive=False)
    cleanup.assert_not_called()
    ingest.drain_cleanup.assert_not_called()
    worker.run_once.assert_not_called()


def test_kernel_exclusion_and_release(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    if sys.platform != "linux":
        pytest.skip("Linux local flock semantics")
    import fcntl

    path = tmp_path / "worker.lock"
    path.touch()
    path.chmod(0o644)
    tmp_path.chmod(0o755)
    monkeypatch.setattr(service_gate, "GATE_FILE", path)
    monkeypatch.setattr(service_gate, "_OWNER", (os.getuid(), os.getgid()))
    with worker_gate(path, Event()) as first, worker_gate(path, Event()) as second:
        assert first and second
        with pytest.raises(GateError, match="busy"), restart_gate(path):
            pytest.fail("restart admitted during work")
    with restart_gate(path) as locked, path.open("rb") as contender, pytest.raises(BlockingIOError):
        assert locked == (path.stat().st_dev, path.stat().st_ino)
        fcntl.flock(contender, fcntl.LOCK_SH | fcntl.LOCK_NB)
    with worker_gate(path, Event()) as acquired:
        assert acquired

"""Use real private files on Linux. Exercise selection and races on Windows too."""

import json
import os
import re
import stat
import sys
from contextlib import nullcontext
from pathlib import Path
from time import time_ns
from types import SimpleNamespace
from typing import Any, cast
from uuid import uuid4

import pytest
from autplay.runtime import service_cleanup as cleanup
from autplay.runtime.service_cleanup import Cleanup, CleanupError, CleanupResult

linux_only = pytest.mark.skipif(sys.platform != "linux", reason="Linux directory fd operations")
_DAY = 86_400 * 10**9


@pytest.fixture
def root(tmp_path: Path) -> Path:
    directory = tmp_path / "diagnostics-tmp"
    directory.mkdir(mode=0o700)
    return directory


@pytest.fixture
def scratch(root: Path, monkeypatch: pytest.MonkeyPatch) -> Path:
    if sys.platform == "linux":
        return root

    # Emulate only the private directory handle and Unix mode/space attributes.
    # The native service must never attempt a path-based fallback on Windows.
    def private(info: os.stat_result) -> SimpleNamespace:
        return SimpleNamespace(
            st_dev=info.st_dev,
            st_ino=info.st_ino,
            st_uid=42,
            st_nlink=info.st_nlink,
            st_mode=stat.S_IFMT(info.st_mode) | 0o600,
            st_blocks=8,
            st_size=info.st_size,
            st_mtime_ns=info.st_mtime_ns,
            # Windows lstat exposes birth time, fstat exposes change time.
            st_ctime_ns=info.st_mtime_ns,
        )

    def move(directory: int, source: str, target: str) -> None:
        assert directory == -2 and not (root / target).exists()
        (root / source).rename(root / target)

    fake = SimpleNamespace(
        O_RDONLY=os.O_RDONLY,
        O_NOFOLLOW=0,
        O_NONBLOCK=0,
        geteuid=lambda: 42,
        path=os.path,
        read=os.read,
        close=os.close,
        open=lambda name, flags, **kw: os.open(root / name, flags | getattr(os, "O_BINARY", 0)),
        fstat=lambda fd: root.stat() if fd == -2 else private(os.fstat(fd)),
        stat=lambda name, **kw: private((root / name).lstat()),
        listdir=lambda fd: os.listdir(root),
        unlink=lambda name, **kw: (root / name).unlink(),
        fstatvfs=lambda fd: SimpleNamespace(f_bavail=42, f_frsize=4096),
    )
    monkeypatch.setattr(cleanup, "_linux", fake)
    monkeypatch.setattr(cleanup, "os", fake)
    monkeypatch.setattr(cleanup, "_locked", lambda path: nullcontext(-2))
    monkeypatch.setattr(cleanup, "_directory", lambda path: nullcontext(-2))
    monkeypatch.setattr(cleanup, "_move", move)
    return root


def _put(root: Path, name: str, body: bytes, days: int = 2) -> Path:
    path = root / name
    path.write_bytes(body)
    if sys.platform == "linux":
        path.chmod(0o600)
    when = time_ns() - days * _DAY
    os.utime(path, ns=(when, when))
    return path


def _probe(root: Path, days: int = 2, *, prefix: str = "") -> Path:
    token = uuid4().hex
    when = time_ns() - days * _DAY
    body = f'{{"probe_v1":"{token}","utc_ns":{when},"ready":true,"active_jobs":0}}\n'
    return _put(root, f"{prefix}probe-{token}.json.tmp", body.encode("ascii"), days)


def test_only_old_agent_snapshots_and_interrupted_claims_are_eligible(scratch: Path) -> None:
    worker = Cleanup(scratch)
    old = _probe(scratch, days=4)
    claimed = _probe(scratch, prefix=f".removing-{uuid4().hex}-")
    fresh = _probe(scratch, days=0)
    old_time = old.stat().st_mtime_ns
    os.utime(fresh, ns=(old_time, old_time))  # The capture time must also be old.
    foreign = _probe(scratch)
    foreign.write_bytes(b"other data")
    os.utime(foreign, ns=(old_time, old_time))
    _put(scratch, f"probe-{uuid4().hex}.json.tmp", old.read_bytes())
    _put(scratch, old.name + ".bak", old.read_bytes())
    for name in ("vault", "backups", "uploads", "logs", "postgres"):
        (scratch / name).mkdir()
        _probe(scratch / name)
    before = set(scratch.rglob("*"))
    plan = worker.preview()
    assert plan.count == 2 and plan.oldest_days == 4
    assert re.fullmatch("[0-9a-f]{64}", plan.revision)
    assert worker.preview() == plan
    result = worker.apply(plan.revision)
    assert result.removed == 2 and result.skipped == 0
    assert 0 <= result.freed_bytes <= plan.bytes
    assert set(scratch.rglob("*")) == before - {old, claimed}
    empty = worker.preview()
    assert empty.count == empty.bytes == empty.oldest_days == 0
    with pytest.raises(CleanupError, match="empty"):
        worker.apply(empty.revision)
    with pytest.raises(CleanupError, match="changed"):
        worker.apply(plan.revision)


def test_same_content_replacement_invalidates_whole_preview(scratch: Path) -> None:
    worker = Cleanup(scratch)
    first, second = _probe(scratch), _probe(scratch)
    plan = worker.preview()
    other = _put(scratch, "replacement", second.read_bytes())
    modified = second.stat().st_mtime_ns
    os.utime(other, ns=(modified, modified))
    other.replace(second)
    with pytest.raises(CleanupError) as error:
        worker.apply(plan.revision)
    assert error.value.code == "changed"
    assert first.is_file() and second.is_file()
    assert worker.preview().revision != plan.revision


def test_swap_at_claim_is_reversed_without_deleting_the_substitute(
    scratch: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    worker = Cleanup(scratch)
    original = _probe(scratch)
    replacement = _put(scratch, "important", b"do not delete")
    plan = worker.preview()
    move = cleanup._move

    def swap(directory: int, source: str, target: str) -> None:
        if source == original.name:
            original.rename(scratch / "saved")
            replacement.rename(original)
        move(directory, source, target)

    monkeypatch.setattr(cleanup, "_move", swap)
    assert worker.apply(plan.revision) == CleanupResult(0, 0, 1)
    assert original.read_bytes() == b"do not delete"
    assert (scratch / "saved").is_file()
    assert len(list(scratch.iterdir())) == 2


@pytest.mark.parametrize("delta", [-4096, 0, 1024, 1024**3])
def test_partial_cleanup_reports_measured_gain_capped_by_removed_blocks(
    scratch: Path, monkeypatch: pytest.MonkeyPatch, delta: int
) -> None:
    worker = Cleanup(scratch)
    kept = _probe(scratch)
    _probe(scratch)
    plan = worker.preview()
    remove = cleanup._remove
    samples = iter((4096, 4096 + delta))

    def partial(root: Path, directory: int, probe: cleanup._Probe, now: int) -> bool:
        if probe.name == kept.name:
            raise PermissionError
        return remove(root, directory, probe, now)

    monkeypatch.setattr(cleanup, "_available", lambda directory: next(samples))
    monkeypatch.setattr(cleanup, "_remove", partial)
    outcome = worker.apply(plan.revision)
    removed_blocks = plan.bytes - worker.preview().bytes
    assert outcome == CleanupResult(1, max(0, min(delta, removed_blocks)), 1)
    assert kept.is_file()


def test_invalid_record_does_not_create_files(root: Path) -> None:
    with pytest.raises(CleanupError, match="unsafe"):
        Cleanup(root).record(ready=True, active_jobs=-1)
    assert not list(root.iterdir())


@pytest.mark.skipif(sys.platform == "linux", reason="requires an unsupported platform")
def test_non_linux_never_falls_back_to_unchecked_paths(root: Path) -> None:
    old = _probe(root)
    worker = Cleanup(root)
    with pytest.raises(CleanupError, match="unavailable"):
        worker.preview()
    with pytest.raises(CleanupError, match="unavailable"):
        worker.apply("0" * 64)
    with pytest.raises(CleanupError, match="unavailable"):
        worker.record(ready=False, active_jobs=2)
    assert list(root.iterdir()) == [old]


@linux_only
def test_atomic_record_lock_and_full_day_retention(
    root: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    worker = Cleanup(root)
    with cleanup._locked(root), pytest.raises(CleanupError, match="unavailable"):
        worker.record(ready=False, active_jobs=1)
    with monkeypatch.context() as patch:
        patch.setattr(os, "write", lambda fd, data: 1)
        with pytest.raises(CleanupError, match="unavailable"):
            worker.record(ready=False, active_jobs=1)
    assert not list(root.iterdir())
    worker.record(ready=False, active_jobs=1)
    (record,) = root.iterdir()
    info = record.stat()
    assert stat.S_IMODE(info.st_mode) == 0o600
    payload = json.loads(record.read_text())
    assert payload == {
        "probe_v1": record.name[6:-9],
        "utc_ns": payload["utc_ns"],
        "ready": False,
        "active_jobs": 1,
    }
    future = max(info.st_mtime_ns, payload["utc_ns"]) + _DAY
    monkeypatch.setattr(cleanup, "time_ns", lambda: future - 1)
    assert worker.preview().count == 0
    monkeypatch.setattr(cleanup, "time_ns", lambda: future)
    plan = worker.preview()
    assert plan.count == plan.oldest_days == 1
    assert plan.bytes == cast(Any, info).st_blocks * 512
    assert worker.apply(plan.revision).removed == 1
    assert not record.exists()


@linux_only
def test_never_traverse_links_or_special_files(root: Path, tmp_path: Path) -> None:
    source = _probe(tmp_path)
    (root / source.name).symlink_to(source)
    hard = _probe(root)
    (tmp_path / "other").hardlink_to(hard)
    shared = _probe(root)
    shared.chmod(0o640)
    fifo = root / f"probe-{uuid4().hex}.json.tmp"
    cast(Any, os).mkfifo(fifo, 0o600)
    when = hard.stat().st_mtime_ns
    os.utime(fifo, ns=(when, when))
    assert Cleanup(root).preview().count == 0
    assert source.is_file() and hard.is_file() and fifo.is_fifo()


@linux_only
def test_private_root_required_and_identity_bound_to_preview(root: Path, tmp_path: Path) -> None:
    worker = Cleanup(root)
    old = _probe(root)
    parent = tmp_path / "alias"
    parent.symlink_to(tmp_path, target_is_directory=True)
    for bad in (parent / root.name, tmp_path / ".." / root.name, tmp_path, Path(root.name)):
        with pytest.raises(CleanupError, match="unsafe"):
            Cleanup(bad).preview()
    root.chmod(0o750)
    with pytest.raises(CleanupError, match="unsafe"):
        worker.preview()
    root.chmod(0o700)
    plan = worker.preview()
    former = root.rename(tmp_path / "previous")
    root.symlink_to(former, target_is_directory=True)
    with pytest.raises(CleanupError, match="unsafe"):
        worker.apply(plan.revision)
    root.unlink()
    root.mkdir(mode=0o700)
    (former / old.name).rename(old)
    with pytest.raises(CleanupError, match="changed"):
        worker.apply(plan.revision)
    assert old.is_file()

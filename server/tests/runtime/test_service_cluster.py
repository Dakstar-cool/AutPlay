"""Exercise the data-volume barrier without a database or any container."""

import os
import stat
import sys
from pathlib import Path, PurePosixPath
from types import SimpleNamespace
from typing import cast
from unittest.mock import Mock, call

import pytest
from autplay.runtime import service_cluster
from autplay.runtime.service_cluster import verify_cluster

_ID = "10203040506070809010"
_HEADER = int(_ID).to_bytes(8, sys.byteorder) + (1800).to_bytes(4, sys.byteorder)
_MOUNT = cast(Path, PurePosixPath("/srv/volume"))


@pytest.fixture
def kernel(monkeypatch: pytest.MonkeyPatch) -> Mock:
    # A descriptor-relative filesystem for exercising the Linux path from Windows too.
    fs = Mock(
        O_RDONLY=0,
        O_NOFOLLOW=1,
        O_CLOEXEC=2,
        O_PATH=4,
        O_DIRECTORY=8,
        O_NONBLOCK=16,
        O_NOATIME=32,
        O_NOCTTY=64,
        path=os.path,
    )
    names = {
        (None, "/"): 10,
        (10, "srv"): 11,
        (11, "volume"): 12,
        (12, "18"): 13,
        (13, "docker"): 14,
        (14, "global"): 15,
        (14, "PG_VERSION"): 16,
        (15, "pg_control"): 17,
    }
    fs.contents = {16: b"18\n", 17: _HEADER.ljust(8192, b"\0")}
    fs.nodes = {
        fd: SimpleNamespace(
            st_ino=fd,
            st_dev=1 if fd < 12 else 2,
            st_ctime_ns=50,
            st_nlink=1,
            st_mode=stat.S_IFREG if fd in fs.contents else stat.S_IFDIR,
            st_size=len(fs.contents.get(fd, b"")),
        )
        for fd in names.values()
    }

    def open_at(name: str, flags: int, *, dir_fd: int | None) -> int:
        fd = names[dir_fd, name]
        assert flags == (1 | 2 | 4 | 8 if fd < 16 else 1 | 2 | 16 | 32 | 64)
        return fd

    def inspect(name: str, *, dir_fd: int, follow_symlinks: bool) -> SimpleNamespace:
        assert not follow_symlinks
        return cast(SimpleNamespace, fs.nodes[names[dir_fd, name]])

    fs.open.side_effect = open_at
    fs.stat.side_effect = inspect
    fs.fstat.side_effect = fs.nodes.__getitem__
    fs.read.side_effect = lambda fd, size: fs.contents[fd][:size]
    monkeypatch.setattr(
        service_cluster, "sys", SimpleNamespace(platform="linux", byteorder=sys.byteorder)
    )
    monkeypatch.setattr(service_cluster, "os", fs)
    monkeypatch.setattr(service_cluster, "_linux", fs)
    return fs


def test_native_identity_reads_only_version_and_control_header(kernel: Mock) -> None:
    assert verify_cluster(_MOUNT, _ID)
    assert kernel.read.call_args_list == [call(16, 3), call(17, 12)]
    assert kernel.close.call_args_list == [call(fd) for fd in range(17, 9, -1)]
    assert not verify_cluster(_MOUNT, str(int(_ID) + 1))


@pytest.mark.parametrize("value", ["", "0", "01", "-1", "+1", " 1", "1\n", "\u0661", str(1 << 64)])
def test_invalid_identity_is_rejected_before_io(kernel: Mock, value: str) -> None:
    assert not verify_cluster(_MOUNT, value)
    kernel.open.assert_not_called()


def test_mount_must_be_absolute_and_physical(kernel: Mock) -> None:
    for candidate in ("/", "srv/volume", "/srv/../volume", "//srv/volume"):
        assert not verify_cluster(cast(Path, PurePosixPath(candidate)), _ID)
    kernel.open.assert_not_called()
    kernel.open.side_effect = PermissionError()
    assert not verify_cluster(_MOUNT, _ID)


@pytest.mark.parametrize("kind", [stat.S_IFLNK, stat.S_IFIFO, stat.S_IFCHR, stat.S_IFBLK])
def test_special_marker_is_never_opened(kernel: Mock, kind: int) -> None:
    kernel.nodes[16].st_mode = kind
    assert not verify_cluster(_MOUNT, _ID)
    assert kernel.open.call_count == kernel.close.call_count == 6
    kernel.read.assert_not_called()


@pytest.mark.parametrize(
    "problem", ["major", "other_format", "short", "size", "endian", "device", "unreadable"]
)
def test_wrong_or_inaccessible_volume_never_passes(kernel: Mock, problem: str) -> None:
    if problem == "major":
        kernel.contents[16] = b"17\n"
    elif problem == "other_format":
        kernel.contents[17] = _HEADER[:8] + (1700).to_bytes(4, sys.byteorder)
    elif problem == "short":
        kernel.contents[17] = _HEADER[:-1]
    elif problem == "size":
        kernel.nodes[17].st_size = 12
    elif problem == "endian":
        kernel.contents[17] = _HEADER[:8][::-1] + _HEADER[8:]
    elif problem == "device":
        kernel.nodes[15].st_dev = 4
    else:
        kernel.read.side_effect = PermissionError()
    assert not verify_cluster(_MOUNT, _ID)
    assert kernel.close.call_count == kernel.open.call_count


@pytest.mark.parametrize("changed", [11, 12, 14, 16, 17])
def test_entry_replaced_while_both_markers_are_open_is_rejected(kernel: Mock, changed: int) -> None:
    def replace(fd: int, size: int) -> bytes:
        if fd == 17:
            kernel.nodes[changed] = SimpleNamespace(st_dev=2, st_ino=99)
        return bytes(kernel.contents[fd][:size])

    kernel.read.side_effect = replace
    assert not verify_cluster(_MOUNT, _ID)
    assert kernel.close.call_count == 8


def test_real_linux_paths_refuse_symlinks_hardlinks_fifo_and_missing_data(tmp_path: Path) -> None:
    if sys.platform != "linux":
        pytest.skip("Linux openat and O_NOATIME")
    root = tmp_path / "physical"
    mount = root / "volume"
    mount.mkdir(parents=True)
    assert not verify_cluster(mount, _ID)
    assert list(mount.iterdir()) == []
    data = mount / "18" / "docker"
    shared = data / "global"
    shared.mkdir(parents=True)
    version = data / "PG_VERSION"
    control = shared / "pg_control"
    version.write_bytes(b"18\n")
    assert not verify_cluster(mount, _ID)
    assert not control.exists()
    control.write_bytes(_HEADER.ljust(8192, b"\0"))
    assert verify_cluster(mount, _ID)
    for component in (root, mount, data.parent, data, shared, version, control):
        target = component.rename(component.with_name("original"))
        component.symlink_to(target, target_is_directory=target.is_dir())
        assert not verify_cluster(mount, _ID)
        component.unlink()
        target.rename(component)
    assert verify_cluster(mount, _ID)
    alias = tmp_path / "alias"
    alias.hardlink_to(control)
    assert not verify_cluster(mount, _ID)
    control.unlink()
    os.mkfifo(control)
    assert not verify_cluster(mount, _ID)

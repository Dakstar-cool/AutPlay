"""Use synthetic ownership on Windows and temporary real directory handles on Linux."""

import json
import stat
import sys
from dataclasses import dataclass, replace
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, call

import pytest
from autplay.runtime import service_permits as permits
from autplay.runtime.service_permits import permitted_services

_API = "a" * 64
_IDS = {
    "api": _API,
    "admin": "b" * 64,
    "stream": "c" * 64,
    "worker": "d" * 64,
    "postgres": "e" * 64,
}
_DOC = json.dumps({"api": _API, "stream": _IDS["stream"]}).encode()
_ETC = "/etc"
_DIR = "autplay-control"
_FILE = "recovery.json"
_OFF = "recovery.disabled"


@dataclass(frozen=True)
class _Info:
    st_ino: int
    st_mode: int
    st_size: int = 0
    st_dev: int = 1
    st_nlink: int = 1
    st_uid: int = 0
    st_gid: int = 47
    st_mtime_ns: int = 1
    st_ctime_ns: int = 2


@pytest.fixture
def tree(monkeypatch: pytest.MonkeyPatch) -> Mock:
    entries = {
        _ETC: _Info(1, stat.S_IFDIR | 0o755, st_gid=0),
        _DIR: _Info(2, stat.S_IFDIR | 0o750),
        _FILE: _Info(3, stat.S_IFREG | 0o640, len(_DOC)),
    }

    def lookup(name: str, *, dir_fd: int | None = None, follow_symlinks: bool = True) -> _Info:
        assert not follow_symlinks
        assert dir_fd == {_ETC: None, _DIR: 10, _FILE: 11, _OFF: 11}[name]
        if name not in entries:
            raise FileNotFoundError
        return entries[name]

    files = Mock(O_RDONLY=1, O_DIRECTORY=2, O_NOFOLLOW=4, O_NONBLOCK=8)
    files.entries = entries
    files.open.side_effect = lambda name, *args, **kwargs: {_ETC: 10, _DIR: 11, _FILE: 12}[name]
    files.stat.side_effect = lookup
    files.fstat.side_effect = lambda fd: entries[{10: _ETC, 11: _DIR, 12: _FILE}[fd]]
    files.read.return_value = _DOC
    monkeypatch.setattr(permits, "sys", SimpleNamespace(platform="linux"))
    monkeypatch.setattr(permits, "_control_gid", lambda: 47)
    monkeypatch.setattr(permits, "os", files)
    return files


def test_unsupported_platform_or_unknown_group_never_opens_files(
    tree: Mock, monkeypatch: pytest.MonkeyPatch
) -> None:
    with monkeypatch.context() as patch:
        patch.setattr(permits, "sys", SimpleNamespace(platform="win32"))
        assert not permitted_services(_IDS)
    monkeypatch.setattr(permits, "_control_gid", Mock(side_effect=KeyError))
    assert not permitted_services(_IDS)
    tree.open.assert_not_called()


def test_exact_subset_no_cache_and_read_only_handles(tree: Mock) -> None:
    approved = permitted_services(_IDS)
    assert isinstance(approved, frozenset) and approved == {"api", "stream"}
    assert tree.open.call_args_list == [
        call("/etc", 7, dir_fd=None),
        call("autplay-control", 7, dir_fd=10),
        call("recovery.json", 13, dir_fd=11),
    ]
    assert tree.close.call_args_list == [call(12), call(11), call(10)]
    tree.read.assert_called_once_with(12, 4097)
    tree.entries[_OFF] = _Info(4, stat.S_IFLNK | 0o777)
    assert not permitted_services(_IDS)
    del tree.entries[_OFF]
    tree.read.return_value = json.dumps({k: v for k, v in _IDS.items() if k != "postgres"}).encode()
    tree.entries[_FILE] = replace(tree.entries[_FILE], st_size=len(tree.read.return_value))
    assert permitted_services(_IDS) == {"api", "admin", "stream", "worker"}
    assert not permitted_services(_IDS | {"api": "f" * 64})
    assert not permitted_services(_IDS | {"postgres": _API})
    assert not permitted_services({"api": _API})


@pytest.mark.parametrize(
    "data",
    [
        b"{}",
        b"[]",
        b"null",
        b"{",
        b'{"api":123}',
        b'{"api":true}',
        b'{"api":{}}',
        b"\xff",
        b"\xef\xbb\xbf" + _DOC,
        _DOC + b"{}",
        f'{{"api":"{_API}","api":"{_API}"}}'.encode(),
        f'{{"api":"{_API}","admin":"{_API}"}}'.encode(),
        json.dumps({"api": _API, "postgres": _IDS["postgres"]}).encode(),
        json.dumps({"api": _API, "unknown": "f" * 64}).encode(),
        json.dumps({"api": _API.upper()}).encode(),
        json.dumps({"api": _API[:-1]}).encode(),
        json.dumps({"api": _API + "0"}).encode(),
        json.dumps({"api": _API, "stream": "f" * 64}).encode(),
        b"[" * 1400 + b"]" * 1400,
    ],
)
def test_invalid_manifest_never_partially_approves(tree: Mock, data: bytes) -> None:
    tree.read.return_value = data
    tree.entries[_FILE] = replace(tree.entries[_FILE], st_size=len(data))
    assert permitted_services(_IDS) == frozenset()


@pytest.mark.parametrize(
    ("name", "changes"),
    [
        (_ETC, {"st_uid": 10}),
        (_ETC, {"st_mode": stat.S_IFDIR | 0o775}),
        (_DIR, {"st_uid": 10}),
        (_DIR, {"st_gid": 0}),
        (_DIR, {"st_mode": stat.S_IFDIR | 0o755}),
        (_DIR, {"st_mode": stat.S_IFDIR | 0o770}),
        (_FILE, {"st_uid": 10}),
        (_FILE, {"st_gid": 0}),
        (_FILE, {"st_nlink": 2}),
        (_FILE, {"st_mode": stat.S_IFREG | 0o644}),
        (_FILE, {"st_mode": stat.S_IFREG | 0o660}),
        (_FILE, {"st_mode": stat.S_IFLNK | 0o640}),
        (_FILE, {"st_mode": stat.S_IFIFO | 0o640}),
        (_FILE, {"st_size": 4097}),
        (_FILE, {"st_size": 0}),
    ],
)
def test_untrusted_or_unbounded_entries_are_never_read(
    tree: Mock, name: str, changes: dict[str, int]
) -> None:
    tree.entries[name] = replace(tree.entries[name], **changes)
    assert not permitted_services(_IDS)
    tree.read.assert_not_called()


@pytest.mark.parametrize("name", [_ETC, _DIR, _FILE, _OFF])
def test_substitution_or_disable_during_read_revokes_entire_selection(
    tree: Mock, name: str
) -> None:
    def changed(fd: int, size: int) -> bytes:
        if name == _OFF:
            tree.entries[name] = _Info(4, stat.S_IFDIR | 0o750)
        else:
            tree.entries[name] = replace(tree.entries[name], st_ino=42)
        return _DOC

    tree.read.side_effect = changed
    assert not permitted_services(_IDS)
    assert tree.close.call_count == 3


def test_unknown_switch_state_missing_file_or_incomplete_read(tree: Mock) -> None:
    lookup = tree.stat.side_effect
    tree.stat.side_effect = PermissionError
    assert not permitted_services(_IDS)
    tree.read.assert_not_called()
    tree.stat.side_effect = lookup
    tree.read.return_value = _DOC[:-1]
    assert not permitted_services(_IDS)
    tree.read.side_effect = OSError
    assert not permitted_services(_IDS)
    del tree.entries[_FILE]
    assert not permitted_services(_IDS)


@pytest.mark.skipif(sys.platform != "linux", reason="real Linux no-follow directory handles")
def test_real_files_never_follow_links_or_ignore_a_dangling_switch(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    # Do not require root, a provisioned system account or access to the real /etc.
    directory = tmp_path / _DIR
    directory.mkdir()
    directory.chmod(0o750)
    config = directory / _FILE
    config.write_bytes(_DOC)
    config.chmod(0o640)
    monkeypatch.setattr(permits, "_ETC", str(tmp_path))
    monkeypatch.setattr(permits, "_ROOT_UID", directory.stat().st_uid)
    monkeypatch.setattr(permits, "_control_gid", lambda: directory.stat().st_gid)
    assert permitted_services(_IDS) == {"api", "stream"}
    switch = directory / _OFF
    switch.symlink_to(tmp_path / "missing")
    assert not permitted_services(_IDS)
    switch.unlink()
    alias = tmp_path / "second"
    alias.hardlink_to(config)
    assert not permitted_services(_IDS)
    alias.unlink()
    config.rename(alias)
    config.symlink_to(alias)
    assert not permitted_services(_IDS)
    config.unlink()
    alias.rename(config)
    assert permitted_services(_IDS) == {"api", "stream"}
    detached = directory.rename(tmp_path / "moved")
    directory.symlink_to(detached, target_is_directory=True)
    assert not permitted_services(_IDS)

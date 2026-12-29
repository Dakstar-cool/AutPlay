"""Actual isolated-child/filesystem proof for the private GO and bounded READ protocol."""

from __future__ import annotations

import hashlib
import io
import json
import os
import struct
import subprocess
from collections.abc import Iterator
from concurrent.futures import Future, ThreadPoolExecutor
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from time import perf_counter, sleep
from typing import BinaryIO, cast

import pytest
from autplay.adapters.child_process import vault_child_launch
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.adapters.filesystem.vault_child import (
    ChildProtocolError,
    decode_document,
    encode_document,
    execute_command,
    read_frame,
    write_frame,
)
from autplay.domain.vault import (
    InvalidStorageKeyError,
    OpaqueStorageKey,
    Sha256Digest,
    StorageSafetyError,
    VaultCapacityError,
)


@dataclass
class Child:
    process: subprocess.Popen[bytes]
    source: BinaryIO
    destination: BinaryIO
    reader: ThreadPoolExecutor

    def read(self) -> tuple[bytes, bytes]:
        return self.pending().result(timeout=5)

    def pending(self) -> Future[tuple[bytes, bytes]]:
        return self.reader.submit(read_frame, self.destination)

    def send(self, tag: bytes, payload: bytes) -> None:
        write_frame(self.source, tag, payload)


@contextmanager
def child(*, defer_rules: bool | None = None) -> Iterator[Child]:
    arguments, environment = vault_child_launch()
    if defer_rules is not None:
        # Use the same isolated interpreter invocation on both sides of the comparison.
        probe = (
            "from autplay.adapters.filesystem.vault_child import main; "
            f"raise SystemExit(main(defer_rules={defer_rules!r}))"
        )
        arguments = [arguments[0], "-I", "-c", probe]
    process = subprocess.Popen(
        arguments,
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        shell=False,
        env=environment,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        start_new_session=os.name != "nt",
    )
    assert process.stdin is not None and process.stdout is not None and process.stderr is not None
    with ThreadPoolExecutor(max_workers=1) as reader:
        instance = Child(
            process, cast(BinaryIO, process.stdin), cast(BinaryIO, process.stdout), reader
        )
        try:
            tag, payload = instance.read()
            assert tag == b"H"
            greeting = decode_document(payload)
            assert greeting["pid"] == process.pid
            assert isinstance(greeting["nonce"], str) and len(greeting["nonce"]) == 32
            assert set(greeting["nonce"]) <= set("0123456789abcdef")
            yield instance
        finally:
            if process.poll() is None:
                process.kill()
            process.wait(timeout=5)
            process.stdin.close()
            process.stdout.close()
            assert process.stderr.read() == b""
            process.stderr.close()


def command(root: Path, key: str, *, kind: str = "UPLOAD") -> dict[str, object]:
    return {
        "version": 1,
        "kind": kind,
        "root": str(root),
        "key": key,
        "max_object_bytes": 1024 * 1024,
        "max_chunk_bytes": 1024 * 1024,
        "max_chunks": 4096,
        "io_block_bytes": 4,
    }


def upload_command(root: Path, key: str, payload: bytes, *, offset: int = 0) -> dict[str, object]:
    return {
        **command(root, key),
        "committed_size": offset,
        "expected_size": offset + len(payload),
        "minimum_free_bytes": 0,
        "offset": offset,
        "payload_sha256": hashlib.sha256(payload).hexdigest(),
    }


def test_bridge_batch_reconciles_one_uncommitted_tail(tmp_path: Path) -> None:
    root = tmp_path / "objects-root"
    payload = b"abcdefghij"
    doc = upload_command(root, "batch", payload, offset=4)
    doc.update(kind="BRIDGE_UPLOAD", max_chunk_bytes=4, batch_bytes=len(payload))
    storage = FilesystemVaultStorage(root)
    storage.prepare_upload_staging(OpaqueStorageKey("batch"), 0)
    path = root / "staging" / "batch"
    path.write_bytes(b"keep-uncommitted")
    for _ in range(2):
        source, destination = io.BytesIO(), io.BytesIO()
        for start in range(0, len(payload), 4):
            write_frame(source, b"D", payload[start : start + 4])
        source.seek(0)
        execute_command(doc, source, destination)
        assert path.read_bytes() == b"keep" + payload
        destination.seek(0)
        tag, result = read_frame(destination)
        assert tag == b"R" and decode_document(result) == {"next_offset": 14}


@pytest.mark.parametrize("size", [0, 4, 33, 99])
def test_bridge_batch_rejects_out_of_range_before_io(tmp_path: Path, size: int) -> None:
    root = tmp_path / "unused"
    doc = upload_command(root, "batch", b"a" * 100)
    doc.update(kind="BRIDGE_UPLOAD", max_chunk_bytes=4, batch_bytes=size)
    with pytest.raises(ChildProtocolError):
        execute_command(doc, io.BytesIO(), io.BytesIO())
    assert not root.exists()


@pytest.mark.parametrize("last", [b"", b"x", b"xyz"])
def test_bridge_batch_does_not_store_partial_frames(tmp_path: Path, last: bytes) -> None:
    root = tmp_path / "unused"
    doc = upload_command(root, "batch", b"abcdef")
    doc.update(kind="BRIDGE_UPLOAD", max_chunk_bytes=4, batch_bytes=6)
    source = io.BytesIO()
    write_frame(source, b"D", b"abcd")
    write_frame(source, b"D", last)
    source.seek(0)
    with pytest.raises(ChildProtocolError):
        execute_command(doc, source, io.BytesIO())
    assert not root.exists()


@pytest.mark.parametrize("defer_rules", [None, True])
def test_no_storage_initialization_before_complete_go_and_payload(
    tmp_path: Path, defer_rules: bool | None
) -> None:
    root = tmp_path / "not-initialized"
    with child(defer_rules=defer_rules) as worker:
        assert not root.exists()
        worker.send(b"G", encode_document(upload_command(root, "staging-test", b"x")))
        pending = worker.pending()
        with pytest.raises(TimeoutError):
            pending.result(timeout=0.05)
        assert not root.exists()
        worker.process.kill()
        worker.process.wait(timeout=5)
        with pytest.raises(ChildProtocolError):
            pending.result(timeout=5)
    assert not root.exists()


@pytest.mark.parametrize("existing", [False, True])
@pytest.mark.parametrize("defer_rules", [None, True])
def test_first_chunk_creates_or_reconciles_zero_receipt_staging(
    tmp_path: Path, existing: bool, defer_rules: bool | None
) -> None:
    root = tmp_path / "vault"
    path = root / "staging" / "first-chunk"
    if existing:
        storage = FilesystemVaultStorage(root)
        storage.create_staging(OpaqueStorageKey("first-chunk"))
        path.write_bytes(b"uncommitted suffix from a dead child")
    with child(defer_rules=defer_rules) as worker:
        worker.send(b"G", encode_document(upload_command(root, "first-chunk", b"new")))
        worker.send(b"D", b"new")
        tag, payload = worker.read()
        assert tag == b"R" and decode_document(payload) == {"next_offset": 3}
        assert worker.process.wait(timeout=5) == 0
    assert path.read_bytes() == b"new"


def test_missing_confirmed_prefix_is_never_recreated(tmp_path: Path) -> None:
    root = tmp_path / "vault"
    with child() as worker:
        worker.send(b"G", encode_document(upload_command(root, "lost-prefix", b"new", offset=4)))
        worker.send(b"D", b"new")
        tag, payload = worker.read()
        assert tag == b"E" and decode_document(payload) == {"code": "staged_file_not_found"}
        assert worker.process.wait(timeout=5) == 2
    assert not (root / "staging" / "lost-prefix").exists()


@pytest.mark.parametrize(
    ("field", "value"),
    [
        ("expected_size", 0),
        ("expected_size", True),
        ("expected_size", 1024 * 1024 + 1),
        ("minimum_free_bytes", -1),
        ("minimum_free_bytes", True),
        ("minimum_free_bytes", 1024**4 + 1),
    ],
)
def test_invalid_upload_bounds_never_initialize_storage(
    tmp_path: Path, field: str, value: object
) -> None:
    root = tmp_path / "vault"
    document = upload_command(root, "first-chunk", b"new")
    document[field] = value
    with pytest.raises(ChildProtocolError):
        execute_command(document, io.BytesIO(), io.BytesIO())
    assert not root.exists()


@pytest.mark.parametrize("free", [12, 13])
@pytest.mark.parametrize("committed", [0, 4])
def test_reserve_check_uses_remaining_bytes_before_any_staging_mutation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, free: int, committed: int
) -> None:
    storage = FilesystemVaultStorage(tmp_path)
    key = OpaqueStorageKey("reserve")
    path = tmp_path / "staging" / key.value
    if committed:
        storage.create_staging(key)
        path.write_bytes(b"kept-uncommitted")
    document = upload_command(tmp_path, key.value, b"new", offset=committed)
    document["minimum_free_bytes"] = 10
    source, destination = io.BytesIO(), io.BytesIO()
    write_frame(source, b"D", b"new")
    source.seek(0)
    monkeypatch.setattr(FilesystemVaultStorage, "available_bytes", lambda _: free)
    if free == 12:
        with pytest.raises(VaultCapacityError):
            execute_command(document, source, destination)
        assert path.read_bytes() == b"kept-uncommitted" if committed else not path.exists()
    else:
        execute_command(document, source, destination)
        assert path.read_bytes() == (b"keptnew" if committed else b"new")


def test_reserve_covers_all_remaining_upload_bytes_not_only_current_chunk(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    document = upload_command(tmp_path, "reserve", b"new")
    document.update({"expected_size": 100, "minimum_free_bytes": 10})
    source = io.BytesIO()
    write_frame(source, b"D", b"new")
    source.seek(0)
    monkeypatch.setattr(FilesystemVaultStorage, "available_bytes", lambda _: 13)
    with pytest.raises(VaultCapacityError):
        execute_command(document, source, io.BytesIO())
    assert not (tmp_path / "staging" / "reserve").exists()


@pytest.mark.parametrize("existing", [False, True])
def test_first_child_initialization_syncs_directory_entries_including_prior_crash(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, existing: bool
) -> None:
    root = tmp_path / "new-parent" / "vault"
    if existing:
        (root / "staging").mkdir(parents=True)
    synced: list[Path] = []
    monkeypatch.setattr(FilesystemVaultStorage, "_fsync_parent", staticmethod(synced.append))
    FilesystemVaultStorage(root)
    # The first call publishes all three subdirectories in root; subsequent
    # calls durably publish root and every parent, including after a prior crash.
    expected = [root / "staging", root, *root.parents[:-1]]
    assert synced == expected


def test_retry_zero_offset_resyncs_directory_entry(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    storage = FilesystemVaultStorage(tmp_path)
    key = OpaqueStorageKey("created-before-crash")
    path = tmp_path / "staging" / key.value
    path.write_bytes(b"uncommitted")
    synced: list[Path] = []
    monkeypatch.setattr(storage, "_fsync_parent", synced.append)
    storage.prepare_upload_staging(key, 0)
    assert path.read_bytes() == b"" and synced == [path]


def test_first_create_rejects_a_replaced_staging_directory(tmp_path: Path) -> None:
    storage = FilesystemVaultStorage(tmp_path)
    staging, outside = tmp_path / "staging", tmp_path / "other-directory"
    outside.mkdir()
    staging.rmdir()
    try:
        staging.symlink_to(outside, target_is_directory=True)
    except OSError:
        pytest.skip("symlink creation is unavailable on this host")
    key = OpaqueStorageKey("new-upload")
    with pytest.raises(StorageSafetyError):
        storage.create_staging(key)
    with pytest.raises(StorageSafetyError):
        storage.prepare_upload_staging(key, 0)
    assert not (outside / key.value).exists()


def test_truncate_and_write_reconcile_only_the_uncommitted_suffix(tmp_path: Path) -> None:
    storage = FilesystemVaultStorage(tmp_path)
    key = OpaqueStorageKey("upload-test")
    storage.create_staging(key)
    original = b"kept--uncommitted"
    storage.write_chunk(
        key,
        offset=0,
        payload=original,
        payload_sha256=Sha256Digest(hashlib.sha256(original).digest()),
    )
    with child() as worker:
        worker.send(b"G", encode_document(upload_command(tmp_path, key.value, b"new", offset=4)))
        worker.send(b"D", b"new")
        tag, payload = worker.read()
        assert tag == b"R" and decode_document(payload) == {"next_offset": 7}
        assert worker.process.wait(timeout=5) == 0
    assert storage.staging_path_for_media(key).read_bytes() == b"keptnew"


def test_bad_hash_never_truncates_existing_staging(tmp_path: Path) -> None:
    storage = FilesystemVaultStorage(tmp_path)
    key = OpaqueStorageKey("upload-test")
    storage.create_staging(key)
    storage.write_chunk(
        key,
        offset=0,
        payload=b"keep",
        payload_sha256=Sha256Digest(hashlib.sha256(b"keep").digest()),
    )
    with child() as worker:
        worker.send(b"G", encode_document(upload_command(tmp_path, key.value, b"expected")))
        worker.send(b"D", b"mismatch")
        tag, payload = worker.read()
        assert tag == b"E" and decode_document(payload) == {"code": "upload_chunk_hash_mismatch"}
        assert worker.process.wait(timeout=5) == 2
    assert storage.staging_path_for_media(key).read_bytes() == b"keep"


def test_stream_never_provisions_a_missing_vault(tmp_path: Path) -> None:
    root = tmp_path / "missing"
    document = {
        **command(root, "a" * 64, kind="STREAM"),
        "start": 0,
        "end": 0,
        "expected_size": 1,
        "verified_at": datetime.now(UTC).isoformat(),
    }
    with pytest.raises(StorageSafetyError):
        execute_command(document, io.BytesIO(), io.BytesIO())
    assert not root.exists()


def _stream_command(
    tmp_path: Path, payload: bytes = b"0123456789abcdef"
) -> tuple[dict[str, object], bytes]:
    storage = FilesystemVaultStorage(tmp_path)
    key = OpaqueStorageKey("range-test")
    storage.create_staging(key)
    storage.write_chunk(
        key,
        offset=0,
        payload=payload,
        payload_sha256=Sha256Digest(hashlib.sha256(payload).digest()),
    )
    committed = storage.commit_staging(key, storage.verify_staging(key))
    document: dict[str, object] = {
        **command(tmp_path, committed.storage_key.value, kind="STREAM"),
        "start": 2,
        "end": 10,
        "expected_size": len(payload),
        "verified_at": (datetime.now(UTC) + timedelta(seconds=1)).isoformat(),
    }
    return document, payload


def test_range_is_pulled_one_block_at_a_time_and_preserves_requested_bytes(tmp_path: Path) -> None:
    document, payload = _stream_command(tmp_path)
    with child() as worker:
        worker.send(b"G", encode_document(document))
        assert worker.read() == (b"O", b"")
        pending = worker.pending()
        with pytest.raises(TimeoutError):
            pending.result(timeout=0.05)
        worker.send(b"N", b"")
        assert pending.result(timeout=5) == (b"D", payload[2:6])
        worker.send(b"N", b"")
        assert worker.read() == (b"D", payload[6:10])
        worker.send(b"N", b"")
        assert worker.read() == (b"D", payload[10:11])
        worker.send(b"N", b"")
        assert worker.read() == (b"R", b"")
        assert worker.process.wait(timeout=5) == 0


@pytest.mark.parametrize("defer_rules", [False, True])
def test_stream_sends_hello_before_loading_reader_and_skips_full_models(
    tmp_path: Path, defer_rules: bool
) -> None:
    # Observe the complete GO/read path in a fresh interpreter, not pytest's module cache.
    document, payload = _stream_command(tmp_path)
    commands = io.BytesIO()
    write_frame(commands, b"G", encode_document(document))
    for _ in range(4):
        write_frame(commands, b"N", b"")
    arguments, environment = vault_child_launch()
    probe = """
import sys
before = set(sys.modules)
from autplay.adapters.filesystem import vault_child

write = vault_child.write_frame
def watch(stream, tag, payload):
    if tag == b"H":
        early = (set(sys.modules) - before) & {"pathlib", "autplay.adapters.filesystem.vault_files"}
        if early:
            raise AssertionError(sorted(early))
        if ("autplay.domain.vault_rules" in sys.modules) == defer_rules:
            raise AssertionError("unexpected import order")
    write(stream, tag, payload)

vault_child.write_frame = watch
status = vault_child.main(defer_rules=defer_rules)
assert "autplay.domain.vault_rules" in sys.modules
heavy = {"typing", "uuid", "dataclasses", "inspect", "autplay.domain.vault", "autplay.ports.vault",
         "autplay.adapters.filesystem.vault"}
loaded = (set(sys.modules) - before) & heavy
if loaded:
    raise AssertionError(sorted(loaded))
raise SystemExit(status)
"""
    result = subprocess.run(
        [arguments[0], "-I", "-c", f"defer_rules = {defer_rules!r}\n" + probe],
        env=environment,
        input=commands.getvalue(),
        capture_output=True,
        timeout=10,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    assert result.returncode == 0, result.stderr
    replies = io.BytesIO(result.stdout)
    assert read_frame(replies)[0] == b"H"
    assert read_frame(replies) == (b"O", b"")
    assert [read_frame(replies) for _ in range(3)] == [
        (b"D", payload[2:6]),
        (b"D", payload[6:10]),
        (b"D", payload[10:11]),
    ]
    assert read_frame(replies) == (b"R", b"")
    assert not replies.read()


@pytest.mark.parametrize("registration_ms", [0, 25])
def test_vault_child_startup_pairs(tmp_path: Path, registration_ms: int) -> None:
    """Run with pytest -s for raw AB/BA timings. The GO delay is synthetic, not a DB."""
    document, payload = _stream_command(tmp_path, bytes(range(256)) * 512)
    block = 48 * 1024
    start = 17
    document.update(start=start, end=start + 2 * block - 1, io_block_bytes=block)
    encoded = encode_document(document)
    for pair, order in enumerate(((False, True), (True, False)), start=1):
        for defer in order:
            launch = perf_counter()
            with child(defer_rules=defer) as worker:
                hello = perf_counter()
                if registration_ms:
                    sleep(registration_ms / 1000)
                go = perf_counter()
                worker.send(b"G", encoded)
                assert worker.read() == (b"O", b"")
                opened = perf_counter()
                worker.send(b"N", b"")
                assert worker.read() == (b"D", payload[start : start + block])
                first = perf_counter()
                worker.send(b"N", b"")
                assert worker.read() == (b"D", payload[start + block : start + 2 * block])
                second = perf_counter()
                worker.send(b"N", b"")
                assert worker.read() == (b"R", b"")
                assert worker.process.wait(timeout=5) == 0
                exited = perf_counter()
            print(
                json.dumps(
                    {
                        "pair": pair,
                        "defer_rules": defer,
                        "synthetic_registration_ms": registration_ms,
                        "launch_to_hello_ms": round((hello - launch) * 1000, 3),
                        "hello_to_go_ms": round((go - hello) * 1000, 3),
                        "go_to_open_ms": round((opened - go) * 1000, 3),
                        "launch_to_48k_ms": round((first - launch) * 1000, 3),
                        "launch_to_96k_ms": round((second - launch) * 1000, 3),
                        "launch_to_exit_ms": round((exited - launch) * 1000, 3),
                    }
                )
            )


@pytest.mark.parametrize(
    ("field", "value", "error"),
    [
        ("key", "../file", InvalidStorageKeyError),
        ("max_chunk_bytes", 0, ValueError),
        ("max_object_bytes", 1024, ValueError),
        ("max_chunks", 0, ValueError),
        ("io_block_bytes", 0, ValueError),
        ("end", 1, ValueError),
    ],
)
def test_stream_rejects_bad_values_before_opening_the_vault(
    tmp_path: Path, field: str, value: object, error: type[Exception]
) -> None:
    root = tmp_path / "missing"
    document = {
        **command(root, "a" * 64, kind="STREAM"),
        "start": 2,
        "end": 10,
        "expected_size": 16,
        "verified_at": datetime.now(UTC).isoformat(),
        field: value,
    }
    with pytest.raises(error):
        execute_command(document, io.BytesIO(), io.BytesIO())
    assert not root.exists()


@pytest.mark.parametrize(
    "fault", ["oversized", "duplicate", "wrong_key", "unknown", "wrong_offset"]
)
def test_malformed_command_is_bounded_sanitized_and_does_not_initialize_storage(
    tmp_path: Path,
    fault: str,
) -> None:
    root = tmp_path / "private-root-must-not-appear"
    with child() as worker:
        document = upload_command(root, "test", b"x")
        if fault == "oversized":
            worker.source.write(struct.pack("!cI", b"G", 8193))
            worker.source.flush()
        elif fault == "duplicate":
            worker.send(b"G", b'{"kind":"UPLOAD","kind":"STREAM"}')
        else:
            if fault == "wrong_key":
                document["key"] = "../elsewhere"
            elif fault == "wrong_offset":
                document["offset"] = 1
            else:
                document["extra"] = "unsupported"
            worker.send(b"G", encode_document(document))
        tag, payload = worker.read()
        assert tag == b"E"
        assert str(root).encode() not in payload
        assert worker.process.wait(timeout=5) == 2
    assert not root.exists()


def test_frames_reject_oversize_before_consuming_payload() -> None:
    stream = io.BytesIO(struct.pack("!cI", b"D", 1024 * 1024 + 1) + b"unread")
    with pytest.raises(ChildProtocolError):
        read_frame(stream)
    assert stream.read() == b"unread"

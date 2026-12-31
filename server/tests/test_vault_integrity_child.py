"""The isolated reader accepts only the job identity and bounded CAS commands."""

from io import BytesIO
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.adapters.filesystem.vault_child import (
    ChildProtocolError,
    decode_document,
    encode_document,
    read_frame,
    write_frame,
)
from autplay.adapters.filesystem.vault_integrity_child import execute_command


def _command(root: Path) -> dict[str, object]:
    return dict(
        version=1,
        action="INTEGRITY",
        claim_id=str(uuid4()),
        root=str(root),
        replica=None,
        reserve=0,
        max_bytes=2**31,
        block=65536,
        chunk=65536,
    )


@pytest.mark.parametrize(
    "change",
    [
        {"sequence": 0},
        {"sequence": True},
        {"operation": "RESTORE"},
        {"operation": "OTHER"},
        {"size": 0},
        {"size": 2**31 + 1},
        {"sha256": "unknown"},
        {"path": "unexpected"},
    ],
)
def test_rejects_unexpected_or_out_of_order_requests(
    tmp_path: Path, change: dict[str, object]
) -> None:
    message: dict[str, object] = {
        "operation": "VERIFY",
        "sha256": "a" * 64,
        "size": 128,
        "sequence": 1,
    }
    source, destination = BytesIO(), BytesIO()
    write_frame(source, b"N", encode_document(message | change))
    source.seek(0)
    with pytest.raises(ChildProtocolError):
        execute_command(_command(tmp_path), source, destination)
    assert not list(tmp_path.iterdir())


def test_initialization_and_finish_only_echo_job_and_sequence(tmp_path: Path) -> None:
    command = _command(tmp_path)
    source, destination = BytesIO(), BytesIO()
    write_frame(source, b"N", encode_document({"operation": "FINISH", "sequence": 1}))
    source.seek(0)
    execute_command(command, source, destination)
    destination.seek(0)
    identity = {"claim_id": command["claim_id"], "action": "INTEGRITY"}
    for record in (identity, {**identity, "sequence": 1, "outcome": "FINISHED"}):
        tag, payload = read_frame(destination)
        assert tag == b"R" and decode_document(payload) == record
    assert destination.read() == b"" and not list(tmp_path.iterdir())

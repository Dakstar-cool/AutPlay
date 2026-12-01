"""A retained child must identify itself without loading the optional trainer."""

import os
import sys
from io import BytesIO, TextIOWrapper
from types import ModuleType
from uuid import UUID

import pytest

from autplay.adapters.filesystem import training_bootstrap
from autplay.adapters.filesystem.vault_child import decode_document, read_frame, write_frame


@pytest.mark.parametrize(
    ("frame", "expected_imports"),
    [(None, []), (b"X", []), (b"G", ["autplay_sona_training.execution_protocol"])],
    ids=["eof", "unexpected-command", "trainer-unavailable-after-go"],
)
def test_training_child_reports_identity_and_exits_on_failure(
    monkeypatch: pytest.MonkeyPatch, frame: bytes | None, expected_imports: list[str]
) -> None:
    source, destination = BytesIO(), BytesIO()
    if frame is not None:
        write_frame(source, frame, b"{}")
        source.seek(0)
    monkeypatch.setattr(sys, "stdin", TextIOWrapper(source))
    monkeypatch.setattr(sys, "stdout", TextIOWrapper(destination))
    imports: list[str] = []

    def observe_import(name: str) -> ModuleType:
        imports.append(name)
        raise ImportError(name)

    monkeypatch.setattr(training_bootstrap, "import_module", observe_import)
    assert training_bootstrap.main() == 2
    assert imports == expected_imports
    destination.seek(0)
    tag, hello = read_frame(destination)
    identity = decode_document(hello)
    assert tag == b"H" and identity["pid"] == os.getpid()
    assert (
        isinstance(identity["nonce"], str) and UUID(hex=identity["nonce"]).hex == identity["nonce"]
    )
    tag, error = read_frame(destination)
    assert tag == b"E"
    assert decode_document(error) == {"version": 1, "code": "controlled_training_failed"}
    assert destination.read() == b""

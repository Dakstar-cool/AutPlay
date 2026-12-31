"""Historical owner index scans with real receipt checks and a local session double."""

import importlib
import json
from dataclasses import asdict
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, Mock
from uuid import uuid4

import pytest
from local_music_acquisition.models import PlaylistItem
from local_music_acquisition.publication import receipt_digest, track_key
from local_music_acquisition.queue_store import write_json


@pytest.fixture
def operator(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> SimpleNamespace:
    monkeypatch.syspath_prepend(str(Path(__file__).resolve().parents[2] / "tools"))
    tool = importlib.import_module("acquisition_preservation_backfill")
    owner, index, state = uuid4(), tmp_path / "index", tmp_path / "state"
    write_json(index / "owner.json", {"schema_version": 1, "owner": str(owner)})
    mode = state / "preservation" / "mode.txt"
    mode.parent.mkdir(parents=True)

    def add(**fields: Any) -> Path:
        item = PlaylistItem(1, "Private artist", str(uuid4()))
        receipt = {
            "schema_version": 1,
            "item": asdict(item),
            "key": track_key(item),
            "sha256": "a" * 64,
            "bytes": 75000,
            "provider": "yt_dlp",
            "vault_handoff_owner": str(owner),
            "source_metadata": {
                "schema_version": 1,
                "provider": "YOUTUBE",
                "source_id": "aBcd_1234-X",
                "fields": {"artist": item.artist},
            },
            **fields,
        }
        path = index / f"{track_key(item)}.json"
        write_json(
            path,
            {
                "schema_version": 1,
                "owner": str(owner),
                "state": "stored_in_vault",
                "receipt_sha256": receipt_digest(receipt),
                "receipt": receipt,
            },
        )
        return path

    sessions = MagicMock()
    session = sessions.return_value.__enter__.return_value
    session.scalar.return_value = None  # No fingerprint cached by a previous archive run.
    session.execute.return_value.first.return_value = SimpleNamespace(
        byte_size=75000, duration_ms=180000, fingerprint_payload=None
    )
    engine = Mock()
    monkeypatch.setattr(tool, "load_api_settings", Mock())
    monkeypatch.setattr(tool, "create_engine", Mock(return_value=engine))
    monkeypatch.setattr(tool, "sessionmaker", Mock(return_value=sessions))
    return SimpleNamespace(
        tool=tool,
        owner=owner,
        index=index,
        mode=mode,
        add=add,
        session=session,
        sessions=sessions,
        engine=engine,
        args=["--owner", str(owner), "--index", str(index), "--state", str(state)],
    )


def test_preview_is_read_only_and_returns_only_counts(
    operator: SimpleNamespace, capsys: pytest.CaptureFixture[str]
) -> None:
    op = operator
    path = op.add()
    original = path.read_bytes()
    op.add(provider="jamendo")
    op.add(source_metadata=None, vault_handoff_owner=None)
    assert op.tool.main(op.args) == 0
    assert json.loads(capsys.readouterr().out) == {
        "apply": False,
        "counts": {
            "ready": 0,
            "missing_id": 1,
            "missing_print": 1,
            "unsupported": 1,
            "invalid": 0,
            "unverified": 0,
        },
    }
    queries = [str(call.args[0]).strip() for call in op.session.execute.call_args_list]
    assert queries.count("SET TRANSACTION READ ONLY") == 2
    assert all(query.startswith(("SELECT", "SET TRANSACTION READ ONLY")) for query in queries)
    op.session.commit.assert_not_called()
    op.engine.dispose.assert_called_once()
    assert original == path.read_bytes() and not op.mode.exists()


def test_invalid_receipts_isolated_before_database_lookup(
    operator: SimpleNamespace, capsys: pytest.CaptureFixture[str]
) -> None:
    op = operator
    op.add(key="b" * 64)
    op.add(vault_handoff_owner=str(uuid4()))
    op.add(sha256="invalid")
    op.add(bytes=True)
    ambiguous = op.add()
    ambiguous.write_text(
        ambiguous.read_text().replace('"source_id":', '"source_id": "untrustedID", "source_id":')
    )
    for field, value in (("owner", str(uuid4())), ("receipt_sha256", "0" * 64)):
        path = op.add()
        write_json(path, {**json.loads(path.read_text()), field: value})
    op.add()
    op.session.execute.return_value.first.return_value = None
    assert op.tool.main(op.args) == 1
    counts = json.loads(capsys.readouterr().out)["counts"]
    assert counts["invalid"] == 7 and counts["unverified"] == 1
    op.sessions.assert_called_once()


@pytest.mark.parametrize(
    ("provider", "source", "identifier"),
    [
        ("yt_dlp", "SOUNDCLOUD", "123456789"),
        ("yt_dlp", "YOUTUBE", "https://example.invalid/aBcd_1234-X"),
        ("youtube", "YOUTUBE", "random text"),
        ("soundcloud", "SOUNDCLOUD", "artist/track"),
        ("soundcloud", "SOUNDCLOUD", 123456789),
        ("soundcloud", "SOUNDCLOUD", "00123"),
    ],
)
def test_missing_or_untrusted_publication_never_guessed(
    operator: SimpleNamespace,
    capsys: pytest.CaptureFixture[str],
    provider: str,
    source: str,
    identifier: object,
) -> None:
    op = operator
    op.add(
        provider=provider,
        source_id="aBcd_1234-X",
        source_metadata={"schema_version": 1, "provider": source, "source_id": identifier},
    )
    assert op.tool.main(op.args) == 0
    assert json.loads(capsys.readouterr().out)["counts"]["missing_id"] == 1


@pytest.mark.parametrize("mode", [None, "report", "paused", "invalid"])
def test_apply_requires_enabled_archive(
    operator: SimpleNamespace, capsys: pytest.CaptureFixture[str], mode: str | None
) -> None:
    op = operator
    op.add()
    if mode:
        op.mode.write_text(mode)
    assert op.tool.main([*op.args, "--apply"]) == 2
    assert json.loads(capsys.readouterr().out) == {"error": "archive_not_enabled"}
    op.sessions.assert_not_called()


def test_apply_forwards_exact_evidence_and_supports_replay(
    operator: SimpleNamespace, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    op = operator
    op.mode.write_text("enabled")
    op.add()
    op.add(
        provider="soundcloud",
        source_metadata={"schema_version": 1, "provider": "SOUNDCLOUD", "source_id": "123456789"},
    )
    save = Mock(side_effect=["ready", "ready", "unchanged", "unchanged"])
    monkeypatch.setattr(op.tool, "record_receipt", save)
    for status in ("ready", "unchanged"):
        assert op.tool.main([*op.args, "--apply"]) == 0
        assert json.loads(capsys.readouterr().out)["counts"][status] == 2
    for provider, service, key in [
        ("yt_dlp", "YOUTUBE", "aBcd_1234-X"),
        ("soundcloud", "SOUNDCLOUD", "123456789"),
    ]:
        save.assert_any_call(
            op.session,
            op.owner,
            provider,
            {"provider": service, "source_id": key},
            "a" * 64,
            75000,
            preview=False,
        )
    assert op.session.commit.call_count == 4


def test_mode_switch_aborts_before_commit(
    operator: SimpleNamespace, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    op = operator
    op.add()
    op.mode.write_text("enabled")

    def pause(*args: object, **kwargs: object) -> str:
        op.mode.write_text("paused")
        return "ready"

    monkeypatch.setattr(op.tool, "record_receipt", pause)
    assert op.tool.main([*op.args, "--apply"]) == 2
    assert json.loads(capsys.readouterr().out) == {"error": "archive_not_enabled"}
    op.session.commit.assert_not_called()


def test_wrong_owner_and_database_failures_are_redacted(
    operator: SimpleNamespace, capsys: pytest.CaptureFixture[str]
) -> None:
    op = operator
    op.add()
    assert op.tool.main(["--owner", str(uuid4()), *op.args[2:]]) == 1
    op.sessions.assert_not_called()
    op.session.execute.side_effect = RuntimeError("private connection string")
    assert op.tool.main(op.args) == 1
    output = capsys.readouterr()
    assert output.out.splitlines() == ['{"error":"backfill_failed"}'] * 2 and not output.err
    op.session.commit.assert_not_called()


def test_required_arguments_and_apply_must_be_explicit(
    operator: SimpleNamespace, capsys: pytest.CaptureFixture[str]
) -> None:
    op = operator
    assert op.tool.main(op.args[2:]) == 2
    assert op.tool.main([*op.args, "--app"]) == 2
    assert op.tool.main(["--owner", "private", *op.args[2:]]) == 2
    op.tool.load_api_settings.assert_not_called()
    output = capsys.readouterr()
    assert output.out.splitlines() == ['{"error":"invalid_arguments"}'] * 3 and not output.err

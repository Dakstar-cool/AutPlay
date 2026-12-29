"""Verify the private bridge transaction with no API, SQLAlchemy or database dependency."""

import io
import json
import runpy
import sys
from collections import Counter
from pathlib import Path
from typing import Any
from unittest.mock import MagicMock
from uuid import UUID

import pytest

BRIDGE = Path(__file__).resolve().parents[2] / "scripts" / "qa167_control.py"
OWNER = UUID(int=1)
ITEM = {
    "recording_id": str(UUID(int=2)),
    "audio_variant_id": str(UUID(int=3)),
    "input_sha256": "a" * 64,
    "model_sha256": "b" * 64,
}
EMBEDDING = {"profile_sha256": "c" * 64, "values": [0.6, 0.8]}


@pytest.mark.parametrize(
    ("tags", "vector", "apply"),
    [
        ("eligible", "eligible", False),
        ("applied", "applied", True),
        ("unchanged", "unchanged", True),
        ("empty", "applied", True),
        ("protected", None, True),
        ("stale", None, True),
        ("applied", "stale", True),
        ("applied", "protected", True),
        ("applied", "unavailable", True),
        ("applied", None, True),  # Old deployment without the optional storage adapter.
    ],
)
def test_bridge_keeps_vectors_private_and_rolls_back_rejections(
    monkeypatch: pytest.MonkeyPatch,
    capsys: pytest.CaptureFixture[str],
    tags: str,
    vector: str | None,
    apply: bool,
) -> None:
    db, orm, domain, metadata, storage = (MagicMock() for _ in range(5))
    for name, module in (
        ("sqlalchemy", db),
        ("sqlalchemy.orm", orm),
        ("autplay.domain.qa167", domain),
        ("autplay.application.qa167_import", metadata),
        ("autplay.adapters.postgresql.qa167_vectors", storage if vector else None),
    ):
        monkeypatch.setitem(sys.modules, name, module)
    monkeypatch.setenv("AUTPLAY_DATABASE_URL", "test")
    monkeypatch.delenv("AUTPLAY_DATABASE_URL_FILE", raising=False)
    raw: dict[str, Any] = {}
    if tags != "applied" or vector is not None:
        raw["qa167_embedding"] = EMBEDDING
    request = dict(action="publish" if apply else "preview", owner=str(OWNER), score=raw)
    monkeypatch.setattr(sys, "stdin", io.StringIO(json.dumps(request)))
    session = orm.Session.return_value.__enter__.return_value
    transaction = session.begin.return_value
    domain.verified_score.return_value = ITEM
    counts = Counter({tags: 1})
    if tags == "applied":
        counts["eligible"] = 1
    metadata.publish_batch.return_value = counts
    if vector:
        storage.publish_vectors.return_value = Counter({vector: 1})
    if vector in ("stale", "protected", "unavailable"):
        with pytest.raises(ValueError, match="publication rejected"):
            runpy.run_path(str(BRIDGE), run_name="__main__")
        assert transaction.__exit__.call_args.args[0] is ValueError
        assert not capsys.readouterr().out
    else:
        runpy.run_path(str(BRIDGE), run_name="__main__")
        transaction.__exit__.assert_called_once_with(None, None, None)
        expected = {tags: 1}
        if tags == "applied":
            expected["eligible"] = 1
        if vector:
            expected[f"vector_{vector}"] = 1
        assert json.loads(capsys.readouterr().out) == {"counts": expected}
    domain.verified_score.assert_called_once_with(raw)
    metadata.publish_batch.assert_called_once_with(session, OWNER, [ITEM], apply=apply)
    if vector:
        row = dict(ITEM, vector=EMBEDDING["values"], profile_sha256=EMBEDDING["profile_sha256"])
        row["variant_id"] = row.pop("audio_variant_id")
        storage.publish_vectors.assert_called_once_with(session, OWNER, [row], apply=apply)
    else:
        storage.publish_vectors.assert_not_called()
    db.create_engine.return_value.dispose.assert_called_once()

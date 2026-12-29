"""Synthetic QA167 cache and a mocked server boundary. Never touch PostgreSQL."""

import hashlib
import json
from collections import Counter
from collections.abc import Iterator
from pathlib import Path
from unittest.mock import MagicMock, patch
from uuid import UUID

import pytest

np = pytest.importorskip("numpy")
pytest.importorskip("autplay")
pytest.importorskip("pgvector")

from sqlalchemy.exc import OperationalError  # noqa: E402

from scripts import qa167_index as cli  # noqa: E402
from scripts import qa167_vector as vector  # noqa: E402

OWNER = UUID(int=444)
ARGS = ["--owner", str(OWNER)]
WIDTH = sum(vector.SIZES.values())


@pytest.fixture
def db(monkeypatch: pytest.MonkeyPatch) -> Iterator[MagicMock]:
    monkeypatch.setenv("AUTPLAY_DATABASE_URL", "postgresql+psycopg://synthetic")
    monkeypatch.delenv("AUTPLAY_DATABASE_URL_FILE", raising=False)
    with (
        patch.object(cli, "create_engine") as engine,
        patch.object(cli, "Session") as sessions,
        patch.object(cli, "store", autospec=True) as adapter,
        patch("scripts.qa167_index.time.sleep"),
    ):
        adapter.publish_vectors.return_value = Counter(eligible=1)
        db = MagicMock(engine=engine, sessions=sessions, store=adapter)
        db.session = sessions.return_value.__enter__.return_value
        yield db


def manifest(root: Path, count: int) -> None:
    (root / "manifest.json").write_text(
        json.dumps(
            {
                "count": count,
                "rows_sha256": hashlib.sha256((root / "rows.json").read_bytes()).hexdigest(),
                "pooled_sha256": hashlib.sha256((root / "pooled.npy").read_bytes()).hexdigest(),
            }
        )
    )


@pytest.fixture
def cache(tmp_path: Path) -> Path:
    rows = [
        [
            str(UUID(int=n)),
            str(UUID(int=n + 500)),
            f"{n:064x}",
            vector.MODEL,
            "private-a",
            "private-b",
            "t",
        ]
        for n in range(1, 52)
    ]
    (tmp_path / "rows.json").write_text(json.dumps(rows))
    np.save(tmp_path / "pooled.npy", np.ones((len(rows), WIDTH), dtype=np.float32))
    weights = np.zeros(len(vector.SIZES), dtype=np.float32)
    weights[0] = 1
    np.savez(
        tmp_path / "profile.npz",
        model=vector.MODEL,
        format=vector.FORMAT,
        center=np.zeros(WIDTH, dtype=np.float32),
        scale=np.ones(WIDTH, dtype=np.float32),
        weights=weights,
    )
    manifest(tmp_path, len(rows))
    return tmp_path


def args(root: Path) -> list[str]:
    return [*ARGS, "--root", str(root), "--profile", str(root / "profile.npz")]


@pytest.mark.parametrize("apply", [False, True])
def test_index(cache: Path, db: MagicMock, capsys: pytest.CaptureFixture[str], apply: bool) -> None:
    db.store.publish_vectors.side_effect = [Counter(eligible=50), Counter(unchanged=1)]
    cli.main(args(cache) + (["--apply"] if apply else []))
    assert json.loads(capsys.readouterr().out) == {
        "mode": "apply" if apply else "preview",
        "total": 51,
        "eligible": 50,
        "unchanged": 1,
    }
    calls = db.store.publish_vectors.call_args_list
    assert [len(c.args[2]) for c in calls] == [50, 1]
    profile = vector.load_profile(cache / "profile.npz")
    for call in calls:
        assert call.args[:2] == (db.session, OWNER)
        assert call.kwargs == {"apply": apply}
        for item in call.args[2]:
            assert item.keys() == {
                "recording_id",
                "variant_id",
                "model_sha256",
                "input_sha256",
                "profile_sha256",
                "vector",
            }
            assert item["profile_sha256"] == profile.sha256
            assert len(item["vector"]) == 512
            assert np.linalg.norm(item["vector"]) == pytest.approx(1.0)
    assert calls[-1].args[2][0]["recording_id"] == str(UUID(int=51))
    sql = [str(c.args[0]) for c in db.session.execute.call_args_list]
    assert sql.count("SET TRANSACTION READ ONLY") == (0 if apply else 2)
    assert any("lock_timeout" in s for s in sql)
    assert any("statement_timeout" in s for s in sql)
    db.store.install.assert_not_called()
    db.engine.return_value.dispose.assert_called_once()


@pytest.mark.parametrize(
    "bad",
    [
        "rows_sha",
        "pooled_sha",
        "count",
        "shape",
        "dtype",
        "nan",
        "zero",
        "model",
        "duplicate",
        "hash",
    ],
)
def test_reject_entire_cache_before_first_transaction(cache: Path, db: MagicMock, bad: str) -> None:
    rows = cache / "rows.json"
    pooled = cache / "pooled.npy"
    if bad == "rows_sha":
        rows.write_bytes(rows.read_bytes() + b" ")
    elif bad == "pooled_sha":
        matrix = np.load(pooled)
        matrix[-1, 0] = 2
        np.save(pooled, matrix)
    elif bad == "count":
        manifest(cache, 50)
    elif bad in {"model", "duplicate", "hash"}:
        data = json.loads(rows.read_bytes())
        if bad == "duplicate":
            data[-1][0] = data[0][0]
        else:
            data[-1][3 if bad == "model" else 2] = "invalid"
        rows.write_text(json.dumps(data))
        manifest(cache, 51)
    else:
        matrix = np.load(pooled)
        if bad == "shape":
            matrix = matrix[:, :-1]
        elif bad == "dtype":
            matrix = matrix.astype(np.float64)
        else:
            matrix[-1] = np.nan if bad == "nan" else 0
        np.save(pooled, matrix)
        manifest(cache, 51)
    with pytest.raises(SystemExit) as exc:
        cli.main([*args(cache), "--apply"])
    assert exc.value.code == 1
    db.sessions.assert_not_called()
    db.store.publish_vectors.assert_not_called()


def test_install_and_neighbors(
    cache: Path, db: MagicMock, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    url = cache / "url"
    url.write_text("postgresql+psycopg://synthetic\n")
    monkeypatch.delenv("AUTPLAY_DATABASE_URL")
    monkeypatch.setenv("AUTPLAY_DATABASE_URL_FILE", str(url))
    cli.main([*ARGS, "--install"])
    db.store.install.assert_called_once_with(db.session)
    assert json.loads(capsys.readouterr().out) == {"mode": "install"}
    assert db.engine.call_args.args[0] == "postgresql+psycopg://synthetic"
    assert db.engine.call_args.kwargs["hide_parameters"] is True
    seed = UUID(int=57)
    hit = UUID(int=58)
    db.store.neighbors.return_value = [MagicMock(recording_id=hit, similarity=0.25)]
    cli.main([*ARGS, "--neighbors", str(seed), "--profile", str(cache / "profile.npz")])
    db.store.neighbors.assert_called_once_with(
        db.session, OWNER, seed, vector.load_profile(cache / "profile.npz").sha256, limit=10
    )
    assert json.loads(capsys.readouterr().out) == {
        "mode": "neighbors",
        "neighbors": [{"recording_id": str(hit), "similarity": 0.25}],
    }
    assert "SET TRANSACTION READ ONLY" in [
        str(c.args[0]) for c in db.session.execute.call_args_list
    ]
    db.store.publish_vectors.assert_not_called()


def test_invalid_actions_and_sources(db: MagicMock, monkeypatch: pytest.MonkeyPatch) -> None:
    for options in (["--install", "--apply"], ["--neighbors", str(OWNER)], ["--apply"], ["--ins"]):
        with pytest.raises(SystemExit):
            cli.main(ARGS + options)
    monkeypatch.setenv("AUTPLAY_DATABASE_URL_FILE", "unused")
    with pytest.raises(SystemExit):
        cli.main([*ARGS, "--install"])
    db.engine.assert_not_called()


def test_lock_retry_and_private_failure(
    cache: Path, db: MagicMock, capsys: pytest.CaptureFixture[str]
) -> None:
    failure = OperationalError("sensitive statement", {}, MagicMock(sqlstate="55P03"))
    db.store.publish_vectors.side_effect = [failure, Counter(applied=50), Counter(applied=1)]
    cli.main([*args(cache), "--apply"])
    report = json.loads(capsys.readouterr().out)
    assert report["lock_retries"] == 1 and report["applied"] == 51
    assert db.store.publish_vectors.call_args_list[0] == db.store.publish_vectors.call_args_list[1]
    db.store.publish_vectors.side_effect = ValueError("private-a")
    with pytest.raises(SystemExit):
        cli.main(args(cache))
    out = capsys.readouterr()
    assert not out.out and "private-a" not in out.err and "synthetic" not in out.err

"""Reproducible QA167 calibration and held-out retrieval on synthetic recordings."""

import importlib
import importlib.util
import json
import sys
from itertools import combinations
from pathlib import Path
from types import ModuleType

import pytest

np = pytest.importorskip("numpy")


@pytest.fixture
def tune(monkeypatch: pytest.MonkeyPatch) -> ModuleType:
    # Exercise the NumPy-only routines without installing torch or caching a stub in scripts.
    path = Path(__file__).resolve().parents[2] / "scripts" / "qa167_tune.py"
    spec = importlib.util.spec_from_file_location("scripts._test_qa167_tune", path)
    assert spec and spec.loader
    module = importlib.util.module_from_spec(spec)
    with monkeypatch.context() as patch:
        patch.setitem(sys.modules, "torch", ModuleType("torch"))
        spec.loader.exec_module(module)
    return module


def test_grid_is_seeded_sparse_and_contains_all_baselines(tune: ModuleType) -> None:
    grid = tune.grid()
    np.testing.assert_array_equal(grid, tune.grid())
    assert grid.dtype == np.float32
    assert grid.shape[1] == len(tune.BLOCKS) == 12
    assert np.isfinite(grid).all() and (grid >= 0).all()
    np.testing.assert_allclose(grid.sum(1), 1.0, atol=1e-6)
    dimensions = np.array(list(tune.vector.SIZES.values()))
    assert np.all((grid > 0) @ dimensions <= 4096)
    counts = np.count_nonzero(grid, axis=1)
    assert set(counts) == {1, 2, 3, 4, 5}
    np.testing.assert_array_equal(grid[:12], np.eye(12))
    pairs = grid[counts == 2]
    assert len(pairs) == 66 * 3
    for i, j in combinations(range(12), 2):
        matching = pairs[(pairs[:, i] > 0) & (pairs[:, j] > 0)]
        np.testing.assert_array_equal(np.sort(matching[:, i]), [0.25, 0.5, 0.75])
    assert tune.weights_dict(grid[12]) == {"cl": 0.75, "mu3m": 0.25}


def test_artist_partition_is_stable_across_order_and_repeats(tune: ModuleType) -> None:
    # Fixed identities from buckets 0, 5, 6, 7, 8 and 9 pin both split boundaries.
    artists = ["credit3", "credit4", "credit7", "credit10", "credit1", "credit2"]
    expected = [0, 0, 1, 1, 2, 2]
    assert [tune.partition(a) for a in artists + artists[::-1]] == expected + expected[::-1]
    assert {tune.partition("uncredited/" + a) for a in artists} == {1}


def test_fitting_uses_only_training_rows_and_keeps_clap_geometry(tune: ModuleType) -> None:
    raw = np.full((4, 9347), 5, dtype=np.float32)
    raw[0, :512], raw[2, :512] = -3, 10
    raw[0, 512:], raw[2, 512:] = 2, 8
    raw[0, 513], raw[2, 513] = 0, 1e-8
    raw[:, 514] = 11
    train = np.array([True, False, True, False])
    center, scale = tune.fitting(raw, train)
    assert center.dtype == scale.dtype == np.float32
    np.testing.assert_array_equal(center[:512], np.zeros(512))
    np.testing.assert_array_equal(scale[:512], np.ones(512))
    np.testing.assert_allclose(center[512:516], [5, 5e-9, 11, 5])
    np.testing.assert_array_equal(scale[512:516], [3, 1, 1, 3])
    raw[~train] = 1e15
    other_center, other_scale = tune.fitting(raw, train)
    np.testing.assert_array_equal(center, other_center)
    np.testing.assert_array_equal(scale, other_scale)


def test_cpu_retrieval_masks_titles_exclusions_and_missing_clap(tmp_path: Path) -> None:
    torch = pytest.importorskip("torch")
    module = importlib.import_module("scripts.qa167_tune")
    artists = [1, 1, 1, 2, 2, 2, 17, 17, 0, 0, 7, 7, 3, 3, 6, 10, 0]
    titles = ["same" if i in (0, 2, 3) else f"title{i}" for i in range(len(artists))]
    titles[13] = titles[12]  # Two files but only one distinct title for credit3.
    rows = [
        [str(i), str(i), f"{i:064x}", module.vector.MODEL, f"credit{a}", titles[i], "f"]
        for i, a in enumerate(artists)
    ]
    rows[16][-1] = "t"
    (tmp_path / "rows.json").write_text(json.dumps(rows), encoding="utf-8")
    raw = np.zeros((len(rows), 9347), dtype=np.float32)
    raw[:, 512] = np.arange(len(rows))
    np.save(tmp_path / "pooled.npy", raw)
    points = np.eye(512, dtype=np.float32)[artists]
    # A same-title recording by another artist would win if the title mask were removed.
    points[[0, 2, 3], 40] = 5
    old = points.copy()
    old[[5, 7]] = 0
    np.save(tmp_path / "old.npy", old)
    with torch.inference_mode():
        study = module.Study(tmp_path, "cpu")
        with pytest.raises(ValueError, match="ten candidates"):
            study.evaluate(points, np.arange(len(rows)) < 12)
        assert study.center[512] == pytest.approx(np.mean([8, 9, 12, 13, 14]))
        for mask, matrix, missing, n, test_n, artists_n in (
            (study.visible, points, [16], 12, 8, 3),
            (study.shared, old, [5, 7, 16], 9, 5, 2),
        ):
            top, metrics = study.evaluate(matrix, mask.copy())
            assert (top[missing] == -1).all()
            assert not np.isin(top[mask], missing).any()
            assert np.all(np.asarray(titles)[top[mask]] != np.asarray(titles)[mask, None])
            assert top[0, 0] == 1
            assert metrics["all"]["n"] == n
            test = metrics["test"]
            assert test["n"] == test["hits"] == test_n
            assert test["artists"] == artists_n
            for name in ("hit10", "hit1", "mrr", "macro10", "macro1", "macro_mrr"):
                assert test[name] == pytest.approx(1.0)


def test_paired_results_use_equal_artist_weights(tune: ModuleType) -> None:
    artists = np.array([1, 1, 2, 2, 3])
    mask = np.array([True, True, True, False, False])
    qa = np.array([[1, 4], [2, 4], [0, 4], [-1, -1], [-1, -1]])
    old = np.array([[2, 4], [2, 4], [3, 4], [-1, -1], [-1, -1]])
    result = tune.paired_results(artists, mask, qa, old)
    assert result["qa_only"] == result["old_only"] == 1
    assert result["macro_delta"] == pytest.approx(-0.25)
    assert result["macro_delta_ci95"] == [-1, 0.5]
    assert result["overlap"] == pytest.approx(4 / 3)
    with pytest.raises(ValueError, match="Missing"):
        tune.paired_results(artists, ~mask, qa, old)

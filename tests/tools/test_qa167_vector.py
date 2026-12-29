"""QA167 window pooling, profile boundaries and acoustic similarity without an accelerator."""

import hashlib
import math
from pathlib import Path
from typing import Any

import pytest

np = pytest.importorskip("numpy")

from scripts import qa167_vector as vector  # noqa: E402

DIM = 9347
SHAPES = {"cl": (2, 512), "mu": (5, 4, 2048), "T": (146,), "R": (177,), "full": (320,)}


def windows(value: float) -> dict[str, Any]:
    return {key: np.full(shape, value, dtype=np.float32) for key, shape in SHAPES.items()}


def archive(tmp_path: Path, **arrays: Any) -> tuple[Path, str]:
    path = tmp_path / "features.npz"
    np.savez(path, **arrays)
    return path, hashlib.sha256(path.read_bytes()).hexdigest()


def test_window_means_and_pinned_muq_layer_order() -> None:
    raw = windows(0)
    raw["cl"][0], raw["cl"][1] = 2, 6
    for window in range(5):
        for layer in range(4):
            raw["mu"][window, layer] = np.arange(2048) + layer * 3000 + 100 * window
    raw["T"].fill(12)
    raw["R"].fill(13)
    raw["full"].fill(14)
    pooled = vector.pool_features(raw)
    expected = [np.full(512, 4)]
    for layer, offset in ((3, 0), (6, 3000), (9, 6000), (12, 9000)):
        mean = np.arange(2048) + offset + 200
        np.testing.assert_array_equal(pooled[f"mu{layer}m"], mean[:1024])
        np.testing.assert_array_equal(pooled[f"mu{layer}s"], mean[1024:])
        expected.append(mean)
    expected.extend([np.full(146, 12), np.full(177, 13), np.full(320, 14)])
    result = vector.merge_parts([(1, pooled)])
    assert result.dtype == np.float32 and result.shape == (DIM,)
    np.testing.assert_array_equal(result, np.concatenate(expected))


@pytest.mark.parametrize("key", SHAPES)
def test_malformed_windows_fail_before_pooling(key: str) -> None:
    raw = windows(1)
    raw[key].flat[0] = np.nan
    with pytest.raises(ValueError):
        vector.pool_features(raw)
    raw[key] = raw[key][1:]
    with pytest.raises(ValueError):
        vector.pool_features(raw)


def test_full_source_is_bound_to_exact_file_bytes(tmp_path: Path) -> None:
    path, digest = archive(tmp_path, **windows(7))
    item = {"features_sha256": digest}
    parts = vector.source_parts(path, item)
    assert len(parts) == 1 and parts[0][0] == 1
    np.testing.assert_array_equal(vector.merge_parts(parts), np.full(DIM, 7))
    with pytest.raises(ValueError):
        vector.source_parts(path, dict(item, segments=[]))
    path.write_bytes(b"not an archive")
    with pytest.raises(ValueError, match="digest"):
        vector.source_parts(path, item)


def segmented(tmp_path: Path) -> tuple[Path, dict[str, Any]]:
    data = {
        f"s{i}_{name}": array
        for i, value in enumerate((2, 10))
        for name, array in windows(value).items()
    }
    path, digest = archive(tmp_path, **data)
    return path, {
        "features_sha256": digest,
        "analysis_mode": "segmented",
        "segments": [{"start_sample": 0, "samples": 3}, {"start_sample": 3, "samples": 1}],
        "total_samples": 4,
    }


def test_segment_timeline_weights_raw_blocks_before_normalization(tmp_path: Path) -> None:
    path, item = segmented(tmp_path)
    parts = vector.source_parts(path, item)
    assert [n for n, _ in parts] == [3, 1]
    np.testing.assert_array_equal(vector.merge_parts(parts), np.full(DIM, 4))


def test_segment_timeline_rejects_nonintegers_and_surplus_blocks(tmp_path: Path) -> None:
    path, item = segmented(tmp_path)
    with pytest.raises(ValueError):
        vector.source_parts(path, dict(item, total_samples=4.0))
    item["segments"][0]["start_sample"] = False
    with pytest.raises(ValueError):
        vector.source_parts(path, item)
    item["segments"] = [{"start_sample": 0, "samples": 4}]
    with pytest.raises(ValueError):
        vector.source_parts(path, item)


@pytest.mark.parametrize("fault", ["gap", "overlap", "zero", "bool", "duration", "empty", "mode"])
def test_malformed_segment_timeline(tmp_path: Path, fault: str) -> None:
    path, item = segmented(tmp_path)
    if fault in ("gap", "overlap"):
        item["segments"][1]["start_sample"] = 4 if fault == "gap" else 2
    elif fault in ("zero", "bool"):
        item["segments"][1]["samples"] = 0 if fault == "zero" else True
        item["total_samples"] = 3 if fault == "zero" else 4
    elif fault == "duration":
        item["total_samples"] = 5
    elif fault == "empty":
        item["segments"] = []
    else:
        item["analysis_mode"] = "approximate"
    with pytest.raises(ValueError):
        vector.source_parts(path, item)


def test_merge_rejects_bad_weights_dimensions_and_nonfinite_values() -> None:
    blocks = vector.pool_features(windows(1))
    with pytest.raises(ValueError):
        vector.merge_parts([])
    for weight in (0, -1, True):
        with pytest.raises(ValueError):
            vector.merge_parts([(weight, blocks)])
    for bad in (np.zeros(511), np.full(512, np.inf)):
        with pytest.raises(ValueError):
            vector.merge_parts([(1, dict(blocks, cl=bad))])


def settings() -> dict[str, Any]:
    return {
        "format": "qa167-cosine-v1",
        "model": vector.MODEL,
        "center": np.full(DIM, 2, dtype=np.float32),
        "scale": np.full(DIM, 4, dtype=np.float32),
        # Only CLAP, MuQ layer 9 spread and the three descriptor groups participate.
        "weights": np.array(
            [0.25, 0, 0, 0, 0, 0, 0.25, 0, 0, 0.125, 0.125, 0.25], dtype=np.float32
        ),
    }


@pytest.mark.parametrize(
    "fault",
    ["extra", "model", "format", "shape", "dtype", "nan", "zero", "negative", "sum", "count"],
)
def test_invalid_profile(tmp_path: Path, fault: str) -> None:
    values = settings()
    if fault in ("extra", "model", "format"):
        values[fault] = "unknown"
    elif fault == "shape":
        values["scale"] = values["scale"][:-1]
    elif fault == "dtype":
        values["center"] = values["center"].astype(np.float64)
    elif fault == "nan":
        values["center"][0] = np.nan
    elif fault == "zero":
        values["scale"][0] = 0
    elif fault == "negative":
        values["weights"][:2] = [0.5, -0.25]
    elif fault == "sum":
        values["weights"] *= 0.5
    else:
        values["weights"] = np.array([1.0], dtype=np.float32)
    path, _ = archive(tmp_path, **values)
    with pytest.raises(ValueError):
        vector.load_profile(path)


def test_profile_limits_stored_and_expanded_bytes(tmp_path: Path) -> None:
    path = tmp_path / "large.npz"
    path.write_bytes(bytes(256 * 1024 + 1))
    with pytest.raises(ValueError, match="Oversized"):
        vector.load_profile(path)
    np.savez_compressed(path, payload=np.zeros(256 * 1024 + 1, dtype=np.uint8))
    assert path.stat().st_size < 256 * 1024
    with pytest.raises(ValueError, match="size"):
        vector.load_profile(path)


def test_selected_blocks_batch_live_equivalence_and_weighted_cosine(tmp_path: Path) -> None:
    path, digest = archive(tmp_path, **settings())
    profile = vector.load_profile(path)
    assert profile.sha256 == digest
    assert profile.dimension == 512 + 1024 + 146 + 177 + 320
    a, b = vector.pool_features(windows(2)), vector.pool_features(windows(2))
    # After centering and scaling CLAP keeps [20, 1]. Descriptors clip [20, -4] to [5, -4].
    a["cl"][:2], b["cl"][:2] = [82, 6], [6, 2]
    a["mu9s"][0], b["mu9s"][0] = 6, -2
    for name in ("R", "T", "full"):
        a[name][:2], b[name][:2] = [82, -14], [2, 6]
    a["mu3m"][0] = 100  # Zero weight.
    raw = np.stack([vector.merge_parts([(1, blocks)]) for blocks in (a, b)])
    batch = vector.embed_batch(profile, raw)
    assert batch.shape == (2, profile.dimension)
    for row, blocks in zip(batch, (a, b), strict=True):
        live = vector.vectorize(profile, [(1, blocks)])
        assert all(type(v) is float for v in live)
        np.testing.assert_allclose(row, live, atol=1e-7)
        assert np.linalg.norm(row) == pytest.approx(1.0)
    expected = 0.25 * 20 / math.sqrt(401) - 0.25 - 0.5 * 4 / math.sqrt(41)
    assert float(batch[0] @ batch[1]) == pytest.approx(expected, abs=1e-6)


def test_reject_invalid_or_degenerate_vectors(tmp_path: Path) -> None:
    path, _ = archive(tmp_path, **settings())
    profile = vector.load_profile(path)
    for bad in (np.zeros(DIM), np.zeros((1, DIM - 1)), np.full((1, DIM), np.nan)):
        with pytest.raises(ValueError):
            vector.embed_batch(profile, bad)
    with pytest.raises(ValueError):
        vector.vectorize(profile, [(1, vector.pool_features(windows(2)))])

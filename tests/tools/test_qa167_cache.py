"""Only trusted live recordings and intact QA167 score files may enter calibration."""

import hashlib
import json
from pathlib import Path
from uuid import UUID

import pytest

np = pytest.importorskip("numpy")
pytest.importorskip("autplay")
pytest.importorskip("pgvector")

from scripts import qa167_cache as cache  # noqa: E402
from scripts import qa167_vector as vector  # noqa: E402


def source(tmp_path: Path) -> tuple[list[str], Path]:
    row = [str(UUID(int=12)), str(UUID(int=13)), "a" * 64, vector.MODEL, "artist", "title", "f"]
    path = tmp_path / "scores" / "aa" / (row[2] + ".json")
    path.parent.mkdir(parents=True)
    file = path.with_suffix(".npz")
    np.savez(
        file,
        cl=np.ones((2, 512)),
        mu=np.ones((5, 4, 2048)),
        T=np.ones(146),
        R=np.ones(177),
        full=np.ones(320),
    )
    path.write_text(
        json.dumps(
            dict(
                recording_id=row[0],
                variant_id=row[1],
                input_sha256=row[2],
                manifest_sha256=row[3],
                features_sha256=hashlib.sha256(file.read_bytes()).hexdigest(),
            )
        )
    )
    return row, path


def test_cache_pins_three_files_and_reports_gaps(tmp_path: Path) -> None:
    row, _ = source(tmp_path)
    missing = [str(UUID(int=15)), row[1], "b" * 64, *row[3:]]
    target = tmp_path / "built"
    info = cache.build(
        [missing, row], {row[0]: np.ones(512)}, [tmp_path / "absent", tmp_path], target
    )
    assert info["missing"] == info["count"] == info["baseline"] == 1
    assert info["segmented"] == 0
    assert json.loads((target / "manifest.json").read_bytes()) == info
    assert json.loads((target / "rows.json").read_bytes()) == [row]
    assert np.load(target / "pooled.npy", allow_pickle=False).shape == (1, 9347)
    assert np.load(target / "old.npy", allow_pickle=False).shape == (1, 512)
    for name in ("rows.json", "old.npy", "pooled.npy"):
        assert (
            hashlib.sha256((target / name).read_bytes()).hexdigest()
            == info[Path(name).stem + "_sha256"]
        )


@pytest.mark.parametrize(
    "case", ["duplicate", "missing", "stale", "wrong_model", "damaged", "old_shape", "old_nan"]
)
def test_failed_build_never_leaves_a_ready_manifest(tmp_path: Path, case: str) -> None:
    row, path = source(tmp_path)
    rows = [row]
    old = {}
    if case == "duplicate":
        rows.append(row)
    if case == "missing":
        path.unlink()
    if case == "stale":
        row[1] = str(UUID(int=55))
    if case == "wrong_model":
        row[3] = "f" * 64
    if case == "damaged":
        path.with_suffix(".npz").write_bytes(b"corrupt")
    if case == "old_shape":
        old[row[0]] = np.ones(513)
    if case == "old_nan":
        old[row[0]] = np.full(512, np.nan)
    with pytest.raises(ValueError):
        cache.build(rows, old, [tmp_path], tmp_path / "out")
    assert not (tmp_path / "out" / "manifest.json").exists()

"""Exercise the failure paths without model bytes, CUDA or a database."""

import json
import sys
from pathlib import Path
from unittest.mock import Mock, patch

import numpy as np
import pytest
from autplay.domain.playlist_themes import EXAMPLES
from autplay_gpu import playlist_check as check
from autplay_gpu import playlist_themes as worker
from numpy.typing import NDArray


def test_unverified_assets_never_reach_onnx(tmp_path: Path) -> None:
    (tmp_path / "tokenizer.json").write_text("{}", encoding="utf-8")
    with patch.object(worker, "ort") as ort, pytest.raises(ValueError, match="artifact_invalid"):
        worker.score_titles(tmp_path, 0, ["example"])
    ort.InferenceSession.assert_not_called()


def test_cpu_fallback_is_rejected_before_first_inference(tmp_path: Path) -> None:
    with (
        patch.object(worker, "verify_files"),
        patch.object(worker, "import_module"),
        patch.object(worker, "ort") as ort,
    ):
        session = ort.InferenceSession.return_value
        session.get_providers.return_value = ["CPUExecutionProvider"]
        with pytest.raises(RuntimeError, match="cuda_required"):
            worker.score_titles(tmp_path, 2, ["example"])
        session.disable_fallback.assert_called_once()
        session.run.assert_not_called()
        assert ort.InferenceSession.call_args.kwargs["providers"] == [
            ("CUDAExecutionProvider", {"device_id": "2"})
        ]
        ort.SessionOptions.return_value.add_session_config_entry.assert_called_once_with(
            "session.disable_cpu_ep_fallback", "1"
        )


def test_retries_do_not_expose_title_or_keep_worker_busy(
    tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    with (
        patch.object(worker, "threading") as threading,
        patch.object(worker, "analyze_due") as tick,
    ):
        stop = threading.Event.return_value
        stop.is_set.side_effect = [False, False, False, True]
        tick.side_effect = [RuntimeError("private playlist"), 12, 0]
        worker.run_playlist_worker(Mock(), tmp_path, 0, 23)
        assert [call.args[0] for call in stop.wait.call_args_list] == [300, 5, 60]
        assert tick.call_args.kwargs["hour_utc"] == 23
        assert "playlist_batch_failed" in caplog.text
        assert "private playlist" not in caplog.text


def test_score_titles_excludes_padding_and_preserves_partial_batch_order(tmp_path: Path) -> None:
    # Two orthogonal directions, with large unrelated values in every masked position.
    def run(_: object, feeds: dict[str, NDArray[np.int64]]) -> list[NDArray[np.float32]]:
        ids = feeds["input_ids"]
        mask = feeds["attention_mask"]
        assert ids.shape == mask.shape == (8, 64)
        assert not feeds["token_type_ids"].any()
        assert (ids[mask == 0] == 1).all()
        values = np.where(mask, ids, 1000)
        return [np.stack((values, 1 - values), axis=2).astype(np.float32)]

    titles = ["A", "B", "A"] * 3
    with (
        patch.object(worker, "verify_files"),
        patch.object(worker, "import_module") as modules,
        patch.object(worker, "ort") as ort,
    ):
        tokenizer = modules.return_value.Tokenizer.from_file.return_value.compile.return_value
        texts = [text for _, text in EXAMPLES] + titles
        tokenizer.encode.side_effect = [
            Mock(ids=[int(x == "A")] * (70 if x == "A" else 3)) for x in texts
        ]
        model = ort.InferenceSession.return_value
        model.get_providers.return_value = ["CUDAExecutionProvider"]
        model.run.side_effect = run
        rows = worker.score_titles(tmp_path, 0, titles)
        assert [c.args[0] for c in tokenizer.encode.call_args_list] == [
            "query: " + t for t in texts
        ]
        assert rows == [[float(t == "B")] * len(EXAMPLES) for t in titles]


def test_offline_probe_validates_all_rows_and_reports_only_counts(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    rows = [
        [0.98 if key == theme else 0.79 for key, _ in EXAMPLES]
        for theme in ("workout", "sad", None, "running", "jazz")
    ]
    rows[2] = [0.86 if key in {"sad", "aggressive"} else 0.8 for key, _ in EXAMPLES]
    with (
        patch.object(sys, "argv", ["check", str(tmp_path), "--device", "2"]),
        patch.object(worker, "score_titles", return_value=rows) as score,
    ):
        check.main()
        score.assert_called_once_with(tmp_path, 2, list(check.TITLES))
        out = capsys.readouterr().out
        assert not any(t in out for t in check.TITLES)
        summary = json.loads(out)
        assert summary["matched"] == summary["cases"] == 8
        assert summary["coverage"] == 0.5
        assert summary["precision"] == summary["recall"] == 1.0
        assert summary["release_approval"] is False
        rows[0] = rows[1]
        with pytest.raises(SystemExit) as mismatch:
            check.main()
        assert mismatch.value.code == 1
        assert json.loads(capsys.readouterr().out)["matched"] == 7
        rows[-1][-1] = float("nan")
        with pytest.raises(SystemExit) as invalid:
            check.main()
        assert invalid.value.code == 2 and not capsys.readouterr().out

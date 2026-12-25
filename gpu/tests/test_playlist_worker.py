"""Exercise the failure paths without model bytes, CUDA or a database."""

from pathlib import Path
from unittest.mock import Mock, patch

import pytest
from autplay_gpu import playlist_themes as worker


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

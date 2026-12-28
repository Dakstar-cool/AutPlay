"""Nightly, offline E5 inference for personal playlists. No user text in logs."""

import hashlib
import logging
import signal
import threading
from datetime import UTC, datetime
from functools import partial
from importlib import import_module
from pathlib import Path
from typing import cast

import numpy as np
import onnxruntime as ort  # type: ignore[import-untyped]
from autplay.adapters.postgresql.playlist_themes import analyze_due
from autplay.domain.playlist_themes import EXAMPLES
from sqlalchemy.orm import Session, sessionmaker

_LOG = logging.getLogger(__name__)
# intfloat/multilingual-e5-small, revision 614241f622f53c4eeff9890bdc4f31cfecc418b3/onnx
_FILES = {
    "tokenizer.json": (
        17082730,
        "0b44a9d7b51c3c62626640cda0e2c2f70fdacdc25bbbd68038369d14ebdf4c39",
    ),
    "model.onnx": (470268510, "ca456c06b3a9505ddfd9131408916dd79290368331e7d76bb621f1cba6bc8665"),
}
_BATCH = 8
_LENGTH = 64


def verify_files(root: Path) -> None:
    for name, (size, digest) in _FILES.items():
        path = root / name
        if path.is_symlink() or not path.is_file() or path.stat().st_size != size:
            raise ValueError("playlist_artifact_invalid")
        with path.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                raise ValueError("playlist_artifact_invalid")


def score_titles(root: Path, device: int, titles: list[str]) -> list[list[float]]:
    """One bounded batch of changed playlists, freeing the session after inference."""
    verify_files(root)
    tokenizer = (
        import_module("tokenizers").Tokenizer.from_file(str(root / "tokenizer.json")).compile()
    )
    ort.disable_telemetry_events()
    ort.preload_dlls(directory="")
    options = ort.SessionOptions()
    options.intra_op_num_threads = 1
    options.inter_op_num_threads = 1
    # Fixed shapes let ORT fold all shape computation without a CPU execution provider.
    options.add_free_dimension_override_by_name("batch_size", _BATCH)
    options.add_free_dimension_override_by_name("sequence_length", _LENGTH)
    options.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    model = ort.InferenceSession(
        str(root / "model.onnx"),
        options,
        providers=[("CUDAExecutionProvider", {"device_id": str(device)})],
    )
    model.disable_fallback()
    if model.get_providers()[:1] != ["CUDAExecutionProvider"]:
        raise RuntimeError("playlist_cuda_required")
    texts = [text for _, text in EXAMPLES] + titles
    vectors = []
    for start in range(0, len(texts), _BATCH):
        group = texts[start : start + _BATCH]
        ids = np.ones((_BATCH, _LENGTH), dtype=np.int64)
        mask = np.zeros_like(ids)
        for i, text in enumerate(group):
            tokens = tokenizer.encode("query: " + text).ids
            if len(tokens) > _LENGTH:
                tokens = tokens[: _LENGTH - 1] + tokens[-1:]
            ids[i, : len(tokens)] = tokens
            mask[i, : len(tokens)] = 1
        states = model.run(
            None, {"input_ids": ids, "attention_mask": mask, "token_type_ids": np.zeros_like(ids)}
        )[0]
        # L2 normalization cancels the mean-pooling divisor. Ignore padding and empty rows.
        pooled = (states[: len(group)] * mask[: len(group), :, None].astype(np.float32)).sum(axis=1)
        vectors.append(pooled / np.linalg.norm(pooled, axis=1, keepdims=True))
    matrix = np.concatenate(vectors)
    scores = matrix[len(EXAMPLES) :] @ matrix[: len(EXAMPLES)].T
    if not np.isfinite(scores).all():
        raise ValueError("playlist_scores_invalid")
    return cast(list[list[float]], scores.tolist())


def run_playlist_worker(
    sessions: sessionmaker[Session],
    root: Path,
    device: int,
    hour_utc: int,
) -> None:
    stop = threading.Event()
    previous = {sig: signal.getsignal(sig) for sig in (signal.SIGINT, signal.SIGTERM)}

    def request_stop(signum: int, frame: object) -> None:
        stop.set()

    try:
        for sig in previous:
            signal.signal(sig, request_stop)
        while not stop.is_set():
            try:
                count = analyze_due(
                    sessions,
                    datetime.now(UTC),
                    hour_utc=hour_utc,
                    predict=partial(score_titles, root, device),
                )
            except Exception:
                # The transaction rolled back. Retry within the same night without logging input.
                _LOG.error("playlist_batch_failed")
                stop.wait(300)
            else:
                if count:
                    _LOG.info("playlist_batch_completed", extra={"count": count})
                stop.wait(5 if count else 60)
    finally:
        for sig, handler in previous.items():
            signal.signal(sig, handler)

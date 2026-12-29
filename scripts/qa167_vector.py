"""Audio similarity from the pinned QA167 encoders, shared by live and offline jobs."""

from __future__ import annotations

import hashlib
from dataclasses import dataclass
from io import BytesIO
from pathlib import Path
from typing import Any
from zipfile import ZipFile

import numpy as np

MODEL = "335486f052b77ba35fdf8ebe6997ba8d9687a3371dacd77b741573c2cfbe49cc"
FORMAT = "qa167-cosine-v1"
SIZES = {
    "cl": 512,
    **{f"mu{layer}{key}": 1024 for layer in (3, 6, 9, 12) for key in ("m", "s")},
    "T": 146,
    "R": 177,
    "full": 320,
}


def pool_features(features: Any) -> dict[str, Any]:
    """Pool equal-length windows within a segment. Preserve means and spreads separately."""
    arrays = {}
    for key, shape in (
        ("cl", (2, 512)),
        ("mu", (5, 4, 2048)),
        ("T", (146,)),
        ("R", (177,)),
        ("full", (320,)),
    ):
        x = np.asarray(features[key], dtype=np.float32)
        if x.shape != shape or not np.isfinite(x).all():
            raise ValueError(f"Bad QA167 feature block {key}")
        arrays[key] = x
    mu = arrays.pop("mu").mean(0)
    arrays["cl"] = arrays["cl"].mean(0)
    for index, layer in enumerate((3, 6, 9, 12)):
        arrays[f"mu{layer}m"] = mu[index, :1024]
        arrays[f"mu{layer}s"] = mu[index, 1024:]
    return arrays


def merge_parts(parts: list[tuple[int, dict[str, Any]]]) -> Any:
    if not parts or any(type(n) is not int or n <= 0 for n, _ in parts):
        raise ValueError("Invalid segment weights")
    total = sum(n for n, _ in parts)
    result = np.zeros(sum(SIZES.values()), dtype=np.float64)
    for n, blocks in parts:
        if any(np.shape(blocks[name]) != (size,) for name, size in SIZES.items()):
            raise ValueError("Invalid feature dimensions")
        result += np.concatenate([blocks[name] for name in SIZES]).astype(np.float64) * (n / total)
    result = result.astype(np.float32)
    if not np.isfinite(result).all():
        raise ValueError("Nonfinite QA167 result")
    return result


def source_parts(file: Path, item: dict[str, Any]) -> list[tuple[int, dict[str, Any]]]:
    buf = file.read_bytes()
    if hashlib.sha256(buf).hexdigest() != item["features_sha256"]:
        raise ValueError("Invalid feature file digest")
    segments = item.get("segments")
    parts = []
    with np.load(BytesIO(buf), allow_pickle=False) as archive:
        if item.get("analysis_mode", "full") == "full":
            if segments is not None:
                raise ValueError("Unexpected segments")
            return [(1, pool_features(archive))]
        if item["analysis_mode"] != "segmented" or not isinstance(segments, list) or not segments:
            raise ValueError("Missing segments")
        expected = {
            f"s{i}_{k}" for i in range(len(segments)) for k in ("mu", "cl", "T", "R", "full")
        }
        if set(archive.files) != expected or len(archive.files) != len(expected):
            raise ValueError("Mismatched QA167 segment blocks")
        samples = 0
        for index, segment in enumerate(segments):
            n = segment["samples"]
            if (
                type(segment["start_sample"]) is not int
                or segment["start_sample"] != samples
                or type(n) is not int
                or n <= 0
            ):
                raise ValueError("Invalid QA167 timeline")
            part = {k: archive[f"s{index}_{k}"] for k in ("mu", "cl", "T", "R", "full")}
            parts.append((n, pool_features(part)))
            samples += n
        if type(item["total_samples"]) is not int or samples != item["total_samples"]:
            raise ValueError("Inconsistent QA167 duration")
    return parts


@dataclass(frozen=True)
class VectorProfile:
    sha256: str
    dimension: int
    center: Any
    scale: Any
    weights: Any


def load_profile(path: Path) -> VectorProfile:
    """The entire operator-provided profile, including preprocessing, identifies one space."""
    with path.open("rb") as stream:
        raw = stream.read(256 * 1024 + 1)
    if len(raw) > 256 * 1024:
        raise ValueError("Oversized QA167 profile")
    with ZipFile(BytesIO(raw)) as archive:
        if sum(x.file_size for x in archive.infolist()) > 256 * 1024:
            raise ValueError("Invalid QA167 profile size")
    with np.load(BytesIO(raw), allow_pickle=False) as data:
        if sorted(data.files) != ["center", "format", "model", "scale", "weights"]:
            raise ValueError("Invalid QA167 profile fields")
        if data["format"].item() != FORMAT or data["model"].item() != MODEL:
            raise ValueError("Wrong QA167 profile")
        center, scale, weights = (data[key] for key in ("center", "scale", "weights"))
    if any(v.dtype != np.float32 or not np.isfinite(v).all() for v in (center, scale, weights)):
        raise ValueError("Invalid QA167 profile numbers")
    if center.shape != (sum(SIZES.values()),) or scale.shape != center.shape or np.any(scale <= 0):
        raise ValueError("Invalid QA167 scaling")
    if (
        weights.shape != (len(SIZES),)
        or np.any(weights < 0)
        or abs(float(weights.sum()) - 1) > 1e-5
    ):
        raise ValueError("Invalid QA167 weights")
    size = sum(n for n, weight in zip(SIZES.values(), weights, strict=True) if weight > 0)
    return VectorProfile(hashlib.sha256(raw).hexdigest(), size, center, scale, weights)


def components(raw: Any, center: Any, scale: Any) -> Any:
    """Normalize each block independently. Call in bounded batches."""
    if raw.ndim != 2 or raw.shape[1] != sum(SIZES.values()) or not np.isfinite(raw).all():
        raise ValueError("Invalid QA167 feature matrix")
    result = np.empty(raw.shape, dtype=np.float32)
    pos = 0
    for name, size in SIZES.items():
        end = pos + size
        x = (raw[:, pos:end] - center[pos:end]) / scale[pos:end]
        if name in ("R", "T", "full"):
            np.clip(x, -5, 5, out=x)
        norm = np.linalg.norm(x, axis=1, keepdims=True)
        if not np.isfinite(norm).all():
            raise ValueError("Invalid QA167 block norm")
        result[:, pos:end] = x / np.maximum(norm, 1e-12)
        pos = end
    return result


def embed_batch(profile: VectorProfile, raw: Any) -> Any:
    """Sqrt weights turn concatenated cosine into a weighted sum of block cosines."""
    normalized = components(raw, profile.center, profile.scale)
    pos = 0
    chunks = []
    for weight, size in zip(profile.weights, SIZES.values(), strict=True):
        if weight > 0:
            chunks.append(normalized[:, pos : pos + size] * np.sqrt(weight))
        pos += size
    result = np.concatenate(chunks, axis=1)
    norm = np.linalg.norm(result, axis=1, keepdims=True)
    if np.any(norm < 1e-8) or not np.isfinite(norm).all():
        raise ValueError("Degenerate QA167 embedding")
    return result / norm


def vectorize(profile: VectorProfile, parts: list[tuple[int, dict[str, Any]]]) -> list[float]:
    return [float(v) for v in embed_batch(profile, merge_parts(parts)[None, :])[0]]

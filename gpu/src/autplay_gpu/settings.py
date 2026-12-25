"""Explicit isolated GPU-worker settings kept outside the CPU server project."""

from __future__ import annotations

import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from uuid import UUID

_SELECTOR = re.compile(
    r"^(?:auto|uuid:GPU-[A-Za-z0-9-]{8,100}|pci:(?:(?:[0-9A-Fa-f]{4}|[0-9A-Fa-f]{8}):)?[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}\.[0-7]|index:[0-9]{1,3})$"
)
_SHA256 = re.compile(r"^[0-9a-f]{64}$")


@dataclass(frozen=True, slots=True)
class GpuWorkerSettings:
    """Selection and runtime bounds for the isolated accelerator process."""

    device_selector: str = "auto"
    minimum_total_memory_mib: int = 4096
    minimum_compute_major: int = 7
    minimum_compute_minor: int = 0
    initial_batch_size: int = 8
    maximum_oom_reductions: int = 3
    model_id: UUID | None = None
    model_cache_root: Path = field(
        default_factory=lambda: (Path.cwd() / "var" / "models").resolve()
    )
    sona_artifact_sha256: str | None = None
    sona_model_manifest_sha256: str | None = None
    sona_tokenizer_sha256: str | None = None
    sona_bind_port: int = 8787
    sona_max_admitted_inferences: int = 4
    sona_inference_timeout_seconds: float = 30.0
    playlist_night_hour_utc: int = 0

    def __post_init__(self) -> None:
        if not 0 <= self.playlist_night_hour_utc <= 23:
            raise ValueError("Invalid playlist night start hour")
        if _SELECTOR.fullmatch(self.device_selector) is None:
            raise ValueError("GPU device selector is invalid")
        if not 1 <= self.minimum_total_memory_mib <= 1_048_576:
            raise ValueError("GPU minimum memory is invalid")
        if not 0 <= self.minimum_compute_major <= 99 or not 0 <= self.minimum_compute_minor <= 99:
            raise ValueError("GPU minimum compute capability is invalid")
        if not 1 <= self.initial_batch_size <= 256:
            raise ValueError("GPU initial batch size is invalid")
        if not 0 <= self.maximum_oom_reductions <= 8:
            raise ValueError("GPU OOM reduction bound is invalid")
        if not self.model_cache_root.is_absolute():
            raise ValueError("GPU model cache root must be absolute")
        sona_hashes = (
            self.sona_artifact_sha256,
            self.sona_model_manifest_sha256,
            self.sona_tokenizer_sha256,
        )
        if any(value is not None for value in sona_hashes) != all(
            value is not None for value in sona_hashes
        ):
            raise ValueError("Sona artifact identity must be configured atomically")
        if any(value is not None and _SHA256.fullmatch(value) is None for value in sona_hashes):
            raise ValueError("Sona artifact identity hash is invalid")
        if not 1_024 <= self.sona_bind_port <= 65_535:
            raise ValueError("Sona loopback port is invalid")
        if not 1 <= self.sona_max_admitted_inferences <= 64:
            raise ValueError("Sona inference admission bound is invalid")
        if not 0.1 <= self.sona_inference_timeout_seconds <= 300:
            raise ValueError("Sona inference timeout is invalid")

    @property
    def sona_configured(self) -> bool:
        return self.sona_artifact_sha256 is not None


def load_gpu_settings(environ: dict[str, str] | None = None) -> GpuWorkerSettings:
    """Load only documented non-secret GPU settings from the environment."""

    values = os.environ if environ is None else environ
    try:
        return GpuWorkerSettings(
            playlist_night_hour_utc=int(values.get("AUTPLAY_PLAYLIST_NIGHT_HOUR_UTC", "0")),
            device_selector=values.get("AUTPLAY_GPU_DEVICE_SELECTOR", "auto"),
            minimum_total_memory_mib=int(values.get("AUTPLAY_GPU_MIN_MEMORY_MIB", "4096")),
            minimum_compute_major=int(values.get("AUTPLAY_GPU_MIN_COMPUTE_MAJOR", "7")),
            minimum_compute_minor=int(values.get("AUTPLAY_GPU_MIN_COMPUTE_MINOR", "0")),
            initial_batch_size=int(values.get("AUTPLAY_GPU_INITIAL_BATCH_SIZE", "8")),
            maximum_oom_reductions=int(values.get("AUTPLAY_GPU_MAX_OOM_REDUCTIONS", "3")),
            model_id=(
                None
                if not values.get("AUTPLAY_GPU_MODEL_ID")
                else UUID(values["AUTPLAY_GPU_MODEL_ID"])
            ),
            model_cache_root=Path(
                values.get(
                    "AUTPLAY_GPU_MODEL_CACHE_ROOT",
                    str((Path.cwd() / "var" / "models").resolve()),
                )
            ),
            sona_artifact_sha256=values.get("AUTPLAY_GPU_SONA_ARTIFACT_SHA256") or None,
            sona_model_manifest_sha256=(
                values.get("AUTPLAY_GPU_SONA_MODEL_MANIFEST_SHA256") or None
            ),
            sona_tokenizer_sha256=values.get("AUTPLAY_GPU_SONA_TOKENIZER_SHA256") or None,
            sona_bind_port=int(values.get("AUTPLAY_GPU_SONA_BIND_PORT", "8787")),
            sona_max_admitted_inferences=int(
                values.get("AUTPLAY_GPU_SONA_MAX_ADMITTED_INFERENCES", "4")
            ),
            sona_inference_timeout_seconds=float(
                values.get("AUTPLAY_GPU_SONA_INFERENCE_TIMEOUT_SECONDS", "30")
            ),
        )
    except ValueError as error:
        raise ValueError("invalid GPU worker configuration") from error


__all__ = ("GpuWorkerSettings", "load_gpu_settings")

"""Provider protocol for the bounded acquisition pipeline."""

from __future__ import annotations

from collections.abc import Iterable
from pathlib import Path
from typing import Protocol

from ..models import AcquiredArtifact, PlaylistItem


def queue_source_order(enabled: Iterable[str]) -> tuple[str, ...]:
    """Keep operator policy intact and give the HTTP pair consecutive queue turns."""
    names = tuple(enabled)
    pair = ("hitmo", "soundcloud")
    if not all(name in names for name in pair):
        return names
    return pair + tuple(name for name in names if name not in pair)


class AcquisitionProvider(Protocol):
    """One ordered provider contour."""

    name: str
    requires_rights_confirmation: bool
    requires_proxy: bool

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact: ...

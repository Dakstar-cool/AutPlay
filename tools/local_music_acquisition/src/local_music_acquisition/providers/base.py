"""Provider protocol for the bounded acquisition pipeline."""

from __future__ import annotations

from collections.abc import Iterable
from pathlib import Path
from typing import Protocol

from ..models import AcquiredArtifact, PlaylistItem

HTTP_SOURCES = ("zvyki", "zvukofon", "lightaudio", "morsmusic")
HTTP_PRIORITY = ("hitmo", *HTTP_SOURCES)
SOURCE_ORDERS = ("ordered", "round-robin")


def queue_source_order(enabled: Iterable[str], mode: str = "ordered") -> tuple[str, ...]:
    """Return the base order before rotating the starting source for each job."""
    names = tuple(enabled)
    pair = ("hitmo", "soundcloud")
    if all(name in names for name in pair):
        names = pair + tuple(name for name in names if name not in pair)
    if mode == "ordered":
        return names
    if mode not in SOURCE_ORDERS:
        raise ValueError("invalid_source_order")
    return tuple(sorted(names, key=lambda name: name != "hitmo"))


class AcquisitionProvider(Protocol):
    """One ordered provider contour."""

    name: str
    requires_rights_confirmation: bool
    requires_proxy: bool

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact: ...

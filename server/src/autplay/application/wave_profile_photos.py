"""Short-lived, process-local thumbnails for authenticated Wave members."""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import datetime
from threading import Condition, Thread
from time import monotonic
from uuid import UUID

from autplay.domain.wave import WaveConflict

MAX_WAVE_PHOTO_BYTES = 32_768
MAX_WAVE_PHOTO_EDGE = 192
MAX_WAVE_PHOTOS = 256


@dataclass(frozen=True, slots=True)
class RoomProfilePhoto:
    device_id: UUID
    display_name: str
    jpeg: bytes


def validate_wave_photo(data: bytes) -> None:
    if (
        not 4 < len(data) <= MAX_WAVE_PHOTO_BYTES
        or not data.startswith(bytes.fromhex("ffd8"))
        or not data.endswith(bytes.fromhex("ffd9"))
    ):
        raise ValueError("Invalid Wave photo")
    offset = 2
    size_found = False
    while offset + 4 <= len(data):
        if data[offset] != 0xFF:
            break
        marker = data[offset + 1]
        size = int.from_bytes(data[offset + 2 : offset + 4], "big")
        end = offset + 2 + size
        if size < 2 or end >= len(data):
            break
        if marker == 0xC0:
            if size_found or size < 8 or data[offset + 4] != 8:
                break
            height = int.from_bytes(data[offset + 5 : offset + 7], "big")
            width = int.from_bytes(data[offset + 7 : offset + 9], "big")
            size_found = 1 <= width <= MAX_WAVE_PHOTO_EDGE and 1 <= height <= MAX_WAVE_PHOTO_EDGE
            if not size_found:
                break
        elif marker == 0xDA:
            # Android emits one baseline scan. Only escaped FF and restart markers
            # belong in its entropy stream. Reject further frames, metadata or trailers.
            if (
                size_found
                and size >= 8
                and end < len(data) - 2
                and not re.search(rb"\xff(?![\x00\xd0-\xd7])", data[end:-2])
            ):
                return
            break
        elif marker == 0xE0:
            if size != 16 or data[offset + 4 : offset + 9] != b"JFIF\0":
                break
        elif marker not in (0xC4, 0xDB, 0xDD):
            break
        offset = end
    raise ValueError("Invalid Wave photo")


class WaveProfilePhotos:
    """Room-scoped memory. The caller authorizes every operation against current membership."""

    def __init__(self) -> None:
        self._photos: dict[tuple[UUID, UUID], tuple[datetime, bytes, float]] = {}
        self._lock = Condition()
        self._running = False

    def expire(self, now: datetime) -> None:
        with self._lock:
            self._expire(now)

    def _expire(self, now: datetime) -> None:
        for key, (expires_at, _, _) in tuple(self._photos.items()):
            if expires_at <= now:
                del self._photos[key]

    def put(
        self, room: UUID, device: UUID, data: bytes, expires_at: datetime, now: datetime
    ) -> None:
        validate_wave_photo(data)
        with self._lock:
            self._expire(now)
            key = (room, device)
            if key not in self._photos and len(self._photos) >= MAX_WAVE_PHOTOS:
                raise WaveConflict()
            deadline = monotonic() + (expires_at - now).total_seconds()
            self._photos[key] = (expires_at, data, deadline)
            if not self._running:
                self._running = True
                Thread(target=self._purge_at_expiry, daemon=True).start()
            self._lock.notify()

    def _purge_at_expiry(self) -> None:
        with self._lock:
            while self._photos:
                current = monotonic()
                for key, (_, _, deadline) in tuple(self._photos.items()):
                    if deadline <= current:
                        del self._photos[key]
                if self._photos:
                    wait = min(row[2] for row in self._photos.values()) - current
                    self._lock.wait(timeout=wait)
            self._running = False

    def discard(self, room: UUID, device: UUID | None = None) -> None:
        with self._lock:
            if device is not None:
                self._photos.pop((room, device), None)
            else:
                for key in tuple(self._photos):
                    if key[0] == room:
                        del self._photos[key]
            self._lock.notify()

    def get_for_members(
        self, room: UUID, members: list[tuple[UUID, str]], now: datetime
    ) -> list[RoomProfilePhoto]:
        with self._lock:
            self._expire(now)
            return [
                RoomProfilePhoto(device, name, stored[1])
                for device, name in members
                if (stored := self._photos.get((room, device))) is not None
            ]

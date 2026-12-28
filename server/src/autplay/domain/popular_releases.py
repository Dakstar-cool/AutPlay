"""Metadata evidence for fresh popular recordings, independent of acquisition authority."""

from __future__ import annotations

import hashlib
import json
import math
import re
import unicodedata
from dataclasses import asdict, dataclass, replace
from datetime import date, timedelta
from typing import Any
from uuid import UUID

PUBLIC_CHARTS = ("zvyki", "zvukofon", "lightaudio", "morsmusic")
RELEASE_SOURCES = (
    "apple",
    "listenbrainz",
    "musicbrainz",
    "deezer",
    "lastfm",
    "spotify",
    "chartmetric",
    *PUBLIC_CHARTS,
)
_YOUTUBE_ID = re.compile(r"[A-Za-z0-9_-]{11}")
_MAX_GROUP_SIZE = 100


def normalized(value: str) -> str:
    """Preserve version, explicit/clean labels and artist credits while comparing text."""
    return " ".join(unicodedata.normalize("NFKC", value).casefold().split())


def precise_date(value: object) -> date | None:
    """A year, month, malformed value or timestamp is not an exact release date."""
    if not isinstance(value, str) or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", value):
        return None
    try:
        return date.fromisoformat(value)
    except ValueError:
        return None


@dataclass(frozen=True, slots=True)
class ReleaseSignal:
    source: str
    origin: str
    region: str = "global"
    rank: int | None = None

    def __post_init__(self) -> None:
        if self.source not in RELEASE_SOURCES or self.origin not in RELEASE_SOURCES:
            raise ValueError("release_signal_invalid")
        if self.rank is not None and (type(self.rank) is not int or not 1 <= self.rank <= 10000):
            raise ValueError("release_rank_invalid")


@dataclass(frozen=True, slots=True)
class ReleaseTrack:
    artist: str
    title: str
    source_id: str
    signals: tuple[ReleaseSignal, ...]
    released_on: date | None = None
    first_released_on: date | None = None
    duration_ms: int | None = None
    recording_mbid: str | None = None
    isrcs: tuple[str, ...] = ()
    explicit: bool | None = None
    verified_youtube_ids: tuple[str, ...] = ()
    ambiguous: bool = False
    agent_route: bool = False

    def __post_init__(self) -> None:
        for value in (self.artist, self.title, self.source_id):
            if not isinstance(value, str) or not 1 <= len(value.strip()) <= 500:
                raise ValueError("release_text_invalid")
            if not all(character.isprintable() for character in value):
                raise ValueError("release_text_invalid")
        if not self.signals or len(self.signals) > 100:
            raise ValueError("release_signals_invalid")
        if any(not isinstance(signal, ReleaseSignal) for signal in self.signals):
            raise ValueError("release_signals_invalid")
        if self.explicit is not None and type(self.explicit) is not bool:
            raise ValueError("release_explicit_invalid")
        if self.duration_ms is not None and (
            type(self.duration_ms) is not int or not 1 <= self.duration_ms <= 3_600_000
        ):
            raise ValueError("release_duration_invalid")
        if self.recording_mbid is not None:
            UUID(self.recording_mbid)
        if any(not re.fullmatch(r"[A-Z]{2}[A-Z0-9]{3}\d{7}", code) for code in self.isrcs):
            raise ValueError("release_isrc_invalid")
        if type(self.ambiguous) is not bool:
            raise ValueError("release_ambiguity_invalid")
        if type(self.agent_route) is not bool or (self.agent_route and not self.recording_mbid):
            raise ValueError("release_route_invalid")
        if (
            len(self.verified_youtube_ids) > 25
            or (self.verified_youtube_ids and not self.recording_mbid)
            or any(
                not isinstance(item, str) or not _YOUTUBE_ID.fullmatch(item)
                for item in self.verified_youtube_ids
            )
        ):
            raise ValueError("release_source_recording_invalid")

    @property
    def key(self) -> str:
        content = [
            normalized(self.artist),
            normalized(self.title),
            self.recording_mbid,
            sorted(self.isrcs),
            self.explicit,
            self.duration_ms,
        ]
        return hashlib.sha256(json.dumps(content, ensure_ascii=False).encode()).hexdigest()

    @property
    def score(self) -> float:
        # Multiple countries and Chartmetric's mirror of Apple are not independent sources.
        origins: dict[str, float] = {}
        for signal in self.signals:
            if signal.rank is not None:
                origins[signal.origin] = max(
                    origins.get(signal.origin, 0), 1 / math.log2(signal.rank + 1)
                )
        return sum(origins.values())

    def document(self) -> dict[str, Any]:
        result = asdict(self)
        # Durable jobs accept JSON arrays, not dataclass tuples.
        result["signals"] = [asdict(signal) for signal in self.signals]
        result["isrcs"] = list(self.isrcs)
        result["verified_youtube_ids"] = list(self.verified_youtube_ids)
        if not self.agent_route:
            result.pop("agent_route")
        result["released_on"] = self.released_on.isoformat() if self.released_on else None
        result["first_released_on"] = (
            self.first_released_on.isoformat() if self.first_released_on else None
        )
        return result

    @classmethod
    def parse(cls, value: dict[str, Any]) -> ReleaseTrack:
        return cls(
            artist=value["artist"],
            title=value["title"],
            source_id=value["source_id"],
            signals=tuple(ReleaseSignal(**signal) for signal in value["signals"]),
            released_on=precise_date(value.get("released_on")),
            first_released_on=precise_date(value.get("first_released_on")),
            duration_ms=value.get("duration_ms"),
            recording_mbid=value.get("recording_mbid"),
            isrcs=tuple(value.get("isrcs", ())),
            explicit=value.get("explicit"),
            verified_youtube_ids=tuple(value.get("verified_youtube_ids", ())),
            agent_route=value.get("agent_route", False),
            ambiguous=value.get("ambiguous", False),
        )


def same_recording(left: ReleaseTrack, right: ReleaseTrack) -> bool:
    """Reject conflicting editions even when names or a recycled ISRC happen to match."""
    if (normalized(left.artist), normalized(left.title)) != (
        normalized(right.artist),
        normalized(right.title),
    ):
        return False
    if left.explicit is not None and right.explicit is not None and left.explicit != right.explicit:
        return False
    if left.duration_ms and right.duration_ms and abs(left.duration_ms - right.duration_ms) > 2000:
        return False
    if left.recording_mbid and right.recording_mbid and left.recording_mbid != right.recording_mbid:
        return False
    return not (left.isrcs and right.isrcs and not set(left.isrcs).intersection(right.isrcs))


def merge_tracks(rows: list[ReleaseTrack]) -> list[ReleaseTrack]:
    """Assign evidence only when it is compatible with one mutually matching set."""
    groups: dict[tuple[str, str], list[ReleaseTrack]] = {}
    merged: list[ReleaseTrack] = []
    for row in rows:
        if row.ambiguous:
            merged.append(row)
        else:
            groups.setdefault((normalized(row.artist), normalized(row.title)), []).append(row)
    for group in groups.values():
        if len(group) > _MAX_GROUP_SIZE:
            merged.extend(replace(row, ambiguous=True) for row in group)
            continue
        group.sort(key=lambda row: (row.key, row.source_id))
        compatible = [
            {i for i, other in enumerate(group) if same_recording(row, other)} for row in group
        ]
        pending = set(range(len(group)))
        for index, neighbors in enumerate(compatible):
            if any(not neighbors.issubset(compatible[neighbor]) for neighbor in neighbors):
                merged.append(replace(group[index], ambiguous=True))
                pending.remove(index)
        while pending:
            indices = compatible[min(pending)] & pending
            component = [group[index] for index in sorted(indices)]
            pending.difference_update(indices)
            merged.append(
                replace(
                    component[0],
                    signals=tuple(
                        sorted(
                            {signal for row in component for signal in row.signals},
                            key=lambda signal: (
                                signal.rank or 10001,
                                signal.origin,
                                signal.source,
                                signal.region,
                            ),
                        )
                    )[:100],
                    released_on=min(
                        (d for row in component if (d := row.released_on)), default=None
                    ),
                    first_released_on=min(
                        (d for row in component if (d := row.first_released_on)), default=None
                    ),
                    duration_ms=next(
                        (row.duration_ms for row in component if row.duration_ms), None
                    ),
                    recording_mbid=next(
                        (row.recording_mbid for row in component if row.recording_mbid), None
                    ),
                    isrcs=tuple(sorted({code for row in component for code in row.isrcs})),
                    explicit=next(
                        (row.explicit for row in component if row.explicit is not None), None
                    ),
                    verified_youtube_ids=tuple(
                        sorted({item for row in component for item in row.verified_youtube_ids})
                    )[:25],
                )
            )
    return sorted(merged, key=lambda row: (-row.score, row.key, row.source_id))


@dataclass(frozen=True, slots=True)
class ReleasePolicy:
    countries: tuple[str, ...] = ("us", "gb", "ru")
    sources: tuple[str, ...] = RELEASE_SOURCES
    days: int = 30
    daily_limit: int = 20
    source_limit: int = 50
    enrichment_limit: int = 60
    interval_hours: int = 12
    require_first_release: bool = True
    spotify_artist_ids: tuple[str, ...] = ()

    def __post_init__(self) -> None:
        if not 1 <= len(self.countries) <= 10 or any(
            re.fullmatch(r"[a-z]{2}", country) is None for country in self.countries
        ):
            raise ValueError("release_countries_invalid")
        if not self.sources or set(self.sources) - set(RELEASE_SOURCES):
            raise ValueError("release_sources_invalid")
        for value, maximum in (
            (self.days, 90),
            (self.daily_limit, 200),
            (self.source_limit, 100),
            (self.enrichment_limit, 200),
            (self.interval_hours, 168),
        ):
            if type(value) is not int or not 1 <= value <= maximum:
                raise ValueError("release_limit_invalid")
        if type(self.require_first_release) is not bool:
            raise ValueError("release_policy_invalid")
        if len(self.spotify_artist_ids) > 20 or any(
            re.fullmatch(r"[A-Za-z0-9]{22}", item) is None for item in self.spotify_artist_ids
        ):
            raise ValueError("release_spotify_artists_invalid")

    def reason(self, track: ReleaseTrack, today: date) -> str:
        if track.ambiguous:
            return "recording_ambiguous"
        released = track.first_released_on or track.released_on
        if released is None:
            return "date_unknown"
        if released > today:
            return "future_release"
        if released < today - timedelta(days=self.days - 1):
            return "outside_release_window"
        if self.require_first_release and track.first_released_on is None:
            return "first_release_unverified"
        if track.score <= 0:
            return "popularity_unverified"
        if track.duration_ms is None or len(f"{track.artist} {track.title}") > 200:
            return "insufficient_match_evidence"
        return "eligible"

    def queue_reason(self, track: ReleaseTrack, today: date) -> str:
        reason = self.reason(track, today)
        return (
            "source_recording_unverified"
            if reason == "eligible" and not (track.verified_youtube_ids or track.agent_route)
            else reason
        )

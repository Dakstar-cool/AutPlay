"""Freeze owner preferences that remain informative outside a bounded wave page."""

from collections import Counter
from collections.abc import Mapping, Sequence
from dataclasses import replace
from uuid import UUID

from autplay.domain.recommendations import SnapshotTrack


def freeze_related_likes(
    tracks: Sequence[SnapshotTrack],
    likes: Mapping[UUID, tuple[str, str | None]],
    artist_keys: Mapping[str, str],
) -> tuple[SnapshotTrack, ...]:
    """Count distinct liked recordings, leaving out the candidate's own vote.

    The adapter has already resolved vetoes, ownership and playability.
    For a missing artist identity use only the exact credit. A missing release
    has no siblings. Neither the source of a track nor download volume is evidence.
    """
    artists: Counter[str] = Counter()
    releases: Counter[str] = Counter()
    for credit, release in likes.values():
        artists[artist_keys.get(credit, credit)] += 1
        if release:
            releases[release] += 1

    def enrich(track: SnapshotTrack) -> SnapshotTrack:
        key = artist_keys.get(track.artist_key, track.artist_key)
        release = track.release_key
        own = likes.get(track.recording_id)
        artist_count = artists[key]
        release_count = releases[release] if release else 0
        if own is not None:
            artist_count -= artist_keys.get(own[0], own[0]) == key
            release_count -= bool(release and own[1] == release)
        return replace(track, other_artist_likes=artist_count, other_release_likes=release_count)

    return tuple(map(enrich, tracks))

"""Second-stage rotation of liked tracks in a bounded wave snapshot."""

from dataclasses import replace
from uuid import UUID

import pytest
from autplay.application.recommendation_selection import balanced_library
from autplay.domain.recommendations import SnapshotTrack


def _track(index: int, *, liked: bool) -> SnapshotTrack:
    return SnapshotTrack(
        recording_id=UUID(int=index),
        user_track_ref_id=None,
        artist_key=f"credit-{index}",
        diversity_artist_key=f"artist-{index}",
        release_key=f"release-{index}",
        metadata_tokens=(),
        availability="LOCAL",
        authorized=True,
        identity_status="ACTIVE",
        preference="LIKED" if liked else "NEUTRAL",
        excluded=False,
        play_count=0,
        organic_play_count=0,
        recommended_play_count=0,
        last_played_at_ms=None,
        added_at_ms=0,
        release_date_ordinal=None,
    )


@pytest.fixture(scope="module")
def pool() -> tuple[SnapshotTrack, ...]:
    return tuple(_track(i, liked=i < 256) for i in range(2048))


def _select(
    tracks: tuple[SnapshotTrack, ...],
    *,
    seed: int = -73,
    rotate: bool = True,
    queued: frozenset[UUID] = frozenset(),
    page_size: int = 50,
) -> tuple[SnapshotTrack, ...]:
    chosen = balanced_library(
        tracks,
        seed=seed,
        page_size=page_size,
        limit=1024,
        expanded=True,
        rotate_liked=rotate,
        queued=queued,
    )
    assert len(chosen) == len({t.recording_id for t in chosen}) == 1024
    return chosen


def test_rotation_preserves_neutral_choices_and_the_64_like_budget(
    pool: tuple[SnapshotTrack, ...],
) -> None:
    original = balanced_library(pool, seed=-73, page_size=50, limit=1024, expanded=True)
    assert original == _select(pool, rotate=False)
    chosen = _select(pool)
    assert chosen == _select(pool[::-1]) == _select(pool)
    assert sum(t.preference == "LIKED" for t in chosen) == 64
    neutral = [t for t in chosen if t.preference == "NEUTRAL"]
    assert len(neutral) == 960
    assert neutral == [t for t in original if t.preference == "NEUTRAL"]
    assert chosen != original
    changed = _select(pool, seed=74)
    assert [t for t in chosen if t.preference == "LIKED"] != [
        t for t in changed if t.preference == "LIKED"
    ]


def test_repeated_seed_gives_returning_artists_a_new_chance_with_a_different_cut(
    pool: tuple[SnapshotTrack, ...],
) -> None:
    # Replace only the SQL representative of each liked artist. The same seed,
    # credits, releases and neutral candidates are used in both requests.
    next_pool = tuple(
        replace(t, recording_id=UUID(int=10_000 + i)) if i < 256 else t for i, t in enumerate(pool)
    )

    def performers(tracks: tuple[SnapshotTrack, ...], *, rotate: bool) -> set[str | None]:
        chosen = _select(tracks, rotate=rotate)
        return {t.diversity_artist_key for t in chosen if t.preference == "LIKED"}

    assert performers(pool, rotate=False) == performers(next_pool, rotate=False)
    before = performers(pool, rotate=True)
    after = performers(next_pool, rotate=True)
    assert len(before) == len(after) == 64
    assert after - before


def test_many_cuts_of_one_performer_or_compilation_do_not_buy_extra_turns(
    pool: tuple[SnapshotTrack, ...],
) -> None:
    tracks = tuple(
        replace(t, diversity_artist_key="one artist")
        if i < 80
        else replace(t, release_key="one compilation")
        if i < 160
        else t
        for i, t in enumerate(pool)
    )
    likes = [t for t in _select(tracks) if t.preference == "LIKED"]
    assert len(likes) == len({t.diversity_artist_key for t in likes}) == 64
    assert len({t.release_key for t in likes}) == 64


def test_queued_likes_and_neutrals_do_not_consume_active_slots(
    pool: tuple[SnapshotTrack, ...],
) -> None:
    first = _select(pool)
    likes = [t.recording_id for t in first if t.preference == "LIKED"]
    neutrals = [t.recording_id for t in first if t.preference == "NEUTRAL"]
    queued = frozenset(likes + neutrals[:100])
    next_page = _select(pool, queued=queued)
    assert queued.isdisjoint(t.recording_id for t in next_page)
    assert sum(t.preference == "LIKED" for t in next_page) == 64


def test_fill_with_extra_likes_before_retaining_queued_context(
    pool: tuple[SnapshotTrack, ...],
) -> None:
    tracks = pool[:1156]  # 256 likes and 900 neutrals.
    queued = frozenset(t.recording_id for t in tracks[:100])
    full = _select(tracks, queued=queued)
    assert sum(t.preference == "LIKED" for t in full) == 124
    assert queued.isdisjoint(t.recording_id for t in full)

    queued = frozenset(t.recording_id for t in tracks[:140])
    sparse = _select(tracks, queued=queued)
    assert set(tracks[140:]) <= set(sparse)
    assert len(queued.intersection(t.recording_id for t in sparse)) == 8


def test_distinct_likes_can_fill_the_page_when_all_neutrals_share_one_release(
    pool: tuple[SnapshotTrack, ...],
) -> None:
    tracks = pool[:256] + tuple(replace(t, release_key="album") for t in pool[256:])
    chosen = _select(tracks, page_size=100)
    assert sum(t.preference == "LIKED" for t in chosen) == 99
    assert len({t.release_key for t in chosen}) == 100

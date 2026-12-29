"""Expanded like evidence, page budgets and fallback under hard diversity limits."""

from collections import Counter
from dataclasses import replace
from uuid import UUID

import pytest
from autplay.application.recommendation_selection import balanced_library, select_diverse_page
from autplay.domain.recommendations import (
    Candidate,
    PipelineDefinition,
    ScoredCandidate,
    SnapshotTrack,
)

PIPELINE = PipelineDefinition("cpu-baseline", "7", "test", "a" * 64, (), ())


def _track(
    index: int, *, liked: bool = False, artist: str | None = None, release: str | None = None
) -> SnapshotTrack:
    return SnapshotTrack(
        recording_id=UUID(int=index),
        user_track_ref_id=None,
        artist_key=f"credit-{index}",
        diversity_artist_key=artist,
        release_key=release,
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


def _page(
    tracks: list[SnapshotTrack], limit: int, pipeline: PipelineDefinition = PIPELINE
) -> list[SnapshotTrack]:
    scored = [ScoredCandidate(Candidate(t, ()), float(-i), ()) for i, t in enumerate(tracks)]
    selected = select_diverse_page(scored, limit=limit, pipeline=pipeline)
    assert selected == sorted(selected, key=lambda item: -item.score)
    return [s.candidate.track for s in selected]


def test_expanded_input_rotates_64_likes_without_changing_the_previous_selection() -> None:
    tracks = [_track(i, liked=True) for i in range(250)] + [_track(i) for i in range(250, 1500)]
    original = balanced_library(tracks, seed=7, page_size=50, limit=1024)
    assert sum(t.preference == "LIKED" for t in original) == 5

    def selected(seed: int, items: list[SnapshotTrack]) -> tuple[SnapshotTrack, ...]:
        return balanced_library(items, seed=seed, page_size=50, limit=1024, expanded=True)

    snapshot = selected(7, tracks)
    assert snapshot == selected(7, tracks[::-1])
    assert len(snapshot) == len({t.recording_id for t in snapshot}) == 1024
    likes = {t.recording_id for t in snapshot if t.preference == "LIKED"}
    assert len(likes) == 64
    assert likes != {t.recording_id for t in selected(8, tracks) if t.preference == "LIKED"}


def test_expanded_input_rotates_performers_and_compilations_before_second_cuts() -> None:
    # Every artist's most recent favorite belongs to the same compilation.
    recent = [
        replace(
            _track(i, liked=True, artist=str(i), release="compilation"), favorites_play_age_ms=i
        )
        for i in range(20)
    ]
    solo = [_track(i + 20, liked=True, artist=str(i), release=str(i)) for i in range(20)]
    tracks = recent + solo + [_track(i) for i in range(40, 350)]
    chosen = balanced_library(tracks, seed=7, page_size=50, limit=256, expanded=True)
    likes = [t for t in chosen if t.preference == "LIKED"]
    assert len(likes) == len({t.diversity_artist_key for t in likes}) == 16
    assert len({t.release_key for t in likes}) == 16
    assert sum(t.release_key == "compilation" for t in likes) == 1


def test_one_favorite_artist_cannot_fill_the_like_budget_from_a_single_release() -> None:
    album = [
        replace(_track(i, liked=True, artist="A", release="repeated"), favorites_play_age_ms=i)
        for i in range(20)
    ]
    other = [_track(i, liked=True, artist="A", release=str(i)) for i in range(20, 25)]
    tracks = album + other + [_track(i) for i in range(30, 130)]
    chosen = balanced_library(tracks, seed=7, page_size=20, limit=64, expanded=True)
    likes = [t for t in chosen if t.preference == "LIKED"]
    assert len(likes) == len({t.release_key for t in likes}) == 5
    assert album[0] in likes


def test_expanded_input_reserves_distinct_neutral_releases_before_filling_the_snapshot() -> None:
    likes = [_track(i, liked=True) for i in range(100)]
    compilation = [
        replace(_track(100 + i, artist=str(i), release="same"), favorites_play_age_ms=1)
        for i in range(1200)
    ]
    # All rare alternatives fall after the 1,200 first artist turns.
    other = [_track(1300 + i, artist=str(i), release=str(i)) for i in range(60)]
    chosen = balanced_library(
        likes + compilation + other, seed=7, page_size=50, limit=1024, expanded=True
    )
    assert sum(t.preference == "LIKED" for t in chosen) == 64
    page = _page(list(chosen), 50)
    assert len(page) == 50
    assert sum(t.preference == "LIKED" for t in page) == 5
    assert sum(t.release_key == "same" for t in page) == 1


def test_queued_likes_are_only_context_and_never_fill_missing_performers() -> None:
    likes = [_track(i, liked=True) for i in range(10)]
    others = [_track(i, release="same") for i in range(10, 40)] + [
        _track(i, artist="same") for i in range(40, 80)
    ]
    queued = frozenset(t.recording_id for t in likes[:2])
    chosen = balanced_library(
        likes + others, seed=7, page_size=10, limit=10, queued=queued, expanded=True
    )
    assert queued.isdisjoint(t.recording_id for t in chosen)
    assert sum(t.preference == "LIKED" for t in chosen) == 7
    assert len(_page(list(chosen), 10)) == 10
    spare = balanced_library(likes, seed=7, page_size=8, limit=9, queued=queued, expanded=True)
    assert len(spare) == 9
    assert len(queued.intersection(t.recording_id for t in spare)) == 1


def test_large_page_can_need_more_than_the_snapshot_like_reserve() -> None:
    likes = [_track(i, liked=True) for i in range(100)]
    compilation = [_track(i, release="same") for i in range(100, 1200)]
    chosen = balanced_library(likes + compilation, seed=7, page_size=100, limit=1024, expanded=True)
    page = _page(list(chosen), 100)
    assert len(page) == 100
    assert sum(t.preference == "LIKED" for t in page) == 99


@pytest.mark.parametrize(("limit", "budget"), [(1, 1), (4, 1), (7, 2), (20, 5), (50, 5), (100, 5)])
def test_page_like_budget_applies_to_the_entire_buffer(limit: int, budget: int) -> None:
    likes = [_track(i, liked=True) for i in range(64)]
    neutral = [_track(i) for i in range(100, 200)]
    assert _page(likes + neutral, limit) == likes[:budget] + neutral[: limit - budget]


def test_page_budget_does_not_promote_low_ranked_likes() -> None:
    tracks = [_track(i, liked=i >= 20) for i in range(30)]
    assert _page(tracks, 20) == tracks[:20]


def test_short_neutral_pool_only_relaxes_likes_and_preserves_input_order() -> None:
    likes = [_track(i, liked=True) for i in range(10)]
    same = [_track(i, artist="group") for i in range(10, 30)]
    album = [_track(i, release="album") for i in range(30, 50)]
    assert _page(likes + same + album, 10) == likes[:7] + same[:2] + album[:1]
    custom = replace(PIPELINE, max_artist_repeat=1, max_release_repeat=2)
    assert _page(likes + same + album, 10, custom) == likes[:7] + same[:1] + album[:2]
    assert _page(same + album, 10) == same[:2] + album[:1]


def test_replace_conflicting_head_instead_of_shortening_page_or_spending_extra_likes() -> None:
    tracks = [
        _track(1, liked=True, artist="A", release="X"),
        _track(2, artist="A", release="Y"),
        _track(3, artist="A", release="Z"),
        _track(4, artist="B", release="X"),
        _track(5, liked=True),
    ]
    assert _page(tracks, 3) == tracks[1:4]
    assert _page(tracks[:4], 3) == tracks[1:4]
    chosen = balanced_library(tracks[:4], seed=2, page_size=3, limit=3, expanded=True)
    assert list(chosen) == tracks[1:4]


def test_likes_only_never_break_artist_or_release_limits() -> None:
    tracks = [_track(i, liked=True, artist=str(i // 5), release=str(i % 3)) for i in range(15)]
    selected = _page(tracks, 10)
    assert len(selected) == len({t.release_key for t in selected}) == 3
    assert max(Counter(t.diversity_artist_key for t in selected).values()) <= 2

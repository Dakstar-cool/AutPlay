"""Independent like ceilings and shared artist/release limits in reranker 5."""

from collections import Counter
from dataclasses import replace
from itertools import pairwise
from uuid import UUID

import pytest
from autplay.application.recommendation_selection import (
    rotate_opening,
    select_diverse_page,
    spread_continuation,
)
from autplay.domain.recommendations import (
    Candidate,
    ComponentVersionRef,
    PipelineDefinition,
    ScoredCandidate,
    SnapshotTrack,
)

RERANKER = ComponentVersionRef("deterministic-diversity-reranker", "reranker", "5", "a" * 64)
CPU = PipelineDefinition("cpu-baseline", "9", "test", "b" * 64, (RERANKER,), ())


def _item(
    index: int, *, liked: bool = False, artist: str | None = None, release: str | None = None
) -> ScoredCandidate:
    track = SnapshotTrack(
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
    return ScoredCandidate(Candidate(track, ()), float(-index), ())


def _page(
    items: list[ScoredCandidate], limit: int, pipeline: PipelineDefinition = CPU
) -> list[ScoredCandidate]:
    page = select_diverse_page(items, limit=limit, pipeline=pipeline)
    tracks = [item.candidate.track for item in page]
    artists = Counter(t.diversity_artist_key or t.artist_key for t in tracks)
    releases = Counter(t.release_key for t in tracks if t.release_key is not None)
    assert len(page) == len({t.recording_id for t in tracks}) <= limit
    assert max(artists.values(), default=0) <= pipeline.max_artist_repeat
    assert max(releases.values(), default=0) <= pipeline.max_release_repeat
    return page


def _likes(items: list[ScoredCandidate]) -> int:
    return sum(t.candidate.track.preference == "LIKED" for t in items)


def test_spaced_continuation_keeps_the_opening_and_the_two_ranked_groups() -> None:
    items = [_item(i, liked=i < 13) for i in range(50)]
    chosen = _page(items, 50)
    for seed in range(100):
        ranked = rotate_opening(chosen, seed=seed)
        spaced = spread_continuation(ranked)
        assert spaced[:20] == ranked[:20]
        assert sorted(spaced[20:], key=lambda x: -x.score) == ranked[20:]
        likes = [i for i, t in enumerate(spaced) if t.candidate.track.preference == "LIKED"]
        assert len(likes) == 13
        assert all(b - a in (3, 4) for a, b in pairwise(likes))
        for preference in ("LIKED", "NEUTRAL"):
            assert [x for x in spaced[20:] if x.candidate.track.preference == preference] == [
                x for x in ranked[20:] if x.candidate.track.preference == preference
            ]


@pytest.mark.parametrize("extra", [0, 1, 2, 5, 30, 80])
def test_spaced_continuation_handles_short_or_one_sided_queues(extra: int) -> None:
    for likes in range(extra + 1):
        items = [_item(i, liked=20 <= i < 20 + likes) for i in range(20 + extra)]
        result = spread_continuation(items)
        assert result[:20] == items[:20]
        assert sorted(result, key=lambda x: -x.score) == items


@pytest.mark.parametrize(
    ("limit", "first", "later"),
    [
        (1, 1, 0),
        (7, 2, 0),
        (20, 5, 0),
        (21, 5, 1),
        (24, 5, 1),
        (25, 5, 2),
        (50, 5, 8),
        (100, 5, 20),
    ],
)
def test_strong_likes_skipped_in_opening_can_lead_the_buffer(
    limit: int, first: int, later: int
) -> None:
    likes = [_item(i, liked=True) for i in range(64)]
    others = [_item(i) for i in range(64, 164)]
    page = _page(likes + others, limit)
    opening_neutrals = min(20, limit) - first
    assert page[:20] == likes[:first] + others[:opening_neutrals]
    assert (
        page[20:] == likes[first : first + later] + others[opening_neutrals : limit - first - later]
    )


def test_unused_opening_allowance_is_not_carried_over_or_forced_into_either_segment() -> None:
    head = [_item(i) for i in range(20)]
    likes = [_item(i, liked=True) for i in range(20, 40)]
    others = [_item(i) for i in range(40, 100)]
    assert _page(head + likes + others, 50) == head + likes[:8] + others[:22]
    assert _page([*others, _item(100, liked=True)], 50) == others[:50]


def test_an_opening_release_and_artist_stay_occupied_when_skipped_likes_return() -> None:
    first = [_item(i, liked=True, artist="A" if i < 2 else None) for i in range(5)]
    blocked = [_item(5, liked=True, release="X"), _item(6, liked=True, artist="A")]
    later = [_item(i, liked=True) for i in range(7, 15)]
    others = [_item(15, release="X")] + [_item(i) for i in range(16, 70)]
    items = first + blocked + later + others
    page = _page(items, 50)
    assert page[:20] == _page(items, 20) == first + others[:15]
    assert page[20:] == later + others[15:37]
    assert _page([items[0], *items, *items], 50) == page


def test_cross_segment_recovery_can_replace_an_opening_track_to_fill_the_page() -> None:
    common = [_item(i) for i in range(19)]
    blocked = _item(19, liked=True, artist="A", release="X")
    rest = [
        _item(20, artist="A", release="Y"),
        _item(21, artist="A", release="Z"),
        _item(22, artist="B", release="X"),
    ]
    assert _page([*common, blocked, *rest], 22) == common + rest


@pytest.mark.parametrize(
    ("neutral", "first", "later"), [(37, 5, 8), (36, 5, 9), (14, 6, 30), (0, 20, 30)]
)
def test_only_relax_likes_as_needed_to_fill_a_sparse_library(
    neutral: int, first: int, later: int
) -> None:
    likes = [_item(i, liked=True) for i in range(50)]
    others = [_item(i) for i in range(50, 50 + neutral)]
    page = _page(likes + others, 50)
    assert len(page) == 50
    assert (_likes(page[:20]), _likes(page[20:])) == (first, later)


def test_hard_artist_limit_can_shorten_the_actual_opening() -> None:
    items = [_item(i, liked=i < 8, artist=str(i % 4)) for i in range(16)]
    page = _page(items, 50)
    assert len(page) == 8
    assert _likes(page) == 2


def test_recovery_keeps_both_ceilings_when_the_only_likes_are_low_ranked() -> None:
    items = [_item(i, liked=i >= 20) for i in range(23)]
    page = _page(items, 23)
    assert len(page) == 23
    assert (_likes(page[:20]), _likes(page[20:])) == (2, 1)


def test_component_version_controls_segment_policy_for_serving_and_shadow() -> None:
    items = [_item(i, liked=i < 16) for i in range(80)]
    shadow = replace(CPU, pipeline_key="sona-lite-shadow", lifecycle_status="SHADOW")
    assert _page(items, 50, shadow) == _page(items, 50)
    for version in ("3", "4"):
        previous = replace(CPU, components=(replace(RERANKER, version=version),))
        assert _page(items, 50, previous) == items[:5] + items[16:61]

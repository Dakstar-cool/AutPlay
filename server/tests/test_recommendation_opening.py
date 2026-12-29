"""Seeded opening order after selection and the hard diversity limits."""

from uuid import UUID

import pytest
from autplay.application.recommendation_selection import rotate_opening
from autplay.domain.recommendations import Candidate, ScoredCandidate, SnapshotTrack


def _item(rank: int, *, liked: bool, artist: int) -> ScoredCandidate:
    track = SnapshotTrack(
        recording_id=UUID(int=rank),
        user_track_ref_id=None,
        artist_key=f"credit-{rank}",
        diversity_artist_key=f"performer-{artist}",
        release_key=f"release-{rank}",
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
    return ScoredCandidate(Candidate(track, ()), 2.0 - rank / 100, ("BASELINE_AFFINITY",))


def _liked(item: ScoredCandidate) -> bool:
    return item.candidate.track.preference == "LIKED"


def _performers(page: list[ScoredCandidate]) -> set[str | None]:
    return {item.candidate.track.diversity_artist_key for item in page}


def test_five_favorites_change_phase_and_keep_the_same_twenty_and_tail() -> None:
    original = tuple(_item(i, liked=i < 5, artist=i) for i in range(50))
    phases: set[int] = set()
    starts: set[UUID] = set()
    for seed in range(100):
        page = rotate_opening(original, seed=seed)
        assert page == rotate_opening(original, seed=seed)
        assert sorted(page[:20], key=lambda item: -item.score) == list(original[:20])
        assert page[20:] == list(original[20:])
        positions = [i for i, item in enumerate(page[:20]) if _liked(item)]
        assert positions == list(range(positions[0], 20, 4))
        assert sum(_liked(item) for item in page[:7]) <= 2
        phases.add(positions[0])
        starts.add(page[0].candidate.recording_id)
    assert phases == {0, 1, 2, 3}
    assert len(starts) >= 15


def test_first_seven_reserve_shared_performers_for_remaining_likes() -> None:
    # Three liked performers also appear with other credits in the neutral lane.
    # Consuming all of them early could force a repeat at the next liked slot.
    groups = [0, 0, 1, 2, 3, 1, 2, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9]
    original = [_item(i, liked=i < 5, artist=a) for i, a in enumerate(groups)]
    for seed in range(-50, 50):
        page = rotate_opening(original, seed=seed)
        assert len(_performers(page[:7])) == 7
        assert 1 <= sum(_liked(item) for item in page[:7]) <= 2
        assert all(_liked(page[i]) == _liked(page[i + 4]) for i in range(16))
    assert original == sorted(original, key=lambda item: -item.score)


def test_short_opening_can_trade_a_slot_when_only_other_artists_are_available() -> None:
    # Two liked cuts of one performer and six different neutral artists.
    original = [_item(i, liked=i < 2, artist=max(1, i)) for i in range(8)]
    for seed in range(32):
        page = rotate_opening(original, seed=seed)
        assert len(_performers(page[:7])) == 7
        assert sum(_liked(item) for item in page[:7]) == 1
        assert _liked(page[-1])


@pytest.mark.parametrize(
    ("size", "likes"), [(0, 0), (1, 1), (2, 0), (6, 5), (9, 1), (20, 19), (20, 20)]
)
def test_sparse_and_one_sided_pages_preserve_every_candidate(size: int, likes: int) -> None:
    original = [_item(i, liked=i < likes, artist=i // 2) for i in range(size)]
    for seed in (-(2**31), 0, 2**31 - 1):
        page = rotate_opening(original, seed=seed)
        assert sorted(page, key=lambda item: -item.score) == original
        assert len(_performers(page[:7])) == min(7, len(_performers(original)))


def test_higher_ranks_are_favored_without_a_permanent_first_song() -> None:
    original = [_item(i, liked=False, artist=i) for i in range(20)]
    starts = [rotate_opening(original, seed=seed)[0] for seed in range(200)]
    assert sum(item in original[:10] for item in starts) > len(starts) * 0.55
    assert any(item in original[-5:] for item in starts)
    assert len({item.candidate.recording_id for item in starts}) >= 15

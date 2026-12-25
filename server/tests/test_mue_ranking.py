"""No listeners, inference, or P11 dependencies needed."""

from dataclasses import replace

import pytest

from autplay.application.mue_ranking import WaveRecording, rank_wave
from autplay.application.mue_shadow import MusicShadowPolicy

POLICY = MusicShadowPolicy(
    b"x" * 32,
    "priority",
    (("happy", 0.4), ("party", 0.4), ("g.pop", 0.5)),
    (
        ("mix", ("happy", "party", "g.pop")),
        ("mood", ("happy", "party")),
        ("genre", ("g.pop",)),
    ),
)


def song(number: int, happy: float, party: float, pop: float) -> WaveRecording:
    audio = bytes([number]) * 32
    return WaveRecording(
        POLICY.compare(
            expected_audio_sha256=audio,
            input_sha256=audio,
            model_sha256=POLICY.model_sha256,
            profile=POLICY.profile,
            scores=(("happy", happy), ("party", party), ("g.pop", pop)),
        ),
        str(number),
        (("happy", 0b11110), ("party", 0b01101)),
    )


def test_rank_uses_full_catalogue_and_preserves_thresholds() -> None:
    a = song(1, 0.4, 0.4, 1)
    b = song(2, 0.9, 0.9, 0.5)
    outside = song(3, 0.5, 0.5, 0.49)
    head, tail = rank_wave(POLICY, "mix", (a, outside, b))
    assert head.artist_group == "2" and tail.artist_group == "1"
    assert head.score == pytest.approx((45 * 5 / 6 + 20 * 0.5) / 65)
    assert head.joint_fifths == 2
    assert rank_wave(POLICY, "mix", (b, a, outside)) == (head, tail)
    assert rank_wave(POLICY, "mix", (outside,)) == ()
    assert rank_wave(POLICY, "mix", ()) == ()


def test_ties_and_genre_free_rule() -> None:
    a = song(1, 0.8, 0.5, 0.6)
    b = song(2, 0.5, 0.8, 1)
    pair = rank_wave(POLICY, "mood", (b, a))
    assert [x.artist_group for x in pair] == ["1", "2"]
    assert [x.score for x in pair] == [0.5, 0.5]
    assert rank_wave(POLICY, "mix", (a, b))[0].artist_group == "2"
    assert rank_wave(POLICY, "mood", (replace(a, support=()),))[0].joint_fifths is None


def test_removed_decisions_are_never_revived() -> None:
    a = song(1, 0.8, 0.9, 1)
    filtered = replace(POLICY, filter_sha256=b"f" * 32, removable=("mix",))
    music = filtered.compare(
        expected_audio_sha256=a.music.audio_sha256,
        input_sha256=a.music.audio_sha256,
        model_sha256=filtered.model_sha256,
        profile=filtered.profile,
        filter_sha256=filtered.filter_sha256,
        scores=a.music.scores,
        removed=("mix",),
    )
    assert rank_wave(filtered, "mix", (replace(a, music=music),)) == ()


def test_bad_inputs() -> None:
    a = song(1, 0.8, 0.8, 0.8)
    for pool in (
        (a, a),
        (replace(a, artist_group=" "),),
        (replace(a, support=(("happy", 32),)),),
        (replace(a, support=(("happy", 1), ("happy", 3))),),
    ):
        with pytest.raises(ValueError):
            rank_wave(POLICY, "mix", pool)
    with pytest.raises(ValueError, match="policies"):
        rank_wave(replace(POLICY, profile="guard4"), "mix", (a,))
    for name in ("unknown", "genre"):
        with pytest.raises(ValueError):
            rank_wave(POLICY, name, (a,))

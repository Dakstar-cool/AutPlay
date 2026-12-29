"""M04 scoring policy using fixed test scores, without ML dependencies."""

import pytest
from autplay.domain.playlist_themes import (
    EXAMPLES,
    GENRE_THEMES,
    THEMES,
    Evidence,
    classify,
    title_allowed,
    track_tags,
)


def votes(**values: float) -> list[float]:
    return [values.get(key, 0.79) for key, _ in EXAMPLES]


@pytest.mark.parametrize(
    "title",
    ["", "💪", "123", "Мои любимые", "Избранное 2025", "Не для бега", "without jazz"],  # noqa: RUF001
)
def test_inconclusive_or_negative_title_cannot_trigger_a_vote(title: str) -> None:
    assert not title_allowed(title)
    assert not classify(Evidence(title, 2, {"jazz": 2}), votes(jazz=0.98))


def test_ambiguous_titles_require_matching_majority_of_distinct_tracks() -> None:
    scores = votes(sad=0.87, aggressive=0.87)
    for count in ({}, {"sad": 1}, {"sad": 2}, {"rock": 4}):
        assert classify(Evidence("Убиться", 4, count), scores) == {}
    assert classify(Evidence("Убиться", 4, {"sad": 3}), scores) == {
        "sad": pytest.approx(0.7125, abs=0.001)
    }
    assert classify(Evidence("Убиться", 4, {"aggressive": 4}), scores) == {"aggressive": 0.8}


def test_typo_repair_and_semantic_match_are_weaker_than_explicit_choice() -> None:
    assert classify(Evidence("Тренеровка", 1, {}), votes()) == {"workout": 0.8}
    assert classify(Evidence("Качалочка", 3, {}), votes(workout=0.95)) == {"workout": 0.85}
    assert classify(Evidence("Качалочка", 0, {}), votes(workout=0.95)) == {}
    assert not classify(Evidence("?? дом", 2, {}), votes(_=0.96, calm=0.95))


def test_one_vote_per_track_and_category() -> None:
    assert track_tags(
        genres=["ДЖАЗ", "Jazz", "hip_hop", "R&B"], moods=["LOVE", "zzz"], activities=["running"]
    ) == {
        "jazz",
        "hip_hop",
        "tag:r&b",
        "running",
        "romance",
    }
    assert {k for k, _ in EXAMPLES if k != "_"} == THEMES
    assert track_tags(genres=list(GENRE_THEMES), moods=[], activities=[]) == GENRE_THEMES
    for key in THEMES - GENRE_THEMES:
        assert track_tags(genres=[], moods=[key], activities=[key]) == {key}
    assert track_tags(
        genres=["genre:rock", "other:rnb", "dance music"], moods=[], activities=[]
    ) == {
        "rock",
        "tag:r&b",
        "tag:dance",
    }


def test_genres_and_sound_are_separate_even_with_identical_words() -> None:
    assert track_tags(genres=[], moods=["electronic", "rock"], activities=["pop"]) == set()
    assert track_tags(
        genres=["g.electronic", "Rock", "g.hiphop", "dance", "sad"],
        moods=["electronic", "sad"],
        activities=["dance", "sad"],
    ) == {"electronic", "rock", "hip_hop", "tag:dance", "dance", "sad"}
    assert track_tags(genres=["calm"], moods=["genre:rock"], activities=["g.metal"]) == set()
    assert track_tags(genres=None, moods=[None, {}, "a" * 101], activities="rock") == set()


def test_nightly_projection_counts_a_genre_only_from_the_genre_field() -> None:
    from unittest.mock import Mock
    from uuid import uuid4

    from autplay.adapters.postgresql.playlist_themes import _inputs

    session = Mock()
    key, refs = uuid4(), [uuid4(), uuid4()]
    scores = [0.87 if k == "electronic" else 0.85 for k, _ in EXAMPLES]
    session.execute.return_value = [(key, ref, None, False, [], ["electronic"], []) for ref in refs]
    sound, signature, digest = _inputs(session, {key: "Synths"})[key]
    assert sound.counts == {}
    assert classify(sound, scores) == {}
    session.execute.return_value = [
        (key, ref, None, False, ["electronic", "EDM"], ["electronic"], []) for ref in refs
    ]
    genre, same_signature, new_digest = _inputs(session, {key: "Synths"})[key]
    assert genre.counts == {"electronic": 2}
    assert classify(genre, scores) == {"electronic": 0.8}
    assert same_signature == signature
    assert new_digest != digest
    recording = uuid4()
    session.execute.return_value = [
        (key, ref, recording, False, ["electronic", "EDM"], [], []) for ref in refs
    ]
    duplicate, original_signature, revised = _inputs(session, {key: "Synths"})[key]
    assert duplicate.tracks == 1 and duplicate.counts == {"electronic": 1}
    assert original_signature == signature and revised != new_digest
    assert classify(duplicate, scores) == {}

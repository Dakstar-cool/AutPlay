"""Offline music projection tests: no model, database or credentials required."""

from dataclasses import replace
from math import inf, nan

import pytest

from autplay.application.mue_shadow import MusicShadow, MusicShadowPolicy, Scores
from autplay.domain.enrichment import MAX_TAGS, validate_tag_scores

AUDIO = b"a" * 32
MODEL = b"m" * 32
FILTER = b"f" * 32
SCORES: Scores = (("dance", 0.5), ("genre", 0.8), ("calm", 0.2))
POLICY = MusicShadowPolicy(
    MODEL,
    "priority",
    (("dance", 0.5), ("genre", 0.3), ("calm", 0.6)),
    (("single", ("dance",)), ("pair", ("dance", "genre")), ("quiet", ("calm", "genre"))),
    FILTER,
    ("pair", "quiet"),
)


def project(
    policy: MusicShadowPolicy = POLICY,
    scores: Scores = SCORES,
    removed: tuple[str, ...] = (),
) -> MusicShadow:
    return policy.compare(
        expected_audio_sha256=AUDIO,
        input_sha256=AUDIO,
        model_sha256=MODEL,
        profile="priority",
        filter_sha256=FILTER,
        scores=scores,
        removed=removed,
    )


def test_removing_a_wave_preserves_all_scores_and_base_decisions() -> None:
    base = project()
    changed = project(removed=("pair",))
    assert base.waves == changed.waves == ("single", "pair")
    assert base.tags == changed.tags == SCORES[:2]
    assert changed.scores == base.scores == SCORES
    validate_tag_scores(changed.tags)
    assert changed.candidate_waves == ("single",) and changed.removed == ("pair",)
    assert base == project() and base.removed == ()


@pytest.mark.parametrize("removed", [("unknown",), ("single",), ("pair", "pair"), ("quiet",)])
def test_no_extra_or_inactive_removals(removed: tuple[str, ...]) -> None:
    with pytest.raises(ValueError, match="wave removal"):
        project(removed=removed)


@pytest.mark.parametrize(
    "values",
    [
        SCORES[:2],
        SCORES[::-1],
        SCORES + SCORES,
        (("dance", nan), *SCORES[1:]),
        (("dance", inf), *SCORES[1:]),
        (("dance", 1.01), *SCORES[1:]),
        (("dance", True), *SCORES[1:]),
    ],
)
def test_scores_and_order_must_match(values: Scores) -> None:
    with pytest.raises(ValueError):
        project(scores=values)


def test_variant_and_model_must_match() -> None:
    with pytest.raises(ValueError, match="input mismatch"):
        POLICY.compare(
            expected_audio_sha256=b"b" * 32,
            input_sha256=AUDIO,
            model_sha256=MODEL,
            profile="priority",
            filter_sha256=FILTER,
            scores=SCORES,
        )
    for policy in (
        replace(POLICY, model_sha256=AUDIO),
        replace(POLICY, profile="guard4"),
        replace(POLICY, filter_sha256=MODEL),
    ):
        with pytest.raises(ValueError, match="input mismatch"):
            project(policy)


def test_version_and_schema() -> None:
    assert POLICY.identity != replace(POLICY, thresholds=SCORES).identity
    assert POLICY.identity != replace(POLICY, removable=("quiet",)).identity
    assert POLICY.identity != replace(POLICY, terms=POLICY.terms[::-1]).identity
    with pytest.raises(ValueError):
        replace(POLICY, terms=(*POLICY.terms, ("oops", ("missing",))))
    with pytest.raises(ValueError):
        replace(POLICY, terms=POLICY.terms * 2)
    with pytest.raises(ValueError):
        replace(POLICY, filter_sha256=None)
    with pytest.raises(ValueError):
        replace(POLICY, removable=("unknown",))


def test_no_truncation_at_five_and_p12_bound() -> None:
    many = tuple((str(i), 0.4) for i in range(MAX_TAGS))
    policy = MusicShadowPolicy(MODEL, "guard4", many, (("all", tuple(dict(many))),))
    result = policy.compare(
        expected_audio_sha256=AUDIO,
        input_sha256=AUDIO,
        model_sha256=MODEL,
        profile="guard4",
        scores=many,
    )
    assert result.tags == many and result.candidate_waves == ("all",)
    with pytest.raises(ValueError, match="bounded"):
        replace(policy, thresholds=(*many, ("extra", 0.1)))

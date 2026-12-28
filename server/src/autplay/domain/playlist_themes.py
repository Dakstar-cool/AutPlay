"""M04. Compare a title with public examples. Never train on personal playlists."""

import re
import unicodedata
from collections import Counter
from dataclasses import dataclass
from difflib import SequenceMatcher
from hashlib import sha256
from pathlib import Path

_CORPUS = Path(__file__).with_name("playlist_examples.tsv").read_text("utf-8")
MODEL_VERSION = "e5-small-614241f-fp32-v1:" + sha256(_CORPUS.encode()).hexdigest()
_NEGATIONS = {"не", "без", "кроме", "нет", "no", "not", "except", "without"}


def normalize(value: str) -> str:
    text = unicodedata.normalize("NFKC", value).casefold().replace("ё", "\u0435")
    return " ".join(re.findall(r"[^\W_]+(?:&[^\W_]+)*", text))


def _vocabulary() -> tuple[dict[str, str], list[tuple[str, str]]]:
    tags: dict[str, str] = {}
    examples: list[tuple[str, str]] = []
    for line in _CORPUS.splitlines()[1:]:
        key, words, phrases = line.split("\t")
        for word in words.split("|"):
            tags[normalize(word)] = key
        examples.extend((key, phrase) for phrase in phrases.split("|"))
    return tags, examples


TAGS, EXAMPLES = _vocabulary()
THEMES = frozenset(TAGS.values()) - {"_"}
GENRE_THEMES = frozenset({"rock", "pop", "hip_hop", "electronic", "classical", "jazz"}) | {
    key for key in THEMES if key.startswith("tag:")
}
_FUZZY = {
    word: key for word, key in TAGS.items() if len(word) >= 7 and " " not in word and key != "_"
}


@dataclass(frozen=True)
class Evidence:
    title: str
    tracks: int
    counts: dict[str, int]


def track_tags(*, genres: object, moods: object, activities: object) -> set[str]:
    """Keep the field of origin. Electronic sound is not a vote for electronic music."""
    tags: set[str] = set()
    for values, genre_field in ((genres, True), (moods, False), (activities, False)):
        if not isinstance(values, list):
            continue
        for raw in values[:32]:
            if not isinstance(raw, str) or len(raw) > 100:
                continue
            token = raw.strip().casefold()
            if genre_field:
                token = token.removeprefix("genre:").removeprefix("other:").removeprefix("g.")
                token = {"dance": "tag:dance", "hiphop": "hip_hop"}.get(token, token)
            key = token if token in THEMES else TAGS.get(normalize(token))
            if key and key in THEMES and (key in GENRE_THEMES) == genre_field:
                tags.add(key)
    return tags


def title_allowed(title: str) -> bool:
    value = normalize(title)
    words = value.split()
    return (
        any(c.isalpha() for c in value)
        and not _NEGATIONS.intersection(words)
        and TAGS.get(" ".join(w for w in words if not w.isdigit())) != "_"
    )


def classify(data: Evidence, similarities: list[float]) -> dict[str, float]:
    if not data.tracks or not title_allowed(data.title):
        return {}
    scores: dict[str, float] = {}
    for (theme, _), score in zip(EXAMPLES, similarities, strict=True):
        scores[theme] = max(score, scores.get(theme, 0.0))
    best, second = sorted(scores, key=lambda k: -scores[k])[:2]
    if best == "_":
        return {}
    results: dict[str, float] = {}
    # Repair one typo only if it resolves to an unambiguous known word.
    for word in normalize(data.title).split():
        if word in TAGS or not 6 <= len(word) <= 32:
            continue
        close = {
            key
            for tag, key in _FUZZY.items()
            if abs(len(tag) - len(word)) <= 1 and SequenceMatcher(None, tag, word).ratio() >= 0.88
        }
        if len(close) == 1:
            results[close.pop()] = 0.8
    # E5 cosine scores cluster tightly. Require separation as well as an absolute floor.
    margin = scores[best] - scores[second]
    if (
        (scores[best] >= 0.905 and margin >= 0.004)
        or (scores[best] >= 0.895 and margin >= 0.006)
        or (scores[best] >= 0.875 and margin >= 0.030)
    ):
        results[best] = max(results.get(best, 0), min(0.85, 0.60 + margin * 4))
    # A single track, a repeated entry or an unrelated majority cannot invent a theme.
    for key, count in Counter(data.counts).most_common():
        if key not in THEMES or count < 2 or count / data.tracks < 0.6:
            continue
        if scores[key] >= 0.84 and scores[best] - scores[key] <= 0.035:
            results[key] = max(results.get(key, 0), 0.45 + 0.35 * count / data.tracks)
    return {
        key: round(results[key], 3) for key in sorted(results, key=lambda k: (-results[k], k))[:3]
    }

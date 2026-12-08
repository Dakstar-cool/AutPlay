# ruff: noqa: RUF001 -- Russian version labels and Unicode release punctuation.
"""Content rules shared with the independently packaged local acquisition worker."""

import re
import unicodedata

MAX_TRACK_SECONDS = 20 * 60

_LIVE = re.compile(
    r"\b(?:live\s+(?:at|from|in|on|version|session|recording|concert|performance)\b"
    r"|live\s*@|live\s+(?:19|20)\d{2}\b|recorded\s+live\b|in\s+concert\b|mtv\s+unplugged\b"
    r"|concert\s+(?:version|recording|performance|at|in)\b|лайф[\s-]+версия\b"
    r"|концерт(?:ный|ная|ное|ные|ной|ном|е|а)\b|концертник\b|концерт\s+в\b"
    r"|жив(?:ой звук|ое исполнение|ая запись)\b|живь[её]м\b|лайв(?:е|а)?\b"
    r"|en vivo\b|ao vivo\b|en concert\b)"
    r"|(?:^|[\[(|:]|\s[-–—]\s*)\s*(?:live|unplugged|концерт)"
    r"\s*(?:$|[\])|,:/\-–—]|\d{4}\b|acoustic\b)"
)
_NON_TRACK = re.compile(
    r"\b(?:full[\s-]+(?:movie|film|episode|album|lp|concert|session)|official\s+(?:teaser\s+)?trailer"
    r"|полный\s+(?:фильм|альбом|концерт)|фильм\s+целиком|все\s+серии|весь\s+альбом"
    r"|официальный трейлер|podcast|audiobook|подкаст|аудиокнига|интервью)\b"
    r"|[\[(]\s*(?:плейлист|playlist)\s*[\])]"
)
_EDITORIAL = re.compile(
    r"^(?:reaction|review|commentary|реакция|обзор)\s*[:|]"
    r"|\b(?:react(?:s|ing|ion)\s+to|reaction\s+video|watch[\s-]+along|first[\s-]+listen"
    r"|with\s+commentary|(?:audio|track[\s-]+by[\s-]+track|artist|director)\s+commentary"
    r"|album\s+(?:review|preview)|song\s+review|official\s+(?:preview|snippet|teaser)"
    r"|реакци[яию]\s+на|обзор\s+(?:трека|альбома|клипа)|с\s+комментари(?:ем|ями))\b"
    r"|(?:[\[(|:]|\s[-–—]\s)\s*"
    r"(?:reaction(?:\s+video)?|review|commentary|реакция|обзор)"
    r"\b(?=\s*(?:[!?.]*\s*(?:$|[\])|:–—-])|(?:by|with)\s+))"
    r"|(?:[\[(|:]|\s[-–—]\s)\s*(?:preview|teaser|snippet)\s*(?:$|[\])|])"
    r"|\breaction\s*\(\s*foow\s*\)"
)


def _normalized_labels(labels: tuple[object, ...]) -> list[str]:
    return [
        " ".join(unicodedata.normalize("NFKC", s).casefold().split())
        for s in labels
        if isinstance(s, str)
    ]


def _is_non_track(label: str) -> bool:
    return bool(_NON_TRACK.search(label) or _EDITORIAL.search(label))


def has_non_track_label(*labels: object) -> bool:
    return any(map(_is_non_track, _normalized_labels(labels)))


def track_review_reasons(
    seconds: float, *labels: object, released_performance: bool = False
) -> tuple[str, ...]:
    reasons = []
    if not 0 < seconds <= MAX_TRACK_SECONDS:
        reasons.append("duration_outside_track_limit")
    texts = _normalized_labels(labels)
    if not released_performance and any(_LIVE.search(s) for s in texts):
        reasons.append("live_performance_label")
    if any(map(_is_non_track, texts)):
        reasons.append("non_track_label")
    return tuple(reasons)

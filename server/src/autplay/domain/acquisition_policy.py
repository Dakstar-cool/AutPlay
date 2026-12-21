# ruff: noqa: RUF001 -- Russian version labels and Unicode release punctuation.
"""Content rules shared with the independently packaged local acquisition worker."""

import re
import unicodedata

MAX_TRACK_SECONDS = 20 * 60
MAX_REFERENCE_SECONDS = 2 * 60 * 60
REFERENCE_TOLERANCE = 2.0
_LONG_COMPILATION = re.compile(
    r"\b(?:compilation|greatest\s+hits|best\s+of|songs?\s+collection|non[\s-]*stop\s+mix"
    r"|dj\s+set|playlist|сборник\w*|лучшие\s+(?:песни|хиты)|плейлист|микс\s+песен"
    r"|on\s+repeat|loop(?:ed)?|зациклен\w*|на\s+повторе)\b"
)


def track_duration_allowed(seconds: float, reference: object = None) -> bool:
    """Only an independently supplied duration can extend the usual limit."""
    if 0 < seconds <= MAX_TRACK_SECONDS:
        return True
    return (
        seconds > MAX_TRACK_SECONDS
        and isinstance(reference, (int, float))
        and not isinstance(reference, bool)
        and 0 < reference <= MAX_REFERENCE_SECONDS
        and abs(seconds - reference) <= REFERENCE_TOLERANCE
    )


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


_VERSION_GROUPS = (
    r"covers?|кавер\w*",
    r"tribute|трибьют\w*",
    r"remix(?:es)?|ремикс\w*",
    r"karaoke|караоке|минусовк\w*",
    r"acoustic|unplugged|акустич\w*",
    r"instrumentals?|инструментал\w*",
    r"spee?d\s*up|nightcore|ускоренн\w*",
    r"slowed|slow\s*down|замедленн\w*",
    r"demo|демо",
    r"remaster(?:ed)?|ремастер\w*",
    r"radio\s+edit",
    r"extended",
    r"mono",
    r"stereo",
)


def album_edit_conflict(album: object, title: str, requested_album: str | None = None) -> bool:
    """An unrequested edit may be labelled only on the source album."""
    if not isinstance(album, str) or not album:
        return False

    def markers(label: str) -> set[str]:
        folded = unicodedata.normalize("NFKC", label).casefold().replace("ё", "е")
        words = re.sub(r"[\W_]+", " ", folded)
        found = {group for group in _VERSION_GROUPS if re.search(rf"\b(?:{group})\b", words)}
        if _LIVE.search(folded):
            found.add("live")
        return found

    return bool(markers(album) - markers(title) - markers(requested_album or ""))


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
    seconds: float, *labels: object, released_performance: bool = False, reference: object = None
) -> tuple[str, ...]:
    reasons = []
    if not track_duration_allowed(seconds, reference):
        reasons.append("duration_outside_track_limit")
    texts = _normalized_labels(labels)
    if not released_performance and any(_LIVE.search(s) for s in texts):
        reasons.append("live_performance_label")
    if any(map(_is_non_track, texts)) or (
        seconds > MAX_TRACK_SECONDS and any(_LONG_COMPILATION.search(s) for s in texts)
    ):
        reasons.append("non_track_label")
    return tuple(reasons)

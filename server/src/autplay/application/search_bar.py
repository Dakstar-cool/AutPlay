"""Combine interactive track results without altering catalogue or enrichment policy."""

from concurrent.futures import ThreadPoolExecutor
from statistics import median_low
from typing import Any

from autplay.adapters.internet_music import InternetMusicProvider
from autplay.application.acquisition_control import DIRECT_HTTP_SOURCES
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.music_discovery import song_version, source_preference
from autplay.domain.music_search import MAX_INTERNET_TRACKS
from autplay.domain.music_variations import cover_evidence
from autplay.domain.track_metadata import normalized

LABELS = {
    "hitmo": "Hitmo",
    "zvyki": "Zvyki",
    "zvukofon": "Zvukofon",
    "lightaudio": "LightAudio",
    "morsmusic": "MorsMusic",
    "soundcloud": "SoundCloud",
    "jamendo": "Jamendo",
    "yt_dlp": "YouTube",
    "bandcamp": "Bandcamp",
    "yandex": "Яндекс Музыка",
}


type _Edition = tuple[str, str, frozenset[str]]
type _Durations = dict[str, set[int]]
_TOLERANCE_MS = 2000


def _reference(durations: _Durations, releases: set[int]) -> int | None:
    """Prefer a structured release. Break ambiguity only with independent catalogues."""
    options = releases or set().union(*durations.values())
    votes = {
        length: sum(
            any(abs(value - length) <= _TOLERANCE_MS for value in values)
            for values in durations.values()
        )
        for length in options
    }
    peak = max(votes.values(), default=0)
    if not releases and peak < 2:
        return None
    winners = sorted(length for length, count in votes.items() if count == peak)
    if not winners or winners[-1] - winners[0] > _TOLERANCE_MS:
        return None
    return median_low(winners)


def ranked_tracks(
    query: str, batches: dict[str, list[dict[str, Any]]], allowed: tuple[str, ...]
) -> list[dict[str, Any]]:
    candidates = []
    durations: dict[_Edition, _Durations] = {}
    releases: dict[_Edition, set[int]] = {}
    for source_index, source in enumerate(LABELS):
        if source not in allowed:
            continue
        preferred = source in ("hitmo", *DIRECT_HTTP_SOURCES)
        for position, row in enumerate(batches.get(source, [])[:MAX_INTERNET_TRACKS]):
            if not isinstance(row, dict):
                continue
            # Do not let a provider supply a request ID, URL, MBID, policy or agent command.
            item = AgentRecording.from_metadata(
                row.get("artist"),
                row.get("title"),
                row.get("duration_ms"),
                album=row.get("_album") if source == "yt_dlp" else None,
            )
            if item is None or any(
                not text.strip() or "://" in text for text in (item.title, item.artist)
            ):
                continue
            preference = source_preference(query, item.title, item.artist)
            edition: _Edition | None = None
            # Artist-only browsing and explicit requests for a different edit retain their order.
            if not preference[1] and not preference[2]:
                base, markers = song_version(item.title)
                artist, title = normalized(item.artist), normalized(base)
                if (
                    artist
                    and title
                    and not cover_evidence(
                        {"artist": item.artist, "title": item.title, "album": item.album}
                    )
                ):
                    edition = artist, title, markers
                    durations.setdefault(edition, {}).setdefault(source, set()).add(
                        item.duration_ms
                    )
                    if source == "jamendo" or (
                        source == "yt_dlp" and row.get("_linked") is True and item.album
                    ):
                        releases.setdefault(edition, set()).add(item.duration_ms)
            candidates.append(
                (preference, edition, position, preferred, source_index, source, item)
            )

    references = {
        key: _reference(values, releases.get(key, set())) for key, values in durations.items()
    }
    ranked = []
    requested = normalized(query)
    for preference, edition, position, preferred, source_index, source, item in candidates:
        length = references.get(edition) if edition is not None else None
        # This is ranking evidence only. Keep the actual duration, ID and edition of each result.
        tier, distance = 1, 0
        if length is not None:
            difference = abs(item.duration_ms - length)
            tier, distance = (0, 0) if difference <= _TOLERANCE_MS else (2, difference)
        group = 0 if tier == 0 else position // 3
        # A cover can put the whole query in its title while crediting a different artist.
        credit_match = requested == normalized(f"{item.artist} {item.title}")
        rank = (
            *preference,
            not credit_match,
            tier,
            distance,
            group,
            not preferred,
            position,
            source_index,
        )
        ranked.append((rank, source, item))

    results: list[dict[str, Any]] = []
    accepted: list[AgentRecording] = []
    for _, source, item in sorted(ranked, key=lambda row: row[0]):
        # Same spelling and recording tolerance only. Never collapse distinct named edits.
        if any(
            old.matches(item.artist, item.title, item.duration_ms)
            and (not old.album or not item.album or old.album == item.album)
            for old in accepted
        ):
            continue
        accepted.append(item)
        results.append({**item.candidate(), "_search_source": source})
        if len(results) >= MAX_INTERNET_TRACKS:
            break
    return results


def search_tracks(
    agent: SharedAcquisition,
    actor: Principal,
    query: str,
    youtube: InternetMusicProvider,
) -> list[dict[str, Any]] | None:
    """None means the installed agent still uses the original phone search."""
    status = agent.control.catalogue_status(agent.root)
    if not status.search_bar:
        return None
    if (
        not status.shared_ready
        or actor.user_id != agent.owner
        or actor.role is not AccountRole.OWNER
    ):
        return []
    allowed = status.authorized_sources
    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="search-bar") as pool:
        pending = pool.submit(agent.control.search_sources, actor, query, allowed)
        rows: list[dict[str, Any]] = []
        if "yt_dlp" in allowed:
            try:
                rows = youtube.search_interactive(query)
            except Exception:
                # The public catalogue can fail independently of the other sources.
                rows = []
        batches = pending.result()
    batches["yt_dlp"] = rows
    current = agent.control.catalogue_status(agent.root)
    if not current.shared_ready or not current.search_bar:
        return []
    return ranked_tracks(
        query, batches, tuple(s for s in allowed if s in current.authorized_sources)
    )

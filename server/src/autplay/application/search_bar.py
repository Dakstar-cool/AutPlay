"""Combine interactive track results without altering catalogue or enrichment policy."""

import re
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
    query: str,
    batches: dict[str, list[dict[str, Any]]],
    allowed: tuple[str, ...],
    *,
    for_display: bool = False,
) -> list[dict[str, Any]]:
    candidates = []
    credits: dict[str, set[str]] = {}
    spellings: dict[str, dict[str, set[str]]] = {}
    cover_albums: dict[tuple[str, str], str] = {}
    recordings: dict[tuple[str, str], set[str]] = {}
    songs: dict[str, set[str]] = {}
    pictures: dict[_Edition, list[tuple[str, str, AgentRecording]]] = {}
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
            by = normalized(item.artist)
            if not by or not normalized(item.title):
                continue
            if for_display:
                # Scrapers sometimes repeat the credit around the real song title.
                title = item.title
                prefix = re.match(r"^(.+?)\s+[-\u2013\u2014]\s+(.+)$", title)
                if prefix and normalized(prefix[1].replace("_", " ")) == by:
                    title = prefix[2].strip()
                suffix = re.match(r"^(.+?)\s+-=\s*(.+)$", title)
                if suffix and normalized(suffix[2]) == by:
                    title = suffix[1].strip()
                if title != item.title:
                    corrected = AgentRecording.from_metadata(
                        item.artist, title, item.duration_ms, album=item.album
                    )
                    if not corrected or not normalized(corrected.title):
                        continue
                    item = corrected
            credits.setdefault(by, set()).add(source)
            spellings.setdefault(item.artist.casefold(), {}).setdefault(item.artist, set()).add(
                source
            )
            recordings.setdefault((by, normalized(item.title)), set()).add(source)
            songs.setdefault(by, set()).add(normalized(item.title))
            ref = row.get("cover_ref")
            pattern = (
                r"(?:yt3|lh3):[a-zA-Z0-9_-]{20,240}" if source == "yt_dlp" else r"[0-9a-f]{64}"
            )
            if isinstance(ref, str) and re.fullmatch(pattern, ref):
                pictures.setdefault(_edition(item), []).append((source, ref, item))
                album_hint = row.get("cover_album")
                if (
                    source == "bandcamp"
                    and isinstance(album_hint, str)
                    and 1 <= len(album_hint) <= 300
                    and album_hint.isprintable()
                    and "://" not in album_hint
                ):
                    cover_albums[(item.request_id.hex, ref)] = album_hint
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
    # "Kevin" / "MacLeod" is a common scraper split. Require independent
    # whole-artist evidence and multiple titles before interpreting an artist query.
    by_artist = len(credits.get(requested, ())) >= 2 and len(songs.get(requested, ())) >= 2
    verified = {
        (artist, title)
        for (artist, title), sites in recordings.items()
        if len(sites) >= 2 and artist + " " + title == requested
    }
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
        if by_artist and credit_match and normalized(item.artist) != requested:
            continue
        if for_display and _miscredited_copy(item, recordings, verified, requested):
            continue
        rank = (
            by_artist and normalized(item.artist) != requested,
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
    displayed: set[_Edition] = set()
    for _, source, item in sorted(ranked, key=lambda row: row[0]):
        group_key = _edition(item)
        if for_display and group_key in displayed:
            continue
        # Same spelling and recording tolerance only. Never collapse distinct named edits.
        if any(
            old.matches(item.artist, item.title, item.duration_ms)
            and (not old.album or not item.album or old.album == item.album)
            for old in accepted
        ):
            continue
        accepted.append(item)
        displayed.add(group_key)
        results.append({**item.candidate(), "_search_source": source})
        if for_display:
            # Only change casing when independent sites agree. The selection ID is case-insensitive.
            variants = spellings[item.artist.casefold()]
            if len(variants) > 1:
                first, second = sorted(variants, key=lambda v: len(variants[v]), reverse=True)[:2]
                if len(variants[first]) > len(variants[second]):
                    results[-1]["artist"] = first
            refs: dict[str, str] = {}
            for site, handle, photo in sorted(
                pictures.get(group_key, ()), key=lambda p: p[0] != source
            ):
                if abs(item.duration_ms - photo.duration_ms) <= _TOLERANCE_MS and (
                    not item.album or not photo.album or item.album == photo.album
                ):
                    refs.setdefault(site, handle)
            if refs or ("yt_dlp" in allowed and source != "yt_dlp"):
                results[-1]["_search_art"] = refs
                if source == "bandcamp" and (
                    album_hint := cover_albums.get((item.request_id.hex, refs.get("bandcamp", "")))
                ):
                    results[-1]["_search_album"] = album_hint
        if len(results) >= MAX_INTERNET_TRACKS:
            break
    return results


def _edition(item: AgentRecording) -> _Edition:
    base, markers = song_version(item.title)
    # "X Remix" and "Y Remix" have the same generic marker but are different recordings.
    return normalized(item.artist), normalized(item.title if markers else base), markers


def _miscredited_copy(
    item: AgentRecording,
    recordings: dict[tuple[str, str], set[str]],
    verified: set[tuple[str, str]],
    requested: str,
) -> bool:
    """Keep labelled editions, suppress repeated full credits from uploader rows."""
    title = normalized(item.title)
    by = normalized(item.artist)
    if title.startswith(by + " ") and (by, title[len(by) + 1 :]) in recordings:
        return True
    if not verified or cover_evidence(
        {"artist": item.artist, "title": item.title, "album": item.album}
    ):
        return False
    if title == requested:
        return True
    bare = re.fullmatch(r"(.+?)\s+\[[^\]]+\]", item.artist)
    return bool(bare and (normalized(bare[1]), title) in verified)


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
        query,
        batches,
        tuple(s for s in allowed if s in current.authorized_sources),
        for_display=True,
    )

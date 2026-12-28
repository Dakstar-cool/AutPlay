"""Combine interactive track results without altering catalogue or enrichment policy."""

import re
from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from functools import cache
from statistics import median_low
from threading import Lock
from typing import Any

from autplay.adapters.internet_music import InternetMusicProvider
from autplay.adapters.search_artwork import version_query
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
_FRAGMENT_MAX_MS = 30_000


def _display_title(title: str) -> str:
    """Drop a redundant release caption only when the edition itself is preserved."""
    release = re.fullmatch(r"(.+)\s+\(([^()]+)\s+\((?:EP|Single)\)\s+(?:19|20)\d{2}\)", title, re.I)
    if release and normalized(release[1].split(" (", 1)[0]) == normalized(release[2]):
        return release[1]
    return title


def _credit(value: str) -> str:
    return " ".join(value.casefold().split())


def _derived_from(artist: str, title: str, original: dict[str, Any]) -> bool:
    """Only explicit version captions. Never infer a work from the query or duration."""
    by, song = _credit(original["artist"]), _credit(original["title"])
    if artist in {f"{by} tribute", f"{song} {by} tribute", f"tribute to {by}"}:
        return title == song
    # Another performer must credit the original artist *and* song in full.
    credit = song if artist == by else f"{by} {song}"
    if not title.startswith(credit):
        return False
    tail = title[len(credit) :]
    if not tail.startswith((" ", "(")):
        return False
    label = tail.strip().removesuffix(" (europa plus)")
    bracketed = re.fullmatch(r"\(([^()]{1,96})\)", label)
    if bracketed:
        label = bracketed[1].strip()
    if re.search(r"\b(?:vs|mashup|medley|feat|ft)\b|[+|/]", label):
        return False
    if re.fullmatch(
        r"demo|piano|instrumental|acoustic|karaoke|extended outro|(?:pt\.?|part) [0-9]{1,2}",
        label,
    ):
        return True
    return bool(
        bracketed
        and re.fullmatch(
            r"(?:.+ )?(?:remix|mix|ремикс|cover|кавер)|(?:.+ )?cover by .+|live(?: .+)?",
            label,
        )
    )


def original_cover_links(items: list[dict[str, Any]]) -> dict[str, str]:
    """Link to an earlier, confirmed result on this page, after receipt IDs settle."""
    originals = [row for row in items if row.get("_search_original") is True]
    if not originals:
        return {}
    links = {}
    seen: set[str] = set()
    for item in items:
        identity = item["candidate_id"]
        if item.get("_search_original") is True:
            seen.add(identity)
        elif "_search_art" in item and item["duration_ms"] > _FRAGMENT_MAX_MS:
            artist, title = _credit(item["artist"]), _credit(item["title"])
            matches = [
                row["candidate_id"] for row in originals if _derived_from(artist, title, row)
            ]
            if len(matches) == 1 and matches[0] in seen and identity != matches[0]:
                links[identity] = matches[0]
    return links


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


class _RankingInputs:
    """Reuse pure metadata work within one search, never grants, ranks or artwork."""

    def __init__(self) -> None:
        self.edition = cache(_edition_key)
        self.preference = cache(source_preference)
        self.normalize = cache(normalized)
        self._validated = cache(AgentRecording.from_metadata)

    def recording(
        self, artist: object, title: object, duration: object, *, album: object
    ) -> AgentRecording | None:
        # Do not hash untrusted containers or let True / 1.0 reuse an integer duration.
        if (
            type(artist) is str
            and type(title) is str
            and type(duration) is int
            and (album is None or type(album) is str)
        ):
            return self._validated(artist, title, duration, album=album)
        return AgentRecording.from_metadata(artist, title, duration, album=album)


def ranked_tracks(
    query: str,
    batches: dict[str, list[dict[str, Any]]],
    allowed: tuple[str, ...],
    *,
    for_display: bool = False,
    pinned: tuple[_Edition, ...] = (),
    inputs: _RankingInputs | None = None,
    preview: bool = False,
    preview_artists: set[str] | None = None,
    choices: tuple[dict[str, Any], ...] = (),
) -> list[dict[str, Any]]:
    parsed = inputs or _RankingInputs()
    normalize = parsed.normalize
    requested = normalize(query)
    candidates = []
    credits: dict[str, set[str]] = {}
    spellings: dict[str, dict[str, set[str]]] = {}
    cover_albums: dict[tuple[str, str], str] = {}
    recordings: dict[tuple[str, str], set[str]] = {}
    versions: dict[_Edition, _Durations] = {}
    songs: dict[str, set[str]] = {}
    pictures: dict[_Edition, list[tuple[str, str, AgentRecording]]] = {}
    linked: set[tuple[str, str, int, str]] = set()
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
            item = parsed.recording(
                row.get("artist"),
                row.get("title"),
                row.get("duration_ms"),
                album=row.get("_album") if source == "yt_dlp" else None,
            )
            if item is None or any(
                not text.strip() or "://" in text for text in (item.title, item.artist)
            ):
                continue
            by = normalize(item.artist)
            if not by or not normalize(item.title):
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
                    corrected = parsed.recording(
                        item.artist, title, item.duration_ms, album=item.album
                    )
                    if not corrected or not normalize(corrected.title):
                        continue
                    item = corrected
            credits.setdefault(by, set()).add(source)
            spellings.setdefault(item.artist.casefold(), {}).setdefault(item.artist, set()).add(
                source
            )
            name = normalize(item.title)
            recordings.setdefault((by, name), set()).add(source)
            if for_display:
                versions.setdefault(parsed.edition(item.artist, item.title), {}).setdefault(
                    source, set()
                ).add(item.duration_ms)
            songs.setdefault(by, set()).add(name)
            ref = row.get("cover_ref")
            pattern = (
                r"(?:yt3|lh3):[a-zA-Z0-9_-]{20,240}" if source == "yt_dlp" else r"[0-9a-f]{64}"
            )
            if isinstance(ref, str) and re.fullmatch(pattern, ref):
                pictures.setdefault(parsed.edition(item.artist, item.title), []).append(
                    (source, ref, item)
                )
                if source == "yt_dlp" and row.get("_linked") is True and item.album:
                    linked.add((_credit(item.artist), _credit(item.title), item.duration_ms, ref))
                album_hint = row.get("cover_album")
                if (
                    source == "bandcamp"
                    and isinstance(album_hint, str)
                    and 1 <= len(album_hint) <= 300
                    and album_hint.isprintable()
                    and "://" not in album_hint
                ):
                    cover_albums[(item.request_id.hex, ref)] = album_hint
            label = _display_title(item.title) if for_display else item.title
            preference = parsed.preference(query, label, item.artist)
            edition: _Edition | None = None
            # In display mode also corroborate a particular song's duration while
            # browsing an artist. Compare recordings within the same edition only.
            if (not preference[1] and not preference[2]) or (for_display and by == requested):
                base, markers = song_version(item.title)
                artist, title = by, normalize(base)
                if (
                    artist
                    and title
                    and not cover_evidence(
                        {"artist": item.artist, "title": item.title, "album": item.album}
                    )
                ):
                    edition = (
                        parsed.edition(item.artist, item.title)
                        if for_display
                        else (artist, title, markers)
                    )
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
    # A slow catalogue may still have the preferred cut. Let the two leading
    # sites and independently corroborated tracks start an artist page.
    waiting = "hitmo" in allowed and "hitmo" not in batches
    ranked = []
    # "Kevin" / "MacLeod" is a common scraper split. Require independent
    # whole-artist evidence and multiple titles before interpreting an artist query.
    by_artist = len(credits.get(requested, ())) >= 2 and len(songs.get(requested, ())) >= 2
    if preview_artists is not None:
        # Valid, authorised credits still count while their tracks await duration evidence.
        preview_artists.update(credits)
    # A rejected cut may be the first mention of a song. Retain its relevance
    # for the confirmed recording without copying any of its selection or art.
    disputed: dict[_Edition, int] = {}
    if for_display and by_artist:
        for _, key, position, _, _, _, item in candidates:
            if key is None or key[0] != requested or item.duration_ms <= _FRAGMENT_MAX_MS:
                continue
            reference = references.get(key)
            if reference is not None and abs(reference - item.duration_ms) > _TOLERANCE_MS:
                disputed[key] = min(position, disputed.get(key, position))
    verified = {
        (artist, title)
        for (artist, title), sites in recordings.items()
        if len(sites) >= 2 and artist + " " + title == requested
    }
    for preference, edition, position, preferred, source_index, source, item in candidates:
        length = references.get(edition) if edition is not None else None
        if preview and normalize(item.artist) == requested:
            variant = parsed.edition(item.artist, item.title)
            lengths = versions[variant]
            if length is None:
                # Count sites, not repeated rows. An unresolved duration
                # conflict holds back this song only, never the entire page.
                values = [ms for group in lengths.values() for ms in group if ms > _FRAGMENT_MAX_MS]
                if values and max(values) - min(values) > _TOLERANCE_MS:
                    continue
                if waiting and source != "zvyki" and len(lengths) < 2:
                    continue
            elif abs(item.duration_ms - length) > _TOLERANCE_MS:
                continue
        # This is ranking evidence only. Keep the actual duration, ID and edition of each result.
        tier, distance = 1, 0
        if length is not None:
            difference = abs(item.duration_ms - length)
            tier, distance = (0, 0) if difference <= _TOLERANCE_MS else (2, difference)
        song_position = position
        if by_artist and for_display:
            # Resolve conflicting copies in place without moving every song with
            # corroboration above the artist's other tracks.
            if tier == 0 and edition is not None:
                song_position = min(position, disputed.get(edition, position))
            tier = int(tier == 2) + 1
        group = 0 if tier == 0 else song_position // 3
        # A cover can put the whole query in its title while crediting a different artist.
        credit_match = requested == normalize(f"{item.artist} {item.title}")
        if by_artist and credit_match and normalize(item.artist) != requested:
            continue
        if for_display and _miscredited_copy(item, recordings, verified, requested, parsed):
            continue
        corroborated = False
        if for_display and verified and not credit_match:
            # A named edition repeated on independent sites is stronger evidence
            # than an uploader whose title merely mentions the requested song.
            variant = parsed.edition(item.artist, item.title)
            by, name, _ = variant
            corroborated = any(
                by == performer and name.startswith(song + " ") for performer, song in verified
            ) and any(
                site != source
                and any(abs(value - item.duration_ms) <= _TOLERANCE_MS for value in values)
                for site, values in versions[variant].items()
            )
        rank = (
            # Prefer full recordings before collapsing duplicates. Keep short works searchable.
            for_display and item.duration_ms <= _FRAGMENT_MAX_MS,
            by_artist and normalize(item.artist) != requested,
            preference[0],
            not corroborated,
            *preference[1:],
            not credit_match,
            tier,
            distance,
            group,
            not preferred,
            song_position,
            position,
            source_index,
        )
        ranked.append((rank, source, item))

    results: list[dict[str, Any]] = []
    accepted: list[AgentRecording] = []
    displayed: set[_Edition] = set()
    # A later catalogue may refine a visible selection, but may not replace
    # it with another cut. Only pin a recording still present and authorized.
    positions = {key: i for i, key in enumerate(pinned)}
    ordered = sorted(ranked, key=lambda row: row[0])
    if positions:
        # A retry may have the original cut with a refined duration and a
        # different catalogue ID. Compare against the first committed choice.
        anchors: dict[_Edition, AgentRecording] = {}
        for choice in choices:
            if choice.get("_search_source") not in allowed:
                continue
            original = parsed.recording(
                choice.get("artist"),
                choice.get("title"),
                choice.get("duration_ms"),
                album=choice.get("_album"),
            )
            if original and original.candidate()["candidate_id"] == choice.get("candidate_id"):
                anchors.setdefault(parsed.edition(original.artist, original.title), original)

        def pin_order(row: tuple[Any, str, AgentRecording]) -> tuple[int, bool]:
            item = row[2]
            key = parsed.edition(item.artist, item.title)
            anchor = anchors.get(key)
            different = anchor is not None and (
                not anchor.matches(item.artist, item.title, item.duration_ms)
                or bool(anchor.album and item.album and anchor.album != item.album)
            )
            return positions.get(key, len(positions)), different

        ordered.sort(key=pin_order)
    for _, source, item in ordered:
        group_key = parsed.edition(item.artist, item.title)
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
            if (
                refs
                or ("yt_dlp" in allowed and source != "yt_dlp")
                or (
                    "lightaudio" in allowed
                    and source != "lightaudio"
                    and version_query(item.artist, item.title)
                )
                or (
                    "soundcloud" in allowed
                    and source != "soundcloud"
                    and re.search(r"\s(?:mix|remix|ремикс)\)", item.title, re.I)
                )
            ):
                results[-1]["_search_art"] = refs
                # Only a plain release corroborated by another permitted catalogue.
                # Its picture stays on this row, never in the cover refs of a version.
                if (
                    not preview
                    and not group_key[2]
                    and item.duration_ms > _FRAGMENT_MAX_MS
                    and (length := references.get(group_key)) is not None
                    and (_credit(item.artist), _credit(item.title), length, refs.get("yt_dlp", ""))
                    in linked
                    and abs(length - item.duration_ms) <= _TOLERANCE_MS
                    and any(
                        site != "yt_dlp" and any(abs(ms - length) <= _TOLERANCE_MS for ms in times)
                        for site, times in durations[group_key].items()
                    )
                ):
                    results[-1]["_search_original"] = True
                if source == "bandcamp" and (
                    album_hint := cover_albums.get((item.request_id.hex, refs.get("bandcamp", "")))
                ):
                    results[-1]["_search_album"] = album_hint
        if len(results) >= MAX_INTERNET_TRACKS:
            break
    return results


def _edition_key(artist: str, title: str) -> _Edition:
    title = _display_title(title)
    base, markers = song_version(title)
    # "X Remix" and "Y Remix" have the same generic marker but are different recordings.
    return normalized(artist), normalized(title if markers else base), markers


def _miscredited_copy(
    item: AgentRecording,
    recordings: dict[tuple[str, str], set[str]],
    verified: set[tuple[str, str]],
    requested: str,
    parsed: _RankingInputs,
) -> bool:
    """Keep labelled editions, suppress repeated full credits from uploader rows."""
    title = parsed.normalize(item.title)
    by = parsed.normalize(item.artist)
    if title.startswith(by + " ") and (by, title[len(by) + 1 :]) in recordings:
        return True
    if not verified:
        return False
    if title != requested:
        bare = re.fullmatch(r"(.+?)\s+\[[^\]]+\]", item.artist)
        if not bare or (parsed.normalize(bare[1]), title) not in verified:
            return False
    return not cover_evidence({"artist": item.artist, "title": item.title, "album": item.album})


type Preview = Callable[[list[dict[str, Any]]], None]
type _Batch = dict[str, list[dict[str, Any]]]


def _same_page(previous: list[dict[str, Any]] | None, head: list[dict[str, Any]]) -> bool:
    # Dict equality treats 1, 1.0 and True alike. Validation and release evidence don't.
    return (
        previous is not None
        and previous == head
        and all(
            type(old.get("duration_ms")) is type(row.get("duration_ms"))
            and (old.get("_linked") is True) == (row.get("_linked") is True)
            for old, row in zip(previous, head, strict=True)
            if isinstance(row, dict)
        )
    )


class _Previews:
    """Bounded provisional pages for one owner request. Never issue selection receipts."""

    def __init__(
        self, agent: SharedAcquisition, query: str, allowed: tuple[str, ...], emit: Preview
    ) -> None:
        self.agent, self.query, self.allowed, self.emit = agent, query, allowed, emit
        self.lock = Lock()
        self.pages: _Batch = {}
        self.inputs = _RankingInputs()
        self._last_rank: tuple[tuple[str, ...], tuple[_Edition, ...]] | None = None
        self.pinned: tuple[_Edition, ...] = ()
        self.visible: list[dict[str, Any]] = []

    def update(self, batches: _Batch) -> None:
        with self.lock:
            if len(self.pinned) >= 8 or not any(batches.values()):
                return
            normalize = self.inputs.normalize
            wanted = normalize(self.query)
            if not wanted:
                return
            for site, batch in batches.items():
                # A matching duration can be well below the first six items.
                # Keep the full bounded page for artist searches only.
                head = batch[:MAX_INTERNET_TRACKS]
                if not any(
                    isinstance(row, dict)
                    and isinstance(row.get("artist"), str)
                    and normalize(row["artist"]) == wanted
                    for row in head
                ):
                    head = head[:6]
                if not _same_page(self.pages.get(site), head):
                    self._last_rank = None
                    self.pages[site] = [
                        row.copy() if isinstance(row, dict) else row for row in head
                    ]
            state = self.agent.control.catalogue_status(self.agent.root)
            if not state.shared_ready or not state.search_bar:
                return
            allowed = tuple(site for site in self.allowed if site in state.authorized_sources)
            # Cumulative replies can repeat the same six rows. A new pin budget
            # or a changed grant must still get its own pass over the page.
            if self._last_rank == (allowed, self.pinned):
                return
            self._last_rank = allowed, self.pinned
            artists: set[str] = set()
            ranked = ranked_tracks(
                self.query,
                self.pages,
                allowed,
                for_display=True,
                pinned=self.pinned,
                inputs=self.inputs,
                preview=True,
                preview_artists=artists,
            )
            rows: list[dict[str, Any]] = []
            editions: list[_Edition] = []
            by_artist = any(normalize(r["artist"]) == wanted for r in ranked)
            exact = any(normalize(f"{r['artist']} {r['title']}") == wanted for r in ranked)
            if exact and not self.pinned and "hitmo" in allowed and "hitmo" not in self.pages:
                # A lone site can have several cuts under the exact same credit.
                # Let the next page resolve the conflict before exposing an action.
                ready = [self.pages[s] for s in allowed if self.pages.get(s)]
                if len(ready) == 1:
                    lengths = [
                        duration
                        for item in ready[0]
                        if isinstance(item, dict)
                        and normalized(f"{item.get('artist')} {item.get('title')}") == wanted
                        and type(duration := item.get("duration_ms")) is int
                        and duration > _FRAGMENT_MAX_MS
                    ]
                    if lengths and max(lengths) - min(lengths) > _TOLERANCE_MS:
                        return
            for item in ranked:
                # Pinning a fast snippet would override the final duration preference.
                if item["duration_ms"] <= _FRAGMENT_MAX_MS:
                    continue
                artist, title = item["artist"], item["title"]
                key = self.inputs.edition(artist, title)
                full = normalize(f"{artist} {title}")
                # Defer a possible split artist name without losing the exact
                # match that keeps uploader copies out of the preview below.
                if wanted in artists and full == wanted:
                    continue
                if exact and normalize(title) == wanted and full != wanted:
                    # The uploader placed the entire artist credit in the title.
                    continue
                if key not in self.pinned and not (
                    wanted in (normalize(artist), normalize(title), full)
                    or (rows and full.startswith(wanted + " "))
                    or (
                        not by_artist
                        and len(wanted) >= 3
                        and (
                            full.startswith(wanted)
                            or (not exact and normalize(title).startswith(wanted))
                        )
                        and not song_version(title)[1]
                    )
                ):
                    continue
                editions.append(key)
                rows.append(item)
                if len(rows) >= min(8, len(self.pinned) + 2):
                    break
            if len(rows) > len(self.pinned) and tuple(editions[: len(self.pinned)]) == self.pinned:
                # Only append new choices. Re-ranking must not reissue an earlier
                # selection with a different duration or album on a later page.
                if any(r["_search_source"] not in allowed for r in self.visible):
                    return
                self.visible = self.visible + rows[len(self.visible) :]
                self.pinned = tuple(editions)
                self.emit(list(self.visible))


def search_tracks(
    agent: SharedAcquisition,
    actor: Principal,
    query: str,
    youtube: InternetMusicProvider,
    progress: Preview | None = None,
    replay: tuple[dict[str, Any], ...] = (),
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
    # A transport replay must not publish conflicting previews or allocate
    # a second set of receipts before the fresh catalogue has been ranked.
    previews = _Previews(agent, query, allowed, progress) if progress and not replay else None

    def sources() -> _Batch:
        if previews is None:
            return agent.control.search_sources(actor, query, allowed)
        result = agent.control.search_sources(actor, query, allowed, progress=previews.update)
        if "yt_dlp" in allowed:
            previews.update(result)
        return result

    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="search-bar") as pool:
        pending = pool.submit(sources)
        rows: list[dict[str, Any]] = []
        if "yt_dlp" in allowed:
            try:
                rows = youtube.search_interactive(query)
            except Exception:
                # The public catalogue can fail independently of the other sources.
                rows = []
        if previews is not None and not pending.done() and rows:
            previews.update({"yt_dlp": rows})
        batches = pending.result()
    batches["yt_dlp"] = rows
    current = agent.control.catalogue_status(agent.root)
    if not current.shared_ready or not current.search_bar:
        return []
    grants = tuple(s for s in allowed if s in current.authorized_sources)
    # Revoke each source independently. Changing an unrelated grant must not
    # undo an already visible and still available recording choice.
    visible = previews.visible if previews else replay
    choices = tuple(row for row in visible if row.get("_search_source") in grants)
    pinned = tuple(_edition_key(row["artist"], row["title"]) for row in choices)
    return ranked_tracks(
        query,
        batches,
        grants,
        for_display=True,
        pinned=pinned,
        inputs=previews.inputs if previews else None,
        choices=choices,
    )

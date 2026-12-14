"""Order admissible audio sources without turning release hints into identities."""

from collections.abc import Callable
from contextlib import suppress
from typing import Any
from uuid import UUID

from autplay.adapters.popular_release_sources import credit, mbid, number, youtube_recording_links
from autplay.adapters.release_source_http import ReleaseSourceError
from autplay.domain.acquisition_policy import album_edit_conflict
from autplay.domain.auth import Principal
from autplay.domain.catalogue_context import CatalogueTrackCard
from autplay.domain.music_discovery import source_title
from autplay.domain.music_search import MAX_INTERNET_TRACKS
from autplay.domain.track_metadata import normalized
from autplay.ports.track_metadata import MetadataProviderError

type ReleaseLookup = Callable[[Principal, UUID], dict[str, object]]


def _release_hints(
    card: CatalogueTrackCard, document: dict[str, Any]
) -> tuple[tuple[str, ...], dict[str, int]]:
    """Only take hints for this recording, including its performer, edit and length."""
    title = document.get("title")
    rows = document.get("artist-credit")
    if (
        mbid(document.get("id")) != str(card.recording_mbid)
        or not isinstance(title, str)
        or not isinstance(rows, list)
        or not rows
        or any(
            not isinstance(row, dict)
            or not isinstance(row.get("artist"), dict)
            or not mbid(row["artist"].get("id"))
            or not isinstance(row["artist"].get("name"), str)
            or not row["artist"]["name"].strip()
            for row in rows
        )
    ):
        return (), {}
    note = document.get("disambiguation")
    expected = source_title(title, None, note if isinstance(note, str) else None)
    if not expected or not card.corroborates(
        title=expected,
        artist=credit(rows),
        measured_duration_ms=number(document.get("length")),
    ):
        return (), {}
    albums: dict[str, int] = {}
    releases = document.get("releases")
    if isinstance(releases, list):
        for release in releases:
            if (
                not isinstance(release, dict)
                or release.get("status") != "Official"
                or not mbid(release.get("id"))
                or not isinstance(release.get("title"), str)
            ):
                continue
            album = normalized(release["title"])
            group = release.get("release-group")
            original_album = (
                isinstance(group, dict)
                and group.get("primary-type") == "Album"
                and group.get("secondary-types") == []
            )
            if album:
                albums[album] = max(albums.get(album, 0), 2 if original_album else 1)
    try:
        linked = youtube_recording_links(document)
    except ReleaseSourceError:
        linked = ()
    return linked, albums


def ranked_sources(
    candidates: list[dict[str, Any]],
    card: CatalogueTrackCard | None,
    principal: Principal,
    lookup: ReleaseLookup | None,
) -> list[dict[str, Any]]:
    """Compare release hints before the public limit and immutable snapshot."""
    if card is not None:
        # Do this before generating fallback IDs. A karaoke album with a plain song
        # title must never become the only remaining match after a failed download.
        candidates = [
            row
            for row in candidates
            if not album_edit_conflict(row.get("_album"), row["title"], card.album)
        ]
        eligible = [
            row
            for row in candidates
            if card.corroborates(
                title=row["title"], artist=row["artist"], measured_duration_ms=row["duration_ms"]
            )
        ]
        links: tuple[str, ...] = ()
        albums: dict[str, int] = {}
        if lookup is not None and len(eligible) > 1:
            # A missing optional catalogue page must not cancel an admitted audio search.
            with suppress(MetadataProviderError):
                links, albums = _release_hints(card, lookup(principal, card.recording_mbid))
        expected = normalized(card.album or "")
        duration = card.duration_ms or 0
        admitted = {row["candidate_id"] for row in eligible}

        def preference(row: dict[str, Any]) -> tuple[int, ...]:
            if row["candidate_id"] not in admitted:
                return (1,)
            album = row.get("_album", "")
            key = normalized(album)
            same_album = bool(expected and key == expected)
            linked = row["provider"] == "YouTube" and row["candidate_id"] in links
            return (
                0,
                -int(linked),
                -int(same_album),
                -albums.get(key, 0),
                -int(row.get("_linked") is True),
                abs(duration - row["duration_ms"]),
            )

        candidates = sorted(candidates, key=preference)

    result = []
    for rank, row in enumerate(candidates[:MAX_INTERNET_TRACKS], 1):
        visible = {key: value for key, value in row.items() if key not in {"_album", "_linked"}}
        if "rank" in visible:
            visible["rank"] = rank
        result.append(visible)
    return result

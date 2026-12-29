"""Public artist previews and a resumable, date-filtered release refresh."""

from datetime import date, timedelta
from uuid import UUID, uuid4

from autplay.domain.artist_release_rules import older_edition, reissue_label
from autplay.domain.music_discovery import MusicDiscoveryPage
from autplay.ports.music_discovery import DatedArtistReleases, MusicDiscoveryProvider
from autplay.ports.track_metadata import MetadataProviderError

PREVIEW_SIZE = 25
MAX_RECENT_EDITIONS = 500
RELEASE_OVERLAP = timedelta(days=7)
# Home can show a liked artist's release on its fourteenth day. This is a
# metadata lookback only, independent of subscription acquisition authority.
HOME_RELEASE_AGE = timedelta(days=14)
BASELINE_LIFETIME = timedelta(days=30)


def _items(page: dict[str, object]) -> list[dict[str, object]]:
    rows = page["items"]
    assert isinstance(rows, list)
    return [row for row in rows if isinstance(row, dict)]


def _release_day(row: dict[str, object]) -> date | None:
    value = row.get("release_date")
    if not isinstance(value, str):
        return None
    if len(value) == 4:
        value += "-01-01"
    elif len(value) == 7:
        value += "-01"
    return date.fromisoformat(value)


def _group_dates(previous: object, page: MusicDiscoveryPage, today: date) -> dict[str, str]:
    # Preserve evidence across incremental pages without changing the album browser.
    dates: dict[str, str] = dict(previous) if isinstance(previous, dict) else {}
    for item in page.items:
        if not item.release_group_id:
            continue
        group = str(item.release_group_id)
        for day in (item.first_release_date, item.release_date):
            if not day or day > today.isoformat():
                continue
            known = dates.get(group)
            if not known or older_edition(day, known) or day.startswith(known):
                dates[group] = day
    return dict(list(dates.items())[-MAX_RECENT_EDITIONS:])


def _latest(
    rows: list[dict[str, object]],
    additions: list[dict[str, object]],
    today: date,
    first_dates: dict[str, str],
) -> list[dict[str, object]]:
    by_id = {str(row["release_id"]): row for row in rows + additions}
    dated = [
        (day, row)
        for row in by_id.values()
        if (day := _release_day(row))
        and day <= today
        and not reissue_label(row.get("title"), row.get("disambiguation"))
        and not older_edition(
            first_dates.get(str(row.get("release_group_id"))), str(row["release_date"])
        )
    ]
    dated.sort(key=lambda item: (item[0], str(item[1]["release_id"])), reverse=True)
    # One edition per group. A current month is useful for display when the
    # only fully dated sibling is old. Never invent a day in the response.
    cutoff = today - HOME_RELEASE_AGE
    month = today.isoformat()[:7]
    groups: dict[str, tuple[int, str]] = {}
    for day, row in dated:
        group = str(row.get("release_group_id") or row["release_id"])
        if row["release_date"] == day.isoformat():
            rank = 0 if day >= cutoff else 2
        else:
            rank = 1 if row["release_date"] == month else 3
        if group not in groups or rank < groups[group][0]:
            groups[group] = rank, str(row["release_id"])
    # Keep exact new releases ahead of month-only dates when space is scarce.
    # Older groups retain their chronological order, as does the final view.
    ranks = {identity: rank for rank, identity in groups.values()}
    ordered = [str(row["release_id"]) for _, row in dated if str(row["release_id"]) in ranks]
    selected = set(sorted(ordered, key=lambda key: min(ranks[key], 2))[:PREVIEW_SIZE])
    return [by_id[key] for key in ordered if key in selected]


def _recent_editions(
    previous: object, additions: list[dict[str, object]], today: date
) -> dict[str, str]:
    # Grouping the public preview must not substitute a sibling edition for a
    # grant's exact release. A newer observation can also retract an exact date.
    dates = {(today - timedelta(days=i)).isoformat() for i in range(7)}
    by_id = dict(previous) if isinstance(previous, dict) else {}
    for row in additions:
        by_id[str(row["release_id"])] = row.get("release_date")
    current = [
        (key, day)
        for key, day in by_id.items()
        if isinstance(key, str) and isinstance(day, str) and day in dates
    ]
    current.sort(key=lambda pair: (pair[1], pair[0]), reverse=True)
    return dict(current[:MAX_RECENT_EDITIONS])


def release_window(checked: date, latest: date | None = None) -> date:
    start = checked - RELEASE_OVERLAP
    return min(start, latest) if latest else start


def _preview_start(today: date) -> date:
    # The provider can index YYYY-MM at the first day of that month.
    return min(today - HOME_RELEASE_AGE, today.replace(day=1))


def build_artist_overview(
    provider: MusicDiscoveryProvider, artist: UUID, saved: dict[str, object] | None, today: date
) -> dict[str, object]:
    data = dict(saved or {})
    pending = data.get("delta_offset") is not None
    rebuild = not saved or (
        not pending and date.fromisoformat(str(data["baseline_day"])) + BASELINE_LIFETIME <= today
    )
    if rebuild:
        data["tracks"] = provider.artist_tracks(artist, limit=PREVIEW_SIZE, offset=0).view()
        baseline = provider.artist_releases(artist, limit=PREVIEW_SIZE, offset=0)
        releases = baseline.view()
        data["releases"] = releases
        data["baseline_day"] = today.isoformat()
        data["baseline_id"] = str(uuid4())
        rows = _items(releases)
        first_dates = _group_dates(None, baseline, today)
        data["first_group_dates"] = first_dates
        albums = _latest([], rows, today, first_dates)
        data["recent_editions"] = _recent_editions(None, rows, today)
        data["latest"] = albums
        if releases["next_offset"] is None and not releases["truncated"]:
            data["checked_day"] = today.isoformat()
            data["delta_offset"] = None
            return data
        # A newer preview must not hide a different release indexed late.
        start = _release_day(albums[0]) if albums else None
        data["delta_start"] = min(start or date.min, _preview_start(today)).isoformat()
        data["delta_end"] = today.isoformat()
        data["delta_offset"] = 0
        # Publish the first screen before scanning a prolific artist's release history.
        return data

    if not pending:
        latest = data["latest"]
        assert isinstance(latest, list)
        start = release_window(
            date.fromisoformat(str(data["checked_day"])),
            _release_day(latest[0]) if latest else None,
        )
        data["delta_start"] = min(start, _preview_start(today)).isoformat()
        data["delta_end"] = today.isoformat()
        data["delta_offset"] = 0
    if not isinstance(provider, DatedArtistReleases):
        raise MetadataProviderError("metadata_provider_unavailable", retryable=True)
    start, end = (date.fromisoformat(str(data[key])) for key in ("delta_start", "delta_end"))
    offset = data["delta_offset"]
    assert isinstance(offset, int)
    delta: MusicDiscoveryPage
    if data.get("browse_latest"):
        delta = provider.artist_releases(artist, limit=50, offset=offset)
    else:
        try:
            delta = provider.recent_artist_releases(artist, start, end, limit=50, offset=offset)
        except MetadataProviderError as error:
            if not error.retryable:
                raise
            # The search index and edition browse are independent provider endpoints.
            # Checkpoint the switch so a failed browse can resume at its own offset.
            data["browse_latest"] = True
            data["delta_offset"] = 0
            return data
    page = delta.view()
    if page["truncated"]:
        raise MetadataProviderError("metadata_response_invalid", retryable=True)
    latest = data["latest"]
    assert isinstance(latest, list)
    additions = _items(page)
    editions = data.get("recent_editions")
    if editions is None:
        editions = _recent_editions(None, latest, today)
    data["recent_editions"] = _recent_editions(editions, additions, today)
    first_dates = _group_dates(data.get("first_group_dates"), delta, today)
    data["first_group_dates"] = first_dates
    data["latest"] = _latest(latest, additions, today, first_dates)
    data["delta_offset"] = page["next_offset"]
    if page["next_offset"] is None:
        data["checked_day"] = end.isoformat()
        data.pop("browse_latest", None)
    return data


def artist_overview_view(data: dict[str, object], known_baseline: UUID | None) -> dict[str, object]:
    releases = data["releases"]
    latest = data["latest"]
    assert isinstance(releases, dict) and isinstance(latest, list)
    return {
        "contract_version": "artist-overview-v1",
        "baseline_id": data["baseline_id"],
        **(
            {"tracks": data["tracks"], "releases": releases}
            if str(known_baseline) != data["baseline_id"]
            else {}
        ),
        "latest": {
            **releases,
            "items": latest,
            "limit": PREVIEW_SIZE,
            "offset": 0,
            "total_count": len(latest),
            "next_offset": None,
            "truncated": False,
        },
        "latest_complete": "checked_day" in data and data.get("delta_offset") is None,
    }

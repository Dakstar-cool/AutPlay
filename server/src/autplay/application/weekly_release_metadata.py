"""Display-only weekly release cards when an artist's regular lookup is unavailable."""

from collections import defaultdict
from collections.abc import Iterable
from datetime import UTC, date, datetime, timedelta
from typing import Any
from urllib.parse import urlencode
from uuid import UUID

from autplay.adapters.artist_release_sources import _FRESH, _listenbrainz
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.release_source_http import PublicReleaseHttp
from autplay.application.artist_release_index import _TTL, _supplement, _visible
from autplay.application.personal_release_audience import ReleaseAudienceMember
from autplay.domain.popular_releases import precise_date


def _solo_names(feed: dict[str, Any], today: date) -> dict[str, dict[str, str]]:
    """Keep the original billing tied to its exact edition, never a collaborator's name."""
    oldest = today - timedelta(days=6)
    names: dict[str, dict[str, str]] = defaultdict(dict)
    seen: dict[str, dict[str, Any]] = {}
    disputed: set[str] = set()
    # _listenbrainz has already validated the envelope and bounded the list.
    for row in feed["payload"]["releases"]:
        if not isinstance(row, dict):
            continue
        edition = row.get("release_mbid")
        if not isinstance(edition, str):
            continue
        if seen.setdefault(edition, row) != row:
            disputed.add(edition)
        credits, name = row.get("artist_mbids"), row.get("artist_credit_name")
        day = precise_date(row.get("release_date"))
        if (
            isinstance(credits, list)
            and len(credits) == 1
            and isinstance(credits[0], str)
            and isinstance(name, str)
            and name.isprintable()
            and 1 <= len(name.strip()) <= 500
            and day is not None
            and oldest <= day <= today
        ):
            names[credits[0]][edition] = name.strip()
    for artist in names.values():
        for edition in disputed.intersection(artist):
            del artist[edition]
    return names


def _empty(page: dict[str, object]) -> bool:
    return not page.get("items") and not page.get("scan_candidates")


def _publish(
    cache: CatalogPageCache, artist: UUID, items: list[dict[str, object]], now: datetime
) -> int:
    key = f"musicbrainz:linked-releases-v3:{artist}"
    saved = cache.saved(key)
    if saved and now - saved[1] < _TTL and not _empty(saved[0]):
        return 0
    overview = cache.saved(f"musicbrainz:artist-overview-v1:{artist}")
    visible = _visible(artist, overview[0] if overview else {}, {"items": items})
    if not visible:
        return 0
    # Keep private grouping evidence for subsequent overview refreshes. Do not copy
    # old items or scan candidates into a page with a new observation timestamp.
    ids = {card["release_id"] for card in visible}
    published = 0

    def refresh(_: dict[str, object] | None) -> dict[str, object]:
        nonlocal published
        published = len(visible)
        return {"items": [row for row in items if row["release_id"] in ids], "retry": True}

    # The cache repeats this check under the page lock. A regular provider refresh
    # may have finished between the optimistic read and this update.
    cache.update(key, refresh, pending=_empty, ttl=_TTL)
    return published


def cache_weekly_releases(
    cache: CatalogPageCache,
    http: PublicReleaseHttp,
    members: Iterable[ReleaseAudienceMember],
    now: datetime,
    *,
    observed: dict[UUID, dict[str, str]] | None = None,
) -> int:
    """Fetch one public week and return the number of newly published metadata cards."""
    if now.utcoffset() is None:
        raise ValueError("weekly releases require a timezone")
    now = now.astimezone(UTC)
    artists = {str(m.artist_mbid): m.artist_mbid for m in members if m.artist_mbid.int}
    if not artists:
        return 0
    today = now.date()
    params = urlencode(dict(release_date=today.isoformat(), past="true", future="false", days=7))
    feed = http.json(_FRESH + "?" + params)
    parsed = _listenbrainz(feed)
    names = _solo_names(feed, today)
    count = 0
    for identity, artist in artists.items():
        billing = names.get(identity, {})
        releases = [row for row in parsed.get(identity, ()) if row.release_id in billing]
        labels = {billing[row.release_id] for row in releases}
        if len(labels) != 1:
            continue
        (name,) = labels
        if observed is not None:
            # Keep exact IDs even when the artist's overview already has cards.
            observed[artist] = {row.release_id: row.date for row in releases}
        items = _supplement(artist, name, releases, today)
        count += _publish(cache, artist, items, now)
    return count

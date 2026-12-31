"""Owner-scoped discovery from the local Vault bridge. No phone session or provider audio."""

from __future__ import annotations

import logging
from collections.abc import Callable, Iterator
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta
from typing import Any
from uuid import UUID

from autplay.adapters.artist_release_sources import ArtistReleaseSources
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseSourceError
from autplay.application.artist_overview import build_artist_overview
from autplay.application.artist_release_index import ArtistReleaseIndex
from autplay.application.personal_release_audience import ReleaseAudienceMember
from autplay.application.shared_acquisition import AgentRecording
from autplay.domain.artist_release_rules import reissue_label, release_title
from autplay.domain.jobs import JobKey
from autplay.domain.popular_releases import precise_date
from autplay.ports.music_discovery import MusicDiscoveryHttp
from autplay.ports.track_metadata import MetadataProviderError

PERSONAL_RELEASE_JOB = JobKey("music.personal-release.track", 1)
INTERVAL = timedelta(hours=6)
_LOG = logging.getLogger(__name__)
_MB = "https://musicbrainz.org/ws/2/"


@dataclass(frozen=True)
class PersonalTrack:
    artist: UUID
    subscription: UUID
    release: UUID
    day: date
    item: AgentRecording


def eligible_day(
    value: object, member: ReleaseAudienceMember, today: date, *, local_library: bool = False
) -> date | None:
    day = precise_date(value)
    if not day or not today - timedelta(days=6) <= day <= today:
        return None
    # An active favorite covers the whole display week for the owner's own
    # library. The original timestamp and other source grants stay intact.
    if (
        not (local_library and member.favorite)
        and day < member.subscribed_at.astimezone(UTC).date()
    ):
        return None
    return day


_SOURCE_CODES = frozenset(
    {
        "access_denied",
        "endpoint_unavailable",
        "network_unavailable",
        "request_budget_exhausted",
        "response_timeout",
        "response_too_large",
        "schema_invalid",
        "stopping",
        "url_rejected",
    }
)


def source_error_code(error: ReleaseSourceError, *, cooldown: bool = False) -> str:
    """Only fixed labels may leave the public metadata transport."""
    code = error.code
    if type(code) is str:
        if code == "rate_limited":
            return "host_cooldown_429" if cooldown else "http_429"
        if code == "temporarily_unavailable":
            return "host_cooldown_503" if cooldown else "http_503"
        if code in _SOURCE_CODES:
            return code
    return "source_error"


class CatalogueTransportError(MetadataProviderError):
    """Keep the original retry contract and a separate, bounded diagnostic."""

    def __init__(self, source: ReleaseSourceError, *, cooldown: bool) -> None:
        super().__init__("personal_catalogue_unavailable", retry_after_seconds=source.retry_after)
        self.report_code = source_error_code(source, cooldown=cooldown)


class _Metadata:
    """Translate transport failures without leaking a private URL or provider body."""

    def __init__(self, http: PublicReleaseHttp) -> None:
        self.http = http

    def json(self, url: str) -> dict[str, Any]:
        if not url.startswith(_MB):
            raise MetadataProviderError("invalid_catalogue_url", retryable=False)
        # A 429/503 replayed from the host cooldown consumes no request budget.
        # Compare around this call, not the artist's whole multi-request overview.
        before = getattr(self.http, "remaining", None)
        try:
            return self.http.json(url)
        except ReleaseSourceError as exc:
            skipped = type(before) is int and self.http.remaining == before
            raise CatalogueTransportError(exc, cooldown=skipped) from None


def _credit(rows: object, artist: UUID) -> bool:
    return isinstance(rows, list) and any(
        isinstance(row, dict)
        and isinstance(row.get("artist"), dict)
        and row["artist"].get("id") == str(artist)
        for row in rows
    )


def edition_tracks(
    http: MusicDiscoveryHttp,
    member: ReleaseAudienceMember,
    release: UUID,
    day: date,
) -> Iterator[PersonalTrack]:
    """A dated, official edition and an independently named track credit are mandatory."""
    doc = http.json(
        _MB + f"release/{release}?inc=recordings+artist-credits+release-groups&fmt=json"
    )
    artist = member.artist_mbid
    if (
        doc.get("id") != str(release)
        or doc.get("status") != "Official"
        or reissue_label(doc.get("title"), doc.get("disambiguation"))
        or precise_date(doc.get("date")) != day
        or not _credit(doc.get("artist-credit"), artist)
    ):
        return
    group = doc.get("release-group")
    if not isinstance(group, dict) or not group.get("id"):
        return
    group_id = UUID(str(group["id"]))
    if not group.get("first-release-date"):
        group = http.json(_MB + f"release-group/{group_id}?fmt=json")
        if group.get("id") != str(group_id):
            return
    first = precise_date(group.get("first-release-date"))
    if not first or first > day or day - first > timedelta(days=6):
        return
    if group.get("secondary-types") or group.get("primary-type") not in {"Album", "EP", "Single"}:
        return

    # Parse the same document with the usual track, media and duration bounds.
    # No extra network query and no authority inferred from the artist name.
    class Edition:
        def json(self, url: str) -> dict[str, Any]:
            return doc

    page = MusicBrainzDiscoveryProvider(Edition()).release_tracks(release, limit=50, offset=0)
    original_dates = {
        row["recording"]["id"]: row["recording"].get("first-release-date")
        for medium in doc["media"]
        for row in medium["tracks"]
    }
    for track in page.edition_items or ():
        if (
            not track.recording_id
            or artist in track.guest_artist_ids
            or reissue_label(track.title, track.disambiguation)
        ):
            continue
        if not any(person.get("mbid") == str(artist) for person in track.artist_members):
            continue
        original = original_dates.get(str(track.recording_id))
        if original is not None:
            recorded = precise_date(original)
            if not recorded or recorded > day or day - recorded > timedelta(days=6):
                continue
        item = AgentRecording.from_metadata(
            track.artist,
            track.title,
            track.duration_ms,
            mbid=str(track.recording_id),
            album=page.edition_title,
        )
        if item is not None:
            yield PersonalTrack(artist, member.subscription_id, release, day, item)


def recent_editions(
    overview: dict[str, object],
    supplement: dict[str, object],
    member: ReleaseAudienceMember,
    today: date,
) -> dict[UUID, date]:
    # Only MB edition IDs can authorize a lookup. Other provider IDs, product codes
    # and display-title matches must never substitute for a recording identity.
    result: dict[UUID, date] = {}
    recent = overview.get("recent_editions")
    if isinstance(recent, dict):
        for identity, value in recent.items():
            if day := eligible_day(value, member, today):
                try:
                    result[UUID(str(identity))] = day
                except ValueError:
                    continue
    for key, source in (("latest", overview), ("external_releases", supplement)):
        rows = source.get(key)
        if not isinstance(rows, list):
            continue
        for row in rows:
            if not isinstance(row, dict):
                continue
            if key == "external_releases" and (
                row.get("source") != "listenbrainz"
                or row.get("artist_mbid") != str(member.artist_mbid)
            ):
                continue
            day = eligible_day(row.get("release_date") or row.get("date"), member, today)
            if day is not None:
                try:
                    result.setdefault(UUID(str(row.get("release_id"))), day)
                except ValueError:
                    continue
    return result


def confirm_external_editions(
    http: MusicDiscoveryHttp,
    member: ReleaseAudienceMember,
    supplement: dict[str, object],
    today: date,
) -> dict[UUID, date]:
    """Recheck a new external-only release against the dated MB index, even on a warm D01."""
    rows = supplement.get("external_releases")
    if not isinstance(rows, list):
        return {}
    pending = {
        (release_title(row["title"]), day)
        for row in rows
        if isinstance(row, dict)
        and row.get("source") in {"apple", "yandex", "jamendo"}
        and row.get("artist_mbid") == str(member.artist_mbid)
        and isinstance(row.get("title"), str)
        and row["title"].strip()
        and (day := eligible_day(row.get("date"), member, today)) is not None
    }
    if not pending:
        return {}
    page = MusicBrainzDiscoveryProvider(http).recent_artist_releases(
        member.artist_mbid,
        min(day for _, day in pending),
        today,
        limit=50,
        offset=0,
        require_album_credit=True,
    )
    view = page.view()
    if view["next_offset"] is not None or view["truncated"]:
        return {}
    matches: dict[tuple[str, date], set[UUID]] = {}
    for candidate in page.items:
        first = precise_date(candidate.release_date)
        if first is None or candidate.release_id is None:
            continue
        key = release_title(candidate.title), first
        if key in pending and not reissue_label(candidate.title, candidate.disambiguation):
            matches.setdefault(key, set()).add(candidate.release_id)
    return {next(iter(ids)): day for (_, day), ids in matches.items() if len(ids) == 1}


class PersonalCatalog:
    """Refresh public D01 pages, independently of opening an Android artist screen."""

    def __init__(self, cache: CatalogPageCache, sources: ArtistReleaseSources) -> None:
        self.cache = cache
        self.index = ArtistReleaseIndex(cache, sources)

    def overview(
        self, http: MusicDiscoveryHttp, artist: UUID, now: datetime
    ) -> tuple[dict[str, object], dict[str, object]]:
        key = f"musicbrainz:artist-overview-v1:{artist}"
        saved = self.cache.saved(key)
        data = saved[0] if saved else {}
        retry = data.get("retry_at")
        if isinstance(retry, str) and datetime.fromisoformat(retry) > now:
            raise MetadataProviderError("personal_catalogue_cooldown")
        provider = MusicBrainzDiscoveryProvider(http)
        if (
            not saved
            or data.get("release_credits_version") != 1
            or (
                now - saved[1] >= INTERVAL - timedelta(minutes=15)
                or data.get("delta_offset") is not None
                or "retry_at" in data
            )
        ):
            previous = data if data.get("release_credits_version") == 1 else None
            try:
                # Finish the HTTP round trips outside the database transaction.
                fresh = build_artist_overview(provider, artist, previous, now.date())
                for _ in range(4):
                    if fresh.get("delta_offset") is None:
                        break
                    fresh = build_artist_overview(provider, artist, fresh, now.date())
                fresh["release_credits_version"] = 1
                fresh.pop("retry_at", None)
                data = self.cache.update(
                    key,
                    lambda _: fresh,
                    pending=lambda old: old == data,
                    retain=lambda _: True,
                )
            except MetadataProviderError:
                _LOG.warning("Personal release overview temporarily unavailable")
                raise

        candidates: list[dict[str, str]] = []

        def supplement() -> dict[str, object]:
            return self.index.supplement(
                artist,
                data,
                lambda: http.json(_MB + f"artist/{artist}?inc=url-rels&fmt=json"),
                lambda task: task(),
                scan=candidates,
            )

        if supplement().get("external_refreshing"):
            supplement()
        # A visible card is a presentation choice. Recheck each private edition separately.
        return data, {"external_releases": candidates}

    def check(
        self,
        http: PublicReleaseHttp,
        member: ReleaseAudienceMember,
        now: datetime,
        consume: Callable[[list[PersonalTrack]], None] | None,
        stopping: Callable[[], bool],
    ) -> None:
        metadata = _Metadata(http)
        data, extra = self.overview(metadata, member.artist_mbid, now)
        if consume is None:
            return
        seen: set[UUID] = set()
        editions = recent_editions(data, extra, member, now.date())
        try:
            editions.update(confirm_external_editions(metadata, member, extra, now.date()))
        except MetadataProviderError:
            _LOG.warning("Personal external release needs another confirmation pass")
        for release, day in editions.items():
            if stopping():
                break
            try:
                tracks = list(edition_tracks(metadata, member, release, day))
            except MetadataProviderError, KeyError, TypeError, ValueError:
                _LOG.warning("Personal release edition not confirmed")
                continue
            unique = {t.item.request_id: t for t in tracks if t.item.request_id not in seen}
            if unique:
                consume(list(unique.values()))
                seen.update(unique)

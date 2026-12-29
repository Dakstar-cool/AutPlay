"""Synthetic MusicBrainz pages. No HTTP, database or production credentials."""

from contextlib import nullcontext
from datetime import UTC, date, datetime, timedelta, timezone
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, Mock, patch
from uuid import UUID

import pytest
from autplay.adapters.postgresql.models import ArtistSubscriptionRow, CatalogBrowsePageRow
from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider
from autplay.application import follow_refresh
from autplay.application.follow_policy import FollowPolicy
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.application.release_approvals import ReleaseGrant
from autplay.application.subscription_release import recent_release
from autplay.domain.auth import AccountRole, Principal

ARTIST, OTHER, GUEST, RELEASE, TRACK, RECORDING = (UUID(int=i) for i in range(1, 7))
DAY = date(2026, 12, 24)


def test_exact_edition_must_be_current_and_no_earlier_than_the_subscription() -> None:
    now = datetime.combine(DAY, datetime.min.time(), tzinfo=UTC)
    follows = ArtistSubscriptionRow(subscribed_at=now - timedelta(days=10))
    preview = [{"release_id": str(RELEASE), "release_date": str(DAY)}]
    page = CatalogBrowsePageRow(observed_at=now, document={"latest": preview})
    assert recent_release(page, follows, RELEASE, now) == str(DAY)  # Existing cached preview.
    rejected_editions: tuple[object, ...] = (
        None,
        [],
        {},
        {str(OTHER): str(DAY)},
        {str(RELEASE): [str(DAY)]},
        {str(RELEASE): str(DAY)[:7]},
        {str(RELEASE): str(DAY - timedelta(days=7))},
        {str(RELEASE): str(DAY + timedelta(days=1))},
    )
    for rejected in rejected_editions:
        page.document = {"latest": preview, "recent_editions": rejected}
        assert recent_release(page, follows, RELEASE, now) is None
    valid = str(DAY - timedelta(days=6))
    page.document = {"latest": [], "recent_editions": {str(RELEASE): valid}}
    assert recent_release(page, follows, RELEASE, now) == valid
    follows.subscribed_at = now - timedelta(days=5)
    assert recent_release(page, follows, RELEASE, now) is None
    follows.subscribed_at = now - timedelta(days=6)
    page.observed_at = now - timedelta(hours=13)
    assert recent_release(page, follows, RELEASE, now) is None
    page.observed_at = now
    page.document["retry_at"] = (now + timedelta(seconds=30)).isoformat()
    assert recent_release(page, follows, RELEASE, now) is None


def test_subscription_and_database_clock_share_the_utc_catalogue_day() -> None:
    now = datetime(2026, 12, 24, 21, 30, tzinfo=UTC)
    local = now.astimezone(timezone(timedelta(hours=3)))
    follows = ArtistSubscriptionRow(subscribed_at=local)
    page = CatalogBrowsePageRow(
        observed_at=now, document={"recent_editions": {str(RELEASE): str(DAY)}}
    )
    assert recent_release(page, follows, RELEASE, now) == str(DAY)
    page.document = {"recent_editions": {str(RELEASE): str(local.date())}}
    assert recent_release(page, follows, RELEASE, local) is None


def _member(identity: UUID, join: str = "") -> dict[str, Any]:
    name = "Guest" if identity == GUEST else "Same name"
    return {"artist": {"id": str(identity), "name": name}, "joinphrase": join}


@pytest.mark.parametrize("delta", [False, True])
def test_artist_releases_ignore_conflicting_credit_and_keep_joint_and_cursor(delta: bool) -> None:
    http = Mock()
    official = {"status": "Official", "date": str(DAY), "title": "New"}
    http.json.return_value = {
        "count" if delta else "release-count": 3,
        "releases": [
            {**official, "id": str(OTHER), "artist-credit": [_member(OTHER)]},
            {
                **official,
                "id": str(RELEASE),
                "artist-credit": [_member(GUEST, " & "), _member(ARTIST)],
            },
        ],
    }
    provider = MusicBrainzDiscoveryProvider(http)
    page = (
        provider.recent_artist_releases(ARTIST, DAY, DAY, limit=2, offset=0)
        if delta
        else provider.artist_releases(ARTIST, limit=2, offset=0)
    )
    assert page.view()["next_offset"] == 2
    assert [row.release_id for row in page.items] == [RELEASE]


@pytest.mark.parametrize("delta", [False, True])
def test_guest_credited_only_on_an_edition_track_survives_the_release_filter(delta: bool) -> None:
    http = Mock()
    track = {
        "id": str(TRACK),
        "recording": {"id": str(RECORDING)},
        "artist-credit": [_member(OTHER, " feat. "), _member(GUEST)],
    }
    release = {
        "id": str(RELEASE),
        "title": "Compilation",
        "status": "Official",
        "artist-credit": [_member(OTHER)],
        "media": [{"tracks": [track]}],
    }
    http.json.return_value = {"count" if delta else "release-count": 1, "releases": [release]}
    provider = MusicBrainzDiscoveryProvider(http)
    page = (
        provider.recent_artist_releases(GUEST, DAY, DAY, limit=1, offset=0)
        if delta
        else provider.artist_releases(GUEST, limit=1, offset=0)
    )
    assert [row.release_id for row in page.items] == [RELEASE]
    http.json.assert_called_once()


def test_artist_release_page_does_not_reuse_unverified_saved_credits() -> None:
    actor = Principal(UUID(int=20), UUID(int=21), UUID(int=22), AccountRole.USER)
    old_key = f"musicbrainz:artist_releases:{ARTIST}:25:0"
    cache = Mock()
    stale = ({"items": [{"release_id": str(OTHER)}]}, datetime.now(UTC))
    cache.saved.side_effect = lambda key: stale if key == old_key else None
    cache.read.side_effect = lambda key, load: load()
    http = Mock()
    http.json.return_value = {"release-count": 0, "releases": []}
    service = MusicDiscoveryService(
        lambda _: nullcontext(MusicBrainzDiscoveryProvider(http)), cache
    )
    assert service.artist_releases(actor, ARTIST, schedule=Mock())["items"] == []
    assert cache.saved.call_args.args[0] == cache.read.call_args.args[0] != old_key


def test_legacy_overview_is_rebuilt_once_under_the_shared_subscription_key() -> None:
    actor = Principal(UUID(int=20), UUID(int=21), UUID(int=22), AccountRole.USER)
    key = f"musicbrainz:artist-overview-v1:{ARTIST}"
    now = datetime.now(UTC)
    stale = {"release_id": str(OTHER), "release_date": str(now.date())}
    old: dict[str, Any] = {
        "baseline_id": str(OTHER),
        "baseline_day": str(now.date()),
        "checked_day": str(now.date()),
        "tracks": {"items": []},
        "releases": {"items": [stale]},
        "latest": [stale],
    }
    cache = Mock()
    cache.saved.return_value = (old, now)

    def update(name: str, refresh: Any, *, pending: Any) -> dict[str, Any]:
        assert name == key and pending(old)
        refreshed: dict[str, Any] = refresh(old)
        assert not pending(refreshed)
        cache.saved.return_value = (refreshed, now)
        return refreshed

    cache.update.side_effect = update
    http = Mock()
    http.json.side_effect = [
        {"recordings": [], "recording-count": 0},
        {
            "release-count": 1,
            "releases": [
                {
                    "id": str(RELEASE),
                    "title": "New",
                    "date": str(now.date()),
                    "status": "Official",
                    "artist-credit": [_member(ARTIST)],
                }
            ],
        },
    ]
    service = MusicDiscoveryService(
        lambda _: nullcontext(MusicBrainzDiscoveryProvider(http)), cache
    )
    for _ in range(2):
        page = service.artist_overview(actor, ARTIST, Mock(), known_baseline=OTHER)
        latest = page["latest"]
        assert isinstance(latest, dict) and [r["release_id"] for r in latest["items"]] == [
            str(RELEASE)
        ]
        assert page["contract_version"] == "artist-overview-v1" and page["baseline_id"] != str(
            OTHER
        )
    assert http.json.call_count == 2
    cache.update.assert_called_once()


def test_busy_cache_cannot_certify_unverified_release_credits() -> None:
    actor = Principal(UUID(int=20), UUID(int=21), UUID(int=22), AccountRole.USER)
    old = {
        "baseline_id": str(OTHER),
        "tracks": {"items": []},
        "releases": {"items": []},
        "latest": [{"release_id": str(OTHER)}],
    }
    cache = Mock()
    cache.saved.return_value = (old, datetime.now(UTC))
    cache.update.return_value = old
    with pytest.raises(MusicError) as caught:
        MusicDiscoveryService(Mock(), cache).artist_overview(actor, ARTIST, Mock())
    assert caught.value.status_code == 503 and caught.value.retryable


def _discovery(
    fallback: bool, join: str, *, flat: bool = False, no_ids: bool = False
) -> tuple[MusicDiscoveryService, Mock]:
    http = Mock()
    row: dict[str, Any] = {
        "id": str(TRACK),
        "recording": {"id": str(RECORDING), "title": "Song", "length": 180000},
    }
    credit = [_member(ARTIST, join), _member(GUEST)]
    (row["recording"] if fallback else row)["artist-credit"] = credit
    if flat:
        row["artist-credit"] = [{"name": f"Same name{join}Guest"}]
    if no_ids:
        row["artist-credit"] = [{"name": "Same name"}]
    http.json.return_value = {
        "id": str(RELEASE),
        "title": "Edition",
        "date": str(DAY),
        "media": [{"position": 1, "tracks": [row]}],
    }
    cache = Mock()
    cache.available_recordings.return_value = {}
    cache.read.side_effect = lambda key, load: load()
    provider = MusicBrainzDiscoveryProvider(http)
    service = MusicDiscoveryService(lambda _: nullcontext(provider), cache)
    return service, cache


@pytest.mark.parametrize("fallback", [False, True])
@pytest.mark.parametrize("join", [" feat. ", " & "])
def test_release_track_preserves_guest_evidence_for_subscription_policy(
    fallback: bool, join: str
) -> None:
    service, cache = _discovery(fallback, join)
    actor = Principal(UUID(int=20), UUID(int=21), UUID(int=22), AccountRole.USER)
    page = service.release_tracks(actor, RELEASE)
    items = page["items"]
    assert isinstance(items, list) and len(items) == 1
    assert items[0].get("guest_artist_ids", []) == ([str(GUEST)] if join == " feat. " else [])
    assert [m["mbid"] for m in items[0]["artist_members"]] == [str(ARTIST), str(GUEST)]
    assert items[0]["acquisition_allowed"] is False
    if join == " feat. ":
        assert cache.read.call_args.args[0] != f"musicbrainz:album-edition-v2:{RELEASE}"


def test_flat_track_label_does_not_hide_structured_guest_on_recording() -> None:
    service, cache = _discovery(True, " feat. ", flat=True)
    actor = Principal(UUID(int=20), UUID(int=21), UUID(int=22), AccountRole.USER)
    old_key = f"musicbrainz:album-edition-v2:{RELEASE}"
    stale = ({"items": [{"recording_id": str(RECORDING)}]}, datetime.now(UTC))
    cache.saved.side_effect = lambda key: stale if key == old_key else None
    items = service.release_tracks(actor, RELEASE, schedule=Mock())["items"]
    assert isinstance(items, list) and items[0].get("guest_artist_ids") == [str(GUEST)]
    assert cache.saved.call_args.args[0] == cache.read.call_args.args[0] != old_key


@pytest.mark.parametrize(
    ("artist", "recording", "allow", "no_ids", "expected"),
    [
        (GUEST, RECORDING, False, False, "edition_excluded"),
        (GUEST, RECORDING, True, False, "source_unavailable"),
        (ARTIST, RECORDING, False, False, "source_unavailable"),
        (OTHER, RECORDING, True, False, "artist_not_credited"),
        (GUEST, TRACK, True, False, "recording_unavailable"),
        (ARTIST, RECORDING, False, True, "artist_not_credited"),
    ],
)
def test_catalogue_guest_is_checked_even_if_grant_says_primary(
    artist: UUID, recording: UUID, allow: bool, no_ids: bool, expected: str
) -> None:
    service, _ = _discovery(False, " feat. ", no_ids=no_ids)
    now = datetime.combine(DAY, datetime.min.time(), tzinfo=UTC)
    actor = Principal(UUID(int=20), UUID(int=21), UUID(int=22), AccountRole.USER)
    subscription = UUID(int=30)
    grant = ReleaseGrant.model_validate(
        dict(
            owner=actor.user_id,
            artist=artist,
            release=RELEASE,
            recording=recording,
            provider="YouTube",
            candidate="candidate00",
            guest=False,
            reissue=False,
            expires_at=(now + timedelta(hours=1)).isoformat(),
        )
    )
    sources = MagicMock()
    session = sources.sessions.return_value.__enter__.return_value
    session.get.side_effect = [
        SimpleNamespace(subscription_id=subscription, subscribed_at=now),
        SimpleNamespace(
            observed_at=now,
            document={"latest": [{"release_id": str(RELEASE), "release_date": str(DAY)}]},
        ),
    ]
    policy = FollowPolicy(enabled=True, include_guests=allow, revision=1, provider="YouTube")
    refresh = follow_refresh.FollowReleaseRefresh(service, sources, Path("unused"), bulk_slots=1)
    with (
        patch.object(follow_refresh, "datetime") as clock,
        patch.object(follow_refresh, "load_policy", return_value=policy),
        patch.object(follow_refresh, "background_allowed", return_value=True),
        patch.object(follow_refresh, "ResourceAuthorityGate"),
        patch.object(follow_refresh, "release_grants", return_value=[grant]),
        patch.object(follow_refresh, "_catalog_turn", return_value=nullcontext(True)),
        patch.object(refresh, "_search", return_value={"candidates": []}) as search,
    ):
        clock.now.return_value = now
        outcome = refresh._offer(actor, subscription, 1, grant)
    assert outcome == expected
    assert search.call_count == int(expected == "source_unavailable")
    sources.select_followed.assert_not_called()

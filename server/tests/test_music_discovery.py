from __future__ import annotations

import hashlib
import json
from collections.abc import Callable, Iterator
from contextlib import contextmanager, nullcontext
from copy import deepcopy
from dataclasses import replace
from datetime import UTC, date, datetime, timedelta
from typing import Any, cast
from unittest.mock import Mock, patch
from urllib.parse import parse_qs, urlsplit
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.application.artist_overview import artist_overview_view, build_artist_overview
from autplay.application.artist_portraits import RAMMSTEIN, wikidata_portrait
from autplay.application.catalog_downloads import CatalogDownloads
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.catalog_artwork import catalogue_api_url, commons_thumbnail
from autplay.domain.catalogue_context import CatalogueContextEntity, CatalogueTrackCard
from autplay.domain.music_discovery import (
    MusicDiscoveryCard,
    MusicDiscoveryEntity,
    MusicDiscoveryKind,
    MusicDiscoveryPage,
    MusicDiscoveryValidationError,
    discovery_page_bounds,
    discovery_query,
)
from autplay.ports.music_discovery import MusicDiscoveryProvider
from autplay.ports.track_metadata import MetadataProviderError


@pytest.mark.parametrize("entity", list(MusicDiscoveryEntity))
def test_catalogue_card_is_namespaced_evidence_and_never_a_selected_source(
    entity: MusicDiscoveryEntity,
) -> None:
    card = MusicDiscoveryCard(entity, uuid4(), "Song (Live / Remix)", artist="AC/DC")
    view = card.view()
    assert view["id"] == f"musicbrainz:{entity}:{card.entity_id}"
    assert view["acquisition_allowed"] is False and view["availability"] == "METADATA_ONLY"
    assert "candidate_id" not in view and "search_id" not in view
    if entity in {MusicDiscoveryEntity.ARTIST, MusicDiscoveryEntity.RELEASE}:
        assert view["download_search_query"] is None and view["can_browse_tracks"] is True
    else:
        assert view["download_search_query"] == "AC/DC Song (Live / Remix)"
        assert view["can_browse_tracks"] is False


def test_official_release_priority_uses_only_requested_recordings() -> None:
    artist = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    first, other = uuid4(), uuid4()
    document = json.dumps({"recordings": [{"id": str(first)}, {"id": str(uuid4())}]}).encode()
    reader = Mock(side_effect=[document, MetadataProviderError("metadata_provider_busy"), None])
    service = MusicDiscoveryService(Mock(), read_public=reader)
    assert service.official_recordings(artist, [first, other]) == {str(first)}
    principal, url = reader.call_args.args
    params = parse_qs(urlsplit(url).query)
    assert principal == artist and params["limit"] == ["2"]
    assert params["query"] == [
        "status:official AND (" + " OR ".join(f'rid:"{r}"' for r in sorted([first, other])) + ")"
    ]
    assert service.official_recordings(artist, [first]) == set()
    assert service.official_recordings(artist, [first]) == set()


def test_source_lookup_suggestion_requires_artist_and_keeps_complete_versions() -> None:
    assert (
        MusicDiscoveryCard(MusicDiscoveryEntity.RECORDING, uuid4(), "Track").download_search_query
        is None
    )
    long = MusicDiscoveryCard(
        MusicDiscoveryEntity.RECORDING, uuid4(), "a" * 195 + " Live", artist="Artist"
    )
    assert long.download_search_query is None
    assert discovery_query("  AC/DC\tSong   (Live)  ") == "AC/DC Song (Live)"


def test_disambiguation_only_versions_survive_lookup_and_conflicting_titles_need_manual_query() -> (
    None
):
    card = MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE_TRACK,
        uuid4(),
        "Song",
        artist="Artist",
        recording_title="Song",
        disambiguation="live at Venue",
    )
    assert card.download_search_query == "Artist Song (live at Venue)"
    conflicting = MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE_TRACK,
        uuid4(),
        "Song (Remix)",
        artist="Artist",
        recording_title="Song (Live)",
    )
    assert conflicting.download_search_query is None
    session = replace(card, disambiguation="Stabal Session")
    assert session.download_search_query == "Artist Song (Stabal Session)"
    assert replace(session, recording_title="Song (Another Session)").download_search_query is None


def test_discography_uses_the_next_matching_audio_if_the_first_source_disappears() -> None:
    sources = Mock()
    acq = str(uuid4())
    sources.status.return_value = {
        "acquisition_id": acq,
        "state": "FAILED",
        "error_code": "provider_source_unavailable",
    }
    sources.select.return_value = {"acquisition_id": str(uuid4()), "state": "READY"}
    service = CatalogDownloads(Mock(), Mock(), Mock(), sources)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    recording, operation, search = uuid4(), uuid4(), uuid4()
    item: dict[str, Any] = {
        "state": "queued",
        "acquisition": acq,
        "candidate": "unavailable",
        "search": str(search),
        "alternate_candidates": ["second"],
    }
    state = {"scope": {"kind": "artist"}, "recordings": {str(recording): item}, "poll": 0}
    service._download(actor, operation, state)
    assert item["state"] == "available" and "acquisition" not in item
    service._download(actor, operation, state)
    sources.select.assert_called_once_with(
        actor, search, "second", recording_mbid=recording, bulk=True, catalog_operation=operation
    )
    assert item["state"] == "vault"


def test_discography_reports_completed_audio_while_download_queue_is_full(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    queued, waiting = str(uuid4()), str(uuid4())
    sources = Mock()
    sources.select.side_effect = MusicError(
        "music_queue_full", "Wait for a slot.", 429, retryable=True, retry_after_seconds=9
    )
    sources.status.return_value = {"acquisition_id": queued, "state": "READY"}
    service = CatalogDownloads(Mock(), Mock(), Mock(), sources)
    monkeypatch.setattr(service, "_take_turn", Mock(return_value=True))
    prior = {
        "phase": "downloading",
        "scope": {"kind": "artist"},
        "recordings": {
            queued: {"state": "queued", "acquisition": queued},
            waiting: {"state": "available", "search": waiting, "candidate": "next"},
        },
        "poll": 0,
    }
    row = Mock(operation_id=uuid4(), document=prior)
    state = service._advance(Mock(), actor, row, deepcopy(prior), datetime.now(UTC))
    assert state["recordings"][queued]["state"] == "vault"
    assert state["recordings"][waiting]["state"] == "available"
    assert state["wait_reason"] == "music_queue_full" and state["poll"] == 1
    assert (
        datetime.fromisoformat(state["retry_at"]) - datetime.fromisoformat(state["queued_at"])
    ).total_seconds() == 9
    sources.status.assert_called_once_with(actor, UUID(queued))


def test_discography_waits_for_exact_operator_audio_then_falls_back_to_native_search(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    operation, exact, wrong = uuid4(), uuid4(), uuid4()
    cards: dict[str, dict[str, object]] = {
        str(recording): {
            "state": "available",
            "source_title": title,
            "operator_card": CatalogueTrackCard(
                CatalogueContextEntity.RECORDING,
                recording,
                recording,
                title,
                "Artist",
                duration_ms=100000,
            ).document(),
        }
        for recording, title in ((exact, "Song"), (wrong, "Other"))
    }
    control = Mock()
    control.submit_catalogue.return_value = True
    control.catalogue_available.return_value = True
    control.catalogue_receipts.return_value = None
    control.catalogue_progress.return_value = {"total": 2, "processed": 1}
    service = CatalogDownloads(Mock(), Mock(), Mock(), Mock(), catalogue_acquisition=control)
    state: dict[str, object] = {
        "scope": {"kind": "artist"},
        "phase": "downloading",
        "recordings": cards,
    }
    assert service._operator_pass(owner, operation, state)
    assert state["operator_submitted"] is True
    assert state["source_progress"] == {"total": 2, "processed": 1}
    control.catalogue_available.return_value = False
    assert service._operator_pass(owner, operation, state)
    assert all(item["state"] == "available" for item in cards.values())
    control.catalogue_receipts.return_value = (
        datetime.now(UTC).timestamp(),
        {
            recording: {
                "title": "Song",
                "artist": "Artist",
                "duration_ms": 100000,
                "sha256": "a" * 64,
            }
            for recording in cards
        },
    )
    ready = Mock(return_value=None)
    monkeypatch.setattr(service, "_operator_ready_ref", ready)
    reused = Mock(return_value={})
    monkeypatch.setattr(service, "_operator_existing_refs", reused)
    assert service._operator_pass(owner, operation, state)
    assert cards[str(exact)]["state"] == "available"
    assert cards[str(wrong)]["state"] == "pending"
    assert cards[str(wrong)]["operator_tried"] is True
    assert [card.recording_mbid for _, card in reused.call_args.args[1]] == [exact]
    reference = uuid4()
    ready.return_value = reference
    assert not service._operator_pass(owner, operation, state)
    assert "source_progress" not in state
    assert cards[str(exact)]["state"] == "vault"
    assert cards[str(exact)]["operator_ref"] == str(reference)
    control.submit_catalogue.assert_called_once()


@pytest.mark.parametrize("outcome", ["stored", "removed", "review"])
def test_archived_operator_track_never_restarts_provider_search(
    monkeypatch: pytest.MonkeyPatch, outcome: str
) -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    recording, reference = uuid4(), uuid4()
    card = CatalogueTrackCard(
        CatalogueContextEntity.RECORDING, recording, recording, "Song", "Artist", duration_ms=100000
    )
    item: dict[str, Any] = {
        "state": "available",
        "source_title": "Song",
        "operator_card": card.document(),
    }
    receipt = (
        {"needs_review": True}
        if outcome == "review"
        else {
            "stored_in_vault": True,
            "title": "Song",
            "artist": "Artist",
            "duration_ms": 100000,
            "sha256": "a" * 64,
        }
    )
    control, sources = Mock(), Mock()
    control.catalogue_receipts.return_value = (1.0, {str(recording): receipt})
    service = CatalogDownloads(Mock(), Mock(), Mock(), sources, catalogue_acquisition=control)
    ready = Mock(return_value=reference if outcome == "stored" else None)
    monkeypatch.setattr(service, "_operator_ready_ref", ready)
    state = {"operator_submitted": True, "recordings": {str(recording): item}}
    assert not service._operator_pass(owner, uuid4(), state)
    assert item["state"] == ("vault" if outcome == "stored" else "failed")
    assert "operator_card" not in item and "operator_tried" not in item
    assert ready.call_count == int(outcome != "review")
    sources.search.assert_not_called()


def test_discography_checks_each_recording_only_once_in_vault() -> None:
    discovery = Mock()
    sources = Mock()
    service = CatalogDownloads(Mock(), discovery, Mock(), sources)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    operation = uuid4()
    recordings = {str(uuid4()): {"state": "pending", "title": ""} for _ in range(120)}
    ready = next(iter(recordings))
    discovery.page_cache.available_recordings.side_effect = lambda _, keys: (
        {ready: str(uuid4())} if ready in keys else {}
    )
    state = {"scope": {"kind": "artist"}, "recordings": recordings}
    for _ in range(4):
        service._inspect(actor, operation, state)
    batches = [call.args[1] for call in discovery.page_cache.available_recordings.call_args_list]
    assert [len(batch) for batch in batches] == [50, 50, 20]
    assert [key for batch in batches for key in batch] == sorted(recordings)
    assert recordings[ready]["state"] == "vault"
    assert sum(item["state"] == "missing" for item in recordings.values()) == 1
    sources.search.assert_not_called()


def test_discography_prefers_the_official_standard_recording_and_keeps_distinct_editions() -> None:
    state: dict[str, Any] = {"scope": {"kind": "artist"}, "recordings": {}}
    for title, note, official in (
        ("Song", "Stabal Session", True),
        ("Song (Slowed)", None, False),
        ("Song", None, False),
        ("The Session", None, True),
    ):
        key = str(uuid4())
        CatalogDownloads._add(
            state, {"recording_id": key, "title": title, "disambiguation": note}, official=official
        )
    ordered = sorted(state["recordings"].values(), key=lambda item: item["priority"])
    assert [item["source_title"] for item in ordered] == [
        "The Session",
        "Song",
        "Song (Stabal Session)",
        "Song (Slowed)",
    ]


def test_paging_advances_by_raw_rows_and_honestly_marks_offset_ceiling() -> None:
    card = MusicDiscoveryCard(MusicDiscoveryEntity.ARTIST, uuid4(), "Artist")
    page = MusicDiscoveryPage((card,), 3, 0, 5, 3).view()
    assert page["next_offset"] == 3 and page["truncated"] is False
    capped = MusicDiscoveryPage((card,), 1, 1000, 2000, 1).view()
    assert capped["next_offset"] is None and capped["truncated"] is True
    empty = MusicDiscoveryPage((), 25, 0, 0, 0).view()
    assert empty["next_offset"] is None and empty["truncated"] is False


@pytest.mark.parametrize("limit,offset", [(0, 0), (51, 0), (True, 0), (1, -1), (1, 1001)])
def test_catalogue_paging_is_bounded_before_provider_access(limit: int, offset: int) -> None:
    with pytest.raises(MusicDiscoveryValidationError):
        discovery_page_bounds(limit, offset)


class Provider:
    def __init__(self, error: MetadataProviderError | None = None) -> None:
        self.error = error
        self.calls: list[tuple[str, object, int, int]] = []

    def search(
        self, query: str, kind: MusicDiscoveryKind, *, limit: int, offset: int
    ) -> MusicDiscoveryPage:
        self.calls.append((query, kind, limit, offset))
        if self.error:
            raise self.error
        return MusicDiscoveryPage((), limit, offset, 0, 0)

    def artist_releases(self, artist_id: object, *, limit: int, offset: int) -> MusicDiscoveryPage:
        return self.search(str(artist_id), MusicDiscoveryKind.ARTIST, limit=limit, offset=offset)

    def artist_tracks(self, artist_id: object, *, limit: int, offset: int) -> MusicDiscoveryPage:
        return self.search(str(artist_id), MusicDiscoveryKind.ARTIST, limit=limit, offset=offset)

    def release_tracks(self, release_id: object, *, limit: int, offset: int) -> MusicDiscoveryPage:
        return self.search(str(release_id), MusicDiscoveryKind.ALBUM, limit=limit, offset=offset)


def test_service_opens_and_closes_a_fresh_owner_context_and_validates_before_opening() -> None:
    owners: list[Principal] = []
    closed: list[Principal] = []
    provider = Provider()

    @contextmanager
    def factory(principal: Principal) -> Iterator[MusicDiscoveryProvider]:
        owners.append(principal)
        try:
            yield provider
        finally:
            closed.append(principal)

    service = MusicDiscoveryService(factory)
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    other = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    service.search(owner, "  AC/DC  ", MusicDiscoveryKind.ARTIST)
    service.artist_tracks(other, uuid4(), limit=5, offset=10)
    service.release_tracks(owner, uuid4(), limit=1)
    assert owners == closed == [owner, other, owner]
    assert provider.calls[0] == ("AC/DC", MusicDiscoveryKind.ARTIST, 25, 0)
    for query in ("", " ", "a" * 201, "a\x00b"):
        with pytest.raises(MusicError) as error:
            service.search(owner, query, MusicDiscoveryKind.ARTIST)
        assert error.value.status_code == 422
    with pytest.raises(MusicError):
        service.artist_tracks(owner, uuid4(), limit=51)
    assert owners == [owner, other, owner]


@pytest.mark.parametrize(
    "provider_code,status,public_code",
    [
        ("metadata_provider_busy", 503, "music_discovery_busy"),
        ("metadata_network_unavailable", 503, "music_discovery_unavailable"),
        ("metadata_response_invalid", 503, "music_discovery_unavailable"),
        ("metadata_release_missing", 404, "music_discovery_entity_not_found"),
    ],
)
def test_provider_errors_are_not_fake_empty_successes(
    provider_code: str,
    status: int,
    public_code: str,
) -> None:
    from contextlib import nullcontext

    provider = Provider(MetadataProviderError(provider_code, retryable=False))
    service = MusicDiscoveryService(lambda _: nullcontext(provider))
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    with pytest.raises(MusicError) as error:
        service.search(owner, "Artist", MusicDiscoveryKind.ARTIST)
    assert error.value.status_code == status and error.value.code == public_code
    assert error.value.retryable is False


def test_official_artist_releases_advance_over_filtered_editions() -> None:
    from autplay.adapters.public_music_search import MusicBrainzDiscoveryProvider

    artist, release, group = uuid4(), uuid4(), uuid4()

    class Http:
        def json(self, url: str) -> dict[str, object]:
            assert f"artist={artist}" in url and "status=official" in url
            return {
                "release-count": 3,
                "release-offset": 0,
                "releases": [
                    {
                        "id": str(release),
                        "title": "Joint edition",
                        "date": "2026-05",
                        "status": "Official",
                        "release-group": {"id": str(group), "primary-type": "Single"},
                    },
                    {"id": str(uuid4()), "title": "Demo", "status": "Bootleg"},
                ],
            }

    page = MusicBrainzDiscoveryProvider(Http()).artist_releases(artist, limit=2, offset=0)
    assert page.view()["next_offset"] == 2
    assert [(row.release_id, row.release_date, row.release_group_id) for row in page.items] == [
        (release, "2026-05", group),
    ]


def test_ranking_failure_preserves_artist_identity_and_skips_unrelated_recordings() -> None:

    artist, recording, internal, unrelated = (uuid4() for _ in range(4))
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)

    def artist_recordings(owner_id: UUID, artist_id: UUID) -> tuple[str, dict[str, str]]:
        assert (owner_id, artist_id) == (owner.user_id, artist)
        return str(artist), {str(recording): str(internal)}

    def read(key: str, loader: Callable[[], dict[str, object]]) -> dict[str, object]:
        return loader()

    cache = Mock(spec_set=CatalogPageCache)
    cache.artist_recordings.side_effect = artist_recordings
    cache.read.side_effect = read

    def read_public(principal: Principal, url: str) -> bytes:
        assert principal == owner and url.endswith(str(artist))
        return json.dumps(
            [
                {
                    "artist_mbids": [str(artist)],
                    "recording_mbid": str(recording),
                    "total_listen_count": 19,
                },
                {
                    "artist_mbids": [str(artist)],
                    "recording_mbid": str(unrelated),
                    "total_listen_count": 90,
                },
            ]
        ).encode()

    service = MusicDiscoveryService(lambda _: nullcontext(Provider()), cache, read_public)
    ranked = service.artist_ranking(owner, artist)
    assert ranked["artist_mbid_confirmed"] is True
    assert ranked["counts"] == {str(internal): 19}
    assert ranked["library_recordings"] == {str(recording): str(internal)}
    assert ranked["recording_counts"] == {str(recording): 19, str(unrelated): 90}
    service.read_public = lambda *_: None
    unavailable = service.artist_ranking(owner, artist)
    assert unavailable["artist_mbid_confirmed"] is True
    assert unavailable["artist_mbid"] == str(artist) and unavailable["ranking_available"] is False


def test_artist_name_fallback_requires_one_exact_match_and_a_complete_result() -> None:
    group, other, local = uuid4(), uuid4(), uuid4()
    principal = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    cache = Mock(spec_set=CatalogPageCache)
    cache.artist_recordings.return_value = (None, {})
    cache.read.side_effect = lambda key, read: (
        read() if key.startswith("musicbrainz:query-v1:") else {}
    )
    rows = [
        {"id": str(other), "name": "ICE NINE KILLERS", "country": "AU"},
        {"id": str(group), "name": "Ice Nine Kills", "country": "US"},
    ]
    doc = {"count": 2, "artists": rows}

    def read(actor: Principal, url: str) -> bytes:
        assert parse_qs(urlsplit(url).query)["query"] == ['artist:"Ice Nine Kills"']
        return json.dumps(doc).encode()

    service = MusicDiscoveryService(lambda _: nullcontext(Provider()), cache, read)

    def resolve() -> dict[str, object]:
        return service.artist_ranking(principal, local, "Ice Nine Kills")

    fallback = resolve()
    assert fallback["artist_mbid"] == str(group)
    assert fallback["artist_mbid_confirmed"] is False
    rows[0]["name"] = "ICE NINE KILLS"
    assert "artist_mbid" not in resolve()
    regional = service.artist_ranking(principal, local, "Ice Nine Kills", "US")
    assert regional["artist_mbid"] == str(group)
    assert regional["artist_mbid_confirmed"] is False
    doc["count"] = 51
    assert "artist_mbid" not in resolve()


def test_late_indexed_album_newer_than_last_release_enters_an_existing_overview() -> None:
    artist, old, new = uuid4(), uuid4(), uuid4()

    def release(identity: UUID, title: str, day: str) -> MusicDiscoveryCard:
        return MusicDiscoveryCard(
            MusicDiscoveryEntity.RELEASE, identity, title, release_id=identity, release_date=day
        )

    class DelayedIndex(Provider):
        def artist_releases(
            self, artist_id: object, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            return MusicDiscoveryPage(
                (release(old, "Play Dead", "2026-06-26"),), limit, offset, 1, 1
            )

        def recent_artist_releases(
            self, artist_id: UUID, start: date, end: date, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            assert start <= date(2026, 11, 9) <= end
            return MusicDiscoveryPage(
                (release(new, "A Very Vicious Christmas", "2026-11-09"),), limit, offset, 1, 1
            )

    provider = DelayedIndex()
    saved = build_artist_overview(provider, artist, None, date(2026, 11, 25))
    page = build_artist_overview(provider, artist, saved, date(2026, 11, 27))
    assert [row["release_id"] for row in cast(list[dict[str, object]], page["latest"])] == [
        str(new),
        str(old),
    ]


def test_artist_overview_keeps_fourteen_day_boundary_even_with_a_newer_edition() -> None:
    artist, newest, boundary = uuid4(), uuid4(), uuid4()
    today = date(2026, 12, 24)
    cutoff = today - timedelta(days=14)

    def card(identity: UUID, day: date) -> MusicDiscoveryCard:
        return MusicDiscoveryCard(
            MusicDiscoveryEntity.RELEASE,
            identity,
            "Release",
            release_id=identity,
            release_date=day.isoformat(),
        )

    class LateEdition(Provider):
        def artist_releases(
            self, artist_id: object, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            return MusicDiscoveryPage((card(newest, today),), limit, offset, 2, 1)

        def recent_artist_releases(
            self, artist_id: UUID, start: date, end: date, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            assert start == today.replace(day=1) <= cutoff and end == today and offset == 0
            return MusicDiscoveryPage((card(boundary, cutoff),), limit, offset, 1, 1)

    provider = LateEdition()
    preview = build_artist_overview(provider, artist, None, today)
    assert preview["delta_start"] == today.replace(day=1).isoformat()
    for saved in (preview, {**preview, "checked_day": today.isoformat(), "delta_offset": None}):
        refreshed = build_artist_overview(provider, artist, saved, today)
        assert [
            row["release_id"] for row in cast(list[dict[str, object]], refreshed["latest"])
        ] == [
            str(newest),
            str(boundary),
        ]


@pytest.mark.parametrize("incremental", [False, True])
@pytest.mark.parametrize("today", [date(2026, 12, 14), date(2026, 12, 6)])
def test_artist_overview_keeps_exact_boundary_when_an_edition_has_only_a_month(
    today: date, incremental: bool
) -> None:
    artist, group = uuid4(), uuid4()

    def card(day: str, family: UUID | None = None) -> MusicDiscoveryCard:
        identity = uuid4()
        return MusicDiscoveryCard(
            MusicDiscoveryEntity.RELEASE,
            identity,
            "Album",
            release_id=identity,
            release_group_id=family,
            release_date=day,
        )

    boundary = card("2026-11-30", group)  # D-14 for likes, D-6 for subscriptions.
    incomplete = card("2026-12", group)
    newest, other_month, older = card(today.isoformat()), card("2026-12"), card("2026-11-29")

    class Editions(Provider):
        def artist_releases(
            self, artist_id: object, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            rows: tuple[MusicDiscoveryCard, ...] = (older, other_month, boundary, newest)
            if not incremental:
                rows += (incomplete,)
            return MusicDiscoveryPage(rows, limit, offset, len(rows), len(rows))

        def recent_artist_releases(
            self, artist_id: UUID, start: date, end: date, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            return MusicDiscoveryPage((incomplete,), limit, offset, 1, 1)

    provider = Editions()
    data = build_artist_overview(provider, artist, None, today)
    if incremental:
        data = build_artist_overview(provider, artist, data, today)
    assert data["latest"] == [row.view() for row in (newest, other_month, boundary, older)]


def test_recent_release_index_failure_resumes_from_edition_browse() -> None:
    artist = uuid4()

    class FallbackProvider(Provider):
        def recent_artist_releases(
            self, artist_id: UUID, start: date, end: date, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            raise MetadataProviderError("metadata_provider_unavailable", retryable=True)

    provider = Mock(spec_set=FallbackProvider)
    edition = MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE,
        uuid4(),
        "New single",
        release_id=uuid4(),
        release_date="2026-11-09",
    )
    provider.artist_tracks.return_value = MusicDiscoveryPage((), 25, 0, 0, 0)
    provider.artist_releases.side_effect = [
        MusicDiscoveryPage((), 25, 0, 0, 0),
        MusicDiscoveryPage((edition,), 50, 0, 1, 1),
    ]
    provider.recent_artist_releases.side_effect = MetadataProviderError(
        "metadata_provider_unavailable", retryable=True
    )
    base = build_artist_overview(provider, artist, None, date(2026, 11, 25))
    pending = build_artist_overview(provider, artist, base, date(2026, 11, 27))
    assert pending["browse_latest"] and pending["delta_offset"] == 0
    final = build_artist_overview(provider, artist, pending, date(2026, 11, 27))
    assert final["latest"] == [edition.view()] and final["delta_offset"] is None
    provider.recent_artist_releases.assert_called_once()


def test_artist_snapshot_updates_latest_without_rereading_tracks_or_replacing_editions() -> None:
    artist, edition, alternate, group = (uuid4() for _ in range(4))
    today = date(2026, 11, 25)
    calls: list[tuple[date, date, int]] = []

    class WithReleases(Provider):
        def recent_artist_releases(
            self, artist_id: UUID, start: date, end: date, *, limit: int, offset: int
        ) -> MusicDiscoveryPage:
            assert artist_id == artist
            calls.append((start, end, offset))
            identity = alternate if offset else edition
            card = MusicDiscoveryCard(
                MusicDiscoveryEntity.RELEASE,
                identity,
                "Album",
                release_id=identity,
                release_date="2026-11-25" if offset else "2026-11-24",
                release_group_id=group,
            )
            return MusicDiscoveryPage((card,), limit, offset, 2, 1)

    provider = WithReleases()
    base = build_artist_overview(provider, artist, None, today - timedelta(days=1))
    token = UUID(str(base["baseline_id"]))
    first = build_artist_overview(provider, artist, base, today)
    assert first["delta_offset"] == 1 and first["checked_day"] == base["checked_day"]
    final = build_artist_overview(provider, artist, first, today)
    # A release known only to November can be indexed at the first day of that month.
    assert calls == [(date(2026, 11, 1), today, 0), (date(2026, 11, 1), today, 1)]
    assert len(provider.calls) == 2
    assert final["tracks"] == base["tracks"] and final["releases"] == base["releases"]
    patch = artist_overview_view(final, token)
    assert patch["latest_complete"] is True and "releases" not in patch and "tracks" not in patch
    assert final["latest"] == [
        MusicDiscoveryCard(
            MusicDiscoveryEntity.RELEASE,
            alternate,
            "Album",
            release_id=alternate,
            release_date="2026-11-25",
            release_group_id=group,
        ).view()
    ]
    assert "tracks" in artist_overview_view(final, uuid4())


def test_cold_artist_overview_preserves_catalogue_backpressure() -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    provider = Provider(MetadataProviderError("metadata_provider_busy", retry_after_seconds=2))
    service = MusicDiscoveryService(lambda _: nullcontext(provider))
    with pytest.raises(MusicError) as failure:
        service.artist_overview(owner, uuid4(), Mock())
    assert failure.value.code == "music_discovery_busy"
    assert failure.value.status_code == 503
    assert failure.value.retryable and failure.value.retry_after_seconds == 2


def test_stale_overview_and_artwork_share_one_background_slot() -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    artist = uuid4()
    doc = build_artist_overview(Provider(), artist, None, datetime.now(UTC).date())
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.return_value = (doc, datetime.now(UTC) - timedelta(days=1))
    service = MusicDiscoveryService(lambda _: nullcontext(Provider()), cache, Mock())
    tasks: list[Callable[[], None]] = []
    image = Mock(return_value=b"cover")
    service.artist_overview(owner, artist, tasks.append)
    refresh, artwork = tasks

    def during_refresh(*args: object, **kwargs: object) -> dict[str, object]:
        artwork()
        image.assert_not_called()
        return doc

    cache.update.side_effect = during_refresh
    with patch.object(service, "artist_portrait", image):
        refresh()
        cache.update.assert_called_once()
        artwork()
        image.assert_called_once_with(owner, artist)


def test_saved_artist_overview_is_shared_and_stale_refresh_runs_after_the_read() -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    other = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    artist = uuid4()
    doc = build_artist_overview(Provider(), artist, None, datetime.now(UTC).date())
    cache = Mock(spec_set=CatalogPageCache)
    cache.saved.return_value = (doc, datetime.now(UTC))
    service = MusicDiscoveryService(lambda _: pytest.fail("Unexpected provider read"), cache)
    tasks: list[Callable[[], None]] = []
    library_artist = str(uuid4())
    cache.library_artist_id.side_effect = lambda who, mbid: (
        library_artist if who == owner.user_id and mbid == artist else None
    )
    first = service.artist_overview(owner, artist, tasks.append)
    assert first["library_artist_id"] == library_artist
    assert service.artist_overview(other, artist, tasks.append) == {
        **first,
        "library_artist_id": None,
    }
    assert not tasks and "tracks" in first and "library_recordings" not in first
    cache.saved.return_value = (doc, datetime.now(UTC) - timedelta(days=1))
    token = UUID(str(doc["baseline_id"]))
    stale = service.artist_overview(other, artist, tasks.append, token)
    assert stale["refreshing"] is True and len(tasks) == 1 and "tracks" not in stale
    cache.update.assert_not_called()
    cache.update.return_value = doc
    tasks[0]()
    assert cache.update.call_args.args[0] == f"musicbrainz:artist-overview-v1:{artist}"


def test_artist_portrait_uses_linked_profile_and_rejects_ambiguous_links() -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.USER)
    artist = uuid4()
    cache = Mock(spec_set=CatalogPageCache)
    credits: dict[str, dict[str, object]] = {}

    def cached(key: str, load: Callable[[], object]) -> object:
        value = load()
        if isinstance(value, tuple):
            image, credit = value
            credits[key] = {"credit": credit, "image_sha256": hashlib.sha256(image).hexdigest()}
            return image
        return value

    cache.read_artwork.side_effect = cached
    cache.saved.side_effect = lambda key: (credits[key], datetime.now(UTC))
    relations = [{"url": {"resource": "https://www.deezer.com/artist/42"}}]
    cdn = "https://cdn-images.dzcdn.net/images/artist/" + "a" * 32 + "/500x500-000000-80-0-0.jpg"
    jpeg = bytes.fromhex("ffd8ffe0")
    calls = []

    def read(principal: Principal, url: str) -> bytes:
        assert principal == owner
        calls.append(url)
        if url.startswith("https://musicbrainz.org/ws/2/artist/"):
            return json.dumps({"id": str(artist), "relations": relations}).encode()
        if url == "https://api.deezer.com/artist/42":
            return json.dumps({"id": 42, "picture_big": cdn}).encode()
        assert url == cdn
        return jpeg

    service = MusicDiscoveryService(lambda _: nullcontext(Provider()), cache, read)
    assert service.artist_portrait(owner, artist) == jpeg and len(calls) == 3
    assert service.artist_portrait_credit(artist, jpeg) == {
        "provider": "Deezer",
        "source": "https://www.deezer.com/artist/42",
    }
    assert service.artist_portrait_credit(artist, b"old image") is None
    relations.append({"url": {"resource": "https://www.deezer.com/artist/43"}})
    calls.clear()
    with pytest.raises(MusicError) as failure:
        service.artist_portrait(owner, artist)
    assert failure.value.code == "catalog_cover_missing" and len(calls) == 1


def test_commons_portrait_requires_matching_wikidata_identity_and_attribution() -> None:
    artist = uuid4()
    claim = {"mainsnak": {"datavalue": {"value": str(artist)}}}
    photo = {"mainsnak": {"datavalue": {"value": "Portrait.jpg"}}}
    image = (
        "https://thumb.wikimedia.org/wikipedia/commons/thumb/a/ab/Portrait.jpg/960px-Portrait.jpg"
    )
    links = ["https://www.wikidata.org/wiki/Q123"]

    def public(url: str) -> dict[str, Any]:
        assert catalogue_api_url(url)
        if url.startswith("https://www.wikidata.org/"):
            return {"entities": {"Q123": {"claims": {"P434": [claim], "P18": [photo]}}}}
        return {
            "query": {
                "pages": [
                    {
                        "title": "File:Portrait.jpg",
                        "imageinfo": [
                            {
                                "thumburl": image,
                                "extmetadata": {
                                    "Artist": {"value": "<a>Photographer</a>"},
                                    "LicenseShortName": {"value": "CC BY-SA 4.0"},
                                },
                            }
                        ],
                    }
                ],
            },
        }

    assert commons_thumbnail(image)
    assert not commons_thumbnail(
        image.replace("thumb.wikimedia.org", "thumb.wikimedia.org.example.org")
    )
    assert wikidata_portrait(artist, links, public) == (
        image,
        {
            "provider": "Wikimedia Commons",
            "source": "https://commons.wikimedia.org/wiki/File:Portrait.jpg",
            "author": "Photographer",
            "license": "CC BY-SA 4.0",
            "license_url": "https://creativecommons.org/licenses/by-sa/4.0/",
        },
    )
    assert wikidata_portrait(uuid4(), links, public) is None
    rammstein = wikidata_portrait(
        RAMMSTEIN, [], lambda _: pytest.fail("Curated photo needs no search")
    )
    assert rammstein is not None
    assert commons_thumbnail(rammstein[0]) and rammstein[1]["author"] == "Tilly antoine"

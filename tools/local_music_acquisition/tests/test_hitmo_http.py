from __future__ import annotations

import json
from contextlib import asynccontextmanager
from unittest.mock import AsyncMock, MagicMock

import pytest

from local_music_acquisition import queue
from local_music_acquisition.matching import hitmo_match_rank
from local_music_acquisition.models import PlaylistItem
from local_music_acquisition.providers import _hitmo_search as search
from local_music_acquisition.providers import hitmo
from local_music_acquisition.providers.hitmo_provider import HitmoProvider

PRIMARY, SECONDARY = hitmo._MODERN_SITES


@pytest.fixture(autouse=True)
def isolated(monkeypatch, tmp_path):
    monkeypatch.setenv("AUTPLAY_HITMO_EVIDENCE_ROOT", str(tmp_path / "logs"))
    monkeypatch.setattr(hitmo, "_MODERN_SITES", (SECONDARY,))
    monkeypatch.setattr(hitmo, "_retry_site_at", {})
    monkeypatch.setattr(hitmo, "_async_playwright", lambda: pytest.fail("Unexpected browser"))
    monkeypatch.setattr(
        search.requests.Session, "get", lambda *a, **kw: pytest.fail("Unexpected network")
    )


def record(artist="Beyonce", title="Halo", duration=226, rate=128, position=1):
    return dict(
        artist=artist, title=title, duration_seconds=duration, bitrate_kbps=rate, position=position
    )


def test_select_exact_time_quality_and_stable_order():
    rows = [
        record(rate=320),
        record(artist="Beyoncé", duration=225, rate=320),
        record(artist="Beyoncé", position=3),
        record(artist="Beyoncé", rate=256, position=4),
    ]
    assert search.select(rows, "Beyoncé", "Halo", 226) is rows[1]
    assert search.select(rows, "Beyoncé", "Halo", None) is rows[1]
    assert search.select([rows[0], record(position=2)], "Beyoncé", "Halo", None) is rows[0]
    assert (
        search.select([record(duration=223), record(duration=None)], "Beyoncé", "Halo", 226) is None
    )
    assert search.select([record(duration=224)], "Beyoncé", "Halo", 226)
    assert search.select([record(), record(artist="Bèyónce")], "Beyoncé", "Halo", None) is None


def test_quality_within_tolerance_then_nearest_duration_then_page_order():
    rows = [
        record(rate=192),
        record(rate=320, duration=228),
        record(rate=320, duration=225),
        record(rate=320, duration=227),
        record(rate=320, duration=229),
        record(rate=320, title="Halo (Radio Edit)"),
        record(rate=None),
        record(rate=99999),
    ]
    assert search.ranked(rows, "Beyonce", "Halo", 226) == [rows[i] for i in (2, 3, 1, 0, 6, 7)]


def test_unknown_duration_keeps_the_first_editions_length():
    rows = [record(duration=122, rate=256), record(duration=208, rate=320, position=2)]
    assert search.select(rows, "Beyonce", "Halo", None) is rows[0]
    assert search.select(rows, "Beyonce", "Halo", 208) is rows[1]
    rows.append(record(duration=123, rate=320, position=3))
    assert search.select(rows, "Beyonce", "Halo", None) is rows[2]
    rows[0]["duration_seconds"] = None
    assert search.select(rows, "Beyonce", "Halo", None) is rows[0]


def test_bounded_extra_queries_preserve_originals():
    assert search.reference_queries("A/B", "Two Words")[-1] == "AB Two Words"
    assert search.reference_queries("Гром", "Далеко")[-1] == "Далеко"
    assert search.reference_queries("Восток", "Свет")[-1] == "vostok Свет"
    assert search.reference_queries("Band Name", "Song") == search.queries("Band Name", "Song")


@pytest.mark.parametrize(
    ("artist", "title", "actual", "printed"),
    [
        ("Гром", "Свет", "Гром (g.r.o.m.)", "Свет"),
        ("Восток", "Свет", "Vostok", "Свет"),
        ("Band", "3-я ночь", "Band", "3-ая ночь"),
        ("A & B", "Song", "B и A", "Song"),
        ("A, B", "Song", "A/B", "Song"),
    ],
)
def test_reference_only_spellings_require_all_credits_title_and_duration(
    artist, title, actual, printed
):
    good = record(actual, printed)
    assert search.select([good], artist, title, None) is None
    rows = [
        good,
        dict(good, version=True),
        dict(good, duration_seconds=229),
        dict(good, title=printed + " (Live)"),
        dict(good, artist=actual + " & Other"),
    ]
    expected = dict(good, verify_artist=artist) if actual in ("B и A", "A/B") else good
    assert search.reference_candidates(rows, artist, title, 226) == [expected]
    item = PlaylistItem(1, artist, title, expected_duration_seconds=226)
    assert queue._source_matches(item, good, 226, provider="hitmo")
    assert not queue._source_matches(item, good, 229, provider="hitmo")


def test_no_arbitrary_alias_or_transliteration_of_english_title():
    for candidate in ("Гром (guest)", "Гром (Live)", "Гром и Иван"):
        assert not search.reference_candidates([record(candidate)], "Гром", "Halo", 226)
    assert not search.reference_candidates([record("Vostok")], "Восток", "Halo", 226)
    assert not search.reference_candidates([record("Band", "4-я ночь")], "Band", "3-я ночь", 226)
    assert not search.reference_candidates([record("A")], "A & B", "Halo", 226)
    assert not search.reference_candidates([record("A & B")], "A/B", "Halo", 226)


def test_shortened_title_needs_file_proof():
    card = record("Группа", "Ветер")
    assert search.reference_candidates([card], "Группа", "Ветер севера", 226) == [
        dict(card, verify_title="Ветер севера")
    ]
    assert not search.reference_candidates([card], "Другие", "Ветер севера", 226)
    assert not search.reference_candidates([card], "Группа", "Ветер (Live)", 226)


@pytest.mark.parametrize(
    "title",
    [
        "Halo (Live)",
        "Halo (Radio Edit)",
        "Halo (DJ Remix)",
        "Halo (Cover)",
        "Halo ft. X",
        "Halo (Mash Up)",
    ],
)
def test_no_version_or_credit_substitution(title):
    assert search.select([record(title=title)], "Beyoncé", "Halo", None) is None


def test_latin_folding_does_not_change_other_alphabets_or_other_providers():
    assert hitmo_match_rank("Tiësto", "Canción", "Tiesto", "Cancion") == 1
    assert hitmo_match_rank("Йод", "Тест", "Иод", "Тест") == 0
    assert hitmo_match_rank("A, Á", "Track", "A, A", "Track") == 0
    item = PlaylistItem(1, "Beyoncé", "Halo", expected_duration_seconds=226, catalogue_id="test")
    fields = {"artist": "Beyonce", "title": "Halo"}
    assert queue._source_matches(item, fields, 226, provider="hitmo")
    assert not queue._source_matches(item, fields, 226, provider="yt_dlp")
    assert queue._source_matches(item, dict(fields, artist=["Beyoncé"]), 226, provider="yt_dlp")
    assert not queue._source_matches(item, fields, 229, provider="hitmo")
    assert not queue._source_matches(
        item, dict(fields, mb_recording_id="different"), 226, provider="hitmo"
    )


def test_parser_tracks_bounds_and_bitrate_only_for_aligned_metadata():
    data = [dict(id=i, artist="A & B", title="Song", duration=126, bitrate=320) for i in range(3)]
    data[1]["duration"] = 124
    data[2]["artist"] = "C"
    envelope = json.dumps([1, json.dumps(dict(list=data), separators=(",", ":"))])
    row = (
        '<div class="__adv_list_track"><a class="__adv_artist">A &amp; B</a>'
        '<a class="__adv_name">Song</a><span class="__adv_duration">02:06</span></div>'
    )
    body = (
        row
        + "<h2><span>Треки</span></h2><div hidden>"
        + row
        + "</div>"
        + row * 4
        + "<h2>Other</h2>"
        + row
        + "<script>self.__next_f.push("
        + envelope
        + ")</script>"
    ).encode()
    status, rows = search.parse(body, SECONDARY, 3)
    assert status == "ok"
    assert [r["position"] for r in rows] == [1, 2, 3]
    assert [r.get("bitrate_kbps") for r in rows] == [320, None, None]
    assert all(r["duration_seconds"] == 126 for r in rows)


def test_primary_empty_and_malformed_are_distinct():
    empty = (
        '<div class="section search-page__empty"><h1>По вашему запросу ничего не найдено</h1></div>'
    )
    assert search.parse(empty.encode(), PRIMARY, 20) == ("exact_match_not_found", [])
    assert search.parse(b'<div class="track-list"><h2>Tracks</h2></div>', PRIMARY, 20) == (
        "result_structure_unsupported",
        [],
    )
    body = (
        '<section class="track-list"><h2>Tracks</h2><div class="track-item">'
        '<span class="track-item__artist">A</span><a class="track-item__title">B</a>'
        '<span class="track-item__duration">1:02:04</span></div></section>'
    )
    assert search.parse(body.encode(), PRIMARY, 20)[1][0]["duration_seconds"] == 3724
    assert search.parse(body[:-4].encode(), PRIMARY, 20)[0] == "result_structure_unsupported"


def test_requery_uses_original_identity_no_browser(monkeypatch):
    fetched = []

    def get(self, site, query, limit, timeout):
        fetched.append(query)
        return (
            "ok",
            [record("Tiesto", "The Business (Live)" if len(fetched) == 1 else "The Business")],
        )

    monkeypatch.setattr(search.SearchClient, "search", get)
    result = hitmo.download_hitmo_tracks(artist="Tiësto", title="The Business", browser="cdp")
    assert result["matched"] == 1 and result["downloaded"] == 0
    assert fetched == ["The Business Tiësto", "tiesto the business"]


def test_failed_retry_never_becomes_a_cached_miss(monkeypatch):
    responses = iter([("exact_match_not_found", []), ("results_timeout", [])])
    monkeypatch.setattr(search.SearchClient, "search", lambda *_: next(responses))
    result = hitmo.download_hitmo_tracks()
    assert result["results"][0]["status"] == "results_timeout"


def test_discovery_uses_twenty_and_preserves_input(monkeypatch):
    def get(self, site, query, limit, timeout):
        assert query == "Halo Beyoncé" and limit == 20
        return "ok", [record()]

    monkeypatch.setattr(search.SearchClient, "search", get)
    provider = HitmoProvider(cdp_endpoint="http://127.0.0.1:9222")
    results = provider.discover(PlaylistItem(1, "Beyoncé", "Halo"))
    assert [r.artist for r in results] == ["Beyonce"]


@pytest.mark.parametrize(
    ("http", "expected"),
    [
        (302, "search_http_error"),
        (429, "search_access_restricted"),
        (403, "search_access_restricted"),
        (404, "exact_match_not_found"),
        (200, "search_response_too_large"),
    ],
)
def test_bounded_public_http(monkeypatch, http, expected):
    client = search.SearchClient()
    assert not client.session.trust_env
    response = MagicMock()
    response.__enter__.return_value = response
    response.status_code = http
    response.headers = {"Content-Type": "text/html; charset=utf-8"}
    response.iter_content.return_value = [b"X" * 100] * 22000
    request = MagicMock(return_value=response)
    monkeypatch.setattr(client.session, "get", request)
    assert client.search(SECONDARY, "A/B", 20, 8) == (expected, [])
    request.assert_called_once_with(
        "https://music.hitmo.net/search/a%2Fb", timeout=8, stream=True, allow_redirects=False
    )
    client.close()


def browser_fixture(monkeypatch, rows):
    @asynccontextmanager
    async def open_page(*args):
        yield object(), False

    monkeypatch.setattr(hitmo, "_browser_page", open_page)
    monkeypatch.setattr(hitmo, "_open_search", AsyncMock(return_value=None))
    monkeypatch.setattr(hitmo, "_extract_candidates", AsyncMock(return_value=rows))


def test_browser_fallback_only_for_unsupported_markup(monkeypatch):
    monkeypatch.setattr(
        search.SearchClient, "search", lambda *_: ("result_structure_unsupported", [])
    )
    browser_fixture(monkeypatch, [record()])
    assert (
        hitmo.download_hitmo_tracks(artist="Beyoncé", title="Halo", browser="cdp")["matched"] == 1
    )


def test_missing_fallback_does_not_block_second_site(monkeypatch):
    monkeypatch.setattr(hitmo, "_MODERN_SITES", (PRIMARY, SECONDARY))
    monkeypatch.setattr(
        search.SearchClient,
        "search",
        lambda self, site, *a: (
            ("result_structure_unsupported", []) if site == PRIMARY else ("ok", [record()])
        ),
    )

    @asynccontextmanager
    async def failed(*args):
        raise hitmo._HitmoError("cdp_connection_failed")
        yield

    monkeypatch.setattr(hitmo, "_browser_page", failed)
    assert (
        hitmo.download_hitmo_tracks(artist="Beyoncé", title="Halo", browser="cdp")["matched"] == 1
    )


@pytest.mark.parametrize(
    "changed",
    [record(position=2), record(duration=205), record(title="Halo (Live)"), record(artist="Other")],
)
def test_changed_page_never_clicks_or_publishes(monkeypatch, tmp_path, changed):
    monkeypatch.setattr(search.SearchClient, "search", lambda *_: ("ok", [record()]))
    browser_fixture(monkeypatch, [changed])
    result = hitmo.download_hitmo_tracks(
        browser="cdp",
        artist="Beyoncé",
        title="Halo",
        download_dir=tmp_path / "music",
        download=True,
        rights_confirmed=True,
    )
    assert result["results"][0]["status"] == "search_result_changed"
    assert not list((tmp_path / "music").iterdir())

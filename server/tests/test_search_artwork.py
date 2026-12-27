"""Search artwork must not change acquisition identity or leak handles."""

import io
import json
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from threading import Event
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock, patch
from uuid import uuid4

import pytest

from autplay.adapters import youtube_music_catalog
from autplay.adapters.internet_music import InternetMusicProvider, _InteractivePool
from autplay.adapters.search_artwork import SearchArtwork, _matching_release, _video_thumb
from autplay.application.internet_music import InternetMusicService, _preserve_choices, _selection
from autplay.application.search_bar import ranked_tracks
from autplay.domain.auth import AccountRole, Principal

SONG = {"artist": "Some Artist", "title": "Song", "duration_ms": 298000}


def test_original_cover_points_to_confirmed_public_row_after_receipts_settle() -> None:
    allowed = ("hitmo", "zvyki", "yt_dlp")
    release = dict(SONG, _linked=True, _album="Studio", cover_ref="lh3:" + "x" * 36)
    versions = [
        ("Some Artist", "Song (piano)"),
        ("Some Artist", "Song(my cover)"),
        ("Some Artist", "Song (X Mix) (Europa Plus)"),
        ("Some Artist", "Song Demo"),
        ("Some Artist", "Song (Extended outro)"),
        ("Some Artist", "Song (Live Festival 2006)"),
        ("New Artist", "Some Artist Song (fingerstyle guitar cover)"),
        ("New Artist", "Some Artist Song instrumental"),
        ("New Artist", "Some Artist Song Pt. 2"),
        ("Song Some Artist Tribute", "Song"),
    ]
    unrelated = [
        ("New Artist", "Song (piano)"),
        ("Some Artist", "Songwriter (Remix)"),
        ("New Artist", "Some Artist Song"),
        ("Some Artist", "Song (A vs B Remix)"),
        ("Some Artist", "Song (Another Album)"),
    ]
    batches = {
        "hitmo": [SONG],
        "yt_dlp": [release],
        "zvyki": [
            dict(SONG, artist=by, title=name, duration_ms=150000 + i * 1000)
            for i, (by, name) in enumerate(versions + unrelated)
        ],
    }
    query = "Some Artist Song"
    rows = ranked_tracks(query, batches, allowed, for_display=True)
    early = ranked_tracks(
        query, {"hitmo": [dict(SONG, duration_ms=297000)]}, allowed, for_display=True
    )
    assert rows[0]["candidate_id"] != early[0]["candidate_id"]
    rows = _preserve_choices(rows, early, allowed)
    base = early[0]["candidate_id"]
    assert rows[0]["candidate_id"] == base
    view = InternetMusicService._search_view(Mock(candidates=rows, search_id=uuid4()))
    assert "_search_" not in json.dumps(view) and "lh3:" not in json.dumps(view)
    linked = []
    for raw, item in zip(rows, view["candidates"], strict=True):
        assert "_search_original" not in _selection(raw)
        if "original_cover_candidate_id" in item:
            assert item["original_cover_candidate_id"] == base != item["candidate_id"]
            assert raw["_search_art"] == {}
            linked.append((item["artist"], item["title"]))
    assert sorted(linked) == sorted(versions)


def test_original_cover_needs_exact_release_and_independent_duration_evidence() -> None:
    release = dict(SONG, _linked=True, _album="Studio", cover_ref="lh3:" + "x" * 36)
    allowed = ("hitmo", "yt_dlp")
    for changes in (
        {"_linked": False},
        {"_album": None},
        {"duration_ms": 300001},
        {"title": "Song (Live)"},
        {"cover_ref": None},
        {"artist": "Someone Else"},
    ):
        batches = {"hitmo": [SONG], "yt_dlp": [{**release, **changes}]}
        rows = ranked_tracks("Some Artist Song", batches, allowed, for_display=True)
        assert not any(row.get("_search_original") for row in rows)
    batches = {"hitmo": [SONG], "yt_dlp": [release]}
    for preview in (True, False):
        rows = ranked_tracks(
            "Some Artist Song", batches, allowed, for_display=preview, preview=preview
        )
        assert not any(row.get("_search_original") for row in rows)
    rows = ranked_tracks("Some Artist Song", batches, ("yt_dlp",), for_display=True)
    assert not any(row.get("_search_original") for row in rows)


def test_catalogue_reuses_one_reader_and_replaces_it_after_a_broken_frame() -> None:
    start = subprocess.Popen
    script = """
import sys, json, os, time
for line in sys.stdin:
    query = json.loads(line)
    if query == 'broken':
        print('bad', flush=True)
    elif query == 'stall':
        time.sleep(20)
    else:
        print(json.dumps([dict(title=query, pid=os.getpid())]), flush=True)
"""
    pool = _InteractivePool(artwork=True, details=True)
    with patch("autplay.adapters.internet_music.subprocess.Popen") as popen:

        def fake_child(command: list[str], **kwargs: object) -> subprocess.Popen[bytes]:
            assert command[-2:] == ["--thumbnail-match", "--release-details"]
            return start(
                [sys.executable, "-I", "-c", script], stdin=subprocess.PIPE, stdout=subprocess.PIPE
            )

        popen.side_effect = fake_child
        try:
            a = pool.search("a", 3)[0]
            b = pool.search("b\n音楽", 3)[0]
            assert a["pid"] == b["pid"] and b["title"] == "b\n音楽"
            with pytest.raises(ValueError):
                pool.search("broken", 3)
            assert pool.search("c", 3)[0]["title"] == "c"
            assert popen.call_count == 2
            with pytest.raises(ValueError, match="invalid_catalogue_frame"):
                pool.search("stall", 0.3)
            assert pool.search("d", 3)[0]["title"] == "d"
            assert popen.call_count == 3
            child, expiry = next(iter(pool._idle.items()))
            expiry.cancel()
            expiry.function()
            assert not pool._idle and child.poll() is not None
        finally:
            for proc, timer in pool._idle.items():
                timer.cancel()
                pool._close(proc)


def test_catalogue_session_is_public_metadata_only(capsys: pytest.CaptureFixture[str]) -> None:
    text = "".join(json.dumps(q) + "\n" for q in ["one", "two", ""])
    with (
        patch.object(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(text.encode()))),
        patch.object(youtube_music_catalog, "_catalog") as create,
    ):
        create.return_value.search.return_value = []
        youtube_music_catalog._serve_interactive(artwork_only=True, release_details=True)
        create.assert_called_once_with()
        calls = create.return_value.search.call_args_list
        assert [c.args for c in calls] == [("one",), ("two",)]
        assert all(c.kwargs == {"filter": "songs", "limit": 15} for c in calls)
        assert capsys.readouterr().out.splitlines() == ["[]", "[]"]


def test_inflight_catalogue_queries_share_work_and_keep_metadata_isolated() -> None:
    provider = InternetMusicProvider()
    entered, finish = Event(), Event()

    def lookup(*args: object, **kwargs: object) -> list[dict[str, object]]:
        entered.set()
        assert finish.wait(3)
        return [dict(SONG)]

    with (
        patch.object(provider, "_search", side_effect=lookup) as search,
        ThreadPoolExecutor(3) as pool,
    ):
        one = pool.submit(provider.search_interactive, "a")
        assert entered.wait(3)
        two = pool.submit(provider.search_interactive, "a")
        finish.set()
        one.result()[0]["title"] = "changed"
        assert two.result() == [SONG] and provider.recent_search("a") == [SONG]
        assert provider.recent_search("b") == []
        assert search.call_count == 1
        assert provider.search("a") == [SONG]
        assert search.call_count == 2


def test_album_image_shared_across_tracks_but_never_grants_or_owners() -> None:
    cache = SearchArtwork()
    entered, finish = Event(), Event()
    actor = uuid4()
    allowed = ("jamendo",)
    raw = dict(SONG, cover_ref="e" * 64)
    rows = ranked_tracks(
        "Some Artist", {"jamendo": [raw, dict(raw, title="Another")]}, allowed, for_display=True
    )

    def fetch(site: str, ref: str) -> bytes:
        entered.set()
        assert finish.wait(3)
        return b"raw"

    native = Mock(side_effect=fetch)
    with (
        patch("autplay.adapters.search_artwork._jpeg", return_value=b"jpeg"),
        ThreadPoolExecutor(2) as pool,
    ):
        a = pool.submit(cache.get, actor, rows[0], allowed, native, Mock())
        assert entered.wait(3)
        b = pool.submit(cache.get, actor, rows[1], allowed, native, Mock())
        finish.set()
        assert a.result() == b.result() == b"jpeg"
        assert cache.get(actor, rows[1], (), native, Mock()) is None
        assert native.call_count == 1
        assert cache.get(uuid4(), rows[0], allowed, native, Mock()) == b"jpeg"
        assert native.call_count == 2


def test_artwork_uses_only_exact_release_from_original_search_before_fallback() -> None:
    allowed = ("zvyki", "yt_dlp")
    row = ranked_tracks("Song", {"zvyki": [SONG]}, allowed, for_display=True)[0]
    provider = Mock()
    hit = dict(SONG, _linked=True, cover_ref="lh3:" + "x" * 34)
    provider.recent_search.return_value = [hit]
    provider.search_interactive.return_value = []
    with (
        patch("autplay.adapters.search_artwork._video_thumb", return_value=b"x"),
        patch("autplay.adapters.search_artwork._jpeg", return_value=b"ok"),
    ):
        assert SearchArtwork().get(uuid4(), row, allowed, Mock(), provider, query="Song") == b"ok"
        provider.search_interactive.assert_not_called()
        provider.recent_search.return_value = [dict(hit, title="Song (Remix)")]
        assert SearchArtwork().get(uuid4(), row, allowed, Mock(), provider, query="Song") is None
        provider.search_interactive.assert_called_once()


def test_preview_miss_yields_to_matching_final_art_without_another_query() -> None:
    allowed = ("zvyki", "yt_dlp")
    row = ranked_tracks("Song", {"zvyki": [SONG]}, allowed, for_display=True)[0]
    cache, provider, owner = SearchArtwork(), Mock(), uuid4()
    provider.recent_search.return_value = []
    provider.search_interactive.return_value = []
    assert cache.get(owner, row, allowed, Mock(), provider, query="Song") is None
    hit = dict(SONG, _linked=True, cover_ref="lh3:" + "x" * 34)
    provider.recent_search.return_value = [dict(hit, title="Song (Remix)")]
    assert cache.get(owner, row, allowed, Mock(), provider, query="Song") is None
    provider.recent_search.return_value = [hit]
    with (
        patch("autplay.adapters.search_artwork._video_thumb", return_value=b"x"),
        patch("autplay.adapters.search_artwork._jpeg", return_value=b"ok"),
    ):
        assert cache.get(owner, row, allowed, Mock(), provider, query="Song") == b"ok"
        assert cache.get(owner, row, ("zvyki",), Mock(), provider, query="Song") is None
    provider.search_interactive.assert_called_once()
    provider.recent_search.assert_called_with("Song", wait=False)


def test_remix_names_are_part_of_display_and_artwork_identity() -> None:
    first = dict(SONG, title="Song (One Remix)")
    other = dict(SONG, title="Song (Two Remix)", cover_ref="a" * 64)
    page = ranked_tracks(
        "Some Artist Song", {"hitmo": [first, other]}, ("hitmo",), for_display=True
    )
    assert [r["title"] for r in page] == [first["title"], other["title"]]
    assert "_search_art" not in page[0]
    provider = Mock()
    provider.search_interactive.return_value = [dict(other, _linked=True)]
    assert _matching_release(provider, first) is None


def test_repeated_artist_picture_and_spelling_consensus_do_not_change_selection() -> None:
    raw = [
        dict(SONG, title=t, artist="Some artist", cover_ref="c" * 64)
        for t in ("Song", "Another", "Third")
    ]
    batches = {
        "hitmo": raw,
        "zvyki": [dict(SONG, title="Fourth")],
        "lightaudio": [dict(SONG, title="Fifth")],
    }
    allowed = (*batches, "yt_dlp")
    page = ranked_tracks("Some Artist", batches, allowed, for_display=True)
    assert {i["artist"] for i in page} == {"Some Artist"}
    row = next(r for r in page if r["title"] == "Song")
    assert (
        row["candidate_id"] == ranked_tracks("Song", {"hitmo": raw}, ("hitmo",))[0]["candidate_id"]
    )
    # Album images legitimately repeat. An old response carrying a known
    # portrait must never fall back to that portrait, even without YouTube.
    assert "_search_portrait" not in row
    row["_search_portrait"] = True
    snapshot = Mock(search_id=uuid4(), candidates=page)
    assert "_search_portrait" not in str(InternetMusicService._search_view(snapshot))
    owner = uuid4()
    service = SearchArtwork()
    native = Mock(return_value=b"portrait")
    with patch.object(service, "_release_image", return_value=b"album") as release:
        assert service.get(owner, row, allowed, native, Mock()) == b"album"
        native.assert_not_called()
        with patch("autplay.adapters.search_artwork._jpeg", side_effect=lambda image: image):
            assert service.get(owner, row, ("hitmo",), native, Mock()) is None
            native.assert_not_called()
        release.assert_called_once()


def test_suppress_repeated_uploader_credits_only_with_strong_evidence() -> None:
    split = dict(SONG, artist="Uploader", title="Some Artist - Song", duration_ms=220000)
    tagged = dict(SONG, artist="Some Artist [Album]", duration_ms=296000)
    duplicate = dict(SONG, title="Some_Artist - Song")
    named = dict(SONG, title="Song (Extended Mix)")
    batch = {"hitmo": [SONG], "soundcloud": [split], "zvyki": [SONG, duplicate, tagged, named]}
    page = ranked_tracks("Some Artist Song", batch, tuple(batch), for_display=True)
    assert [r["title"] for r in page] == ["Song", "Song (Extended Mix)"]
    # One uncorroborated row must not erase a separate artist's recording.
    assert (
        len(ranked_tracks("Some Artist Song", batch, ("hitmo", "soundcloud"), for_display=True))
        == 2
    )


def test_album_hint_is_private_and_does_not_change_track_identity() -> None:
    raw = dict(SONG, cover_ref="d" * 64, cover_album="New Album!")
    page = ranked_tracks("Song", {"bandcamp": [raw]}, ("bandcamp", "yt_dlp"), for_display=True)
    row = page[0]
    assert row["_search_album"] == "New Album!"
    assert (
        row["candidate_id"]
        == ranked_tracks("Song", {"bandcamp": [SONG]}, ("bandcamp",))[0]["candidate_id"]
    )
    assert "New Album" not in str(
        InternetMusicService._search_view(Mock(search_id=uuid4(), candidates=page))
    )
    provider = Mock()
    hit = dict(
        SONG, _linked=True, cover_ref="yt3:" + "a" * 32, _album="New Album", duration_ms=293500
    )
    provider.search_interactive.return_value = [hit]
    assert _matching_release(provider, row) == hit["cover_ref"]
    for change in (
        dict(_album="Other"),
        dict(title="Song (Live)"),
        dict(artist="Other"),
        dict(duration_ms=290000),
        dict(_linked=False),
    ):
        provider.search_interactive.return_value = [hit | change]
        assert _matching_release(provider, row) is None


def test_work_and_movement_require_work_number_and_same_full_movement() -> None:
    row = dict(SONG, title="Piano Variations, BWV 123: Variatio 17 a 2 Clav.")
    hit = dict(
        SONG,
        title="Variatio 17. a 2 Clav.",
        _linked=True,
        cover_ref="yt3:" + "b" * 32,
        _album="Bach: Piano Variations BWV 123 (Edition)",
    )
    provider = Mock()
    provider.search_interactive.return_value = [hit]
    assert _matching_release(provider, row) == hit["cover_ref"]
    for change in (
        dict(_album="Piano Variations BWV 1234"),
        dict(title="Variatio 18 a 2 Clav."),
        dict(artist="Other"),
    ):
        provider.search_interactive.return_value = [hit | change]
        assert _matching_release(provider, row) is None


def test_collection_range_uses_specific_work_movement_and_key() -> None:
    row = dict(
        SONG,
        title="The Well Tempered Clavier, Book I, BWV 846-869 Prelude No. 2 in C Minor, BWV 847",
    )
    hit = dict(
        SONG,
        title="Prelude 2 in C Minor, BWV 847",
        _linked=True,
        cover_ref="lh3:" + "x" * 36,
        duration_ms=299000,
    )
    provider = Mock()
    provider.search_interactive.return_value = [hit]
    assert _matching_release(provider, row) == hit["cover_ref"]
    provider.search_interactive.assert_called_once_with(
        "Some Artist Prelude BWV 847", artwork_only=True
    )
    for wrong in (
        "Fugue 2 in C Minor, BWV 847",
        "Prelude 2 in C Minor, BWV 848",
        "Prelude 2 in C-Sharp Minor, BWV 847",
        "Prelude 3 in C Minor, BWV 847",
    ):
        assert _matching_release(provider, row, hits=[dict(hit, title=wrong)]) is None


@pytest.mark.parametrize(
    ("title", "term", "match", "reject"),
    [
        ("Song (instrumental)", "Song instrumental", "Song (minus)", "Song (minus -1)"),
        ("Song (минус)", "Song instrumental", "Song (instrumental)", "Song (piano)"),
        (
            "Song (One vox cover)",
            "Song One vox cover",
            "song (ONE VOX COVER)",
            "Song (Two vox cover)",
        ),
    ],
)
def test_version_cover_requires_matching_credit_and_grant(
    title: str, term: str, match: str, reject: str
) -> None:
    allowed = ("zvyki", "lightaudio")
    track = dict(SONG, title=title)
    row = ranked_tracks("Song", {"zvyki": [track]}, allowed, for_display=True)[0]
    key = row["candidate_id"]
    hit = dict(track, artist="some artist", title=match, duration_ms=300000, cover_ref="f" * 64)
    native, provider = Mock(return_value=b"raw"), Mock()
    lookup = Mock(return_value=[hit])
    cache = SearchArtwork()
    owner = uuid4()
    with patch("autplay.adapters.search_artwork._jpeg", side_effect=lambda b: b):
        assert cache.get(owner, row, allowed, native, provider, version_search=lookup) == b"raw"
        assert cache.get(owner, row, ("zvyki",), native, provider, version_search=lookup) is None
        lookup.assert_called_once_with("Some Artist " + term)
        native.assert_called_once_with("lightaudio", "f" * 64)
        for change in (
            dict(title="Song"),
            dict(title=reject),
            dict(artist="Other"),
            dict(duration_ms=300001),
            dict(cover_ref="http://example.invalid"),
        ):
            lookup.return_value = [hit | change]
            assert cache.get(uuid4(), row, allowed, native, provider, version_search=lookup) is None
        assert native.call_count == 1
        lookup.reset_mock()
        for other in ("Song", "Song (live)", "Song (cover)", "Song (instrumental) (live)"):
            assert (
                cache.get(
                    uuid4(),
                    dict(row, title=other),
                    allowed,
                    native,
                    provider,
                    version_search=lookup,
                )
                is None
            )
        lookup.assert_not_called()
        assert row["candidate_id"] == key and row["title"] == title and row["_search_art"] == {}
        provider.search_interactive.assert_not_called()


def test_named_remix_artwork_requires_exact_caption_duration_and_permission() -> None:
    allowed = ("zvyki", "soundcloud")
    mix = dict(SONG, title="Song (Example Remix)")
    row = ranked_tracks("Song", {"zvyki": [mix]}, allowed, for_display=True)[0]
    hit = dict(
        SONG,
        artist="Uploader",
        title="Some Artist - Song (Example Remix)[www.sample.test]",
        cover_ref="e" * 64,
        duration_ms=299000,
    )
    actor = uuid4()
    native = Mock(return_value=b"raw")
    lookup = Mock(return_value=[hit])
    cache = SearchArtwork()
    with patch("autplay.adapters.search_artwork._jpeg", side_effect=lambda b: b):
        assert cache.get(actor, row, allowed, native, Mock(), mix_search=lookup) == b"raw"
        assert cache.get(actor, row, ("zvyki",), native, Mock(), mix_search=lookup) is None
        lookup.assert_called_once_with("Some Artist Song Example Remix")
        for caption in ("Song - Some Artist (Example Remix)", "Some Artist - Song (Example Remix)"):
            lookup.return_value = [dict(hit, title=caption)]
            assert cache.get(uuid4(), row, allowed, native, Mock(), mix_search=lookup) == b"raw"
        native.reset_mock()
        for change in (
            dict(title="Song (Example Remix)"),
            dict(cover_ref="bad"),
            dict(title="Some Artist - Song (Other Remix)"),
            dict(title="Other - Song (Example Remix)"),
            dict(duration_ms=301000),
        ):
            lookup.return_value = [hit | change]
            assert cache.get(uuid4(), row, allowed, native, Mock(), mix_search=lookup) is None
        native.assert_not_called()


def test_numbered_movement_keeps_work_key_and_movement_identity() -> None:
    row = dict(SONG, title="Suite, BWV 123: Prelude No. 2")
    hit = dict(
        SONG,
        title="Suite, BWV 123: No. 2 in C-Sharp Major, Prelude No. 2",
        _linked=True,
        cover_ref="lh3:" + "a" * 28,
    )
    assert _matching_release(Mock(), row, hits=[hit]) == hit["cover_ref"]
    for wrong in (
        "Suite, BWV 124: No. 2 in C-Sharp Major, Prelude No. 2",
        "Suite, BWV 123: No. 1 in C-Sharp Major, Prelude No. 2",
        "Suite, BWV 123: No. 2 in C-Sharp Major, Fugue No. 2",
    ):
        assert _matching_release(Mock(), row, hits=[dict(hit, title=wrong)]) is None


def test_caption_is_only_an_artwork_hint_and_never_erases_an_edit() -> None:
    hit = dict(SONG, _linked=True, cover_ref="lh3:" + "a" * 28)
    for note in ("Музыка для тренировок", 'ОСТ из сериала "Название" / "Show"'):  # noqa: RUF001
        row = dict(SONG, title=f"Song ({note})")
        assert _matching_release(Mock(), row, hits=[hit]) == hit["cover_ref"]
        assert row["title"] == f"Song ({note})"
        for wrong in (
            dict(hit, duration_ms=295999),
            dict(hit, artist="Other"),
            dict(hit, title="Song (Remix)"),
        ):
            assert _matching_release(Mock(), row, hits=[wrong]) is None
        edited = dict(row, title=f"Song (One Remix) ({note})")
        assert _matching_release(Mock(), edited, hits=[hit]) is None


def test_named_mix_with_matching_release_suffix_can_reuse_exact_artwork() -> None:
    mix = dict(SONG, title="Song (One Remix) (Song (EP) 2009)")
    other = dict(SONG, title="Song (Two Remix)", cover_ref="b" * 64)
    image = dict(SONG, title="Song (One Remix)", cover_ref="c" * 64)
    batches = {"hitmo": [mix], "zvukofon": [other, image]}
    rows = ranked_tracks("Some Artist Song", batches, tuple(batches), for_display=True)
    assert len(rows) == 2
    result = next(row for row in rows if row["_search_source"] == "hitmo")
    assert result["title"] == mix["title"]
    assert result["_search_art"] == {"zvukofon": "c" * 64}


def test_interactive_cache_returns_copies_and_never_affects_enrichment() -> None:
    provider = InternetMusicProvider()
    with patch.object(
        provider, "_search", side_effect=[[dict(SONG)], [], [], [dict(SONG)]]
    ) as search:
        provider.search_interactive("A")[0]["title"] = "Edited"
        assert provider.search_interactive("A")[0]["title"] == "Song"
        assert provider.search("A") == []
        assert provider.search_interactive("B") == []
        assert provider.search_interactive("B") == [SONG]
        assert search.call_count == 4
        search.side_effect = [[dict(SONG, title="Different")]]
        assert provider.search_interactive("A", artwork_only=True)[0]["title"] == "Different"
        assert provider.search_interactive("A")[0]["title"] == "Song"


def test_bandcamp_artwork_outage_can_use_confirmed_release() -> None:
    provider = Mock()
    provider.search_interactive.return_value = [
        dict(SONG, _linked=True, cover_ref="yt3:" + "z" * 48)
    ]
    allowed = ("bandcamp", "yt_dlp")
    row = ranked_tracks(
        "Song", {"bandcamp": [dict(SONG, cover_ref="e" * 64)]}, allowed, for_display=True
    )[0]
    with (
        patch("autplay.adapters.search_artwork._video_thumb", return_value=b"raw"),
        patch(
            "autplay.adapters.search_artwork._jpeg",
            side_effect=lambda image: b"jpeg" if image else None,
        ),
    ):
        assert (
            SearchArtwork().get(uuid4(), row, allowed, Mock(return_value=None), provider) == b"jpeg"
        )
        assert (
            SearchArtwork().get(uuid4(), row, ("bandcamp",), Mock(return_value=None), provider)
            is None
        )
        provider.search_interactive.assert_called_once()


def test_edition_grouping_keeps_named_versions_and_uses_matching_picture() -> None:
    plain = ranked_tracks("Some Artist Song", {"hitmo": [SONG]}, ("hitmo",))[0]
    batches = {
        "hitmo": [SONG, dict(SONG, duration_ms=147000), dict(SONG, title="Song (Album Version)")],
        "soundcloud": [dict(SONG, title="Song (Radio Edit)", cover_ref="d" * 64)],
        "lightaudio": [dict(SONG, cover_ref="a" * 64), dict(SONG, title="Some Artist Song")],
        "zvukofon": [dict(SONG, cover_ref="b" * 64, duration_ms=70000)],
        "jamendo": [dict(SONG, cover_ref="http://local")],
    }
    page = ranked_tracks("Some Artist Song", batches, tuple(batches), for_display=True)
    assert len(page) == 2 and page[0]["candidate_id"] == plain["candidate_id"]
    assert page[0]["_search_art"] == {"lightaudio": "a" * 64}
    assert page[1]["title"] == "Song (Radio Edit)"
    snapshot = Mock(search_id=uuid4(), candidates=page)
    item = InternetMusicService._search_view(snapshot)["candidates"][0]
    assert item["has_cover"] and "cover_ref" not in item and "_search_art" not in item
    assert "a" * 64 not in str(item)


def test_artist_split_requires_independent_evidence_and_does_not_hide_track_query() -> None:
    split = dict(SONG, artist="Some", title="Artist")
    rows = {"zvyki": [split], "hitmo": [SONG], "jamendo": [dict(SONG, title="Second")]}
    page = ranked_tracks("Some Artist", rows, tuple(rows), for_display=True)
    assert [r["title"] for r in page] == ["Song", "Second"]
    assert (
        ranked_tracks("Some Artist", rows, ("zvyki", "hitmo"), for_display=True)[0]["title"]
        == "Artist"
    )


def test_cover_rechecks_owner_expiry_source_and_cache() -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    row = ranked_tracks(
        "Song", {"hitmo": [dict(SONG, cover_ref="a" * 64)]}, ("hitmo",), for_display=True
    )[0]
    search = SimpleNamespace(
        user_id=actor.user_id, expires_at=datetime.now(UTC) + timedelta(minutes=1), candidates=[row]
    )
    sessions = MagicMock()
    sessions.return_value.__enter__.return_value.get.return_value = search
    agent = Mock()
    state = agent.control.catalogue_status.return_value
    state.authorized_sources = ("hitmo",)
    api = InternetMusicService(sessions, Mock(), agent=agent)
    key = uuid4()
    with patch("autplay.adapters.search_artwork._jpeg", return_value=b"jpeg"):
        for _ in range(2):
            assert api.search_cover(actor, key, row["candidate_id"]) == b"jpeg"
        agent.control.search_cover.assert_called_once()
        assert not api.search_cover(actor, key, "unrelated")
        state.authorized_sources = ()
        assert not api.search_cover(actor, key, row["candidate_id"])
        state.authorized_sources = ("hitmo",)
        search.user_id = uuid4()
        assert not api.search_cover(actor, key, row["candidate_id"])
        search.user_id = actor.user_id
        search.expires_at = datetime.now(UTC)
        assert not api.search_cover(actor, key, row["candidate_id"])


def test_no_native_picture_requires_matching_structured_release() -> None:
    assert not _video_thumb("https://example.invalid/x")
    provider = Mock()
    hit = dict(SONG, _linked=True, cover_ref="yt3:" + "z" * 48)
    provider.search_interactive.return_value = [
        dict(hit, title="Song (Live)"),
        dict(hit, duration_ms=1000),
        dict(hit, artist="Other"),
    ]
    assert _matching_release(provider, SONG) is None
    provider.search_interactive.return_value.append(hit)
    assert _matching_release(provider, SONG) == hit["cover_ref"]
    page = ranked_tracks("Song", {"zvyki": [SONG]}, ("zvyki", "yt_dlp"), for_display=True)
    with (
        patch("autplay.adapters.search_artwork._video_thumb", return_value=b"image"),
        patch("autplay.adapters.search_artwork._jpeg", return_value=b"jpeg"),
    ):
        assert (
            SearchArtwork().get(uuid4(), page[0], ("zvyki", "yt_dlp"), Mock(), provider) == b"jpeg"
        )

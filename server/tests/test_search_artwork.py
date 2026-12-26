"""Search artwork must not change acquisition identity or leak handles."""

from datetime import UTC, datetime, timedelta
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock, patch
from uuid import uuid4

from autplay.adapters.internet_music import InternetMusicProvider
from autplay.adapters.search_artwork import SearchArtwork, _matching_release, _video_thumb
from autplay.application.internet_music import InternetMusicService
from autplay.application.search_bar import ranked_tracks
from autplay.domain.auth import AccountRole, Principal

SONG = {"artist": "Some Artist", "title": "Song", "duration_ms": 298000}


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

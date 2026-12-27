from __future__ import annotations

import io
import sys
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, PropertyMock, patch

import pytest

from autplay.adapters import internet_music
from autplay.adapters import youtube_music_catalog as catalog
from autplay.adapters.filesystem.provider_child import ProviderChildError
from autplay.adapters.internet_music import InternetMusicProvider, InternetMusicProviderError
from autplay.domain.acquisition_policy import track_review_reasons


def test_catalogue_warmup_only_fetches_visitor_headers(capsys: pytest.CaptureFixture[str]) -> None:
    headers = PropertyMock(return_value={"X-Goog-Visitor-Id": "private"})
    with (
        patch.object(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(b"null\n"))),
        patch.object(catalog, "_catalog") as create,
    ):
        type(create.return_value).base_headers = headers
        catalog._serve_interactive(artwork_only=False, release_details=True)
        headers.assert_called_once_with()
        create.return_value.search.assert_not_called()
        assert capsys.readouterr().out == "[]\n"


@pytest.mark.parametrize("warm_first", [False, True])
def test_one_reader_is_shared_with_startup_and_reaped_on_shutdown(warm_first: bool) -> None:
    provider = InternetMusicProvider(release_details=True)
    child = Mock(stdin=io.BytesIO(), stdout=io.BytesIO(b"[]\n[]\n"))
    child.poll.return_value = None
    with patch("autplay.adapters.internet_music.subprocess.Popen", return_value=child) as spawn:
        try:
            if warm_first:
                provider.warm_interactive()
            provider.search_interactive("Test")
            provider.warm_interactive()
            assert child.stdin.getvalue() == (b"null\n" if warm_first else b"") + b'"Test"\n'
            spawn.assert_called_once()
            assert "--thumbnail-match" not in spawn.call_args.args[0]
            assert not provider._interactive_pages and not provider._pending
        finally:
            provider.close_interactive()
        child.kill.assert_called_once()
        child.wait.assert_called_once()
        assert all(not pool._idle for pool in provider._readers.values())


def test_favorites_filter_before_limit_and_before_transfer(monkeypatch: pytest.MonkeyPatch) -> None:
    song = dict(
        videoId="123456789ab",
        title="Single",
        resultType="song",
        videoType="MUSIC_VIDEO_TYPE_ATV",
        artists=[{"name": "Main"}, {"name": "Guest"}],
        album={"name": "Album"},
        duration_seconds=180,
    )
    rows = [song | {"album": {"name": "Piano Covers"}, "videoId": f"{n:011d}"} for n in range(30)]
    rows.append(song)
    details = dict(
        videoId="123456789ab",
        title="Song (cover)",
        musicVideoType="MUSIC_VIDEO_TYPE_ATV",
        isLiveContent=False,
        lengthSeconds="180",
    )
    provider = SimpleNamespace(
        search=lambda *a, **kw: rows,
        get_song=lambda *_: {"videoDetails": details, "playabilityStatus": {"status": "OK"}},
    )
    monkeypatch.setattr(catalog, "_catalog", lambda: provider)
    found = catalog.song_candidates("Main", favorites=True)
    assert len(found) == 1 and found[0]["artist"] == "Main, Guest"
    assert found[0]["_primary_artist"] == "Main" and found[0]["_album"] == "Album"
    assert len(catalog.song_candidates("Main")) == 25
    assert catalog.current_song_duration("123456789ab") == 180
    assert catalog.current_song_duration("123456789ab", exclude_covers=True) is None
    details.update(title="Single", shortDescription="Новинка! Кавер на хит группы.")
    assert catalog.current_song_duration("123456789ab", exclude_covers=True) is None
    assert catalog.current_song_duration("123456789ab") == 180
    rows[:] = [song | {"description": "Originally performed by One."}]
    assert not catalog.song_candidates("Main", favorites=True)
    assert catalog.song_candidates("Main")


def test_search_requires_an_available_catalog_audio_track(monkeypatch: pytest.MonkeyPatch) -> None:
    song = dict(
        videoId="123456789ab",
        title="Live Forever",
        resultType="song",
        videoType="MUSIC_VIDEO_TYPE_ATV",
        artists=[{"name": "Oasis"}],
        album={"name": "Definitely Maybe"},
        duration_seconds=276,
        isExplicit=False,
    )

    def search(query: str, *, filter: str, limit: int) -> list[dict[str, object]]:
        assert (query, filter, limit) == ("Oasis", "songs", 50)
        return [
            song | {"resultType": "video"},
            song | {"videoType": "MUSIC_VIDEO_TYPE_UGC"},
            song | {"artists": []},
            song | {"album": {"name": "Live at Wembley"}},
            song | {"title": "Sweet Dreams Reaction (FOOW)"},
            song | {"isAvailable": False},
            song | {"duration_seconds": 1201},
            song,
            song,
        ]

    monkeypatch.setattr(catalog, "_catalog", lambda: SimpleNamespace(search=search))
    assert catalog.song_candidates("Oasis") == [
        dict(
            candidate_id="123456789ab",
            provider="YouTube",
            title="Live Forever",
            artist="Oasis",
            duration_ms=276000,
            rank=1,
        )
    ]
    assert catalog.song_candidates("Oasis", include_explicit=True)[0]["explicit"] is False
    assert catalog.song_candidates("Oasis live at Wembley") == []
    # A confirmed edition may contain a released live recording or a studio track.
    live = song | {"title": "Song (Live at Wembley)"}
    monkeypatch.setattr(
        catalog,
        "_catalog",
        lambda: SimpleNamespace(
            search=lambda *args, **kwargs: [
                live,
                live | {"videoId": "123456789ac", "videoType": "MUSIC_VIDEO_TYPE_OMV"},
                live | {"videoId": "123456789ad", "title": "Full concert (Live at Wembley)"},
            ]
        ),
    )
    assert [
        row["title"]
        for row in catalog.song_candidates(
            "Oasis Song (Live at Wembley)", released_performance=True
        )
    ] == ["Song (Live at Wembley)"]


def test_studio_preference_precedes_result_limit_and_respects_requested_edits(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    template = dict(
        artists=[{"name": "Artist | hitmos"}],
        album={"name": "Album"},
        duration_seconds=180,
        resultType="song",
        videoType="MUSIC_VIDEO_TYPE_ATV",
    )
    titles = ["Song (Sped Up)"] * 29 + [
        "Song | Stabal Session",
        "[muzmo.ru] Song",
        "Another Song",
        "Song (Remix)",
        "Trap Requiem (Original Mix)",
        "Chemical Reaction",
        "Chemical Reaction (Remix)",
        "Reactor",
        "Ответная реакция",
    ]

    def search(query: str, **kwargs: object) -> list[dict[str, object]]:
        assert "muzmo" not in query
        return [dict(template, title=t, videoId=f"{i:011d}") for i, t in enumerate(titles)]

    monkeypatch.setattr(catalog, "_catalog", lambda: SimpleNamespace(search=search))
    ordinary = catalog.song_candidates("Artist Song [muzmo.ru]")
    assert (ordinary[0]["title"], ordinary[0]["artist"]) == ("Song", "Artist")
    assert [c["rank"] for c in ordinary] == list(range(1, 26))
    for edit in ("Sped Up", "Remix"):
        assert catalog.song_candidates("Artist Song " + edit)[0]["title"] == f"Song ({edit})"
    assert (
        catalog.song_candidates("Artist Song (Stabal Session)")[0]["title"]
        == "Song | Stabal Session"
    )


def test_twenty_five_distinct_studio_songs_keep_provider_order(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def search(query: str, *, filter: str, limit: int) -> list[dict[str, object]]:
        def song(i: int) -> dict[str, object]:
            return dict(
                videoId=f"{i:011d}",
                title=f"Song {i}",
                artists=[{"name": "Artist"}],
                album={"name": "Album"},
                duration_seconds=180,
                resultType="song",
                videoType="MUSIC_VIDEO_TYPE_ATV",
            )

        return [song(40) | {"isAvailable": False}, song(0)] + [song(i) for i in range(40)]

    monkeypatch.setattr(catalog, "_catalog", lambda: SimpleNamespace(search=search))
    rows = catalog.song_candidates("Artist")
    assert [row["candidate_id"] for row in rows] == [f"{i:011d}" for i in range(25)]
    assert [row["rank"] for row in rows] == list(range(1, 26))


def test_explicit_studio_version_precedes_a_bare_english_speed_edit() -> None:
    from autplay.domain.music_discovery import source_preference

    editions = ["Song speed up", "Song (Remix)", "Song (Studio Version)"]
    assert (
        sorted(editions, key=lambda t: source_preference("Artist Song", t, "Artist"))[0]
        == editions[2]
    )
    assert (
        sorted(editions, key=lambda t: source_preference("Artist Song speed up", t, "Artist"))[0]
        == editions[0]
    )


@pytest.mark.parametrize(
    "label",
    [
        "Трек (Live)",
        "Live at Wembley",
        "Песня — лайв",
        "Song (Live in Montreal)",
        "MTV Unplugged",
        "Live @ KEXP",
        "Track (Concert Version)",
        "Песня (лайф-версия)",
        "Официальный концерт в Москве",
        "Song - Live",
        "Full Album",
        "Official Trailer",
        "Интервью для радио",
    ],
)
def test_performance_and_non_track_labels(label: str) -> None:
    assert track_review_reasons(180, label)


@pytest.mark.parametrize(
    "label",
    [
        "Live Forever",
        "Live and Let Die",
        "Long Live",
        "Movie Theme (Original Soundtrack)",
        "Концерт для фортепиано № 1",
        "Song (Remix)",
    ],
)
def test_studio_and_soundtrack_titles(label: str) -> None:
    assert not track_review_reasons(180, label)


@pytest.mark.parametrize("title", ["Reaction", "Chain Reaction", "Reaction (Remix)", "Teaser"])
def test_short_tracks_with_ordinary_titles_remain_eligible(title: str) -> None:
    assert not track_review_reasons(15, title)


@pytest.mark.parametrize(
    "label",
    [
        "Sweet Dreams Reaction (FOOW)",
        '"Far Over The Misty Mountains Cold" - REACTION!',
        "There's Something Dark [With Commentary]",
        "What Beautiful Things [With Commentary]",
        "Watch-along: Sweet Dreams",
        "First Listen: Sweet Dreams",
        "Sweet Dreams [Reaction Video]",
        "Confession [ Album preview ]",
        "Confession - Album Preview",
        "Confession — Teaser",
        "Confession (Snippet)",
        "Sweet Dreams — реакция",
        "Реакция на Sweet Dreams",
        "Песня (с комментариями)",  # noqa: RUF001
        "Review: Sweet Dreams",
        "Sweet Dreams (Reaction!)",
    ],
)
def test_editorial_labels_are_filtered_even_for_released_performances(label: str) -> None:
    assert track_review_reasons(180, label, released_performance=True) == ("non_track_label",)


@pytest.mark.parametrize(
    "change",
    [
        {"videoId": "another0000"},
        {"isLiveContent": True},
        {"musicVideoType": "MUSIC_VIDEO_TYPE_OMV"},
        {"musicVideoType": "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"},
        {"title": "Song (Live)"},
        {"title": "Song [With Commentary]"},
        {"lengthSeconds": "7200"},
        {"musicVideoType": None},
    ],
)
def test_exact_player_rechecks_source_kind(
    monkeypatch: pytest.MonkeyPatch, change: dict[str, object]
) -> None:
    details = {
        "videoId": "123456789ab",
        "title": "Song",
        "musicVideoType": "MUSIC_VIDEO_TYPE_ATV",
        "lengthSeconds": "180",
        "isLiveContent": False,
    }
    monkeypatch.setattr(
        catalog,
        "_catalog",
        lambda: SimpleNamespace(get_song=lambda _: {"videoDetails": details | change}),
    )
    assert catalog.current_song_duration("123456789ab") is None


def test_download_requires_private_token_provider_before_starting_process(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.delenv("AUTPLAY_MUSIC_PO_TOKEN_URL", raising=False)
    with pytest.raises(InternetMusicProviderError, match="provider_token_configuration_invalid"):
        InternetMusicProvider().download("B3j5Z5NkCxw", tmp_path)


def test_download_propagates_terminal_policy_rejection(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("AUTPLAY_MUSIC_PO_TOKEN_URL", "http://music-po-token:4416")

    def rejected(identity: str, path: Path, maximum: int) -> Path:
        assert identity == "B3j5Z5NkCxw"
        raise ProviderChildError("provider_track_policy_rejected")

    monkeypatch.setattr(internet_music, "download_youtube", rejected)
    with pytest.raises(InternetMusicProviderError) as failure:
        InternetMusicProvider().download("B3j5Z5NkCxw", tmp_path)
    assert failure.value.code == "provider_track_policy_rejected" and not failure.value.retryable

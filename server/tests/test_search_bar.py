"""Interactive source ranking, privacy and backward compatibility."""

import json
import time
from collections.abc import Callable
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock, patch
from uuid import uuid4

import pytest
from autplay.application.internet_music import InternetMusicService, _preserve_choices, _selection
from autplay.application.music_library import MusicError
from autplay.application.search_bar import LABELS, _Previews, ranked_tracks
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.check_acquisition_agent import main

ALL = tuple(LABELS)
SONG = {"artist": "Fixture", "title": "Original", "duration_ms": 180000}


def announce(root: Path, sources: tuple[str, ...] = ALL, version: int = 1) -> None:
    (root / "agent.json").write_text(
        json.dumps(
            {
                "schema_version": 1,
                "last_seen_unix": time.time(),
                "catalogue_version": 1,
                "catalogue_cancel_version": 1,
                "catalogue_execution_version": 1,
                "shared_acquisition_version": 1,
                "sources": ALL,
                "authorized_sources": sources,
                "direct_http_sources": ["zvyki", "zvukofon", "lightaudio", "morsmusic"],
                "search_bar_version": version,
                "source_order": "round-robin",
            }
        )
    )


def test_unchanged_pending_page_is_read_once_until_atomic_replacement(tmp_path: Path) -> None:
    from autplay.application.acquisition_control import AcquisitionControlService

    announce(tmp_path)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    api = AcquisitionControlService(tmp_path, catalogue_owner=actor.user_id)
    root = tmp_path / "search"
    root.mkdir(exist_ok=True)
    ticks = 0
    results = {"hitmo": [SONG]}

    def publish(_: float) -> None:
        nonlocal ticks
        ticks += 1
        assert ticks <= 4
        if ticks in (1, 4):
            page = root / "next"
            page.write_text(json.dumps({"version": 1, "results": results, "pending": ticks == 1}))
            page.replace(next(root.glob("*.query")).with_suffix(".reply"))

    progress = Mock()
    with (
        patch("autplay.application.acquisition_control.time.sleep", side_effect=publish),
        patch.object(api, "_read", wraps=api._read) as read,
    ):
        assert api.search_sources(actor, "Original", ("hitmo",), progress=progress) == results
    progress.assert_called_once_with(results)
    assert sum(c.args[0].suffix == ".reply" for c in read.call_args_list) == 2
    assert not list(root.iterdir())


def test_ephemeral_search_ipc_keeps_atomic_create_and_durable_commands(tmp_path: Path) -> None:
    from autplay.application.acquisition_control import AcquisitionControlService
    from autplay.domain.web_admin import WebAdminError

    root = tmp_path / "search"
    root.mkdir()
    write = AcquisitionControlService._write_new
    with patch("autplay.application.acquisition_control.os.fsync") as sync:
        for path in (root / "a.query", root / "b.cover"):
            write(path, b"one")
            with pytest.raises(WebAdminError):
                write(path, b"two")
            assert path.read_bytes() == b"one"
        sync.assert_not_called()
        for path in (root / "command.json", tmp_path / "a.query", tmp_path / "playlist.txt"):
            write(path, b"command")
        assert sync.call_count == 3


def test_named_versions_need_independent_duration_evidence_to_move_up() -> None:
    version = dict(SONG, title="Original (New Mix)")
    single = dict(SONG, title="Original (Other Mix)")
    batches = {
        "hitmo": [SONG, single, version],
        "zvukofon": [SONG, dict(version, duration_ms=182000)],
    }
    results = ranked_tracks("Fixture Original", batches, ALL, for_display=True)
    assert [r["title"] for r in results] == ["Original", version["title"], single["title"]]
    batches["zvukofon"][1]["duration_ms"] = 188000
    results = ranked_tracks("Fixture Original", batches, ALL, for_display=True)
    assert [r["title"] for r in results] == ["Original", single["title"], version["title"]]


def test_priority_preserves_relevance_distinct_versions_and_duration() -> None:
    batches = {
        "hitmo": [dict(SONG, title="Another"), SONG, dict(SONG, duration_ms=220000)],
        "yt_dlp": [dict(SONG, artist="FIXTURE", duration_ms=181000), dict(SONG, title="Exact")],
        "zvyki": [dict(SONG, title="Original (Radio Edit)")],
        "bandcamp": [dict(SONG, title="Hidden")],
        "lightaudio": [dict(SONG, duration_ms=True), dict(SONG, artist="https://invalid")],
    }
    results = ranked_tracks("Fixture Original", batches, tuple(s for s in ALL if s != "bandcamp"))
    assert results[0]["_search_source"] == "hitmo"
    assert sorted(row["duration_ms"] for row in results if row["title"] == "Original") == [
        180000,
        220000,
    ]
    assert {row["title"] for row in results} == {
        "Another",
        "Original",
        "Exact",
        "Original (Radio Edit)",
    }
    assert ranked_tracks("Exact", batches, ALL)[0]["_search_source"] == "yt_dlp"


def test_linked_release_ranks_close_http_source_without_changing_its_identity() -> None:
    near = dict(SONG, duration_ms=178000)
    batches = {
        "hitmo": [dict(SONG, duration_ms=n) for n in (212000, 90000, 202000)] + [near],
        "yt_dlp": [dict(SONG, _linked=True, _album="Album")],
        "zvyki": [dict(SONG, duration_ms=170000)],
    }
    results = ranked_tracks("Fixture Original", batches, ALL)
    assert results[0] == ranked_tracks("Fixture Original", {"hitmo": [near]}, ALL)[0]
    assert [r["duration_ms"] for r in results] == [178000, 170000, 202000, 212000, 90000]
    # Revocation must also remove the hidden influence of a duration reference.
    restricted = ranked_tracks("Fixture Original", batches, ("hitmo", "zvyki"))
    assert restricted[0]["duration_ms"] == 212000


def test_artist_browsing_resolves_duration_without_borrowing_another_editions_art() -> None:
    batches = {
        "hitmo": [dict(SONG, duration_ms=248000), dict(SONG, title="Second")],
        "zvukofon": [dict(SONG, cover_ref="a" * 64)],
        "yt_dlp": [dict(SONG, _linked=True, _album="Album")],
    }
    results = ranked_tracks("Fixture", batches, ALL, for_display=True)
    original = next(row for row in results if row["title"] == "Original")
    assert original["duration_ms"] == 180000 and original["_search_art"] == {"zvukofon": "a" * 64}
    assert ranked_tracks("Fixture", batches, ALL)[0]["duration_ms"] == 248000


def test_jamendo_duration_is_scoped_to_the_requested_artist_and_edition() -> None:
    batches = {
        "hitmo": [dict(SONG, duration_ms=222000), dict(SONG, title="Original (Radio Edit)")],
        "jamendo": [SONG],
        "yt_dlp": [dict(SONG, artist="Other", duration_ms=222000, _linked=True, _album="Other")],
    }
    results = ranked_tracks("Fixture Original", batches, ALL)
    assert results[0]["_search_source"] == "jamendo"
    requested = ranked_tracks("Fixture Original (Radio Edit)", batches, ALL)
    assert requested[0]["title"] == "Original (Radio Edit)"
    assert ranked_tracks("Fixture", batches, ALL)[0]["duration_ms"] == 222000


def test_one_service_cannot_outvote_multiple_sources_or_settle_conflicting_releases() -> None:
    other = dict(SONG, duration_ms=240000)
    batches = {"hitmo": [other] * 10, "lightaudio": [SONG], "morsmusic": [SONG]}
    assert ranked_tracks("Fixture Original", batches, ALL)[0]["duration_ms"] == 180000
    batches = {
        "hitmo": [other, SONG],
        "yt_dlp": [dict(SONG, _linked=True, _album="First")],
        "jamendo": [other],
    }
    results = ranked_tracks("Fixture Original", batches, ALL)
    assert [row["duration_ms"] for row in results] == [240000, 180000]


def test_full_credit_beats_a_different_artist_with_the_query_in_the_title() -> None:
    batches = {
        "hitmo": [dict(SONG, artist="Other", title="Fixture - Original")],
        "zvyki": [dict(SONG, duration_ms=179000)],
        "yt_dlp": [dict(SONG, _linked=True, _album="Album")],
    }
    results = ranked_tracks("Fixture Original", batches, ALL)
    assert [row["artist"] for row in results] == ["Fixture", "Other"]
    assert results[0]["_search_source"] == "zvyki"


def test_short_fragments_yield_to_longer_editions_without_rewriting_candidates() -> None:
    short = dict(SONG, duration_ms=30_000)
    other = dict(SONG, title="Another", duration_ms=30_001)
    batches = {"hitmo": [short, other]}
    results = ranked_tracks("Fixture Original", batches, ALL, for_display=True)
    assert [row["duration_ms"] for row in results] == [30_001, 30_000]
    assert (
        results[1]
        == ranked_tracks("Fixture Original", {"hitmo": [short]}, ALL, for_display=True)[0]
    )
    # Even a release hint for a clip must not displace a full same-title recording.
    batches["jamendo"] = [short]
    batches["zvyki"] = [SONG]
    merged = ranked_tracks("Fixture Original", batches, ALL, for_display=True)
    assert [row["duration_ms"] for row in merged] == [180_000, 30_001]
    assert merged[0]["_search_source"] == "zvyki"


def test_short_first_batch_cannot_pin_a_fragment_ahead_of_the_song(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    announce(tmp_path, sources=("hitmo", "zvyki"))
    service = InternetMusicService(Mock(), Mock(), Mock(), agent=agent)
    pages: list[list[dict[str, object]]] = []

    def lookup(*args: object, progress: Callable[..., None]) -> dict[str, list[dict[str, object]]]:
        early = {
            "hitmo": [{"artist": "Звук", "title": "Adele- Hello, It's Me", "duration_ms": 10_000}]
        }
        progress(early)
        assert not pages
        late = {**early, "zvyki": [{"artist": "Adele", "title": "Hello", "duration_ms": 296_000}]}
        progress(late)
        return late

    with patch.object(agent.control, "search_sources", side_effect=lookup):
        final = service._agent_search(
            agent, actor, "Adele Hello", search_bar=True, progress=pages.append
        )
    assert [[r["duration_ms"] for r in page] for page in pages] == [[296_000]]
    assert [r["duration_ms"] for r in final] == [296_000, 10_000]


def test_ambiguous_first_site_cannot_pin_the_wrong_cut_or_uploader(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    announce(tmp_path, sources=("hitmo", "lightaudio"))
    service = InternetMusicService(Mock(), Mock(), Mock(), agent=agent)
    pages: list[list[dict[str, object]]] = []

    def lookup(*args: object, progress: Callable[..., None]) -> dict[str, list[dict[str, object]]]:
        early = {
            "lightaudio": [
                dict(SONG, duration_ms=171000),
                dict(SONG, artist="Uploader", title="Fixture - Original"),
                dict(SONG, duration_ms=181000),
            ]
        }
        progress(early)
        assert not pages
        late = {**early, "hitmo": [SONG]}
        progress(late)
        return late

    with patch.object(agent.control, "search_sources", side_effect=lookup):
        final = service._agent_search(
            agent, actor, "Fixture Original", search_bar=True, progress=pages.append
        )
    assert len(pages) == 1 and len(pages[0]) == 1
    assert pages[0][0]["candidate_id"] == final[0]["candidate_id"]
    assert final[0]["duration_ms"] == 180000


def test_artist_preview_does_not_offer_an_unconfirmed_cut_before_the_song(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    allowed = ("hitmo", "lightaudio", "zvyki")
    announce(tmp_path, sources=allowed)
    pages: list[list[dict[str, object]]] = []
    preview = _Previews(agent, "Fixture", allowed, pages.append)
    long = dict(SONG, duration_ms=458000)
    short = dict(SONG, duration_ms=125000)
    other = dict(SONG, title="Another")
    fast = {"lightaudio": [long, long, other]}
    preview.update(fast)
    preview.update({"zvyki": [other]})
    assert pages and [row["title"] for row in pages[-1]] == ["Another"]
    # Neither a repeated row nor a tie between two sites decides a conflict.
    hitmo = [dict(SONG, artist="Someone Else", title=f"Other {n}") for n in range(7)] + [short]
    preview.update({"hitmo": hitmo})
    assert len(pages[-1]) == 1
    zvyki = [other, *hitmo[:-1], short]
    preview.update({"zvyki": zvyki})
    assert all(row["duration_ms"] != 458000 for page in pages for row in page)
    final = ranked_tracks(
        "Fixture",
        {**fast, "zvyki": zvyki, "hitmo": hitmo},
        allowed,
        for_display=True,
        pinned=preview.pinned,
    )
    assert [row["duration_ms"] for row in final[:2]] == [180000, 125000]
    assert [r["candidate_id"] for r in pages[-1]] == [r["candidate_id"] for r in final[:2]]


def test_confirmed_cut_keeps_the_songs_rank_on_a_full_artist_page() -> None:
    def page(prefix: str) -> list[dict[str, object]]:
        return [dict(SONG, title=f"{prefix} {i}") for i in range(25)]

    batches = {source: page(source) for source in ("hitmo", "zvukofon", "lightaudio", "morsmusic")}
    batches["lightaudio"][2] = dict(SONG, duration_ms=458000, cover_ref="a" * 64)
    batches["hitmo"][7] = dict(SONG, duration_ms=125000, cover_ref="b" * 64)
    batches["zvukofon"][23] = dict(SONG, duration_ms=125000)
    rows = ranked_tracks("Fixture", batches, tuple(batches), for_display=True)
    assert len(rows) == 25
    song = [r for r in rows if r["title"] == "Original"]
    assert len(song) == 1
    assert song[0]["duration_ms"] == 125000 and song[0]["_search_source"] == "hitmo"
    assert song[0]["_search_art"] == {"hitmo": "b" * 64}


@pytest.mark.parametrize("with_uploader", [False, True])
@pytest.mark.parametrize(
    ("query", "split_title"),
    [("Fixture Artist", "Artist"), ("Robin Sparrow", "Sparrow!")],
)
def test_artist_preview_does_not_pin_a_split_name_while_waiting(
    tmp_path: Path, with_uploader: bool, query: str, split_title: str
) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    allowed = ("hitmo", "lightaudio")
    announce(tmp_path, sources=allowed)
    pages: list[list[dict[str, object]]] = []
    split = dict(SONG, artist=query.split()[0], title=split_title)
    songs = [dict(SONG, artist=query, title=title) for title in ("One", "Two", "Three", "Four")]

    def lookup(*args: object, progress: Callable[..., None]) -> dict[str, list[dict[str, object]]]:
        early = {"lightaudio": [split, *songs]}
        if with_uploader:
            early["lightaudio"].append(dict(SONG, artist="Uploader", title=query))
        progress(early)
        assert not pages
        late = {**early, "hitmo": songs}
        progress(late)
        return late

    service = InternetMusicService(Mock(), Mock(), Mock(), agent=agent)
    with patch.object(agent.control, "search_sources", side_effect=lookup):
        final = service._agent_search(agent, actor, query, search_bar=True, progress=pages.append)
    assert [row["title"] for row in final[:2]] == ["One", "Two"]
    assert pages and [row["candidate_id"] for row in pages[0]] == [
        row["candidate_id"] for row in final[:2]
    ]


def test_exact_song_preview_ignores_invalid_and_ungranted_artist_credits(tmp_path: Path) -> None:
    agent = SharedAcquisition(tmp_path, uuid4(), Mock())
    announce(tmp_path, sources=("hitmo", "lightaudio"))
    split = dict(SONG, title="Artist")
    song = dict(SONG, artist="Fixture Artist")
    preview = _Previews(agent, "Fixture Artist", ALL, Mock())
    preview.update({"lightaudio": [split, dict(song, duration_ms=True)], "zvyki": [song]})
    assert [row["title"] for row in preview.visible] == ["Artist"]


def test_artist_preview_requires_independent_evidence_while_waiting(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    allowed = ("lightaudio", "hitmo", "zvukofon")
    announce(tmp_path, sources=allowed)
    preview = _Previews(agent, "Fixture", allowed, Mock())
    preview.update({"lightaudio": [SONG, SONG]})
    assert not preview.visible
    preview.update(
        {"zvukofon": [dict(SONG, artist="Different"), dict(SONG, title="Original (Live)")]}
    )
    assert not preview.visible
    preview.update({"zvukofon": [dict(SONG, duration_ms=182000)]})
    assert len(preview.visible) == 1 and preview.visible[0]["title"] == "Original"
    # No extra gate when the primary catalogue is disabled.
    announce(tmp_path, sources=("lightaudio",))
    alone = _Previews(agent, "Fixture", allowed, Mock())
    alone.update({"lightaudio": [SONG]})
    assert len(alone.visible) == 1


def test_late_conflicting_cut_cannot_replace_an_actionable_recording(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    allowed = ("hitmo", "jamendo")
    announce(tmp_path, sources=allowed)
    pages: list[list[dict[str, object]]] = []
    early = {"hitmo": [dict(SONG, cover_ref="a" * 64)]}
    complete = {**early, "jamendo": [dict(SONG, duration_ms=458000, cover_ref="b" * 64)]}

    def lookup(*args: object, progress: Callable[..., None]) -> dict[str, list[dict[str, object]]]:
        progress(early)
        return complete

    service = InternetMusicService(Mock(), Mock(), Mock(), agent=agent)
    with patch.object(agent.control, "search_sources", side_effect=lookup):
        final = service._agent_search(
            agent, actor, "Fixture Original", search_bar=True, progress=pages.append
        )
    assert pages == [final]
    assert len(final) == 1 and final[0]["duration_ms"] == 180000
    assert final[0]["_search_art"] == {"hitmo": "a" * 64}
    # A new search with no outstanding selection still ranks by release evidence.
    fresh = ranked_tracks("Fixture Original", complete, allowed, for_display=True)
    assert fresh[0]["duration_ms"] == 458000
    assert fresh[0]["candidate_id"] != final[0]["candidate_id"]


def test_refinement_preserves_receipt_and_exposes_only_display_metadata() -> None:
    allowed = ("morsmusic", "yt_dlp")
    early = ranked_tracks("Fixture", {"morsmusic": [SONG]}, allowed, for_display=True)
    late = dict(
        SONG, artist="FIXTURE", duration_ms=182000, _album="Album", cover_ref="lh3:" + "x" * 36
    )
    rows = ranked_tracks("Fixture", {"yt_dlp": [late]}, allowed, for_display=True)
    assert rows[0]["candidate_id"] != early[0]["candidate_id"]
    merged = _preserve_choices(rows, early, allowed)
    assert _selection(merged[0]) == _selection(early[0])
    assert merged[0]["_search_art"] == {"yt_dlp": late["cover_ref"]}
    view = InternetMusicService._search_view(Mock(search_id=uuid4(), candidates=merged))
    assert view["candidates"] == [
        dict(
            SONG,
            artist="FIXTURE",
            duration_ms=182000,
            candidate_id=early[0]["candidate_id"],
            provider="YouTube",
            has_cover=True,
        )
    ]
    assert _preserve_choices(rows, early, ("yt_dlp",)) == rows
    assert _preserve_choices(rows, [dict(early[0], candidate_id="fake")], allowed) == rows
    for changed in (
        dict(title="Original (Radio Edit)"),
        dict(artist="Other"),
        dict(duration_ms=182001),
    ):
        newer = ranked_tracks("Fixture", {"yt_dlp": [late | changed]}, allowed, for_display=True)
        assert _preserve_choices(newer, early, allowed) == newer
    other_album = ranked_tracks(
        "Fixture", {"yt_dlp": [dict(late, _album="Other")]}, allowed, for_display=True
    )
    assert _preserve_choices(other_album, rows, allowed) == other_album


def test_first_page_includes_all_sources_and_only_validated_fields() -> None:
    batches = {
        source: [
            dict(
                SONG,
                title=f"Test {source} {i}",
                url="private",
                candidate_id="fake",
                _recording_mbid="bad",
            )
            for i in range(30)
        ]
        for source in reversed(ALL)
    }
    results = ranked_tracks("Fixture", batches, ALL)
    assert len(results) == 25
    assert [row["_search_source"] for row in results[:5]] == list(ALL[:5])
    assert {row["_search_source"] for row in results} == set(ALL)
    assert all(row["candidate_id"].startswith("agent-") for row in results)
    assert "private" not in json.dumps(results) and "_recording_mbid" not in json.dumps(results)


def test_progressive_editions_keep_order_and_late_evidence(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    announce(tmp_path)
    provider = Mock()
    provider.search_interactive.return_value = []
    service = InternetMusicService(Mock(), Mock(), provider, agent=agent)
    pages: list[list[dict[str, object]]] = []

    def lookup(*args: object, progress: Callable[..., None]) -> dict[str, list[dict[str, object]]]:
        early = {"zvyki": [SONG, dict(SONG, title="Second")]}
        progress(early)
        assert len(pages) == 1
        late = {
            **early,
            "hitmo": [
                dict(SONG, duration_ms=181000),
                dict(SONG, title="Third"),
                dict(SONG, title="Fourth"),
            ],
        }
        progress(late)
        return late

    with patch.object(agent.control, "search_sources", side_effect=lookup):
        final = service._agent_search(
            agent, actor, "Fixture", search_bar=True, progress=pages.append
        )
    assert [len(p) for p in pages] == [2, 4]
    assert pages[1][:2] == pages[0]
    assert [row["title"] for row in final] == ["Original", "Second", "Third", "Fourth"]
    assert final[0]["_search_source"] == "hitmo"
    assert pages[0][0]["_search_source"] == "zvyki"


def test_repeated_progress_respects_new_pins_and_grants(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    announce(tmp_path)
    pages: list[list[dict[str, object]]] = []
    preview = _Previews(agent, "Fixture", ALL, pages.append)
    batch = {"hitmo": [SONG, dict(SONG, title="Two"), dict(SONG, title="Three")]}
    with patch("autplay.application.search_bar.ranked_tracks", wraps=ranked_tracks) as rank:
        preview.update(batch)
        preview.update(batch)  # Identical input can fill the next two slots.
        preview.update(batch)
        assert rank.call_count == 3 and [len(p) for p in pages] == [2, 3]
        preview.update({"hitmo": [dict(row) for row in batch["hitmo"]]})
        assert rank.call_count == 3
        announce(tmp_path, sources=("zvyki",))
        preview.update(batch)
        assert rank.call_count == 4 and len(pages) == 2
        preview.update({"zvyki": [dict(SONG, title="Four")]})
        assert len(pages) == 2
        announce(tmp_path)
        preview.update(batch)
        assert rank.call_count == 6 and len(pages[-1]) == 4
        assert pages[-1][:3] == pages[1]


def test_metadata_reuse_is_local_and_never_reuses_art_or_invalid_input(tmp_path: Path) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    announce(tmp_path)
    hit = dict(SONG, cover_ref="a" * 64)
    fresh = dict(SONG, cover_ref="b" * 64)
    with patch.object(
        AgentRecording, "from_metadata", wraps=AgentRecording.from_metadata
    ) as validate:
        preview = _Previews(agent, "Fixture", ALL, Mock())
        preview.update({"hitmo": [hit]})
        result = ranked_tracks(
            "Fixture", {"zvyki": [fresh]}, ("zvyki",), for_display=True, inputs=preview.inputs
        )
        assert validate.call_count == 1
        assert result[0]["_search_art"] == {"zvyki": "b" * 64}
        assert result[0]["_search_source"] == "zvyki"
        ranked_tracks("Fixture", {"hitmo": [hit]}, ALL)
        assert validate.call_count == 2
        for bad in (dict(SONG, duration_ms=180000.0), dict(SONG, title=["Original"])):
            assert ranked_tracks("Fixture", {"hitmo": [bad]}, ALL, inputs=preview.inputs) == []
    preview = _Previews(agent, "Fixture", ALL, Mock())
    corrected = dict(SONG, duration_ms=180000.0)
    preview.update({"hitmo": [corrected]})
    assert not preview.visible
    corrected["duration_ms"] = 180000
    preview.update({"hitmo": [corrected]})
    assert len(preview.visible) == 1


def test_search_scope_rollback_and_revocation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    monkeypatch.setenv("AUTPLAY_CATALOGUE_ACQUISITION_OWNER_ID", str(actor.user_id))
    args = ["--root", str(tmp_path), "--require-round-robin", "--require-search-bar"]
    agent = SharedAcquisition(tmp_path, actor.user_id, Mock())
    provider = Mock()
    provider.search.return_value = [SONG]
    service = InternetMusicService(Mock(), Mock(), provider, agent=agent)
    with patch.object(agent.control, "search_sources", return_value={"hitmo": [SONG]}) as find:
        announce(tmp_path, version=0)
        assert main(args) == 1
        assert (
            service._agent_search(agent, actor, "Original", search_bar=True)[0]["provider"]
            == "AutPlay"
        )
        announce(tmp_path)
        assert main(args) == 0
        assert "_search_source" not in service._agent_search(agent, actor, "Original")[0]
        for other in (replace(actor, role=AccountRole.USER), replace(actor, user_id=uuid4())):
            with pytest.raises(MusicError):
                service._agent_search(agent, other, "Original", search_bar=True)
        find.assert_not_called()
        provider.search_interactive.side_effect = TimeoutError()
        result = service._agent_search(agent, actor, "Original", search_bar=True)
        assert result[0]["_search_source"] == "hitmo"
        provider.search_interactive.assert_called_with("Original")

        def revoke(*args: object) -> dict[str, list[dict[str, object]]]:
            announce(tmp_path, sources=("zvyki",))
            return {"hitmo": [SONG]}

        find.side_effect = revoke
        assert service._agent_search(agent, actor, "Original", search_bar=True) == []

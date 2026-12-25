"""Interactive source ranking, privacy and backward compatibility."""

import json
import time
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock, patch
from uuid import uuid4

import pytest

from autplay.application.internet_music import InternetMusicService
from autplay.application.music_library import MusicError
from autplay.application.search_bar import LABELS, ranked_tracks
from autplay.application.shared_acquisition import SharedAcquisition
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

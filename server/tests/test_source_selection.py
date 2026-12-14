"""Offline release selection over the real catalogue parser, without any media fetch."""

from dataclasses import replace
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock
from uuid import uuid4

import pytest
from autplay.adapters import youtube_music_catalog as catalog
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.source_selection import ranked_sources
from autplay.domain.auth import Principal
from autplay.domain.catalogue_context import CatalogueContextEntity, CatalogueTrackCard
from autplay.ports.track_metadata import MetadataProviderError


@pytest.fixture
def recording() -> CatalogueTrackCard:
    identity = uuid4()
    return CatalogueTrackCard(
        CatalogueContextEntity.RECORDING,
        identity,
        identity,
        "Спокойная ночь",
        "Кино",
        duration_ms=392066,
    )


def song(i: int, album: str, **fields: Any) -> dict[str, Any]:
    return (
        dict(
            videoId=f"{i:011d}",
            title="Спокойная ночь",
            duration_seconds=392,
            resultType="song",
            videoType="MUSIC_VIDEO_TYPE_ATV",
            artists=[{"name": "Кино", "id": "UC_artist"}],
            album={"name": album, "id": f"MPRE_{i}"},
        )
        | fields
    )


def evidence(card: CatalogueTrackCard) -> dict[str, Any]:
    return {
        "id": str(card.recording_mbid),
        "title": card.title,
        "artist-credit": [{"artist": {"name": card.artist, "id": str(uuid4())}}],
        "length": card.duration_ms,
        "relations": [],
        "releases": [
            {
                "id": str(uuid4()),
                "title": "Сборник",
                "status": "Official",
                "release-group": {"primary-type": "Album", "secondary-types": ["Compilation"]},
            },
            {
                "id": str(uuid4()),
                "title": "Альбом",
                "status": "Official",
                "release-group": {"primary-type": "Album", "secondary-types": []},
            },
        ],
    }


def results(monkeypatch: pytest.MonkeyPatch, rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    monkeypatch.setattr(catalog, "_catalog", lambda: SimpleNamespace(search=lambda *a, **k: rows))
    return catalog.song_candidates("Кино Спокойная ночь", release_details=True)


@pytest.mark.parametrize("reverse", [False, True])
def test_original_album_before_compilation_and_limit(
    recording: CatalogueTrackCard, monkeypatch: pytest.MonkeyPatch, reverse: bool
) -> None:
    rows = [song(i, "Сборник") for i in range(35)] + [
        song(35, "Official Audio"),
        song(36, "Альбом", artists=[{"name": "Виктор Цой"}]),
        song(37, "Альбом", title="Спокойная ночь (Remix)"),
        song(38, "Альбом", duration_seconds=395),
        song(39, "Альбом", videoType="MUSIC_VIDEO_TYPE_UGC"),
        song(40, "Альбом"),
    ]
    if reverse:
        rows.reverse()
    candidates = results(monkeypatch, rows)
    assert len(candidates) == 40
    lookup = Mock(return_value=evidence(recording))
    actor = Mock(spec=Principal)
    ranked = ranked_sources(candidates, recording, actor, lookup)
    lookup.assert_called_once_with(actor, recording.recording_mbid)
    assert ranked[0]["candidate_id"] == "00000000040"
    assert [row["rank"] for row in ranked] == list(range(1, 26))
    assert all(
        set(row) == {"candidate_id", "title", "artist", "duration_ms", "provider", "rank"}
        for row in ranked
    )
    assert len(catalog.song_candidates("Кино Спокойная ночь")) == 25


def test_active_direct_recording_link_and_explicit_edition(
    recording: CatalogueTrackCard,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    edition = replace(
        recording,
        entity_type=CatalogueContextEntity.RELEASE_TRACK,
        entity_id=uuid4(),
        release_mbid=uuid4(),
        album="Сборник",
    )
    doc = evidence(edition)
    candidates = results(monkeypatch, [song(1, "Альбом"), song(2, "Сборник"), song(3, "Иное")])
    link = {
        "target-type": "url",
        "type-id": "7e41ef12-a124-4324-afdb-fdbae687a89c",
        "url": {"resource": "https://music.youtube.com/watch?v=00000000003"},
    }

    def first() -> str:
        rows = ranked_sources(candidates, edition, Mock(spec=Principal), Mock(return_value=doc))
        return str(rows[0]["candidate_id"])

    doc["relations"] = [link | {"ended": True}]
    assert first() == "00000000002"
    doc["relations"] = [link]
    assert first() == "00000000003"
    doc["id"] = str(uuid4())
    assert first() == "00000000002"


@pytest.mark.parametrize(
    "change",
    [
        {"title": "Спокойная ночь (Remix)"},
        {"length": 395000},
        {"id": str(uuid4())},
        {"artist-credit": [{"artist": {"name": "Виктор Цой", "id": str(uuid4())}}]},
        {"artist-credit": [None]},
        {"releases": [{"status": "Bootleg", "title": "Альбом", "id": str(uuid4())}]},
    ],
)
def test_contradictions_give_no_preference(
    recording: CatalogueTrackCard,
    monkeypatch: pytest.MonkeyPatch,
    change: dict[str, Any],
) -> None:
    rows = results(monkeypatch, [song(1, "Иное"), song(2, "Альбом")])
    result = ranked_sources(
        rows, recording, Mock(), Mock(return_value=evidence(recording) | change)
    )
    assert result[0]["candidate_id"] == "00000000001"


def test_no_extra_lookup_for_free_search_or_one_source(
    recording: CatalogueTrackCard,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    rows = results(monkeypatch, [song(1, "Иное", duration_seconds=391), song(2, "Альбом")])
    lookup = Mock(side_effect=MetadataProviderError("metadata_provider_unavailable"))
    for card, choices in ((None, rows), (recording, rows[:1])):
        result = ranked_sources(choices, card, Mock(), lookup)
        assert result[0]["candidate_id"] == "00000000001"
        assert "_album" not in result[0] and "_linked" not in result[0]
    lookup.assert_not_called()
    assert ranked_sources(rows, recording, Mock(), lookup)[0]["candidate_id"] == "00000000002"
    lookup.assert_called_once()


def test_catalogue_detail_lookup_only_uses_public_recording_id(
    recording: CatalogueTrackCard,
) -> None:
    actor = Mock(spec=Principal)
    reader = Mock(return_value=b'{"relations":[]}')
    discovery = MusicDiscoveryService(Mock(), read_public=reader)
    assert discovery.recording_sources(actor, recording.recording_mbid) == {"relations": []}
    reader.assert_called_once_with(
        actor,
        f"https://musicbrainz.org/ws/2/recording/{recording.recording_mbid}"
        "?inc=artist-credits+url-rels+releases+release-groups&fmt=json",
    )


@pytest.mark.parametrize(
    "album", ["Karaoke", "Cover", "Remix", "Sped Up", "Трибьют", "Каверы", "Slowed"]
)
def test_album_only_edits_never_become_automatic_fallbacks(
    recording: CatalogueTrackCard, monkeypatch: pytest.MonkeyPatch, album: str
) -> None:
    rows = results(monkeypatch, [song(1, album), song(2, "Альбом")])
    lookup = Mock()
    assert ranked_sources(rows[:1], recording, Mock(), lookup) == []
    accepted = ranked_sources(rows, recording, Mock(), lookup)
    assert [r["candidate_id"] for r in accepted] == ["00000000002"]
    lookup.assert_not_called()
    assert len(ranked_sources(rows, None, Mock(), lookup)) == 2


def test_a_requested_edit_is_preserved(
    recording: CatalogueTrackCard, monkeypatch: pytest.MonkeyPatch
) -> None:
    edit = replace(recording, title="Спокойная ночь (Remix)")
    rows = results(monkeypatch, [song(1, "Remix", title=edit.title)])
    assert ranked_sources(rows, edit, Mock(), None)[0]["title"] == edit.title


@pytest.mark.parametrize("bad", [{}, None, {"name": ""}, {"id": "UC_guest"}, {"name": "  "}])
def test_bad_collaboration_credit_is_not_a_solo_song(
    monkeypatch: pytest.MonkeyPatch, bad: object
) -> None:
    assert not results(monkeypatch, [song(1, "Альбом", artists=[{"name": "Кино"}, bad])])


@pytest.mark.parametrize(
    ("title", "album", "conflict"),
    [
        ("Song", "Live Forever", False),
        ("Song", "Караоке", True),
        ("Song", "Album (Radio Edit)", True),
        ("Song", "Remixes", True),
        ("Song (Remix)", "Remixes", False),
        ("Song (Remix)", "Acoustic", True),
        ("Song (Sped Up)", "Ускорённая версия", False),
        ("Song", "Инструментал", True),
    ],
)
def test_album_labels_are_checked_by_version_family(title: str, album: str, conflict: bool) -> None:
    from autplay.domain.acquisition_policy import album_edit_conflict

    assert album_edit_conflict(album, title) is conflict

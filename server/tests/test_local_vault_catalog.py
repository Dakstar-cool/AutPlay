"""Verify public edition evidence without a network connection or a database."""

from copy import deepcopy
from datetime import date
from typing import Any
from uuid import UUID

import pytest
from autplay.adapters.public_track_metadata import PublicMetadataHttp
from autplay.application.local_vault_catalog import edition_snapshots

ARTIST, RELEASE, GROUP, FIRST, SECOND = (UUID(int=i) for i in range(1, 6))
DAY = date(2026, 12, 25)


def _credit() -> list[dict[str, Any]]:
    return [{"artist": {"id": str(ARTIST), "name": "North"}}]


def _track(recording: UUID, position: int) -> dict[str, Any]:
    return {
        "id": str(UUID(int=100 + position)),
        "position": position,
        "title": f"Track {position}",
        "length": 123_400,
        "artist-credit": _credit(),
        "recording": {
            "id": str(recording),
            "first-release-date": "2021-01-03",
            "title": "Original",
            "artist-credit": _credit(),
        },
    }


@pytest.fixture
def doc() -> dict[str, Any]:
    return {
        "id": str(RELEASE),
        "title": "An album",
        "date": DAY.isoformat(),
        "status": "Official",
        "release-group": {
            "id": str(GROUP),
            "first-release-date": "2026-12-19",
            "primary-type": "Album",
            "secondary-types": [],
        },
        "artist-credit": _credit(),
        "media": [
            {"position": 1, "track-count": 2, "tracks": [_track(FIRST, 1), _track(SECOND, 2)]}
        ],
    }


def test_fresh_album_can_reuse_old_recordings_without_io(
    doc: dict[str, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    def forbid(*args: object, **kwargs: object) -> None:
        pytest.fail("the complete edition is already supplied")

    monkeypatch.setattr(PublicMetadataHttp, "__init__", forbid)
    monkeypatch.setattr(PublicMetadataHttp, "get", forbid)
    source = deepcopy(doc)
    snapshots = edition_snapshots(doc, ARTIST, RELEASE, DAY)
    assert doc == source
    assert set(snapshots) == {FIRST, SECOND}
    item = snapshots[FIRST]
    assert item["release_track"] == str(UUID(int=101))
    assert item["duration_ms"] == 123_400
    assert (item["type"], item["status"]) == ("Album", "Official")
    assert item["recording_members"] == item["release_members"] == item["track_members"]
    assert item["recording_members"][0]["mbid"] == str(ARTIST)
    assert item["fields"] == {
        "album": "An album",
        "album_artist": "North",
        "release_date": DAY.isoformat(),
        "original_release_date": "2026-12-19",
        "mb_release_group_id": str(GROUP),
        "mb_release_id": str(RELEASE),
        "mb_recording_id": str(FIRST),
        "disc_number": 1,
        "track_number": 1,
        "title": "Track 1",
        "artist": "North",
    }


@pytest.mark.parametrize(
    ("level", "key", "value"),
    [
        ("release", "id", str(GROUP)),
        ("release", "status", "Bootleg"),
        ("release", "date", "2026-12-24"),
        ("release", "date", "2026-12"),
        ("release", "title", "Anniversary Edition"),
        ("release", "artist-credit", []),
        ("release", "medium-count", 2),
        ("release", "label-info", [None]),
        pytest.param("release", "disambiguation", "x" * (2 * 1024 * 1024), id="oversize"),
        ("group", "id", str(UUID(int=0))),
        ("group", "first-release-date", "2026-12-18"),
        ("group", "first-release-date", "2026-12-26"),
        ("group", "first-release-date", "2026-12"),
        ("group", "first-release-date", None),
        ("group", "disambiguation", "Re-issue"),
        ("group", "primary-type", "Other"),
        ("group", "secondary-types", ["Compilation"]),
        ("group", "secondary-type-ids", [str(SECOND)]),
        ("disc", "track-count", 3),
        ("disc", "track-offset", 1),
        ("disc", "position", True),
    ],
)
def test_unconfirmed_edition_is_rejected(
    doc: dict[str, Any], level: str, key: str, value: object
) -> None:
    {"release": doc, "group": doc["release-group"], "disc": doc["media"][0]}[level][key] = value
    assert edition_snapshots(doc, ARTIST, RELEASE, DAY) == {}


@pytest.mark.parametrize("collision", ["recording", "track", "position"])
def test_duplicate_is_never_resolved_by_filtering_one_copy_out(
    doc: dict[str, Any], collision: str
) -> None:
    first, second = doc["media"][0]["tracks"]
    if collision == "recording":
        second["recording"]["id"] = first["recording"]["id"]
    elif collision == "track":
        second["id"] = first["id"]
    else:
        second["position"] = first["position"]
    second["artist-credit"] = []
    assert edition_snapshots(doc, ARTIST, RELEASE, DAY) == {}


@pytest.mark.parametrize(
    "problem",
    [
        "artist",
        "guest",
        "inconsistent",
        "invalid",
        "missing",
        "video",
        "duration",
        "reissue",
        "track_id",
    ],
)
def test_bad_track_cannot_borrow_its_album_or_recording_credit(
    doc: dict[str, Any], problem: str
) -> None:
    track = doc["media"][0]["tracks"][0]
    other = {"artist": {"id": str(UUID(int=12)), "name": "North"}, "joinphrase": " feat. "}
    if problem == "artist":
        track["recording"]["artist-credit"] = [other]
    elif problem == "guest":
        track["artist-credit"].insert(0, other)
    elif problem == "inconsistent":
        track["artist-credit"][0]["artist"]["name"] = "South"
    elif problem == "invalid":
        track["artist-credit"][0]["name"] = "Bad\x00name"
    elif problem == "missing":
        del track["artist-credit"]
    elif problem == "video":
        track["recording"]["video"] = True
    elif problem == "duration":
        track["length"] = 0
    elif problem == "reissue":
        track["recording"]["disambiguation"] = "Remastered"
    else:
        track["id"] = "malformed"
    assert set(edition_snapshots(doc, ARTIST, RELEASE, DAY)) == {SECOND}


def test_numbering_can_restart_on_another_disc(doc: dict[str, Any]) -> None:
    disc = doc["media"][0]
    second = disc["tracks"].pop()
    disc["track-count"] = 1
    second["position"] = 1
    doc["media"].append({"position": 2, "track-count": 1, "tracks": [second]})
    result = edition_snapshots(doc, ARTIST, RELEASE, DAY)
    assert result[SECOND]["fields"]["disc_number"] == 2
    doc["media"][1]["position"] = 1
    assert edition_snapshots(doc, ARTIST, RELEASE, DAY) == {}


def test_oversize_edition_does_not_yield_even_its_first_track(doc: dict[str, Any]) -> None:
    disc = doc["media"][0]
    disc["track-count"] = 101
    disc["tracks"] += [_track(UUID(int=i + 2000), i) for i in range(3, 102)]
    assert edition_snapshots(doc, ARTIST, RELEASE, DAY) == {}

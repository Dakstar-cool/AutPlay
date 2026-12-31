"""An upload instant is useful only after identifying a compatible edition."""

from typing import Any

import pytest
from autplay.adapters.preservation_search import YOUTUBE_UPLOAD
from autplay.application.preservation_ranking import rank_origins
from autplay.web.preservation import archive_context
from autplay.web.renderer import AdminTemplateRenderer

TRACK = dict(
    artist="Artist",
    title="Song",
    version="Original",
    duration_ms=170000,
    isrc="AA1234567890",
    recording_id="recording",
)


def result(key: str, uploaded_at: str = "", **changes: Any) -> dict[str, Any]:
    return {**TRACK, "source": "youtube", "object_id": key, "uploaded_at": uploaded_at, **changes}


def test_dates_with_timezone_and_incomplete_day_are_not_fabricated() -> None:
    a = result("1", "2019-10-11T00:30:00+02:00")
    b = result("2", "2019-10-10T23:00:00Z", official=True)
    no_upload = result("3", release_date="1990-01-01", published_at="2000-01-01")
    report = rank_origins(TRACK, [b, no_upload, a], ["apple"])
    assert report["status"] == "earliest" and report["errors"] == ["apple"]
    assert [r["object_id"] for r in report["candidates"] if r["selected"]] == ["1"]
    for other in (result("4", "2019-10-10"), result("4", "2019-10-10T22:30:00Z")):
        tied = rank_origins(TRACK, [other, a, b], [])
        assert tied["status"] == "tie" and not any(r["selected"] for r in tied["candidates"])
    assert rank_origins(TRACK, [no_upload, result("4", "1999-02-30")], [])["status"] == "undated"


def test_creation_is_visible_but_cannot_select_or_reorder_candidates() -> None:
    first = result("artist/a", source="soundcloud", created_at="2024-01-01")
    second = result("artist/b", source="soundcloud", created_at="1998-01-01")
    report = rank_origins(TRACK, [second, first], [])
    assert report["status"] == "undated"
    assert [row["created_at"] for row in report["candidates"]] == ["2024-01-01", "1998-01-01"]
    assert not any(row["selected"] for row in report["candidates"])
    report = rank_origins(TRACK, [second, result("one", "2020-01-01")], [])
    [winner, context] = report["candidates"]
    assert winner["selected"] and not context["selected"] and not context["uploaded_at"]


def test_soundcloud_display_date_does_not_rank_or_promote_a_candidate() -> None:
    first = result("artist/a", source="soundcloud")
    second = result("artist/b", source="soundcloud", displayed_at="2001-02-03")
    duplicate = result("artist/b", source="soundcloud")
    report = rank_origins(TRACK, [second, first, duplicate], [])
    assert report["status"] == "undated"
    [a, b] = report["candidates"]
    assert a["object_id"] == "artist/a" and b["displayed_at"] == "2001-02-03"
    assert not b["selected"] and not b["uploaded_at"] and not b["published_at"]
    video = result("one", "2020-01-01", displayed_at="1990-01-01")
    [winner, context] = rank_origins(TRACK, [second, video], [])["candidates"]
    assert winner["selected"] and not winner.get("displayed_at") and not context["selected"]


def test_upload_basis_stays_with_its_date_when_combining_reports() -> None:
    video = result("one", "2020-01-01", upload_basis=YOUTUBE_UPLOAD)
    for other in (result("one"), result("one", "2020-01-01")):
        for rows in ([video, other], [other, video]):
            [item] = rank_origins(TRACK, rows, [])["candidates"]
            assert item["upload_basis"] == YOUTUBE_UPLOAD
            assert item["uploaded_at"] == "2020-01-01"
    instant = result("one", "2020-01-01T10:00:00Z")
    for rows in ([video, instant], [instant, video]):
        [item] = rank_origins(TRACK, rows, [])["candidates"]
        assert item["uploaded_at"] == instant["uploaded_at"] and not item["upload_basis"]
    for row in (
        dict(video, source="soundcloud"),
        dict(video, uploaded_at=""),
        dict(video, upload_basis="other"),
    ):
        [item] = rank_origins(TRACK, [row], [])["candidates"]
        assert not item["upload_basis"]


@pytest.mark.parametrize(
    ("locale", "created", "displayed", "notice"),
    [
        ("en", "Object created", "Date shown on SoundCloud", "The date alone cannot establish"),
        ("ru", "Создание объекта", "Отображаемая дата SoundCloud", "дата не подтверждает"),
    ],
)
def test_archive_displays_creation_and_video_date_provenance(
    locale: str, created: str, displayed: str, notice: str
) -> None:
    video = result("a1234567890", "2020-01-01", upload_basis=YOUTUBE_UPLOAD)
    track = result(
        "artist/song",
        source="soundcloud",
        created_at="2018-03-04T05:06:07Z",
        displayed_at="2019-02-03",
    )
    other = result("artist/alt", source="soundcloud")
    origin = rank_origins(TRACK, [track, video, other], [])
    context = archive_context({"versions": []})
    context["item"] = {"index": 0, "origin": origin}
    page = AdminTemplateRenderer().render("archive_evidence.html", locale=locale, context=context)
    assert page.count(created) == 1 and 'datetime="2018-03-04T05:06:07+00:00"' in page
    assert page.count(displayed) == 1 and "2019-02-03" in page
    assert page.count("playerMicroformatRenderer.uploadDate") == page.count(notice) == 1


@pytest.mark.parametrize(
    "conflict",
    [
        dict(version="Remastered"),
        dict(title="Song (Radio Edit)"),
        dict(title="Another Song"),
        dict(isrc="AA1234567891"),
        dict(artist="Other"),
        dict(duration_ms=230000),
        dict(recording_id="different"),
        dict(version="Re-recorded"),
    ],
)
def test_older_conflict_cannot_beat_original(conflict: dict[str, Any]) -> None:
    report = rank_origins(
        TRACK, [result("1", "2000-01-01", **conflict), result("2", "2010-01-01")], []
    )
    [winner, other] = report["candidates"]
    assert winner["object_id"] == "2" and winner["selected"] and not other["selected"]


def test_same_id_corroboration_conflicts_and_unknown_edition() -> None:
    first = result("one", "2000-01-01")
    second = result("one", "2000-01-01T10:00:00Z")
    assert len(rank_origins(TRACK, [first, second], [])["candidates"]) == 1
    assert rank_origins(TRACK, [first, result("one", "2001-01-01")], [])["status"] == "conflict"
    explicit = {**TRACK, "version": "Explicit"}
    assert (
        rank_origins(explicit, [result("1", "1999-01-01", version="")], [])["status"] == "conflict"
    )
    acoustic = {**TRACK, "acoustic_algorithm": "fp", "acoustic_hash": "a" * 64}
    mismatch = result("1", "1999-01-01", acoustic_algorithm="fp", acoustic_hash="b" * 64)
    assert rank_origins(acoustic, [mismatch], [])["status"] == "conflict"
    assert (
        rank_origins(acoustic, [dict(mismatch, acoustic_algorithm="new")], [])["status"]
        == "earliest"
    )


def test_missing_edition_requires_recording_evidence_before_comparing_dates() -> None:
    unidentified = result("old", "1999-01-01", version=None, recording_id=None, isrc=None)
    later = result("new", "2005-01-01")
    report = rank_origins(TRACK, [unidentified, later], [])
    [winner, incomplete] = report["candidates"]
    assert winner["object_id"] == "new" and winner["selected"]
    assert incomplete["match"] == "uncertain" and not incomplete["selected"]
    for candidate in (
        dict(unidentified, recording_id=TRACK["recording_id"]),
        dict(unidentified, isrc=TRACK["isrc"]),
        dict(unidentified, version=" original "),
    ):
        report = rank_origins(TRACK, [later, candidate], [])
        assert report["status"] == "earliest"
        assert report["candidates"][0]["object_id"] == "old"
        tie = rank_origins(TRACK, [later, dict(candidate, uploaded_at=later["uploaded_at"])], [])
        assert tie["status"] == "tie" and not any(row["selected"] for row in tie["candidates"])
    report = rank_origins(dict(TRACK, version=None), [unidentified], [])
    assert report["status"] == "earliest" and report["candidates"][0]["match"] == "metadata"


@pytest.mark.parametrize(
    ("left", "right"),
    [
        ({"isrc": "AA1234567890"}, {"isrc": "AA1234567891"}),
        ({"recording_id": "one"}, {"recording_id": "two"}),
        ({"release_id": "one"}, {"release_id": "two"}),
        ({"duration_ms": 169000}, {"duration_ms": 171001}),
        (
            {"acoustic_algorithm": "fp", "acoustic_hash": "a" * 64},
            {"acoustic_algorithm": "fp", "acoustic_hash": "b" * 64},
        ),
    ],
)
def test_same_object_cannot_merge_contradictory_evidence_without_reference_ids(
    left: dict[str, Any], right: dict[str, Any]
) -> None:
    track = {"artist": "Artist", "title": "Song", "version": "Original"}
    base = {**track, "source": "youtube", "object_id": "one", "uploaded_at": "2000-01-01"}
    first, second = {**base, **left}, {**base, **right}
    for items in ([first, base, second], [second, base, first]):
        report = rank_origins(track, items, [])
        [item] = report["candidates"]
        assert report["status"] == item["match"] == "conflict" and not item["selected"]


def test_distinct_acoustic_algorithms_do_not_contradict_each_other() -> None:
    first = result("one", "2000-01-01", acoustic_algorithm="one", acoustic_hash="a" * 64)
    second = dict(first, acoustic_algorithm="two", acoustic_hash="b" * 64)
    assert rank_origins(TRACK, [first, second], [])["status"] == "earliest"


def test_upload_recording_id_is_local_to_sona() -> None:
    upload = dict(TRACK, source="upload", recording_id="internal", isrc=None)
    report = rank_origins(upload, [result("1", "2005-01-01", recording_id="external")], [])
    assert report["status"] == "earliest"
    assert report["candidates"][0]["match"] == "metadata"

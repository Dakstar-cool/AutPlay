"""A local catalogue may confirm unlinked tracks only for the release audience."""

import json
from hashlib import sha256
from unittest.mock import Mock
from uuid import UUID

import pytest
import test_personal_release_audience as audience
from autplay.application.personal_release_audience import (
    personal_release_audience,
    release_audience_member,
)
from autplay.application.release_credit_evidence import catalog_artist_evidence
from sqlalchemy import event
from sqlalchemy.orm import Session
from test_personal_release_audience import ARTIST, NAMESAKE, NOW, OTHER, OWNER, _play, _track

db = audience.db
_NAME = "élan band"
_FIRST = {"title": "North", "ms": 122_000, "id": 101}
_SECOND = {"title": "South (Remix)", "ms": 201_000, "id": 102}
_ARTIST = {"name": "Élan Band", "apple_id": 7, "mbid": str(ARTIST), "tracks": [_FIRST, _SECOND]}
_A, _B = UUID(int=10), UUID(int=11)
_EXPECTED = {_A: {ARTIST}, _B: {ARTIST}}


def _cache(session: Session, *artists: object, key: str = _NAME, version: object = 1) -> None:
    page = "autplay:release-credits:apple:v1:" + sha256(key.encode("utf-8")).hexdigest()
    session.connection().exec_driver_sql(
        "INSERT INTO catalog.browse_page VALUES (?,?)",
        (page, json.dumps({"version": version, "artists": artists})),
    )


def _song(
    session: Session,
    number: int,
    title: str,
    ms: int,
    owner: UUID = OWNER,
    name: str = "  E\u0301LAN   BAND ",
) -> UUID:
    _track(session, number, None, owner)
    ref = UUID(int=number)
    run = session.connection().exec_driver_sql
    run(
        "UPDATE library.user_track_ref SET raw_artist=?,raw_title=?,raw_duration_ms=? "
        "WHERE user_track_ref_id=?",
        (name, title, ms, ref.hex),
    )
    run("UPDATE catalog.artist_credit SET display_name=? WHERE artist_credit_id=?", (name, ref.hex))
    run(
        "UPDATE catalog.artist_credit_name SET credited_name=? WHERE artist_credit_id=?",
        (name, ref.hex),
    )
    return ref


def _pair(session: Session) -> set[UUID]:
    return {_song(session, 10, "north", 121_000), _song(session, 11, "South   (REMIX)", 202_000)}


def test_unlinked_display_credit_and_single_member_are_read_only(db: Session) -> None:
    refs = _pair(db)
    run = db.connection().exec_driver_sql
    run("DELETE FROM catalog.artist_credit_name WHERE artist_credit_id=?", (_A.hex,))
    run("INSERT INTO library.track_metadata VALUES (?,'QUEUED','{}')", (_A.hex,))
    run(
        "INSERT INTO library.track_metadata VALUES (?,'NOT_FOUND',?)",
        (_B.hex, json.dumps({"fields": {"artist": _NAME, "title": "South (Remix)"}})),
    )
    assert catalog_artist_evidence(db, OWNER, refs) == {}
    _cache(db, _ARTIST)
    refs.add(_song(db, 12, "South", 201_000))
    refs.add(_song(db, 13, "North", 123_001))
    refs.add(_song(db, 14, "Unknown", 122_000))
    run("PRAGMA query_only=ON")
    assert catalog_artist_evidence(db, OWNER, refs) == _EXPECTED
    assert catalog_artist_evidence(db, OTHER, refs) == {}
    assert catalog_artist_evidence(db, OWNER, {_A}) == {}


def test_cannot_borrow_a_second_title_from_another_owner_or_a_duplicate(db: Session) -> None:
    _cache(db, _ARTIST)
    refs = {
        _song(db, 10, "North", 122_000),
        _song(db, 11, " NORTH ", 122_500),
        _song(db, 12, "South (Remix)", 201_000, owner=OTHER),
    }
    _song(db, 13, "South (Remix)", 201_000)
    assert catalog_artist_evidence(db, OWNER, refs) == {}
    assert catalog_artist_evidence(db, OTHER, refs) == {}


@pytest.mark.parametrize(
    ("state", "document"),
    [
        ("REVIEW", {}),
        ("READY", {}),
        ("FAILED", {}),
        ("RETRY", {}),
        ("QUEUED", {"fields": {"mb_recording_id": str(ARTIST)}}),
        ("NOT_FOUND", {"fields": {"mb_release_id": str(ARTIST)}}),
        ("QUEUED", {"fields": {"artist": "Different artist"}}),
        ("NOT_FOUND", {"fields": {"title": "North (live)"}}),
        ("NOT_FOUND", {"catalog_identity_v1": {}}),
        ("NOT_FOUND", {"provenance": {"title": {"source": "USER"}}}),
        ("QUEUED", {"provenance": {"artist": {"locked": True}}}),
        ("QUEUED", {"selection": {"title": "North"}}),
        ("QUEUED", {"artwork_source": {"locked": True}}),
        ("NOT_FOUND", {"album_group_v1": {"provider": "MUSICBRAINZ"}}),
        ("QUEUED", {"acquisition_evidence": {"fields": {"mb_recording_id": str(ARTIST)}}}),
        ("QUEUED", {"pending_acquisition_evidence": {"fields": {"title": "North (live)"}}}),
        ("QUEUED", {"conflicts": ["artist"]}),
        ("QUEUED", {"fields": []}),
    ],
)
def test_conflicting_or_user_selected_metadata_is_not_missing_evidence(
    db: Session, state: str, document: dict[str, object]
) -> None:
    refs = _pair(db)
    _cache(db, _ARTIST)
    db.connection().exec_driver_sql(
        "INSERT INTO library.track_metadata VALUES (?,?,?)", (_A.hex, state, json.dumps(document))
    )
    assert catalog_artist_evidence(db, OWNER, refs) == {}


@pytest.mark.parametrize(
    "statement",
    [
        "UPDATE library.user_track_ref SET resolution_status='AMBIGUOUS'",
        "UPDATE library.user_track_ref SET deleted_at=1",
        "UPDATE library.user_track_ref SET raw_duration_ms=NULL",
        "UPDATE catalog.recording SET identity_status='MERGED'",
        "UPDATE catalog.recording SET deleted_at=1",
        "UPDATE catalog.artist_credit SET deleted_at=1",
        "UPDATE catalog.artist_credit_name SET credited_name='Another name'",
        "INSERT INTO catalog.artist_credit_name SELECT * FROM catalog.artist_credit_name",
        "INSERT INTO catalog.release_track (recording_id,artist_credit_id) "
        "SELECT recording_id,'other-credit' FROM catalog.recording",
        "INSERT INTO identity.external_reference (provider_id,artist_id,external_entity_type) "
        "SELECT 1,artist_id,'ARTIST' FROM catalog.artist",
        "INSERT INTO identity.external_reference (provider_id,recording_id,external_entity_type) "
        "SELECT 1,recording_id,'RECORDING' FROM catalog.recording",
    ],
)
def test_unavailable_or_already_linked_recording_is_skipped(db: Session, statement: str) -> None:
    refs = _pair(db)
    _cache(db, _ARTIST)
    db.connection().exec_driver_sql(statement)
    assert catalog_artist_evidence(db, OWNER, refs) == {}


@pytest.mark.parametrize(
    "other",
    [
        {"mbid": str(NAMESAKE), "apple_id": 8, "tracks": [{**_FIRST, "id": 900}]},
        {"mbid": str(NAMESAKE), "apple_id": 7, "tracks": []},
        {"mbid": "bad-id"},
        {"name": "Wrong name"},
        {"apple_id": True},
        {"tracks": [{**_FIRST, "id": 102}]},
        {"tracks": [{**_SECOND, "ms": False}]},
    ],
)
def test_namesake_or_broken_bucket_cannot_confirm_both_titles(
    db: Session, other: dict[str, object]
) -> None:
    _cache(db, _ARTIST, {**_ARTIST, **other})
    assert catalog_artist_evidence(db, OWNER, _pair(db)) == {}


def test_absent_members_still_require_the_exact_display_name_and_cache_version(db: Session) -> None:
    refs = _pair(db)
    run = db.connection().exec_driver_sql
    run("DELETE FROM catalog.artist_credit_name")
    _cache(db, _ARTIST, version=True)
    assert catalog_artist_evidence(db, OWNER, refs) == {}
    run("DELETE FROM catalog.browse_page")
    _cache(db, _ARTIST)
    assert catalog_artist_evidence(db, OWNER, refs) == _EXPECTED
    run(
        "UPDATE catalog.artist_credit SET display_name='Different' WHERE artist_credit_id=?",
        (_A.hex,),
    )
    assert catalog_artist_evidence(db, OWNER, refs) == {}


def test_two_namesakes_with_two_matches_each_cannot_win_the_same_name(db: Session) -> None:
    refs = _pair(db)
    refs.add(_song(db, 12, "East", 180_000))
    refs.add(_song(db, 13, "West", 180_000))
    _cache(
        db,
        _ARTIST,
        {
            "name": _NAME,
            "mbid": str(NAMESAKE),
            "apple_id": 8,
            "tracks": [
                {"title": "East", "id": 103, "ms": 180_000},
                {"title": "West", "id": 104, "ms": 180_000},
            ],
        },
    )
    assert catalog_artist_evidence(db, OWNER, refs) == {}


def test_unambiguous_namesake_survives_and_target_rechecks_the_whole_pair(db: Session) -> None:
    _pair(db)
    _cache(
        db,
        _ARTIST,
        {
            **_ARTIST,
            "mbid": str(NAMESAKE),
            "apple_id": 8,
            "tracks": [{**_FIRST, "id": 900, "ms": 130_000}],
        },
    )
    _play(db, 100, 10, 3_600_000)
    assert personal_release_audience(db, OWNER, NOW) == ()
    _play(db, 101, 11, 1000)
    (member,) = personal_release_audience(db, OWNER, NOW)
    assert member.artist_mbid == ARTIST
    assert release_audience_member(db, OWNER, ARTIST, NOW) == member
    assert release_audience_member(db, OWNER, NAMESAKE, NOW) is None
    db.connection().exec_driver_sql(
        "INSERT INTO library.user_track_preference (user_track_ref_id,preference) "
        "VALUES (?,'DISLIKED')",
        (_B.hex,),
    )
    assert personal_release_audience(db, OWNER, NOW) == ()
    assert release_audience_member(db, OWNER, ARTIST, NOW) is None


def test_reads_reference_batches_then_catalogue_batches(db: Session) -> None:
    refs: set[UUID] = set()
    for i in range(129):
        name = f"artist {i}"
        _cache(db, {**_ARTIST, "name": name}, key=name)
        refs.add(_song(db, 100 + i * 2, "North", 122_000, name=name))
        refs.add(_song(db, 101 + i * 2, "South (Remix)", 201_000, name=name))
    missing = {UUID(int=i) for i in range(1000, 1300)}
    count = Mock()
    event.listen(db.connection(), "before_cursor_execute", count)
    assert catalog_artist_evidence(db, OWNER, set()) == {}
    assert count.call_count == 0
    assert catalog_artist_evidence(db, OWNER, refs | missing) == {ref: {ARTIST} for ref in refs}
    assert count.call_count == 4

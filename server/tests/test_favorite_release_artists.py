"""Artist hearts in the release audience are independent of follows and track likes."""

import json
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid5

import test_personal_release_audience as audience
from autplay.application.favorite_release_artists import favorite_release_artists
from autplay.application.personal_release_audience import (
    ReleaseAudienceMember,
    listening_audience_id,
    personal_release_audience,
    release_audience_member,
)
from sqlalchemy.orm import Session
from test_personal_release_audience import ARTIST, NAMESAKE, NOW, OTHER, OWNER, _play, _track

db = audience.db
_START = NOW - timedelta(hours=2)
_WHEN = int(_START.timestamp()) * 1000
_KEY = f"mb:{ARTIST}"
_LOCAL = UUID(int=10)


def _heart(
    session: Session,
    key: str,
    liked: bool = True,
    changed: int = _WHEN,
    owner: UUID = OWNER,
    aliases: tuple[str, ...] = (),
) -> None:
    record = uuid5(owner, "autplay:portable-artist-preference:v1:" + key)
    doc: dict[str, object] = {
        "version": 1,
        "artist_key": key,
        "name": "Same name",
        "liked": liked,
        "updated_at_ms": changed,
    }
    if aliases:
        doc["artist_aliases"] = aliases
    session.connection().exec_driver_sql(
        "INSERT INTO account.portable_record VALUES (?,?, 'ARTIST_PREFERENCE', ?)",
        (owner.hex, record.hex, json.dumps(doc)),
    )


def _exclude(session: Session, artist: UUID, excluded: bool, owner: UUID = OWNER) -> None:
    key = f"mb:{artist}"
    record = uuid5(owner, "artist-exclusion:" + key)
    doc = {"version": 1, "artist_id": key, "excluded": excluded, "counter": 1}
    session.connection().exec_driver_sql(
        "INSERT INTO account.portable_record VALUES (?,?, 'ARTIST_EXCLUSION', ?)",
        (owner.hex, record.hex, json.dumps(doc)),
    )


def test_direct_heart_needs_no_play_and_does_not_subscribe(db: Session) -> None:
    _heart(db, _KEY)
    _heart(db, f"mb:{NAMESAKE}", owner=OTHER)
    _exclude(db, ARTIST, True, OTHER)
    _exclude(db, NAMESAKE, False)
    db.connection().exec_driver_sql("PRAGMA query_only=ON")
    assert favorite_release_artists(db, OWNER, NOW) == ({ARTIST: _START}, set())
    assert favorite_release_artists(db, OTHER, NOW) == ({NAMESAKE: _START}, {ARTIST})
    member = ReleaseAudienceMember(
        ARTIST, listening_audience_id(OWNER, ARTIST), _START, False, favorite=True
    )
    assert personal_release_audience(db, OWNER, NOW) == (member,)
    assert release_audience_member(db, OWNER, ARTIST, NOW) == member
    assert release_audience_member(db, OWNER, NAMESAKE, NOW) is None


def test_artist_exclusion_is_independent_of_likes_and_removals(db: Session) -> None:
    _heart(db, _KEY)
    _exclude(db, ARTIST, True)
    _exclude(db, NAMESAKE, True)
    assert favorite_release_artists(db, OWNER, NOW) == ({}, {ARTIST, NAMESAKE})


def test_artist_heart_and_subscription_keep_independent_flags(db: Session) -> None:
    follow = UUID(int=28)
    run = db.connection().exec_driver_sql
    run(
        "INSERT INTO discovery.artist_subscription VALUES (?,?,?,?)",
        (OWNER.hex, ARTIST.hex, follow.hex, NOW.isoformat(" ")),
    )
    _heart(db, _KEY)
    for favorite in (True, False):
        if not favorite:
            _heart(db, _KEY, liked=False, changed=_WHEN + 1)
        member = ReleaseAudienceMember(ARTIST, follow, NOW, True, favorite=favorite)
        assert personal_release_audience(db, OWNER, NOW) == (member,)
        assert release_audience_member(db, OWNER, ARTIST, NOW) == member


def test_exclusion_vetoes_implicit_sources_but_preserves_an_explicit_follow(db: Session) -> None:
    _track(db, 10)
    _play(db, 100, 10, 3_600_000)
    _heart(db, _KEY)
    _exclude(db, ARTIST, True)
    assert personal_release_audience(db, OWNER, NOW) == ()
    assert release_audience_member(db, OWNER, ARTIST, NOW) is None
    follow = UUID(int=28)
    db.connection().exec_driver_sql(
        "INSERT INTO discovery.artist_subscription VALUES (?,?,?,?)",
        (OWNER.hex, ARTIST.hex, follow.hex, NOW.isoformat(" ")),
    )
    expected = ReleaseAudienceMember(ARTIST, follow, NOW, True)
    assert personal_release_audience(db, OWNER, NOW) == (expected,)
    assert release_audience_member(db, OWNER, ARTIST, NOW) == expected


def test_no_guess_from_names_unscoped_keys_or_foreign_credits(db: Session) -> None:
    _track(db, 10, ARTIST, owner=OTHER)
    _heart(db, "tag:same name")
    _heart(db, str(_LOCAL))
    _heart(db, str(NAMESAKE))
    _heart(db, f"mb:{UUID(int=0)}")
    _heart(db, f"mb:{ARTIST}", changed=8_640_000_000_000_000)
    assert favorite_release_artists(db, OWNER, NOW) == ({}, set())


def test_catalogue_credit_requires_one_live_global_link_and_visible_recording(db: Session) -> None:
    _track(db, 10)
    _heart(db, str(_LOCAL))
    run = db.connection().exec_driver_sql
    assert favorite_release_artists(db, OWNER, NOW) == ({ARTIST: _START}, set())
    run(
        "INSERT INTO identity.external_reference "
        "(artist_id,external_id,external_entity_type,provider_id,market_scope) "
        "VALUES (?,?,'ARTIST',1,'GLOBAL')",
        (_LOCAL.hex, str(NAMESAKE)),
    )
    assert favorite_release_artists(db, OWNER, NOW) == ({}, set())
    run("UPDATE identity.external_reference SET deleted_at=1 WHERE external_id=?", (str(NAMESAKE),))
    assert favorite_release_artists(db, OWNER, NOW) == ({ARTIST: _START}, set())
    run("UPDATE catalog.recording SET deleted_at=1")
    assert favorite_release_artists(db, OWNER, NOW) == ({}, set())


def test_album_artist_is_visible_only_through_a_live_release(db: Session) -> None:
    _track(db, 10)
    _track(db, 11, NAMESAKE, owner=OTHER)
    _heart(db, str(UUID(int=11)))
    run = db.connection().exec_driver_sql
    run(
        "INSERT INTO catalog.release (release_id, artist_credit_id) VALUES (1,?)",
        (UUID(int=11).hex,),
    )
    run("INSERT INTO catalog.medium (medium_id, release_id) VALUES (1,1)")
    run(
        "INSERT INTO catalog.release_track (recording_id, medium_id) VALUES (?,1)",
        (_LOCAL.hex,),
    )
    assert favorite_release_artists(db, OWNER, NOW) == ({NAMESAKE: _START}, set())
    run("UPDATE catalog.release SET deleted_at=1")
    assert favorite_release_artists(db, OWNER, NOW) == ({}, set())


def test_latest_confirmed_key_wins_and_an_unlike_wins_a_tie(db: Session) -> None:
    _track(db, 10)
    _heart(db, _KEY, liked=False)
    _heart(db, str(_LOCAL))
    assert favorite_release_artists(db, OWNER, NOW) == ({}, set())
    db.connection().exec_driver_sql("DELETE FROM account.portable_record")
    _heart(db, _KEY, liked=False)
    _heart(db, str(_LOCAL), changed=_WHEN + 1)
    assert favorite_release_artists(db, OWNER, NOW) == (
        {ARTIST: _START + timedelta(milliseconds=1)},
        set(),
    )
    db.connection().exec_driver_sql("DELETE FROM account.portable_record")
    _heart(db, str(_LOCAL), liked=False, changed=_WHEN + 1)
    _heart(db, _KEY)
    assert favorite_release_artists(db, OWNER, NOW) == ({}, set())


def test_profile_alias_does_not_rebind_a_different_catalogue_identity(db: Session) -> None:
    _track(db, 10)
    _heart(db, str(_LOCAL), liked=False, changed=_WHEN + 1)
    _heart(db, f"mb:{NAMESAKE}", aliases=(f"{UUID(int=99)}/{_LOCAL}",))
    assert favorite_release_artists(db, OWNER, NOW) == ({NAMESAKE: _START}, set())


def test_legacy_backfill_uses_zero_and_one_for_like_and_unlike(db: Session) -> None:
    _heart(db, _KEY, changed=0)
    _heart(db, f"mb:{NAMESAKE}", liked=False, changed=1)
    assert favorite_release_artists(db, OWNER, NOW) == (
        {ARTIST: datetime(1970, 1, 1, tzinfo=UTC)},
        set(),
    )

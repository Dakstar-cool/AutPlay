"""In-memory owner, catalogue and portable-history joins, without a running Sona."""

import json
from collections.abc import Iterator
from datetime import UTC, datetime, timedelta
from typing import Any
from uuid import UUID

import pytest
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.personal_release_audience import (
    ReleaseAudienceMember,
    listening_audience_id,
    personal_release_audience,
    release_audience_member,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from sqlalchemy import create_engine
from sqlalchemy.orm import Session, sessionmaker
from starlette.testclient import TestClient

OWNER, OTHER, ARTIST, NAMESAKE, RECORDING, RELEASE = (UUID(int=i) for i in range(1, 7))
NOW = datetime(2026, 12, 31, 4, tzinfo=UTC)
START = NOW - timedelta(hours=5)


@pytest.fixture
def db() -> Iterator[Session]:
    # Keep only referenced columns. JSON extraction is native to SQLite, the one
    # PostgreSQL array-length function needs a local equivalent for this fixture.
    engine = create_engine("sqlite://", connect_args={"check_same_thread": False})
    with Session(engine) as session:
        connection = session.connection()
        sqlite = connection.connection.driver_connection
        assert sqlite is not None
        sqlite.create_function(
            "jsonb_array_length", 1, lambda data: len(json.loads(data)) if data else None
        )
        for schema in ("library", "identity", "discovery", "catalog", "account"):
            connection.exec_driver_sql(f"ATTACH DATABASE ':memory:' AS {schema}")
        for table in (
            "account.user_account(user_id, status, deleted_at, music_reset_id)",
            "account.device(device_id, user_id, revoked_at, music_reset_id)",
            "discovery.artist_subscription(user_id, artist_mbid, subscription_id, subscribed_at)",
            "library.listening_event(listening_event_id, user_id, user_track_ref_id, "
            "recording_id, started_at, played_ms, excluded_from_taste)",
            "library.user_track_ref(user_track_ref_id, user_id, recording_id, "
            "resolution_status, deleted_at, raw_artist, raw_title, raw_duration_ms)",
            "library.library_entry(user_id, user_track_ref_id, removed_at)",
            "library.user_track_preference(user_track_ref_id, excluded_from_taste, "
            "preference, liked_at_ms, updated_at)",
            "library.portable_taste_signal(user_id, user_track_ref_id, interaction, weight)",
            "library.track_metadata(user_track_ref_id, state, document)",
            "catalog.recording(recording_id, artist_credit_id, identity_status, deleted_at)",
            "catalog.release_track(recording_id, medium_id, artist_credit_id, deleted_at)",
            "catalog.medium(medium_id, release_id, deleted_at)",
            "catalog.release(release_id, deleted_at, artist_credit_id)",
            "catalog.artist_credit(artist_credit_id, deleted_at, display_name)",
            "catalog.artist_credit_name(artist_credit_id, artist_id, credited_name)",
            "catalog.artist(artist_id, identity_status, deleted_at)",
            "catalog.browse_page(page_key, document)",
            "account.portable_record(user_id, record_id, kind, document)",
            "identity.source_provider(provider_id, provider_key, deleted_at)",
            "identity.external_reference(artist_id, external_id, external_entity_type, "
            "provider_id, market_scope, deleted_at, recording_id, release_id)",
        ):
            connection.exec_driver_sql(f"CREATE TABLE {table}")
        connection.exec_driver_sql(
            "INSERT INTO identity.source_provider VALUES (1,'musicbrainz',NULL)"
        )
        yield session


def _track(db: Session, number: int, mbid: UUID | None = ARTIST, owner: UUID = OWNER) -> None:
    run = db.connection().exec_driver_sql
    key = UUID(int=number).hex
    run(
        "INSERT INTO library.user_track_ref (user_track_ref_id,user_id,recording_id,"
        "resolution_status,deleted_at) VALUES (?,?,?,'RESOLVED',NULL)",
        (key, owner.hex, key),
    )
    run("INSERT INTO library.library_entry VALUES (?,?,NULL)", (owner.hex, key))
    run("INSERT INTO catalog.recording VALUES (?,?,'ACTIVE',NULL)", (key, key))
    run("INSERT INTO catalog.artist_credit VALUES (?,NULL,'Same name')", (key,))
    artist = run(
        "SELECT artist_id FROM identity.external_reference WHERE external_id=?", (str(mbid),)
    ).scalar()
    run("INSERT INTO catalog.artist_credit_name VALUES (?,?,'Same name')", (key, artist or key))
    if artist:
        return
    run("INSERT INTO catalog.artist VALUES (?,'ACTIVE',NULL)", (key,))
    if mbid:
        run(
            "INSERT INTO identity.external_reference (artist_id,external_id,external_entity_type,"
            "provider_id,market_scope,deleted_at) VALUES (?,?,'ARTIST',1,'GLOBAL',NULL)",
            (key, str(mbid)),
        )


def _play(
    db: Session,
    event: int,
    track: int,
    duration: int,
    *,
    start: datetime = START,
    owner: UUID = OWNER,
    excluded: bool = False,
    recording: int | None = None,
) -> None:
    db.connection().exec_driver_sql(
        "INSERT INTO library.listening_event VALUES (?,?,?,?,?,?,?)",
        (
            UUID(int=event).hex,
            owner.hex,
            UUID(int=track).hex,
            UUID(int=recording).hex if recording else None,
            start.isoformat(" "),
            duration,
            excluded,
        ),
    )


def test_hour_uses_credited_mbid_across_tracks_without_namesakes_or_repeat_credits(
    db: Session,
) -> None:
    _track(db, 10)
    _track(db, 11)
    db.connection().exec_driver_sql(
        "INSERT INTO catalog.artist_credit_name SELECT * FROM catalog.artist_credit_name"
    )
    _track(db, 12, NAMESAKE)
    _play(db, 100, 10, 1_800_000)
    _play(db, 101, 11, 1_799_999, start=START + timedelta(minutes=30))
    _play(db, 102, 12, 1_800_000)
    assert personal_release_audience(db, OWNER, NOW) == ()
    _play(db, 103, 10, 1, start=START + timedelta(milliseconds=3_599_999))
    member = ReleaseAudienceMember(
        ARTIST, listening_audience_id(OWNER, ARTIST), START + timedelta(hours=1), False
    )
    db.connection().exec_driver_sql("PRAGMA query_only=ON")
    assert personal_release_audience(db, OWNER, NOW) == (member,)
    assert release_audience_member(db, OWNER, ARTIST, NOW) == member
    assert release_audience_member(db, OWNER, NAMESAKE, NOW) is None
    assert member.subscription_id != listening_audience_id(OTHER, ARTIST)
    assert member.subscription_id != listening_audience_id(OWNER, NAMESAKE)


def test_later_favorite_preserves_the_hour_and_only_marks_active_membership(db: Session) -> None:
    _track(db, 10)
    _track(db, 11)
    _play(db, 100, 10, 3_600_000)
    run = db.connection().exec_driver_sql
    run(
        "INSERT INTO library.user_track_preference (user_track_ref_id,preference,liked_at_ms) "
        "VALUES (?,'LIKED',?)",
        (UUID(int=11).hex, int(NOW.timestamp()) * 1000),
    )
    for favorite in (True, False):
        if not favorite:
            run(
                "UPDATE library.library_entry SET removed_at=? WHERE user_track_ref_id=?",
                (NOW.isoformat(), UUID(int=11).hex),
            )
        member = ReleaseAudienceMember(
            ARTIST,
            listening_audience_id(OWNER, ARTIST),
            START + timedelta(hours=1),
            False,
            favorite=favorite,
        )
        assert personal_release_audience(db, OWNER, NOW) == (member,)
        assert release_audience_member(db, OWNER, ARTIST, NOW) == member


def test_explicit_follow_preserves_its_generation_and_date(db: Session) -> None:
    _track(db, 10)
    _play(db, 100, 10, 3_600_000)
    run = db.connection().exec_driver_sql
    for artist in (ARTIST, NAMESAKE):
        run(
            "INSERT INTO discovery.artist_subscription VALUES (?,?,?,?)",
            (OWNER.hex, artist.hex, UUID(int=artist.int + 25).hex, NOW.isoformat(" ")),
        )
    first, second = personal_release_audience(db, OWNER, NOW)
    assert first == ReleaseAudienceMember(ARTIST, UUID(int=28), NOW, True)
    assert release_audience_member(db, OWNER, ARTIST, NOW) == first
    assert second == ReleaseAudienceMember(NAMESAKE, UUID(int=29), NOW, True)
    assert personal_release_audience(db, OTHER, NOW) == ()
    run("DELETE FROM discovery.artist_subscription")
    assert release_audience_member(db, OWNER, ARTIST, NOW) == ReleaseAudienceMember(
        ARTIST, listening_audience_id(OWNER, ARTIST), START + timedelta(hours=1), False
    )


def test_adopted_play_ids_count_once_even_if_both_legacy_copies_survive(db: Session) -> None:
    _track(db, 10)
    _play(db, 100, 10, 1_800_000)
    _play(db, 101, 10, 1_800_000)
    document = json.dumps({"event_ids": [str(UUID(int=100)), str(UUID(int=101))]})
    db.connection().exec_driver_sql(
        "INSERT INTO account.portable_record VALUES (?,?, 'LISTENING', ?)",
        (OWNER.hex, UUID(int=100).hex, document),
    )
    assert personal_release_audience(db, OWNER, NOW) == ()
    _play(db, 102, 10, 1_800_000, start=START + timedelta(minutes=30))
    assert [member.artist_mbid for member in personal_release_audience(db, OWNER, NOW)] == [ARTIST]


def test_rejects_cross_owner_stale_and_excluded_evidence(db: Session) -> None:
    _track(db, 10)
    _track(db, 11, owner=OTHER)
    _play(db, 100, 10, 3_600_000, owner=OTHER)
    _play(db, 101, 11, 3_600_000)
    _play(db, 102, 10, 3_600_000, recording=11)
    _play(db, 103, 10, 3_600_000, excluded=True)
    _play(db, 104, 10, 3_600_000, start=NOW + timedelta(hours=1))
    assert personal_release_audience(db, OWNER, NOW) == ()
    assert personal_release_audience(db, OTHER, NOW) == ()
    _play(db, 105, 10, 3_600_000)
    assert release_audience_member(db, OWNER, ARTIST, NOW)
    db.connection().exec_driver_sql(
        "INSERT INTO library.user_track_preference (user_track_ref_id,excluded_from_taste) "
        "VALUES (?,true)",
        (UUID(int=10).hex,),
    )
    assert release_audience_member(db, OWNER, ARTIST, NOW) is None


def _metadata() -> dict[str, Any]:
    key = f"musicbrainz:release:{RELEASE}"
    proof = {
        "source": "MUSICBRAINZ",
        "source_id": key,
        "locked": False,
        "observed_at": START.isoformat(),
        "normalization_version": "v1",
    }
    fields = {"mb_recording_id": str(RECORDING), "mb_release_id": str(RELEASE), "album": "Album"}
    return {
        "fields": fields,
        "provenance": {"mb_recording_id": proof},
        "album_group_v1": {
            "schema_version": 1,
            "key": key,
            "provider": "MUSICBRAINZ",
            "release_id": str(RELEASE),
            "title": "Album",
            "album_artist": None,
            "release_date": None,
            "disc_number": None,
            "track_number": None,
            "evidence": proof,
        },
        "catalog_identity_v1": {
            "fields": fields,
            "recording_members": [{"mbid": str(ARTIST), "name": "Same name"}],
            "release_members": [{"mbid": str(NAMESAKE), "name": "Same name"}],
        },
    }


def test_confirmed_metadata_belongs_to_the_owner_and_recording(db: Session) -> None:
    _track(db, 10, None)
    _play(db, 100, 10, 3_600_000)
    run = db.connection().exec_driver_sql
    document = _metadata()
    run(
        "INSERT INTO library.track_metadata VALUES (?,'READY',?)",
        (UUID(int=10).hex, json.dumps(document)),
    )
    assert [member.artist_mbid for member in personal_release_audience(db, OWNER, NOW)] == [ARTIST]
    assert personal_release_audience(db, OTHER, NOW) == ()
    document["fields"] = {**document["fields"], "mb_recording_id": str(UUID(int=555))}
    run("UPDATE library.track_metadata SET document=?", (json.dumps(document),))
    assert personal_release_audience(db, OWNER, NOW) == ()


def test_legacy_fields_need_provider_evidence_and_unambiguous_cached_track(db: Session) -> None:
    _track(db, 10, None)
    _play(db, 100, 10, 3_600_000)
    run = db.connection().exec_driver_sql
    document = _metadata()
    del document["catalog_identity_v1"]
    run(
        "INSERT INTO library.track_metadata VALUES (?,'READY',?)",
        (UUID(int=10).hex, json.dumps(document)),
    )
    assert personal_release_audience(db, OWNER, NOW) == ()
    item = {
        "entity_type": "release_track",
        "release_id": str(RELEASE),
        "recording_id": str(RECORDING),
        "artist_members": [{"mbid": str(ARTIST)}],
    }
    run(
        "INSERT INTO catalog.browse_page VALUES (?,?)",
        (f"musicbrainz:album-edition-v3:{RELEASE}", json.dumps({"items": [item]})),
    )
    assert release_audience_member(db, OWNER, ARTIST, NOW)
    conflict = {**item, "artist_members": [{"mbid": str(NAMESAKE)}]}
    run("UPDATE catalog.browse_page SET document=?", (json.dumps({"items": [item, conflict]}),))
    assert personal_release_audience(db, OWNER, NOW) == ()
    run("UPDATE catalog.browse_page SET document=?", (json.dumps({"items": [item]}),))
    document["provenance"]["mb_recording_id"]["source"] = "USER"
    run("UPDATE library.track_metadata SET document=?", (json.dumps(document),))
    assert personal_release_audience(db, OWNER, NOW) == ()


def test_ambiguous_live_reference_never_falls_back_to_metadata(db: Session) -> None:
    _track(db, 10)
    _play(db, 100, 10, 3_600_000)
    run = db.connection().exec_driver_sql
    run(
        "INSERT INTO identity.external_reference (artist_id,external_id,external_entity_type,"
        "provider_id,market_scope,deleted_at) VALUES (?,?,'ARTIST',1,'GLOBAL',NULL)",
        (UUID(int=10).hex, str(NAMESAKE)),
    )
    run(
        "INSERT INTO library.track_metadata VALUES (?,'READY',?)",
        (UUID(int=10).hex, json.dumps(_metadata())),
    )
    assert personal_release_audience(db, OWNER, NOW) == ()


def test_joint_recording_counts_each_confirmed_artist_and_stops_after_removal(db: Session) -> None:
    _track(db, 10)
    _track(db, 11, NAMESAKE)
    run = db.connection().exec_driver_sql
    run(
        "INSERT INTO catalog.artist_credit_name VALUES (?,?,'Same name')",
        (UUID(int=10).hex, UUID(int=11).hex),
    )
    _play(db, 100, 10, 3_600_000, start=NOW - timedelta(hours=1))
    assert personal_release_audience(db, OWNER, NOW - timedelta(milliseconds=1)) == ()
    joined = personal_release_audience(db, OWNER, NOW)
    assert [member.artist_mbid for member in joined] == [ARTIST, NAMESAKE]
    assert joined[1] == release_audience_member(db, OWNER, NAMESAKE, NOW)
    run("UPDATE library.user_track_ref SET deleted_at=?", (NOW.isoformat(),))
    assert release_audience_member(db, OWNER, NAMESAKE, NOW) is None
    assert personal_release_audience(db, OWNER, NOW) == ()


_PATH = "/api/v1/music/discovery/artist-release-audience"
_AUTH = {"Authorization": "Bearer first"}


def _app(db: Session, *, enabled: bool = True, subscriptions: bool = True) -> FastAPI:
    actors = {
        "Bearer first": Principal(OWNER, UUID(int=801), UUID(int=901), AccountRole.USER),
        "Bearer second": Principal(OTHER, UUID(int=802), UUID(int=902), AccountRole.USER),
    }
    connection = db.connection()
    for actor in actors.values():
        connection.exec_driver_sql(
            "INSERT INTO account.user_account VALUES (?,'ACTIVE',NULL,NULL)", (actor.user_id.hex,)
        )
        connection.exec_driver_sql(
            "INSERT INTO account.device VALUES (?,?,NULL,NULL)",
            (actor.device_id.hex, actor.user_id.hex),
        )

    def authenticate(request: Request) -> None:
        actor = actors.get(request.headers.get("Authorization", ""))
        if not actor:
            raise ApiError("unauthorized", "Authentication required.", 401)
        request.state.principal = actor

    app = FastAPI()
    install_error_handlers(app)
    app.include_router(
        create_music_discovery_router(
            None,
            authenticated=authenticate,
            enabled=enabled,
            subscriptions=ArtistSubscriptions(sessionmaker(bind=connection))
            if subscriptions
            else None,
        ),
        prefix="/api/v1",
    )
    return app


def test_audience_http_orders_and_pages_explicit_and_listening_members(db: Session) -> None:
    app = _app(db)
    start = datetime(2000, 1, 1, tzinfo=UTC)
    for number, artist in ((10, ARTIST), (11, NAMESAKE)):
        _track(db, number, artist)
        _play(db, 100 + number, number, 3_600_000, start=start)
    follows = [NAMESAKE, *(UUID(int=i) for i in range(1001, 1100))]
    db.connection().exec_driver_sql(
        "INSERT INTO discovery.artist_subscription VALUES (?,?,?,?)",
        [
            (OWNER.hex, mbid.hex, UUID(int=mbid.int + 5000).hex, start.isoformat(" "))
            for mbid in reversed(follows)
        ],
    )
    db.connection().exec_driver_sql("PRAGMA query_only=ON")
    expected = [
        {"artist_mbid": str(mbid), "subscribed": mbid != ARTIST} for mbid in [ARTIST, *follows]
    ]
    with TestClient(app) as client:
        first = client.get(_PATH, headers=_AUTH)
        assert first.status_code == 200 and "no-store" in first.headers["cache-control"]
        assert first.headers["vary"] == "Authorization"
        assert first.json() == {"artists": expected[:100], "next": expected[99]["artist_mbid"]}
        cursor = first.json()["next"]
        second = client.get(_PATH, params={"after": cursor}, headers=_AUTH)
        assert second.json() == {"artists": expected[100:], "next": None}
        exact = client.get(_PATH, params={"after": str(ARTIST)}, headers=_AUTH)
        assert exact.json() == {"artists": expected[1:], "next": None}
        end = client.get(_PATH, params={"after": str(follows[-1])}, headers=_AUTH)
        assert end.json() == {"artists": [], "next": None}
        other = client.get(_PATH, headers={"Authorization": "Bearer second"})
        assert other.json() == {"artists": [], "next": None}
        old = client.get("/api/v1/music/discovery/artist-subscriptions", headers=_AUTH)
        assert old.json() == {"artists": [str(mbid) for mbid in follows], "next": None}


def test_audience_http_requires_active_device_and_valid_cursor(db: Session) -> None:
    with TestClient(_app(db)) as client:
        unauthenticated = client.get(_PATH)
        assert unauthenticated.status_code == 401
        malformed = client.get(_PATH, params={"after": "not-a-uuid"}, headers=_AUTH)
        assert malformed.status_code == 422
        assert client.post(_PATH, headers=_AUTH).status_code == 405
        db.connection().exec_driver_sql("UPDATE account.device SET revoked_at='revoked'")
        revoked = client.get(_PATH, headers=_AUTH)
        assert revoked.status_code == 403
        for response in (unauthenticated, malformed, revoked):
            assert "no-store" in response.headers["cache-control"]
            assert response.headers["vary"] == "Authorization"


@pytest.mark.parametrize(("enabled", "subscriptions"), [(True, False), (False, True)])
def test_audience_disabled_like_explicit_subscriptions(
    db: Session, enabled: bool, subscriptions: bool
) -> None:
    with TestClient(_app(db, enabled=enabled, subscriptions=subscriptions)) as client:
        response = client.get(_PATH, headers=_AUTH)
        assert response.status_code == 404
        assert response.json()["error"]["code"] == "subscriptions_disabled"
        assert "no-store" in response.headers["cache-control"]


def test_audience_openapi_exposes_only_the_paginated_artist_contract(db: Session) -> None:
    schema = _app(db).openapi()
    path = schema["paths"][_PATH]
    assert set(path) == {"get"}
    operation = path["get"]
    (cursor,) = operation["parameters"]
    assert cursor["name"] == "after" and cursor["in"] == "query" and not cursor["required"]
    assert {"type": "string", "format": "uuid"} in cursor["schema"]["anyOf"]
    response = operation["responses"]["200"]["content"]["application/json"]["schema"]
    models = schema["components"]["schemas"]
    page = models[response["$ref"].split("/")[-1]]
    assert set(page["required"]) == {"artists", "next"}
    assert {"type": "null"} in page["properties"]["next"]["anyOf"]
    items = page["properties"]["artists"]
    assert items["maxItems"] == 100
    member = models[items["items"]["$ref"].split("/")[-1]]
    assert set(member["properties"]) == {"artist_mbid", "subscribed"}
    assert member["properties"]["artist_mbid"]["format"] == "uuid"
    assert member["properties"]["subscribed"]["type"] == "boolean"

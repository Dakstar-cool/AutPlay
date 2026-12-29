from concurrent.futures import ThreadPoolExecutor
from typing import Any
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.external_collections import CollectionReader
from autplay.adapters.postgresql.models import (
    CollectionImportRow,
    LibraryEntryRow,
    PlaylistEntryRow,
    PlaylistRow,
    SyncEventRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.portable_account import PortableAccountRecordRow
from autplay.application.external_collections import ExternalCollections
from autplay.application.imported_favorite_repair import repair_imported_favorites
from autplay.application.portable_account_data import validate_portable_record
from autplay.domain.external_collections import CollectionError, CollectionLink
from sqlalchemy import create_engine, func, select, text
from sqlalchemy.orm import sessionmaker

from .test_sync_runtime import _principal


def test_preview_confirm_replay_and_owner_edits(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    track = {"id": "12", "title": "Home", "artists": [{"name": "Example"}], "durationMs": 1234}
    tracks = [{"track": track}, {"track": track}]

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        assert provider == "yandex" and token is None
        if path == "/albums/55/with-tracks":
            return {"result": {"id": "55", "title": "Edition", "volumes": [[track], [track]]}}
        return {"result": {"title": "A mix", "tracks": tracks, "trackCount": len(tracks)}}

    service = ExternalCollections(sessions, CollectionReader(fetch))
    with sessions.begin() as session:
        owner = _principal(session, "Owner").user_id
        other = _principal(session, "Other").user_id
    op = uuid4()
    link = "https://music.yandex.ru/users/test/playlists/8?utm_campaign=redacted"

    def preview(key: UUID, favorites: bool = False) -> dict[str, Any]:
        return service.start(owner, key, link, favorites=favorites, new_copy=False)

    first = preview(op)
    assert first["state"] == "PREVIEW" and first["read"] == 2 and first["complete"]
    with pytest.raises(CollectionError, match="import_not_found"):
        service.report(other, op)
    with pytest.raises(CollectionError, match="stale_preview"):
        service.confirm(owner, op, first["revision"] + 1)
    with sessions() as session:
        assert not session.scalars(select(PlaylistEntryRow)).all()
        stored = session.get(CollectionImportRow, (owner, op))
        assert stored is not None
        assert "redacted" not in str(stored.snapshot)
    with ThreadPoolExecutor(max_workers=2) as pool:
        results = list(pool.map(lambda _: service.confirm(owner, op, first["revision"]), range(2)))
    assert results[0]["import_job_id"] == results[1]["import_job_id"]
    with monkeypatch.context() as saved_report:
        match = Mock(side_effect=AssertionError("Saved reports must use committed import entries"))
        saved_report.setattr("autplay.application.external_collections.recording_matches", match)
        assert service.report(owner, op) == results[0]
        match.assert_not_called()
    with sessions() as session:
        rows = session.scalars(
            select(PlaylistEntryRow).order_by(PlaylistEntryRow.position_key)
        ).all()
        assert len(rows) == 2 and rows[0].user_track_ref_id == rows[1].user_track_ref_id
        assert not session.scalars(select(UserTrackPreferenceRow)).all()
        assert not session.scalars(select(LibraryEntryRow)).all()
        assert not session.scalar(
            text("SELECT count(*) FROM jobs.job WHERE job_type LIKE 'music.playlist.%'")
        )
        assert (
            session.scalar(
                text("""SELECT count(*) FROM jobs.job
            WHERE job_type='music.collection.track' AND user_id=:owner AND priority=2"""),
                {"owner": owner},
            )
            == 1
        )
    repeat = uuid4()
    assert preview(repeat)["collection_id"] == first["collection_id"]
    service.confirm(owner, repeat, 1)
    favorite = uuid4()
    preview(favorite, True)
    service.confirm(owner, favorite, 1)
    with sessions.begin() as session:
        pref = session.scalars(select(UserTrackPreferenceRow)).one()
        assert pref.preference == "LIKED"
        assert not pref.excluded_from_taste
        event = session.scalars(
            select(SyncEventRow).where(SyncEventRow.aggregate_type == "USER_TRACK_PREFERENCE")
        ).one()
        assert isinstance(event.payload, dict)
        assert event.payload["excluded_from_taste"] is False
        assert event.payload["updated_at_ms"] == int(pref.updated_at.timestamp() * 1000)
        pref.preference = "NEUTRAL"
        pref.excluded_from_taste = True
    another = uuid4()
    preview(another, True)
    service.confirm(owner, another, 1)
    album = uuid4()
    doc = service.start(
        owner, album, "https://music.yandex.ru/album/55", favorites=False, new_copy=False
    )
    assert [e["disc"] for e in doc["entries"]] == [1, 2]
    service.confirm(owner, album, doc["revision"])
    with sessions() as session:
        assert len(session.scalars(select(PlaylistEntryRow)).all()) == 2
        saved = session.scalars(select(UserTrackPreferenceRow)).one()
        assert saved.preference == "NEUTRAL" and saved.excluded_from_taste
        assert session.scalar(text("SELECT count(*) FROM library.listening_event")) == 0
        assert (
            session.scalar(
                text(
                    "SELECT count(*) FROM library.track_metadata WHERE document ? 'album_group_v1'"
                )
            )
            == 2
        )
    # A manually removed occurrence stays removed when the source grows and shrinks.
    with sessions.begin() as session:
        from datetime import UTC, datetime

        members = session.scalars(
            select(PlaylistEntryRow).order_by(PlaylistEntryRow.position_key)
        ).all()
        members[0].removed_at = datetime.now(UTC)
    tracks.append({"track": {**track, "id": "13", "title": "Another track"}})
    updated = uuid4()
    changed = preview(updated)
    service.confirm(owner, updated, changed["revision"])
    tracks.pop(0)
    final_op = uuid4()
    changed = preview(final_op)
    assert service.confirm(owner, final_op, changed["revision"])["missing_occurrences"] == 1
    with sessions() as session:
        active_entries = session.scalars(
            select(PlaylistEntryRow).where(PlaylistEntryRow.removed_at.is_(None))
        ).all()
        assert len(active_entries) == 2
    engine.dispose()


def test_historical_favorites_publish_once_and_revert_without_overwriting_edits(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        tracks = [
            {"track": {"id": str(i), "title": f"Track {i}", "artists": [{"name": "Artist"}]}}
            for i in range(1, 4)
        ]
        return {"result": {"title": "Mix", "tracks": tracks, "trackCount": len(tracks)}}

    service = ExternalCollections(sessions, CollectionReader(fetch))
    with sessions.begin() as session:
        owner = _principal(session, "Owner").user_id
        other = _principal(session, "Other").user_id
    with monkeypatch.context() as legacy:
        legacy.setattr(
            "autplay.application.collection_projection._favorite_excluded", lambda *_: True
        )
        op = uuid4()
        preview = service.start(
            owner,
            op,
            "https://music.yandex.ru/users/test/playlists/8",
            favorites=True,
            new_copy=False,
        )
        service.confirm(owner, op, preview["revision"])
    with sessions.begin() as session:
        first, second, third = session.scalars(select(UserTrackPreferenceRow)).all()
        third.preference = "DISLIKED"
        record_id, kind, document, digest = validate_portable_record(
            {
                "record_id": str(uuid4()),
                "kind": "PREFERENCE",
                "document": {
                    "version": 1,
                    "updated_at_ms": int(second.updated_at.timestamp() * 1000),
                    "track_key": str(second.user_track_ref_id),
                    "title": "Original",
                    "artist": "Artist",
                    "preference": "LIKED",
                    "rating": None,
                    "excluded_from_taste": True,
                },
            }
        )
        session.add(
            PortableAccountRecordRow(
                user_id=owner,
                record_id=record_id,
                kind=kind,
                document=document,
                content_hash=digest,
                created_at=second.created_at,
                updated_at=second.updated_at,
            )
        )
    batch = uuid4()
    assert repair_imported_favorites(sessions, other, batch)["eligible"] == 0
    assert repair_imported_favorites(sessions, owner, batch) == {
        "eligible": 2,
        "changed": 0,
        "direct": 2,
        "linked": 0,
    }
    assert repair_imported_favorites(sessions, owner, batch, apply=True)["changed"] == 2
    assert repair_imported_favorites(sessions, owner, batch, apply=True)["changed"] == 0
    with sessions.begin() as session:
        changes = session.scalars(
            select(SyncEventRow).where(
                SyncEventRow.aggregate_type == "USER_TRACK_PREFERENCE",
                SyncEventRow.server_row_version == 2,
            )
        ).all()
        assert len(changes) == 2
        for change in changes:
            assert change.event_type == "EXTERNAL_COLLECTION_PROJECTED"
            assert isinstance(change.payload, dict)
            assert change.payload["excluded_from_taste"] is False
            assert change.payload["server_user_track_ref_id"] == str(change.aggregate_id)
        copy = session.get(PortableAccountRecordRow, (owner, record_id))
        assert copy is not None and copy.document["excluded_from_taste"] is False
        assert (
            copy.content_hash
            == validate_portable_record(
                {"record_id": str(record_id), "kind": kind, "document": copy.document}
            )[3]
        )
        current = session.get(UserTrackPreferenceRow, first.user_track_ref_id)
        assert current is not None
        current.preference = "DISLIKED"
    assert repair_imported_favorites(sessions, owner, batch, rollback=True)["eligible"] == 1
    assert (
        repair_imported_favorites(sessions, owner, batch, apply=True, rollback=True)["changed"] == 1
    )
    assert repair_imported_favorites(sessions, owner, batch, rollback=True)["eligible"] == 0
    with sessions() as session:
        prefs = {
            row.user_track_ref_id: row for row in session.scalars(select(UserTrackPreferenceRow))
        }
        assert prefs[first.user_track_ref_id].preference == "DISLIKED"
        assert prefs[second.user_track_ref_id].excluded_from_taste
        assert prefs[third.user_track_ref_id].preference == "DISLIKED"
        copy = session.get(PortableAccountRecordRow, (owner, record_id))
        assert copy is not None and copy.document["excluded_from_taste"] is True
        assert session.scalar(text("SELECT count(*) FROM library.listening_event")) == 0
    engine.dispose()


def test_yandex_shared_favorites_reconcile_full_count_and_confirm(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    listed, liked = 4327, 4393

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        assert provider == "yandex" and token is None
        if path == "/users/7/likes/tracks":
            marks = [{"id": str(i)} for i in range(liked)]
            marks[0]["timestamp"] = "2020-01-01T03:00:00+03:00"
            marks[-1]["timestamp"] = "2020-01-01T00:00:00.001Z"
            return {"result": {"library": {"tracks": marks}}}
        assert path.startswith("/playlist/lk.")
        return {
            "result": {
                "title": "Favorites",
                "kind": 3,
                "owner": {"uid": 7},
                "trackCount": listed,
                "tracks": [
                    {
                        "track": {
                            "id": str(i),
                            "title": f"Track {i}",
                            "artists": [{"name": "Artist"}],
                        }
                    }
                    for i in range(listed)
                ],
            }
        }

    def details(ids: list[str], token: str | None) -> list[dict[str, Any]]:
        assert len(ids) == liked - listed
        return [
            {"id": key, "title": f"Track {key}", "artists": [{"name": "Artist"}]} for key in ids
        ]

    service = ExternalCollections(sessions, CollectionReader(fetch, yandex_details=details))
    with sessions.begin() as session:
        owner = _principal(session, "Favorites").user_id
    operation = uuid4()
    link = f"https://music.yandex.ru/playlists/lk.{uuid4()}"
    preview = service.start(owner, operation, link, favorites=True, new_copy=False)
    assert preview["complete"]
    assert preview["read"] == preview["expected"] == preview["likes_count"] == liked
    saved = service.confirm(owner, operation, preview["revision"])
    assert saved["state"] == "SAVED" and saved["complete"]
    repeated = service.confirm(owner, operation, preview["revision"])
    assert repeated["import_job_id"] == saved["import_job_id"]
    with sessions() as session:
        assert session.scalar(select(func.count()).select_from(UserTrackPreferenceRow)) == liked
        date = UserTrackPreferenceRow.liked_at_ms
        assert list(session.scalars(select(date).where(date.is_not(None)).order_by(date))) == [
            1_577_836_800_000,
            1_577_836_800_001,
        ]
        assert session.scalar(select(func.count()).select_from(PlaylistEntryRow)) == 0
        assert (
            session.scalar(
                text("""SELECT count(*) FROM jobs.job
            WHERE job_type='music.collection.track' AND user_id=:owner AND priority=2"""),
                {"owner": owner},
            )
            == liked
        )
    engine.dispose()


def test_yandex_forms_save_before_the_review_report_is_available(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    from typing import cast

    from autplay.application.auth import AuthService
    from autplay.application.imports import ImportService
    from autplay.domain.auth import InvalidAccessTokenError, Principal
    from autplay.domain.external_collections import CollectionPage
    from autplay.entrypoints.api import create_app
    from autplay.runtime.http import ApiError
    from autplay.runtime.settings import ApiSettings
    from pydantic import SecretStr
    from starlette.testclient import TestClient

    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    with sessions.begin() as session:
        owner, other = _principal(session, "Import owner"), _principal(session, "Other")

    class Auth:
        def authenticate_access(self, token: str) -> Principal:
            if token == "owner":
                return owner
            if token == "other":
                return other
            raise InvalidAccessTokenError()

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        assert provider == "yandex" and token is None
        if path == "/users/7/likes/tracks":
            raise CollectionError("source_access_required", 403)
        assert path in {"/users/test/playlists/3", "/users/test/playlists/8"}
        favorites = path.endswith("/3")
        return {
            "result": {
                "title": "Favorites" if favorites else "Tren",
                "kind": 3 if favorites else 8,
                "owner": {"uid": 7},
                "trackCount": 3,
                "tracks": [
                    {"track": {"id": key, "title": key, "artists": [{"name": "Artist"}]}}
                    for key in (["first", "second"] if favorites else ["third", "first", "third"])
                ],
            }
        }

    reader, read_page = CollectionReader(fetch), CollectionReader.page

    def from_fixture(
        self: CollectionReader,
        link: CollectionLink,
        favorites: bool,
        cursor: str | None,
        token: str | None = None,
    ) -> CollectionPage:
        return read_page(reader, link, favorites, cursor, token)

    def report_unavailable(*args: object, **kwargs: object) -> None:
        raise ApiError("runtime_unavailable", "Fixture report outage.", 503, retryable=True)

    monkeypatch.setattr(CollectionReader, "page", from_fixture)
    settings = ApiSettings(
        database_url=SecretStr(database_url),
        auth_signing_secret=SecretStr("runtime-test-signing-secret-at-least-32-bytes"),
        public_access_source_hmac_secret=SecretStr("fixture-source-secret-at-least-32-bytes"),
    )
    base = "/api/v1/collection-imports"
    headers = {"Authorization": "Bearer owner"}
    with TestClient(create_app(settings, auth_service=cast(AuthService, Auth()))) as client:
        for favorites, kind, expected in (
            (True, 3, ["first", "second"]),
            (False, 8, ["third", "first", "third"]),
        ):
            operation = uuid4()
            operation_url = f"{base}/{operation}"
            body = {
                "operation_id": str(operation),
                "url": f"https://music.yandex.ru/users/test/playlists/{kind}",
                "favorites": favorites,
            }
            preview_response = client.post(base, json=body, headers=headers)
            assert preview_response.status_code == 200
            preview = preview_response.json()
            assert preview["state"] == "PREVIEW"
            assert preview["read"] == len(expected) and preview["expected"] == 3
            assert preview["complete"] is not favorites and preview["likes_count"] is None
            assert [entry["track_id"] for entry in preview["entries"]] == expected

            command = {"revision": preview["revision"]}
            with monkeypatch.context() as outage:
                outage.setattr(ImportService, "report", report_unavailable)
                result = client.post(operation_url + "/confirm", json=command, headers=headers)
                assert result.status_code == 200
                saved = result.json()
                assert saved["state"] == "SAVED"
                report_url = f"/api/v1/imports/{saved['import_job_id']}"
                assert client.get(report_url, headers=headers).status_code == 503
            assert client.get(operation_url, headers=headers).json() == saved
            assert client.post(base, json=body, headers=headers).json() == saved
            assert (
                client.post(operation_url + "/confirm", json=command, headers=headers).json()
                == saved
            )
            report = client.get(report_url, params={"limit": 1}, headers=headers)
            assert report.status_code == 200
            review = report.json()
            assert review["progress_total"] == len(expected)
            assert review["entries"][0]["source_row_key"] == "00000000"
            next_page = client.get(
                report_url, params={"after": review["next_after"]}, headers=headers
            )
            assert [entry["source_row_key"] for entry in next_page.json()["entries"]] == [
                f"{index:08d}" for index in range(1, len(expected))
            ]
            assert (
                client.get(report_url, headers={"Authorization": "Bearer other"}).status_code == 404
            )

    with sessions() as session:
        assert session.scalars(select(PlaylistRow.name)).all() == ["Tren"]
        assert session.scalars(
            select(UserTrackRefRow.raw_title)
            .join(
                PlaylistEntryRow,
                PlaylistEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .order_by(PlaylistEntryRow.position_key)
        ).all() == ["third", "first", "third"]
        assert session.scalars(select(UserTrackPreferenceRow.preference)).all() == [
            "LIKED",
            "LIKED",
        ]
        assert session.scalar(text("SELECT count(*) FROM library.listening_event")) == 0
        for aggregate, count in (
            ("PLAYLIST", 1),
            ("PLAYLIST_ENTRY", 3),
            ("USER_TRACK_PREFERENCE", 2),
        ):
            assert (
                session.scalar(
                    select(func.count())
                    .select_from(SyncEventRow)
                    .where(
                        SyncEventRow.user_id == owner.user_id,
                        SyncEventRow.aggregate_type == aggregate,
                    )
                )
                == count
            )
        assert (
            session.scalar(
                text(
                    "SELECT count(*) FROM jobs.job "
                    "WHERE job_type='music.collection.track' AND priority=2"
                )
            )
            == 3
        )
    engine.dispose()


def test_yandex_likes_restore_missing_metadata_without_recreating_track(database_url: str) -> None:
    from datetime import timedelta
    from unittest.mock import Mock

    from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
    from autplay.application.playlist_vault import COLLECTION_TRACK, PlaylistVaultHandler

    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    with sessions.begin() as session:
        owner = _principal(session, "Restore favorites").user_id

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        if path.endswith("/likes/tracks"):
            return {"result": {"library": {"tracks": [{"id": "17"}]}}}
        return {"result": {"title": "Favorites", "kind": 3, "owner": {"uid": 7}, "tracks": []}}

    details: list[dict[str, Any]] = []
    service = ExternalCollections(
        sessions, CollectionReader(fetch, yandex_details=lambda *_: details)
    )
    link = f"https://music.yandex.ru/playlists/lk.{uuid4()}"

    def save() -> None:
        operation = uuid4()
        preview = service.start(owner, operation, link, favorites=True, new_copy=False)
        service.confirm(owner, operation, preview["revision"])

    save()
    with sessions() as session:
        ref = session.scalars(select(UserTrackRefRow).where(UserTrackRefRow.user_id == owner)).one()
        assert ref.raw_title is None
        identity = ref.user_track_ref_id
    details.append({"id": "17", "title": "Recovered", "artists": [{"name": "Artist"}]})
    save()
    with sessions() as session:
        ref = session.scalars(select(UserTrackRefRow).where(UserTrackRefRow.user_id == owner)).one()
        assert (ref.user_track_ref_id, ref.raw_title, ref.raw_artist) == (
            identity,
            "Recovered",
            "Artist",
        )
        preference = session.get(UserTrackPreferenceRow, identity)
        assert preference is not None and preference.preference == "LIKED"
        assert (
            session.scalar(
                text("""SELECT count(*) FROM sync.sync_event WHERE aggregate_id=:ref
            AND payload->>'title'='Recovered' AND server_row_version=:version"""),
                {"ref": identity, "version": ref.row_version},
            )
            == 1
        )
    with sessions.begin() as session:
        (lease,) = PostgresJobRepository(session).claim(
            worker_id="collection-test",
            supported=(COLLECTION_TRACK,),
            lease_interval=timedelta(minutes=1),
            limit=1,
        )
    search, acquire = Mock(return_value=[]), Mock()
    handler = PlaylistVaultHandler(sessions, search, acquire)
    handler(Mock(), lease)
    search.assert_called_once_with("Artist Recovered")
    with sessions.begin() as session:
        session.get_one(UserTrackPreferenceRow, identity).preference = "NEUTRAL"
    handler(Mock(), lease)
    search.assert_called_once()
    acquire.assert_not_called()
    engine.dispose()


def test_yandex_playlist_relinks_only_compatible_owner_vault_audio(database_url: str) -> None:
    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, owner, ref, _ = setup(database_url)
    with sessions.begin() as session:
        other = _principal(session, "Other account")
        track = session.get_one(UserTrackRefRow, ref)
        title, artist = track.raw_title, track.raw_artist

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        items = [
            {"id": "122", "title": title, "artists": [{"name": artist}], "durationMs": 180000},
            {"id": "123", "title": title, "artists": [{"name": artist}], "durationMs": 190000},
            {
                "id": "124",
                "title": title,
                "artists": [{"name": artist}],
                "durationMs": 180000,
                "version": "Live",
            },
        ]
        return {
            "result": {
                "title": "Training",
                "trackCount": 3,
                "tracks": [{"track": t} for t in items],
            }
        }

    service = ExternalCollections(sessions, CollectionReader(fetch))
    link = "https://music.yandex.ru/users/test/playlists/8"

    def save(user: UUID, *, favorites: bool = False) -> dict[str, Any]:
        operation = uuid4()
        preview = service.start(user, operation, link, favorites=favorites, new_copy=False)
        return service.confirm(user, operation, preview["revision"])

    original = save(owner.user_id)
    assert original["playable"] == 0
    publish_audio(sessions, owner, ref)
    with sessions.begin() as session:
        session.execute(
            text("""UPDATE catalog.recording SET duration_ms=180000
            WHERE recording_id=(SELECT recording_id FROM library.user_track_ref
                                WHERE user_track_ref_id=:ref)"""),
            {"ref": ref},
        )
    recovered = save(owner.user_id)
    assert recovered["playable"] == 1 and recovered["collection_id"] == original["collection_id"]
    assert save(other.user_id)["playable"] == 0
    favorites = save(owner.user_id, favorites=True)
    assert favorites["playable"] == 1
    assert save(other.user_id, favorites=True)["playable"] == 0
    engine.dispose()


def test_paged_retry_and_session_only_soundcloud(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.adapters import collection_access
    from autplay.domain.external_collections import CollectionPage, SourceTrack

    sessions = sessionmaker(create_engine(database_url), expire_on_commit=False)
    with sessions.begin() as session:
        owner = _principal(session, "Paged").user_id
    monkeypatch.setattr(collection_access, "access_token", lambda *_: "fixture")

    class Pages(CollectionReader):
        interrupt = True

        def page(
            self,
            link: CollectionLink,
            favorites: bool,
            cursor: str | None,
            token: str | None = None,
        ) -> CollectionPage:
            if link.provider == "soundcloud":
                if cursor:
                    return CollectionPage(
                        "SC profile",
                        886,
                        [],
                        sets=[(str(i), "Set") for i in range(63)],
                        expected_sets=63,
                    )
                return CollectionPage(
                    "SC profile",
                    886,
                    [SourceTrack(str(i), "Session only", "Private") for i in range(808)],
                    "sets",
                )
            if cursor and self.interrupt:
                self.interrupt = False
                raise CollectionError("source_unavailable", 503)
            return CollectionPage(
                "Long playlist",
                1000,
                [
                    SourceTrack(str(i), "Track", "Artist")
                    for i in range(50 if cursor else 0, 100 if cursor else 50)
                ],
                None if cursor else "50",
                "v1",
            )

    service = ExternalCollections(sessions, Pages())
    key = uuid4()
    first = service.start(
        owner, key, "https://open.spotify.com/playlist/" + "a" * 22, favorites=False, new_copy=False
    )
    assert first["state"] == "READING" and first["read"] == 50
    with pytest.raises(CollectionError, match="source_unavailable"):
        service.advance(owner, key)
    assert service.report(owner, key)["state"] == "PARTIAL"
    result = service.advance(owner, key)
    assert (result["state"], result["read"], result["expected"], result["complete"]) == (
        "PREVIEW",
        100,
        1000,
        False,
    )
    assert service.report(owner, key, 50)["entries"][0]["track_id"] == "50"
    sc = uuid4()
    result = service.start(
        owner, sc, "https://soundcloud.com/example/likes", favorites=True, new_copy=False
    )
    assert (result["read"], result["expected"], result["read_sets"], result["complete"]) == (
        808,
        886,
        63,
        False,
    )
    with pytest.raises(CollectionError, match="preview_required"):
        service.confirm(owner, sc, result["revision"])
    with sessions() as session:
        stored = session.get(CollectionImportRow, (owner, sc))
        assert stored is not None
        assert stored.snapshot == {}
        assert not session.scalars(select(UserTrackPreferenceRow)).all()


def test_soundcloud_can_confirm_only_independent_playable_catalog_entries(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.adapters import collection_access
    from autplay.domain.external_collections import CollectionPage, SourceTrack

    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, owner, ref, _ = setup(database_url)
    publish_audio(sessions, owner, ref)
    with sessions.begin() as session:
        recording = session.scalar(
            text("SELECT recording_id FROM library.user_track_ref WHERE user_track_ref_id=:id"),
            {"id": ref},
        )
        provider = session.scalar(
            text("""INSERT INTO identity.source_provider
                (provider_key,display_name,adapter_id,adapter_version)
            VALUES('soundcloud','SoundCloud','fixture','1') RETURNING provider_id""")
        )
        session.execute(
            text("""INSERT INTO identity.external_reference
                    (provider_id,external_entity_type,external_id,recording_id)
                    VALUES(:provider,'RECORDING','fixture-id',:recording)"""),
            {"provider": provider, "recording": recording},
        )

    class Reader(CollectionReader):
        def page(
            self,
            link: CollectionLink,
            favorites: bool,
            cursor: str | None,
            token: str | None = None,
        ) -> CollectionPage:
            return CollectionPage(
                "session title",
                2,
                [
                    SourceTrack("fixture-id", "other source title", "session artist"),
                    SourceTrack("unknown", "never persisted", "session artist"),
                ],
            )

    monkeypatch.setattr(collection_access, "access_token", lambda *_: "fixture")
    service = ExternalCollections(sessions, Reader())
    op = uuid4()
    page = service.start(
        owner.user_id, op, "https://soundcloud.com/example/likes", favorites=True, new_copy=False
    )
    assert page["read"] == 2 and page["playable"] == 1 and page["selection_key"]
    saved = service.confirm(owner.user_id, op, page["revision"], page["selection_key"])
    assert saved["state"] == "SAVED" and saved["read"] == 1
    with sessions() as session:
        stored = session.get(CollectionImportRow, (owner.user_id, op))
        assert stored is not None
        doc = stored.snapshot
        assert (
            "session artist" not in str(doc)
            and "fixture-id" not in str(doc)
            and "never persisted" not in str(doc)
        )
        preference = session.get(UserTrackPreferenceRow, ref)
        assert preference is not None and preference.preference == "LIKED"
        assert not preference.excluded_from_taste
    engine.dispose()


def test_http_authorization_callback_and_revocation(
    database_url: str, tmp_path: Any, monkeypatch: pytest.MonkeyPatch
) -> None:
    from urllib.parse import parse_qs, urlsplit

    from autplay.adapters import collection_access
    from autplay.domain.auth import InvalidAccessTokenError, Principal
    from autplay.domain.external_collections import CollectionPage, SourceTrack
    from autplay.entrypoints.api import create_app
    from autplay.runtime.settings import ApiSettings
    from cryptography.fernet import Fernet
    from pydantic import SecretStr
    from starlette.testclient import TestClient

    sessions = sessionmaker(create_engine(database_url))
    with sessions.begin() as session:
        owner, other = _principal(session, "HTTP"), _principal(session, "Other")

    class Auth:
        def authenticate_access(self, token: str) -> Principal:
            if token == "owner":
                return owner
            if token == "other":
                return other
            raise InvalidAccessTokenError()

    secret_file = tmp_path / "key"
    key = Fernet.generate_key()
    secret_file.write_bytes(key)
    monkeypatch.setenv("AUTPLAY_IMPORT_KEY_FILE", str(secret_file))
    monkeypatch.setenv("AUTPLAY_IMPORT_SPOTIFY_CLIENT_ID", "test")
    monkeypatch.setenv(
        "AUTPLAY_IMPORT_SPOTIFY_REDIRECT_URI",
        "https://test.example/api/v1/collection-imports/spotify/callback",
    )
    monkeypatch.setattr(
        collection_access,
        "spotify_exchange",
        lambda code, verifier: Fernet(key).encrypt(b"fixture").decode(),
    )
    monkeypatch.setattr(
        CollectionReader,
        "page",
        lambda *_: CollectionPage("Private tracks", 1, [SourceTrack("one", "Track", "Example")]),
    )

    def revoked(*args: Any) -> None:
        raise CollectionError("source_access_required", 403)

    monkeypatch.setattr(CollectionReader, "check_spotify_access", revoked)
    settings = ApiSettings(
        database_url=SecretStr(database_url),
        auth_signing_secret=SecretStr("runtime-test-signing-secret-at-least-32-bytes"),
        public_access_source_hmac_secret=SecretStr(
            "public-access-source-hmac-secret-at-least-32-bytes"
        ),
    )
    endpoint = "/api/v1/collection-imports"
    op = uuid4()
    body = {
        "operation_id": str(op),
        "url": "https://open.spotify.com/collection/tracks",
        "favorites": True,
    }
    headers = {"Authorization": "Bearer owner"}
    with TestClient(create_app(settings, auth_service=Auth())) as client:  # type: ignore[arg-type]
        assert client.post(endpoint, json=body).status_code == 401
        assert (
            client.post(
                endpoint, json={**body, "owner": str(other.user_id)}, headers=headers
            ).status_code
            == 422
        )
        result = client.post(endpoint, json=body, headers=headers)
        assert result.status_code == 200 and "no-store" in result.headers["cache-control"]
        query = parse_qs(urlsplit(result.json()["authorization_url"]).query)
        assert query["scope"] == ["user-library-read"] and query["code_challenge_method"] == [
            "S256"
        ]
        params = {"code": "fixture", "state": query["state"][0]}
        assert client.get(endpoint + "/spotify/callback", params=params).status_code == 200
        assert client.get(endpoint + "/spotify/callback", params=params).status_code == 403
        report = f"{endpoint}/{op}"
        assert client.get(report, headers={"Authorization": "Bearer other"}).status_code == 404
        preview = client.post(report + "/resume", headers=headers).json()
        assert preview["state"] == "PREVIEW" and preview["read"] == 1
        assert (
            client.post(
                report + "/confirm", json={"revision": preview["revision"]}, headers=headers
            ).status_code
            == 403
        )
        assert client.get(report, headers=headers).json()["read"] == 0
    with sessions.begin() as session:
        row = session.get(CollectionImportRow, (owner.user_id, op))
        assert row and row.snapshot == {} and row.state == "PARTIAL"
        session.execute(
            text(
                "UPDATE importing.collection_import SET created_at=now()-interval '2 hours' "
                "WHERE operation_id=:op"
            ),
            {"op": op},
        )
    assert ExternalCollections(sessions).cleanup_expired() == 1


def test_album_uses_confirmed_edition_and_rechecks_vault(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    from autplay.adapters import collection_access

    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, owner, ref, _ = setup(database_url)
    publish_audio(sessions, owner, ref)
    with sessions.begin() as session:
        track = session.execute(
            text("""SELECT r.recording_id,r.artist_credit_id,r.title,a.display_name
            FROM library.user_track_ref u JOIN catalog.recording r USING(recording_id)
            JOIN catalog.artist_credit a ON a.artist_credit_id=r.artist_credit_id
            WHERE u.user_track_ref_id=:ref"""),
            {"ref": ref},
        ).one()
        session.execute(
            text(
                "UPDATE catalog.recording SET duration_ms=180000, explicit=NULL "
                "WHERE recording_id=:id"
            ),
            {"id": track.recording_id},
        )
    source = {
        "id": "777",
        "title": track.title,
        "artists": [{"name": track.display_name}],
        "durationMs": 180000,
    }

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        return {
            "result": {
                "id": "55",
                "title": "Original edition",
                "trackCount": 1,
                "volumes": [[source]],
            }
        }

    service = ExternalCollections(sessions, CollectionReader(fetch))

    def start() -> tuple[UUID, dict[str, Any]]:
        op = uuid4()
        return op, service.start(
            owner.user_id, op, "https://music.yandex.ru/album/55", favorites=False, new_copy=False
        )

    op, preview = start()
    saved = service.confirm(owner.user_id, op, preview["revision"])
    assert saved["playable"] == 0
    with sessions.begin() as session:
        args = {
            "artist": track.artist_credit_id,
            "recording": track.recording_id,
            "title": track.title,
        }
        group = session.scalar(
            text("""INSERT INTO catalog.release_group
                (artist_credit_id,title,normalized_title,primary_type)
            VALUES(:artist,'Edition','edition','ALBUM') RETURNING release_group_id"""),
            args,
        )
        release = session.scalar(
            text("""INSERT INTO catalog.release(release_group_id,artist_credit_id,title)
            VALUES(:grp,:artist,'Edition') RETURNING release_id"""),
            {**args, "grp": group},
        )
        medium = session.scalar(
            text(
                """INSERT INTO catalog.medium(release_id,position) VALUES(:rid,1)
                RETURNING medium_id"""
            ),
            {"rid": release},
        )
        session.execute(
            text("""INSERT INTO catalog.release_track
                (medium_id,recording_id,artist_credit_id,sequence_no,title)
            VALUES(:medium,:recording,:artist,1,:title)"""),
            {**args, "medium": medium},
        )
        provider = session.scalar(
            text("""INSERT INTO identity.source_provider
                (provider_key,display_name,adapter_id,adapter_version)
            VALUES('yandex','Test','fixture','1') RETURNING provider_id""")
        )
        session.execute(
            text("""INSERT INTO identity.external_reference
                (provider_id,external_entity_type,external_id,release_id)
             VALUES(:provider,'RELEASE','55',:rid)"""),
            {"provider": provider, "rid": release},
        )
    op, preview = start()
    assert preview["identified"] == preview["playable"] == 1
    again = service.confirm(owner.user_id, op, preview["revision"])
    assert again["import_job_id"] == saved["import_job_id"] and again["playable"] == 1
    source["contentWarning"] = "explicit"
    _, preview = start()
    assert preview["identified"] == preview["playable"] == 0
    with sessions.begin() as session:
        sc = session.scalar(
            text("""INSERT INTO identity.source_provider
            (provider_key,display_name,adapter_id,adapter_version)
            VALUES('soundcloud','SoundCloud','fixture','1') RETURNING provider_id""")
        )
        session.execute(
            text("""INSERT INTO identity.external_reference
            (provider_id,external_entity_type,external_id,release_id)
            VALUES(:provider,'RELEASE','soundcloud:playlists:7',:rid)"""),
            {"provider": sc, "rid": release},
        )
        session.execute(
            text("""INSERT INTO identity.external_reference
            (provider_id,external_entity_type,external_id,recording_id)
            VALUES(:provider,'RECORDING','soundcloud:tracks:7',:rid)"""),
            {"provider": sc, "rid": track.recording_id},
        )
    monkeypatch.setattr(collection_access, "access_token", lambda *_: "fixture")

    def read_set(provider: str, path: str, token: str | None) -> dict[str, Any]:
        return {
            "urn": "soundcloud:playlists:7",
            "title": "Transient title",
            "is_album": True,
            "track_count": 1,
            "tracks": [{"urn": "soundcloud:tracks:7", "title": track.title}],
        }

    service = ExternalCollections(sessions, CollectionReader(read_set))
    collection = uuid4()
    result = service.start(
        owner.user_id,
        collection,
        "https://soundcloud.com/fixture/sets/example",
        favorites=False,
        new_copy=False,
    )
    assert result["action"] == "ALBUM" and result["selection_key"]
    result = service.confirm(owner.user_id, collection, result["revision"], result["selection_key"])
    assert result["action"] == "ALBUM" and result["name"] == "Edition" and result["playable"] == 1
    engine.dispose()


def test_confirmed_favorites_plan_allocates_by_unique_artist_tracks(database_url: str) -> None:
    from datetime import timedelta

    from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
    from autplay.application.playlist_vault import (
        FAVORITES_ARTIST,
        FAVORITES_PLAN,
        PlaylistVaultHandler,
        favorites_limit,
    )

    assert [favorites_limit(n) for n in (1, 50, 100, 200, 300, 400, 900)] == [
        60,
        60,
        55,
        45,
        35,
        25,
        25,
    ]
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    with sessions.begin() as session:
        owner = _principal(session, "Favorites expansion").user_id
    source_rows = [
        {"id": str(base + index), "title": f"Favorite {index}", "artists": [{"name": artist}]}
        for artist, base, size in (
            ("Leader", 100, 11),
            ("Second", 200, 5),
            ("A & B", 300, 2),
            ("Once", 400, 1),
        )
        for index in range(size)
    ]

    def fetch(_provider: str, path: str, _token: str | None) -> dict[str, Any]:
        if path.endswith("/likes/tracks"):
            tracks = [{"id": item["id"]} for item in source_rows]
            return {"result": {"library": {"tracks": [*tracks, tracks[-1]]}}}
        return {"result": {"title": "Favorites", "kind": 3, "owner": {"uid": 7}, "tracks": []}}

    service = ExternalCollections(
        sessions, CollectionReader(fetch, yandex_details=lambda *_: source_rows)
    )
    operation = uuid4()
    preview = service.start(
        owner,
        operation,
        f"https://music.yandex.ru/playlists/lk.{uuid4()}",
        favorites=True,
        new_copy=False,
    )
    with sessions() as session:
        assert (
            session.scalar(
                text("SELECT count(*) FROM jobs.job WHERE job_type='music.favorites.plan'")
            )
            == 0
        )
    service.confirm(owner, operation, preview["revision"])
    with sessions.begin() as session:
        (plan,) = PostgresJobRepository(session).claim(
            worker_id="favorites-plan-test",
            supported=(FAVORITES_PLAN,),
            lease_interval=timedelta(minutes=1),
            limit=1,
        )
    search = Mock(
        return_value=[
            {"title": "Favorite 0", "artist": "Leader"},
            {"title": "Extra (кавер)", "artist": "Leader"},
            {"title": "Extra 0", "artist": "Leader", "_album": "Piano Covers"},
            *({"title": f"Extra {index}", "artist": "Leader"} for index in range(12)),
        ]
    )
    acquire = Mock(return_value=None)
    handler = PlaylistVaultHandler(sessions, search, acquire)
    handler(Mock(), plan)
    handler(Mock(), plan)
    with sessions.begin() as session:
        leases = PostgresJobRepository(session).claim(
            worker_id="favorites-artist-test",
            supported=(FAVORITES_ARTIST,),
            lease_interval=timedelta(minutes=1),
            limit=10,
        )
        assert {lease.payload["artist"]: lease.payload["limit"] for lease in leases} == {
            "Leader": 10,
            "Second": 5,
            "A & B": 3,
        }
        assert (
            session.scalar(
                text(
                    "SELECT count(*) FROM jobs.job "
                    "WHERE job_type='music.collection.track' AND priority=2"
                )
            )
            == 19
        )
    lead = next(lease for lease in leases if lease.payload["artist"] == "Leader")
    handler(Mock(), lead)
    search.assert_called_once_with("Leader")
    assert [call.args[0]["title"] for call in acquire.call_args_list] == [
        f"Extra {index}" for index in range(10)
    ]
    assert all(call.kwargs == {"supplemental": True} for call in acquire.call_args_list)
    assert all("_album" not in call.args[0] for call in acquire.call_args_list)
    with sessions() as session:
        assert session.scalar(select(func.count()).select_from(UserTrackPreferenceRow)) == 19
    engine.dispose()


@pytest.mark.parametrize(("size", "budget"), [(50, 60), (150, 50), (400, 25)])
def test_favorites_expansion_respects_budget_without_extra_likes_or_plays(
    database_url: str, size: int, budget: int
) -> None:
    from collections import Counter
    from datetime import timedelta

    from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
    from autplay.adapters.postgresql.models import ListeningEventRow
    from autplay.application.playlist_vault import (
        FAVORITES_ARTIST,
        FAVORITES_PLAN,
        PlaylistVaultHandler,
    )

    # Two distinct favorites per artist give each a quota of three. Repeat all
    # source IDs to catch both duplicate jobs and sizing the budget by raw rows.
    rows = {
        str(index + 1): {
            "id": str(index + 1),
            "title": f"Favorite {index % 2}",
            "artists": [{"name": f"Artist {index // 2:03}"}],
        }
        for index in range(size)
    }

    def fetch(_provider: str, path: str, _token: str | None) -> dict[str, Any]:
        if path.endswith("/likes/tracks"):
            likes = [{"id": key} for key in rows] * 2
            return {"result": {"library": {"tracks": likes}}}
        return {"result": {"title": "Favorites", "kind": 3, "owner": {"uid": 7}, "tracks": []}}

    def search(artist: str) -> list[dict[str, Any]]:
        return [
            {"artist": "Unrelated", "title": "Skip"},
            {"artist": artist, "title": "Favorite 0"},
            {"artist": artist, "title": "Extra 0"},
            *({"artist": artist, "title": f"Extra {i}"} for i in range(5)),
        ]

    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    try:
        with sessions.begin() as session:
            owner = _principal(session, "Favorites budget").user_id
        service = ExternalCollections(
            sessions, CollectionReader(fetch, yandex_details=lambda ids, _: [rows[i] for i in ids])
        )
        operation = uuid4()
        preview = service.start(
            owner,
            operation,
            f"https://music.yandex.ru/playlists/lk.{uuid4()}",
            favorites=True,
            new_copy=False,
        )
        for _ in range(2):
            service.confirm(owner, operation, preview["revision"])

        def preferences() -> dict[UUID, str]:
            with sessions() as session:
                assert not session.scalar(select(func.count()).select_from(ListeningEventRow))
                return dict(
                    session.execute(
                        select(
                            UserTrackPreferenceRow.user_track_ref_id,
                            UserTrackPreferenceRow.preference,
                        )
                    )
                    .tuples()
                    .all()
                )

        before = preferences()
        assert len(before) == size and set(before.values()) == {"LIKED"}
        with sessions.begin() as session:
            assert (
                session.scalar(
                    text("SELECT count(*) FROM jobs.job WHERE job_type='music.collection.track'")
                )
                == size
            )
            (plan,) = PostgresJobRepository(session).claim(
                worker_id="budget-plan",
                supported=(FAVORITES_PLAN,),
                lease_interval=timedelta(minutes=1),
                limit=2,
            )
        acquire = Mock(return_value=None)
        handler = PlaylistVaultHandler(sessions, search, acquire)
        handler(Mock(), plan)
        handler(Mock(), plan)
        with sessions.begin() as session:
            leases = PostgresJobRepository(session).claim(
                worker_id="budget-artists",
                supported=(FAVORITES_ARTIST,),
                lease_interval=timedelta(minutes=1),
                limit=25,
            )
        quotas: dict[str, int] = {}
        for lease in leases:
            artist, limit = lease.payload["artist"], lease.payload["limit"]
            assert isinstance(artist, str) and type(limit) is int
            quotas[artist] = limit
        assert len(quotas) == len(leases)
        assert sorted(quotas.values()) == sorted(
            [3] * (budget // 3) + ([budget % 3] if budget % 3 else [])
        )
        for lease in leases:
            handler(Mock(), lease)
        extra = [(c.args[0]["artist"], c.args[0]["title"]) for c in acquire.call_args_list]
        assert len(extra) == len(set(extra)) == budget
        assert Counter(artist for artist, _ in extra) == quotas
        assert all(title.startswith("Extra ") for _, title in extra)
        assert all(call.kwargs == {"supplemental": True} for call in acquire.call_args_list)
        assert preferences() == before
        print(
            f"favorites: raw={size * 2} unique={size} budget={budget} "
            f"artists={len(leases)} supplemental={len(extra)} likes={len(before)} plays=0"
        )
    finally:
        engine.dispose()

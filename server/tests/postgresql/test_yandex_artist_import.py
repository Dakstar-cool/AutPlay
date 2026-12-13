from datetime import timedelta
from typing import Any
from unittest.mock import Mock
from uuid import UUID, uuid4, uuid5

import pytest
from autplay.adapters.external_collections import CollectionReader
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import (
    CollectionImportRow,
    ImportJobRow,
    JobRow,
    LibraryEntryRow,
    PlaylistEntryRow,
    PlaylistRow,
    SyncEventRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.application.external_collections import ExternalCollections
from autplay.application.playlist_vault import COLLECTION_TRACK, PlaylistVaultHandler, catalog_match
from autplay.domain.external_collections import CollectionError
from sqlalchemy import create_engine, func, select, text
from sqlalchemy.orm import sessionmaker

from .test_sync_runtime import _principal

URL = "https://music.yandex.ru/artist/42"


def _track(track_id: int) -> dict[str, Any]:
    return {
        "id": str(track_id),
        "artists": [{"id": 42, "name": "Artist"}],
        "title": "Song",
        "version": f"Mix {track_id}",
        "durationMs": 180000 + track_id,
    }


def _response(page: int, total: int, tracks: list[dict[str, Any]]) -> dict[str, Any]:
    return {
        "result": {
            "pager": {"page": page, "perPage": len(tracks), "total": total},
            "tracks": tracks,
        }
    }


def test_artist_preview_requires_confirmation_and_replays_per_owner(
    database_url: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    sessions = sessionmaker(create_engine(database_url), expire_on_commit=False)
    with sessions.begin() as session:
        owner = _principal(session, "Owner").user_id
        other = _principal(session, "Other").user_id
    credentials = Mock(side_effect=AssertionError("Artist lookup must not open owner credentials"))
    monkeypatch.setattr("autplay.adapters.collection_access.access_token", credentials)
    calls: list[str] = []

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        assert provider == "yandex" and token is None
        assert path == "/artists/42/tracks?page=0&page-size=70"
        calls.append(path)
        plain = [{**_track(i), "title": f"Track {i}", "version": None} for i in (3, 4)]
        return _response(0, 5, [_track(1), _track(2), _track(1), *plain])

    reader = CollectionReader(fetch)
    blocked = ExternalCollections(sessions, reader)
    service = ExternalCollections(sessions, reader, yandex_artist_lookup=True)
    op = uuid4()
    with pytest.raises(CollectionError, match="artist_lookup_disabled"):
        blocked.start(owner, op, URL, favorites=False, new_copy=False)
    with pytest.raises(CollectionError, match="artist_is_not_favorites"):
        service.start(owner, op, URL, favorites=True, new_copy=False)
    assert not calls
    with sessions() as session:
        assert session.get(CollectionImportRow, (owner, op)) is None
    page = service.start(
        owner, op, URL + "/tracks?secret=redacted", favorites=False, new_copy=False
    )
    assert page["state"] == "PREVIEW" and page["action"] == "PLAYLIST" and page["complete"]
    assert page["name"] == "Artist" and page["expected"] == page["read"] == 4
    assert page["playable"] == 0 and page["import_job_id"] is None
    assert [item["version"] for item in page["entries"]] == ["Mix 1", "Mix 2", None, None]
    assert len(calls) == 1
    # /users/artist/playlists/42 has this legacy UUID and must remain a different playlist.
    legacy = uuid5(owner, "external-collection:yandex:artist/42:PLAYLIST")
    assert UUID(page["collection_id"]) != legacy
    with pytest.raises(CollectionError, match="import_not_found"):
        service.confirm(other, op, page["revision"])
    with pytest.raises(CollectionError, match="stale_preview"):
        service.confirm(owner, op, page["revision"] + 1)
    with pytest.raises(CollectionError, match="artist_lookup_disabled"):
        blocked.confirm(owner, op, page["revision"])
    with sessions() as session:
        draft = session.get(CollectionImportRow, (owner, op))
        assert draft and draft.kind == "ARTIST" and draft.source_key == "artist/42"
        assert "redacted" not in str(draft.snapshot)
        for model in (PlaylistRow, PlaylistEntryRow, ImportJobRow, UserTrackRefRow, SyncEventRow):
            assert session.scalar(select(func.count()).select_from(model)) == 0
        assert not session.scalar(select(JobRow).where(JobRow.user_id == owner))

    saved = service.confirm(owner, op, page["revision"])
    assert saved["state"] == "SAVED" and saved["import_job_id"]
    assert service.confirm(owner, op, page["revision"]) == saved
    assert service.start(owner, op, URL, favorites=False, new_copy=False) == saved
    assert len(calls) == 1
    repeat = uuid4()
    again = service.start(owner, repeat, URL, favorites=False, new_copy=False)
    assert again["collection_id"] == saved["collection_id"]
    repeated = service.confirm(owner, repeat, again["revision"])
    assert repeated["import_job_id"] == saved["import_job_id"]
    second = service.start(other, op, URL, favorites=False, new_copy=False)
    assert second["collection_id"] != saved["collection_id"]
    assert second["state"] == "PREVIEW"
    assert len(calls) == 3
    credentials.assert_not_called()
    with sessions() as session:
        playlist = session.scalars(select(PlaylistRow)).one()
        assert playlist.owner_user_id == owner and playlist.visibility == "PRIVATE"
        assert session.scalar(select(func.count()).select_from(ImportJobRow)) == 1
        refs = set(session.scalars(select(PlaylistEntryRow.user_track_ref_id)))
        assert len(refs) == session.scalar(select(func.count()).select_from(PlaylistEntryRow)) == 4
        jobs = session.scalars(
            select(JobRow).where(JobRow.job_type == "music.collection.track")
        ).all()
        assert len(jobs) == 2 and all(job.user_id == owner for job in jobs)
        plain_refs = {uuid5(owner, f"external-track:yandex:{i}") for i in (3, 4)}
        assert plain_refs < refs
        assert {job.idempotency_key for job in jobs} == {str(ref) for ref in plain_refs}
        assert all(job.payload == {"ref": job.idempotency_key} for job in jobs)
        assert not session.scalar(select(LibraryEntryRow))
        assert not session.scalar(select(UserTrackPreferenceRow))


def test_artist_resume_never_commits_partial_or_conflicting_pages(database_url: str) -> None:
    sessions = sessionmaker(create_engine(database_url), expire_on_commit=False)
    with sessions.begin() as session:
        owner = _principal(session, "Owner").user_id
    first = _response(0, 72, [_track(i + 1) for i in range(70)])
    changed = _response(1, 71, [_track(71)])
    conflict = _response(1, 72, [{**_track(70), "version": "Other"}, _track(71)])
    last = _response(1, 72, [_track(70), _track(71)])
    fetch = Mock(side_effect=[first, changed, first, conflict, last])
    reader = CollectionReader(fetch)
    service = ExternalCollections(sessions, reader, yandex_artist_lookup=True)
    op = uuid4()
    partial = service.start(owner, op, URL, favorites=False, new_copy=False)
    assert partial["state"] == "READING" and not partial["complete"] and partial["read"] == 70
    with pytest.raises(CollectionError, match="preview_required"):
        service.confirm(owner, op, partial["revision"])
    with pytest.raises(CollectionError, match="artist_lookup_disabled"):
        ExternalCollections(sessions, reader).advance(owner, op)
    assert fetch.call_count == 1
    reset = service.advance(owner, op)
    assert reset["state"] == "READING" and not reset["complete"] and reset["read"] == 0
    restored = service.advance(owner, op)
    with pytest.raises(CollectionError, match="invalid_source_response"):
        service.advance(owner, op)
    with pytest.raises(CollectionError, match="preview_required"):
        service.confirm(owner, op, restored["revision"])
    with sessions() as session:
        assert not session.scalar(select(PlaylistRow))
        assert not session.scalar(select(JobRow).where(JobRow.user_id == owner))
    preview = service.advance(owner, op)
    assert preview["complete"] and preview["state"] == "PREVIEW"
    assert preview["read"] == preview["expected"] == 71
    assert preview["next_offset"] == 50
    remaining = service.report(owner, op, offset=50)
    assert len(remaining["entries"]) == 21 and remaining["next_offset"] is None
    assert fetch.call_count == 5


def test_artist_version_never_falls_back_to_the_studio_track(database_url: str) -> None:
    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, principal, ref, _ = setup(database_url)
    owner = principal.user_id
    publish_audio(sessions, principal, ref)
    with sessions.begin() as session:
        recording = session.get_one(UserTrackRefRow, ref).recording_id
        assert recording is not None
        session.execute(
            text("UPDATE catalog.recording SET duration_ms=180000 WHERE recording_id=:id"),
            {"id": recording},
        )
        assert catalog_match(session, "Artist", "Original", 180000, owner=owner) == recording

    studio = {**_track(201), "title": "Original", "durationMs": 180000, "version": None}
    live = {**studio, "id": "202", "version": "Live"}
    remix = {**_track(203), "title": "Unmatched", "version": "Remix"}
    other = {**_track(204), "title": "Another", "version": None}

    def fetch(provider: str, path: str, token: str | None) -> dict[str, Any]:
        if path == "/users/test/playlists/8":
            return {"result": {"title": "Earlier", "trackCount": 1, "tracks": [live]}}
        return _response(0, 4, [studio, live, remix, other])

    service = ExternalCollections(sessions, CollectionReader(fetch), yandex_artist_lookup=True)
    # An earlier playlist already queued the same ref. Enqueue-time filtering alone is insufficient.
    earlier = uuid4()
    playlist = "https://music.yandex.ru/users/test/playlists/8"
    previous = service.start(owner, earlier, playlist, favorites=False, new_copy=False)
    service.confirm(owner, earlier, previous["revision"])
    op = uuid4()
    preview = service.start(owner, op, URL, favorites=False, new_copy=False)
    saved = service.confirm(owner, op, preview["revision"])
    assert saved["read"] == 4 and saved["identified"] == saved["playable"] == 1
    with sessions.begin() as session:
        leases = PostgresJobRepository(session).claim(
            worker_id="artist-test",
            supported=(COLLECTION_TRACK,),
            lease_interval=timedelta(minutes=1),
            limit=10,
        )
    assert {lease.payload["ref"] for lease in leases} == {
        str(ref),
        str(uuid5(owner, "external-track:yandex:202")),
        str(uuid5(owner, "external-track:yandex:204")),
    }
    search, acquire = Mock(return_value=[]), Mock()
    handler = PlaylistVaultHandler(sessions, search, acquire)
    for lease in leases:
        handler(Mock(), lease)
    report = service.report(owner, op)
    assert report["identified"] == report["playable"] == 1
    assert service.report(owner, earlier)["playable"] == 0
    search.assert_called_once_with("Artist Another")
    acquire.assert_not_called()
    engine.dispose()


def test_artist_exact_live_recording_stays_playable_without_search(database_url: str) -> None:
    from .test_track_metadata import setup
    from .test_track_metadata_acquisition import publish_audio

    engine, sessions, principal, ref, _ = setup(database_url)
    owner = principal.user_id
    publish_audio(sessions, principal, ref)
    with sessions.begin() as session:
        recording = session.get_one(UserTrackRefRow, ref).recording_id
        session.execute(
            text("""UPDATE catalog.recording SET duration_ms=180000, version_text='Live'
                WHERE recording_id=:id"""),
            {"id": recording},
        )
    live = {**_track(201), "title": "Original", "durationMs": 180000, "version": "Live"}
    reader = CollectionReader(lambda *_: _response(0, 1, [live]))
    service = ExternalCollections(sessions, reader, yandex_artist_lookup=True)
    op = uuid4()
    preview = service.start(owner, op, URL, favorites=False, new_copy=False)
    assert preview["identified"] == preview["playable"] == 1
    saved = service.confirm(owner, op, preview["revision"])
    assert saved["identified"] == saved["playable"] == 1
    with sessions() as session:
        assert session.scalars(select(PlaylistEntryRow.user_track_ref_id)).one() == ref
        assert not session.scalar(select(JobRow).where(JobRow.job_type == "music.collection.track"))
    engine.dispose()

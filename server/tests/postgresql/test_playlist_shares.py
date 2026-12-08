from concurrent.futures import ThreadPoolExecutor
from typing import Any
from uuid import uuid4

from autplay.adapters.postgresql.confirmed_edition import musicbrainz_reference
from autplay.adapters.postgresql.models import (
    PlaylistRow,
    UserTrackRefExternalReferenceRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.shared_catalog import playlist_catalog_handles
from autplay.application.playlist_shares import PlaylistShares
from autplay.application.sync import SyncService
from autplay.entrypoints.playlist_share_http import create_playlist_share_router
from fastapi import FastAPI, HTTPException, Request
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker

from .test_sync_runtime import _bind, _event, _principal


def test_frozen_links_survive_deletion_and_preserve_private_recipient_access(
    database_url: str,
) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    source, ref, mbid = uuid4(), uuid4(), uuid4()
    with sessions.begin() as session:
        sender = _principal(session, "Sender")
        receiver = _principal(session, "Recipient")
        session.add(
            PlaylistRow(playlist_id=source, owner_user_id=sender.user_id, name="Private original")
        )
        session.add(
            UserTrackRefRow(user_track_ref_id=ref, user_id=sender.user_id, raw_title="Song")
        )
        external = musicbrainz_reference(session, "RECORDING", str(mbid))
        session.flush()
        session.add(
            UserTrackRefExternalReferenceRow(
                user_track_ref_id=ref,
                external_reference_id=external.external_reference_id,
                relation_role="IMPORT_EVIDENCE",
            )
        )

    def authenticate(request: Request) -> None:
        actor = {"sender": sender, "recipient": receiver}.get(
            request.headers.get("Authorization", "")
        )
        if actor is None:
            raise HTTPException(401)
        request.state.principal = actor

    app = FastAPI()
    app.include_router(
        create_playlist_share_router(PlaylistShares(sessions), authenticate), prefix="/api/v1"
    )
    root = "/api/v1/playlist-shares"
    body: dict[str, Any] = {
        "playlist_id": str(source),
        "name": "<Mix>",
        "description": "Live",
        "tracks": [
            {"ref": str(ref), "title": "<Song>", "artist": "A"},
            {"ref": str(uuid4()), "title": "Phone only", "artist": "B"},
        ],
        "entries": [0, 1, 0],
    }
    with TestClient(app) as client:

        def publish(actor: str = "sender", **changes: object) -> str:
            response = client.post(root, headers={"Authorization": actor}, json={**body, **changes})
            assert response.status_code == 200, response.text
            token = response.json()["token"]
            assert isinstance(token, str)
            return token

        assert client.post(root, json=body).status_code == 401
        with sessions() as session:
            assert session.scalar(text("SELECT count(*) FROM playlist.shared_snapshot")) == 0
        with ThreadPoolExecutor(max_workers=2) as pool:
            first, retry = pool.map(lambda _: publish(), range(2))
        assert first == retry
        edited = publish(entries=[1, 0])
        assert first != edited
        different_recording = {**body["tracks"][1], "ref": str(uuid4())}
        replaced = publish(tracks=[body["tracks"][0], different_recording])
        assert replaced != first  # same metadata, distinct phone-only recording
        original_copy = client.get(f"{root}/{first}/file").json()
        assert original_copy["tracks"][0]["recording_mbid"] == str(mbid)
        assert original_copy["tracks"][1]["recording_id"] is None
        assert str(ref) not in str(original_copy) and str(sender.user_id) not in str(original_copy)
        assert set(original_copy["tracks"][0]) == {
            "recording_id",
            "recording_mbid",
            "title",
            "artist",
            "duration_ms",
        }
        other = publish("recipient")
        assert client.get(f"{root}/{other}/file").json()["tracks"][0]["recording_mbid"] is None
        with sessions.begin() as session:
            session.execute(
                text("DELETE FROM playlist.playlist WHERE playlist_id=:source"), {"source": source}
            )
        assert client.get(f"{root}/{first}/file").json() == original_copy
        assert original_copy["entries"] == [0, 1, 0]
        assert client.get(f"{root}/{edited}/file").json()["entries"] == [1, 0]
        page = client.get(f"{root}/{first}")
        assert page.status_code == 200 and page.text.count("&lt;Song&gt;") == 2
        assert "<Mix>" not in page.text and f"{first}/file" in page.text
        assert (
            client.delete(f"{root}/{first}", headers={"Authorization": "sender"}).status_code == 405
        )
        assert client.get(f"{root}/{uuid4()}").status_code == 404
        assert (
            client.post(
                root, headers={"Authorization": "sender"}, json={**body, "entries": [0, 7]}
            ).status_code
            == 422
        )
        assert client.get(f"{root}/{publish(entries=[], tracks=[])}/file").json()["entries"] == []

    sync = SyncService(engine, cursor_secret=b"test-only-sync-secret-with-32-bytes")
    bound = _bind(sync, receiver, uuid4())
    copy_refs = [uuid4(), uuid4()]
    events = [
        _event(
            receiver,
            identity,
            index + 1,
            "USER_TRACK_REF_CREATED",
            "USER_TRACK_REF",
            {
                "title": original_copy["tracks"][index]["title"],
                "shared_playlist_id": first,
                "shared_track_index": index,
            },
        )
        for index, identity in enumerate(copy_refs)
    ]
    result = sync.push(receiver, {**bound, "events": events}, uuid4())
    assert [ack["outcome"] for ack in result["acks"]] == ["APPLIED", "APPLIED"]
    with sessions() as session:
        for identity in copy_refs:
            saved = session.get_one(UserTrackRefRow, identity)
            assert saved.user_id == receiver.user_id and saved.recording_id is None
            assert (
                playlist_catalog_handles(session, receiver.user_id)[identity]["resolution_status"]
                == "CATALOG_ONLY"
            )
        assert (
            session.scalar(
                text(
                    "SELECT external_reference_id FROM library.user_track_ref_external_reference "
                    "WHERE user_track_ref_id=:id"
                ),
                {"id": copy_refs[0]},
            )
            == external.external_reference_id
        )
        assert (
            session.scalar(
                text("SELECT count(*) FROM library.library_entry WHERE user_id=:id"),
                {"id": receiver.user_id},
            )
            == 0
        )
    engine.dispose()


def test_music_links_open_in_android_and_preserve_unavailable_tracklists(database_url: str) -> None:
    from autplay.entrypoints.music_share_http import create_music_share_router

    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    with sessions.begin() as session:
        sender = _principal(session, "Music sender")
        other = _principal(session, "Other")
        private_ref = uuid4()
        session.add(
            UserTrackRefRow(
                user_track_ref_id=private_ref, user_id=other.user_id, raw_title="Private"
            )
        )
    shares = PlaylistShares(sessions)

    def authenticate(request: Request) -> None:
        if request.headers.get("Authorization") != "sender":
            raise HTTPException(401)
        request.state.principal = sender

    app = FastAPI()
    app.include_router(create_music_share_router(shares, authenticate), prefix="/api/v1")
    app.include_router(create_playlist_share_router(shares, authenticate), prefix="/api/v1")
    root = "/api/v1/music-shares"
    body = {
        "kind": "SINGLE",
        "name": "<Title>",
        "artist": "Artist",
        "tracks": [
            {"title": "<Title>", "artist": "Artist", "ref": str(private_ref), "duration_ms": 19000}
        ],
    }
    with TestClient(app, base_url="https://api.example.test") as client:
        auth = {"Authorization": "sender"}
        assert client.post(root, json=body).status_code == 401
        first = client.post(root, headers=auth, json=body)
        assert first.status_code == 200, first.text
        token = first.json()["token"]
        assert client.post(root, headers=auth, json=body).json()["token"] == token
        page = client.get(f"{root}/{token}")
        assert page.status_code == 200
        assert "&lt;Title&gt;" in page.text and "<Title>" not in page.text
        assert "autplay://music-share?url=https%3A%2F%2Fapi.example.test%2Fapi%2Fv1" in page.text
        metadata = client.get(f"{root}/{token}/metadata").json()
        assert metadata["token"] == token and metadata["kind"] == "SINGLE"
        assert metadata["tracks"][0] == {
            "title": "<Title>",
            "artist": "Artist",
            "disc": 1,
            "position": "1",
            "duration_ms": 19000,
            "recording_id": None,
            "recording_mbid": None,
        }
        assert str(private_ref) not in str(metadata)
        assert client.get(f"/api/v1/playlist-shares/{token}/file").status_code == 404

        album = {
            **body,
            "kind": "ALBUM",
            "name": "Edition",
            "tracks": [
                {"title": "First", "disc": 1, "position": "1"},
                {"title": "Second", "disc": 2, "position": "1"},
            ],
            "edition": {"source": "discogs", "id": "460"},
        }
        assert client.post(root, headers=auth, json={**album, "kind": "SINGLE"}).status_code == 422
        published = client.post(root, headers=auth, json=album)
        assert published.status_code == 200, published.text
        album_token = published.json()["token"]
        loaded = client.get(f"{root}/{album_token}/metadata").json()
        assert loaded["edition"] == album["edition"]
        assert [(row["disc"], row["position"], row["title"]) for row in loaded["tracks"]] == [
            (1, "1", "First"),
            (2, "1", "Second"),
        ]
        assert client.get(f"{root}/{uuid4()}/metadata").status_code == 404
    engine.dispose()


def test_confirmed_one_track_single_supplies_release_metadata(database_url: str) -> None:
    from autplay.adapters.postgresql.models import (
        LibraryEntryRow,
        MediumRow,
        RecordingRow,
        ReleaseGroupRow,
        ReleaseRow,
        ReleaseTrackRow,
    )
    from autplay.application.music_library import MusicLibraryService
    from autplay.application.playlist_shares import MUSIC_SHARE_FORMAT, MusicShareBody

    engine = create_engine(database_url)
    sessions = sessionmaker(engine, expire_on_commit=False)
    ref, group, release, medium, mbid = (uuid4() for _ in range(5))
    with sessions.begin() as session:
        owner = _principal(session, "Confirmed single")
        session.add(
            UserTrackRefRow(
                user_track_ref_id=ref,
                user_id=owner.user_id,
                raw_title="Track",
                raw_artist="Artist",
            )
        )
        session.flush()

        session.add(
            LibraryEntryRow(
                user_id=owner.user_id,
                user_track_ref_id=ref,
                source="IMPORT",
                availability_status="LOCAL",
            )
        )
        session.flush()
        recording = MusicLibraryService.prepare_in_transaction(session, owner.user_id, ref)
        credit = session.get_one(RecordingRow, recording).artist_credit_id
        session.add(
            ReleaseGroupRow(
                release_group_id=group,
                artist_credit_id=credit,
                title="Real Single",
                normalized_title="real single",
                primary_type="SINGLE",
            )
        )
        session.flush()
        session.add(
            ReleaseRow(
                release_id=release,
                release_group_id=group,
                artist_credit_id=credit,
                title="Real Single",
            )
        )
        session.flush()
        session.add(MediumRow(medium_id=medium, release_id=release, position=1, track_count=1))
        session.flush()
        session.add(
            ReleaseTrackRow(
                medium_id=medium,
                recording_id=recording,
                artist_credit_id=credit,
                sequence_no=1,
                title="Track",
            )
        )
        musicbrainz_reference(session, "RELEASE", str(mbid)).release_id = release

    shares = PlaylistShares(sessions)
    body = MusicShareBody.model_validate(
        {
            "kind": "SINGLE",
            "name": "Track",
            "artist": "Artist",
            "tracks": [{"title": "Track", "artist": "Artist", "ref": str(ref)}],
        }
    )
    token = shares.publish_music(owner.user_id, body)
    snapshot = shares.snapshot(token, MUSIC_SHARE_FORMAT)
    assert snapshot is not None
    assert snapshot["name"] == "Real Single"
    assert snapshot["edition"] == {"source": "musicbrainz", "id": str(mbid)}
    assert snapshot["tracks"][0]["recording_id"] == str(recording)
    assert snapshot["tracks"][0]["position"] == "1"
    engine.dispose()

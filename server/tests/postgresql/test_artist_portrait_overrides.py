"""The first valid portrait shares only the selected cover across this Sona."""

from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime
from hashlib import sha256
from threading import Barrier
from uuid import UUID, uuid4

from autplay.adapters.postgresql.artist_portrait_overrides import ArtistPortraitOverrides
from autplay.adapters.postgresql.catalog_images import artist_artwork_key
from autplay.adapters.postgresql.models import (
    ArtistRow,
    LibraryEntryRow,
    RecordingRow,
    UserAccountRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.catalogue_context import CatalogBrowsePageRow
from autplay.adapters.postgresql.models.identity import ExternalReferenceRow, SourceProviderRow
from autplay.adapters.postgresql.models.track_metadata import MetadataArtworkRow, TrackMetadataRow
from autplay.application.music_library import MusicLibraryService
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from sqlalchemy import create_engine, event
from sqlalchemy.orm import Session, sessionmaker

from .test_recommendation_credits import _credit
from .test_wave_runtime import _principal


def _cover(
    session: Session,
    owner: Principal,
    credit: UUID,
    content: bytes,
    source: str,
    *,
    title: str | None = None,
) -> dict[str, str]:
    ref = UserTrackRefRow(
        user_id=owner.user_id, raw_title=title or content[3:].decode(), raw_artist="Same Name"
    )
    session.add(ref)
    session.flush()
    session.add(
        LibraryEntryRow(
            user_id=owner.user_id,
            user_track_ref_id=ref.user_track_ref_id,
            source="SEARCH",
            availability_status="LOCAL",
        )
    )
    session.flush()
    recording_id = MusicLibraryService.prepare_in_transaction(
        session, owner.user_id, ref.user_track_ref_id
    )
    recording = session.get(RecordingRow, recording_id)
    assert recording is not None
    recording.artist_credit_id = credit
    recording.identity_status = "ACTIVE"
    digest = sha256(content).hexdigest()
    session.add(MetadataArtworkRow(sha256=digest, content=content))
    session.flush()
    session.add(
        TrackMetadataRow(
            user_track_ref_id=ref.user_track_ref_id,
            artwork_sha256=digest,
            document={"artwork_source": {"source": source}},
        )
    )
    return {"track_ref_id": str(ref.user_track_ref_id), "sha256": digest}


def test_any_member_can_fix_an_artist_cover_exactly_once(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    try:
        with sessions.begin() as s:
            owner_user = _principal(s, "Owner")
            member = _principal(s, "Member")
            admin_user = _principal(s, "Admin")
            owner = Principal(
                owner_user.user_id, owner_user.device_id, owner_user.session_id, AccountRole.OWNER
            )
            admin = Principal(
                admin_user.user_id, admin_user.device_id, admin_user.session_id, AccountRole.ADMIN
            )
            account = s.get(UserAccountRow, owner.user_id)
            assert account is not None
            account.role = "OWNER"
            app_artist, namesake, contested_artist, mbid = uuid4(), uuid4(), uuid4(), uuid4()
            for artist in (app_artist, namesake, contested_artist):
                s.add(
                    ArtistRow(
                        artist_id=artist,
                        name="Same Name",
                        sort_name="Same Name",
                        normalized_name="same name",
                        identity_status="ACTIVE",
                    )
                )
            s.flush()
            provider = SourceProviderRow(
                provider_key="musicbrainz",
                display_name="MusicBrainz",
                adapter_id="musicbrainz",
                adapter_version="test",
            )
            s.add(provider)
            s.flush()
            s.add(
                ExternalReferenceRow(
                    provider_id=provider.provider_id,
                    external_entity_type="ARTIST",
                    external_id=str(mbid),
                    market_scope="GLOBAL",
                    artist_id=app_artist,
                )
            )
            recording = _credit(s, (app_artist, "PRIMARY"))
            other_recording = _credit(s, (namesake, "PRIMARY"))
            content = b"\xff\xd8\xff" + b"x" * 1_048_576
            selected = _cover(s, owner, recording, content, "PUBLIC_CATALOG", title="Large cover")
            secondary = _cover(s, owner, recording, b"\xff\xd8\xffembedded-cover", "EMBEDDED")
            generated = _cover(s, owner, recording, b"\xff\xd8\xffgenerated", "GENERATED")
            wrong_artist = _cover(s, owner, other_recording, b"\xff\xd8\xffwrong", "PUBLIC_CATALOG")
            private_content = b"\xff\xd8\xffprivate"
            private = _cover(s, member, recording, private_content, "SOURCE_NATIVE")
            contested = _credit(s, (contested_artist, "PRIMARY"))
            owner_content = b"\xff\xd8\xffowner"
            member_content = b"\xff\xd8\xffmember"
            owner_candidate = _cover(s, owner, contested, owner_content, "EMBEDDED")
            member_candidate = _cover(s, member, contested, member_content, "SOURCE_NATIVE")

        subjects = {str(p.device_id): p for p in (owner, member, admin)}

        def authenticate(request: Request) -> None:
            principal = subjects.get(request.headers.get("Authorization", ""))
            if principal is None:
                raise ApiError("auth_invalid", "Authentication is required.", 401)
            request.state.principal = principal

        app = FastAPI()
        install_error_handlers(app)
        app.include_router(
            create_music_discovery_router(
                None,
                authenticated=authenticate,
                portraits=ArtistPortraitOverrides(sessions),
            )
        )
        owner_headers = {"Authorization": str(owner.device_id)}
        member_headers = {"Authorization": str(member.device_id)}
        admin_headers = {"Authorization": str(admin.device_id)}
        prefix = "/music/discovery"
        base = f"{prefix}/artist-portraits/{app_artist}"
        catalog = f"{prefix}/artist-portraits/{mbid}"
        with TestClient(app) as client:
            response = client.get(base + "/choices", headers=owner_headers, params={"limit": 1})
            assert response.status_code == 200
            first = response.json()
            assert first["next_offset"] == 1
            rest = client.get(base + "/choices", headers=owner_headers, params={"offset": 1}).json()
            assert {item["sha256"] for item in first["items"] + rest["items"]} == {
                selected["sha256"],
                secondary["sha256"],
            }
            member_choices = client.get(base + "/choices", headers=member_headers).json()
            assert [item["sha256"] for item in member_choices["items"]] == [private["sha256"]]
            assert member_choices["locked"] is False
            access = prefix + "/artist-portraits/access"
            with sessions.begin() as s:
                s.add(
                    CatalogBrowsePageRow(
                        page_key=artist_artwork_key(mbid),
                        document={"image_sha256": selected["sha256"]},
                        observed_at=datetime.now(UTC),
                    )
                )
            for identity, alias in ((app_artist, False), (mbid, True)):
                params = {"artist_id": str(identity), "musicbrainz": str(alias).lower()}
                assert client.get(access, headers=owner_headers, params=params).json() == {
                    "can_edit": False,
                    "locked": True,
                }
            assert client.get(base + "/choices", headers=owner_headers).json()["items"] == []
            assert client.put(base, headers=owner_headers, json=secondary).status_code == 409
            with sessions.begin() as s:
                s.delete(s.get_one(CatalogBrowsePageRow, artist_artwork_key(mbid)))
            assert client.get(access).status_code == 401
            assert client.put(base, json=selected).status_code == 401
            for headers in (owner_headers, member_headers, admin_headers):
                assert client.get(
                    access, headers=headers, params={"artist_id": str(app_artist)}
                ).json() == {
                    "can_edit": True,
                    "locked": False,
                }
            assert client.put(base, headers=member_headers, json=selected).status_code == 404
            assert client.put(base, headers=admin_headers, json=selected).status_code == 404
            for invalid in (generated, wrong_artist, private):
                assert client.put(base, headers=owner_headers, json=invalid).status_code == 404

            assert client.put(base, headers=member_headers, json=private).status_code == 204
            assert client.get(catalog + "/image", params={"musicbrainz": "true"}).status_code == 401
            shared = client.get(
                catalog + "/image", headers=owner_headers, params={"musicbrainz": "true"}
            )
            assert shared.status_code == 200 and shared.content == private_content
            assert "no-store" in shared.headers["Cache-Control"]
            assert (
                client.get(f"{prefix}/artists/{mbid}/portrait", headers=owner_headers).content
                == private_content
            )
            assert (
                client.get(
                    f"{prefix}/artist-portraits/{namesake}/image", headers=member_headers
                ).status_code
                == 204
            )
            listed = client.get(base + "/choices", headers=owner_headers).json()
            assert listed == {
                "items": [],
                "selected_sha256": private["sha256"],
                "next_offset": None,
                "locked": True,
            }
            artist_query = {"artist_id": str(mbid), "musicbrainz": "true"}
            for headers in (owner_headers, member_headers, admin_headers):
                assert client.get(access, headers=headers, params=artist_query).json() == {
                    "can_edit": False,
                    "locked": True,
                }
                changed = client.put(
                    catalog, headers=headers, params={"musicbrainz": "true"}, json=secondary
                )
                assert changed.status_code == 409
                assert changed.json()["error"]["code"] == "artist_portrait_locked"
                assert client.delete(base, headers=headers).status_code == 409
                assert client.get(base + "/image", headers=headers).content == private_content

            # Rows written by the previous owner-only feature carry just the image digest.
            legacy_path = f"{prefix}/artist-portraits/{namesake}"
            legacy_content = b"\xff\xd8\xffwrong"
            with sessions.begin() as s:
                s.add(
                    CatalogBrowsePageRow(
                        page_key=f"sona:artist-portrait-override-v1:{namesake}",
                        document={"image_sha256": wrong_artist["sha256"]},
                        observed_at=datetime.now(UTC),
                    )
                )
            assert (
                client.get(legacy_path + "/image", headers=member_headers).content == legacy_content
            )
            assert (
                client.put(legacy_path, headers=owner_headers, json=wrong_artist).status_code == 409
            )

            # Both requests pass the preliminary checks before PostgreSQL sees either insert.
            ready = Barrier(2, timeout=10)

            @event.listens_for(engine, "before_cursor_execute")
            def wait_for_both(
                _conn: object, _cursor: object, statement: str, *args: object
            ) -> None:
                if statement.startswith("INSERT INTO catalog.browse_page"):
                    ready.wait()

            target = f"{prefix}/artist-portraits/{contested_artist}"
            try:
                with ThreadPoolExecutor(max_workers=2) as contenders:
                    first_request = contenders.submit(
                        client.put, target, headers=owner_headers, json=owner_candidate
                    )
                    second_request = contenders.submit(
                        client.put, target, headers=member_headers, json=member_candidate
                    )
                    owner_reply, member_reply = first_request.result(), second_request.result()
            finally:
                event.remove(engine, "before_cursor_execute", wait_for_both)
            assert sorted((owner_reply.status_code, member_reply.status_code)) == [204, 409]
            winning_cover = owner_content if owner_reply.status_code == 204 else member_content
            assert client.get(target + "/image", headers=admin_headers).content == winning_cover
    finally:
        engine.dispose()

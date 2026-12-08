"""Changing a portrait shares only the selected real cover across this Sona."""

from hashlib import sha256
from uuid import UUID, uuid4

from autplay.adapters.postgresql.artist_portrait_overrides import ArtistPortraitOverrides
from autplay.adapters.postgresql.models import (
    ArtistRow,
    LibraryEntryRow,
    RecordingRow,
    UserAccountRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.identity import ExternalReferenceRow, SourceProviderRow
from autplay.adapters.postgresql.models.track_metadata import MetadataArtworkRow, TrackMetadataRow
from autplay.application.music_library import MusicLibraryService
from autplay.domain.auth import AccountRole, Principal
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.runtime.http import ApiError, install_error_handlers
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from sqlalchemy import create_engine
from sqlalchemy.orm import Session, sessionmaker

from .test_recommendation_credits import _credit
from .test_wave_runtime import _principal


def _cover(
    session: Session,
    owner: Principal,
    credit: UUID,
    content: bytes,
    source: str,
) -> dict[str, str]:
    ref = UserTrackRefRow(
        user_id=owner.user_id, raw_title=content[3:].decode(), raw_artist="Same Name"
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


def test_only_owner_can_share_a_downloaded_cover_for_its_artist(database_url: str) -> None:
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
            app_artist, namesake, mbid = uuid4(), uuid4(), uuid4()
            for artist in (app_artist, namesake):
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
            content = b"\xff\xd8\xffdownloaded-cover"
            selected = _cover(s, owner, recording, content, "PUBLIC_CATALOG")
            secondary = _cover(s, owner, recording, b"\xff\xd8\xffembedded-cover", "EMBEDDED")
            generated = _cover(s, owner, recording, b"\xff\xd8\xffgenerated", "GENERATED")
            wrong_artist = _cover(s, owner, other_recording, b"\xff\xd8\xffwrong", "PUBLIC_CATALOG")
            private = _cover(s, member, recording, b"\xff\xd8\xffprivate", "SOURCE_NATIVE")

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
            assert client.get(base + "/choices", headers=member_headers).status_code == 403
            assert client.get(
                prefix + "/artist-portraits/access", headers=member_headers
            ).json() == {
                "can_edit": False,
            }
            assert client.put(base, headers=member_headers, json=selected).status_code == 403
            assert client.put(base, headers=admin_headers, json=selected).status_code == 403
            for invalid in (generated, wrong_artist, private):
                assert client.put(base, headers=owner_headers, json=invalid).status_code == 404

            assert client.put(base, headers=owner_headers, json=selected).status_code == 204
            assert client.get(catalog + "/image", params={"musicbrainz": "true"}).status_code == 401
            shared = client.get(
                catalog + "/image", headers=member_headers, params={"musicbrainz": "true"}
            )
            assert shared.status_code == 200 and shared.content == content
            assert "no-store" in shared.headers["Cache-Control"]
            assert (
                client.get(f"{prefix}/artists/{mbid}/portrait", headers=member_headers).content
                == content
            )
            assert (
                client.get(
                    f"{prefix}/artist-portraits/{namesake}/image", headers=member_headers
                ).status_code
                == 204
            )
            assert client.delete(base, headers=member_headers).status_code == 403
            assert (
                client.delete(
                    catalog, headers=owner_headers, params={"musicbrainz": "true"}
                ).status_code
                == 204
            )
            assert client.get(base + "/image", headers=member_headers).status_code == 204
    finally:
        engine.dispose()

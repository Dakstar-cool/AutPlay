from __future__ import annotations

import json
import os
import stat
import time
from pathlib import Path
from typing import cast
from uuid import uuid4

import pytest
from autplay.application.acquisition_control import (
    AcquisitionControlService,
    CatalogueAcquisitionTrack,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.discovery import (
    BulkArtistResolution,
    DiscoveryCandidate,
    ProviderArtist,
    ProviderArtistTracks,
)
from autplay.domain.web_admin import AuthenticatedWebSession, WebActor, WebAdminError
from autplay.entrypoints.acquisition_control_http import create_acquisition_control_router
from autplay.entrypoints.admin_web_http import WebAdminHttp
from autplay.entrypoints.discovery_admin_http import ManualDiscoveryHttp
from autplay.runtime.web_security import encode_request_integrity_token
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from starlette.testclient import TestClient


def _actor(role: AccountRole = AccountRole.OWNER) -> WebActor:
    return WebActor(uuid4(), uuid4(), uuid4(), role, 0)


def test_catalogue_spool_is_owner_scoped_and_submission_is_replayable(tmp_path: Path) -> None:
    owner = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    stranger = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    control = AcquisitionControlService(tmp_path, catalogue_owner=owner.user_id)
    agent = tmp_path / "agent.json"
    agent.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "last_seen_unix": time.time(),
                "sources": ["jamendo", "soundcloud"],
            }
        )
    )
    assert not control.catalogue_available(owner)
    agent.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "last_seen_unix": time.time(),
                "sources": ["jamendo", "soundcloud"],
                "catalogue_version": 1,
            }
        )
    )
    assert not control.catalogue_available(owner)
    agent.write_text(
        json.dumps({**json.loads(agent.read_text()), "catalogue_execution_version": 1})
    )
    assert not control.catalogue_available(owner)
    agent.write_text(json.dumps({**json.loads(agent.read_text()), "catalogue_cancel_version": 1}))
    recording, queue = uuid4(), uuid4()
    track = CatalogueAcquisitionTrack(recording, "Artist", "Song", None, 100000)
    with pytest.raises(WebAdminError, match="forbidden"):
        control.submit_catalogue(stranger, queue, [track])
    assert control.submit_catalogue(owner, queue, [track])
    assert control.submit_catalogue(owner, queue, [track])
    playlist = (tmp_path / "playlists" / f"{queue}.txt").read_text()
    assert playlist.splitlines()[1] == f"{recording}\tArtist\tSong\t\t100000"
    assert len(list((tmp_path / "requests").iterdir())) == 1
    assert control.catalogue_receipts(owner, queue) is None
    assert control.catalogue_progress(owner, queue) is None
    with pytest.raises(WebAdminError, match="forbidden"):
        control.catalogue_progress(stranger, queue)
    status = tmp_path / "status" / f"{queue}.json"
    value = json.loads(status.read_text())
    value.update(state="running", requested=20, downloaded=5, failed=1, retry=7, needs_review=2)
    status.write_text(json.dumps(value))
    assert control.catalogue_progress(owner, queue) == {"total": 20, "processed": 8}
    value.update(state="paused")
    status.write_text(json.dumps(value))
    assert control.catalogue_progress(owner, queue) is None

    # A legacy agent may have taken over after submission.
    agent.write_text(json.dumps({**json.loads(agent.read_text()), "catalogue_cancel_version": 0}))
    cancel = uuid4()
    with pytest.raises(WebAdminError, match="acquisition_cancel_unsupported"):
        control.control_catalogue(owner, cancel, queue, "cancel")
    assert not (tmp_path / "requests" / f"{cancel}.json").exists()
    agent.write_text(json.dumps({**json.loads(agent.read_text()), "catalogue_cancel_version": 1}))
    with pytest.raises(WebAdminError, match="forbidden"):
        control.control_catalogue(stranger, cancel, queue, "cancel")
    for _ in range(2):
        control.control_catalogue(owner, cancel, queue, "cancel")
    command = tmp_path / "requests" / f"{cancel}.json"
    assert json.loads(command.read_text())["action"] == "cancel"
    assert not control.catalogue_cancelled(owner, queue)
    value.update(state="cancelled", cancel_version=1)
    status.write_text(json.dumps(value))
    assert control.catalogue_cancelled(owner, queue)
    with pytest.raises(WebAdminError, match="acquisition_action_invalid"):
        control.control_catalogue(owner, uuid4(), queue, "resume")
    with pytest.raises(WebAdminError, match="acquisition_action_invalid"):
        control.action(_actor(), uuid4(), queue, "retry")


def test_submit_is_bounded_owner_only_and_never_carries_operator_paths(tmp_path: Path) -> None:
    control = AcquisitionControlService(tmp_path / "control")
    owner = _actor()
    operation_id = uuid4()
    control.submit_track(
        owner,
        operation_id,
        artist="Artist",
        title="Song",
        workers=3,
        yt_dlp_concurrency=2,
        soundcloud_concurrency=1,
    )
    request = json.loads((tmp_path / "control" / "requests" / f"{operation_id}.json").read_text())
    assert request == {
        "schema_version": 1,
        "action": "submit",
        "queue_id": str(operation_id),
        "workers": 3,
        "yt_dlp_concurrency": 2,
        "soundcloud_concurrency": 1,
    }
    configuration_id = uuid4()
    control.configure(
        owner,
        configuration_id,
        operation_id,
        workers=4,
        yt_dlp_concurrency=2,
        soundcloud_concurrency=2,
    )
    configuration = json.loads(
        (tmp_path / "control" / "requests" / f"{configuration_id}.json").read_text()
    )
    assert configuration["action"] == "configure" and configuration["workers"] == 4
    assert (tmp_path / "control" / "playlists" / f"{operation_id}.txt").read_text() == (
        "Artist\tSong\n"
    )
    if os.name != "nt":
        assert stat.S_IMODE((tmp_path / "control" / "requests").stat().st_mode) == 0o2770
        assert (
            stat.S_IMODE(
                (tmp_path / "control" / "requests" / f"{operation_id}.json").stat().st_mode
            )
            == 0o660
        )
    assert control.queues(owner)[0].state == "queued"
    assert control.agent_online(owner) is False
    (tmp_path / "control" / "agent.json").write_text(
        json.dumps({"schema_version": 1, "last_seen_unix": time.time(), "sources": ["hitmo"]})
    )
    assert control.agent_online(owner) is True
    assert control.agent_sources(owner) == ("hitmo",)
    with pytest.raises(WebAdminError, match="forbidden"):
        control.queues(_actor(AccountRole.ADMIN))
    with pytest.raises(WebAdminError, match="acquisition_input_invalid"):
        control.submit_track(
            owner,
            uuid4(),
            artist="Artist\nInjected",
            title="Song",
            workers=2,
            yt_dlp_concurrency=1,
            soundcloud_concurrency=1,
        )
    with pytest.raises(WebAdminError, match="acquisition_input_invalid"):
        control.submit_track(
            owner,
            uuid4(),
            artist="Artist",
            title="Song\u2028Injected",
            workers=2,
            yt_dlp_concurrency=1,
            soundcloud_concurrency=1,
        )


def test_artist_group_renders_bounded_status_without_playlist_contents(tmp_path: Path) -> None:
    control = AcquisitionControlService(tmp_path / "control")
    owner = _actor()
    operation_id = uuid4()
    control.submit_artist_group(
        owner,
        operation_id,
        artist="Artist",
        titles="First\nSecond",
        workers=2,
        yt_dlp_concurrency=1,
        soundcloud_concurrency=1,
    )
    status_path = tmp_path / "control" / "status" / f"{operation_id}.json"
    status = json.loads(status_path.read_text())
    status["requested"] = 2
    status["pending"] = 2
    status["providers"] = {
        "yt_dlp": {
            "requests": 3,
            "downloaded": 1,
            "misses": 1,
            "failures": 1,
            "deferred": 0,
            "circuit_open": True,
        }
    }
    status_path.write_text(json.dumps(status))
    cancelled_id = uuid4()
    (status_path.parent / f"{cancelled_id}.json").write_text(
        json.dumps({**status, "state": "cancelled"})
    )
    queues = control.queues(owner)
    html = AdminTemplateRenderer().render(
        "acquisition_control.html",
        locale="ru",
        context={
            "page_title": "Acquisition",
            "authenticated": True,
            "navigation": (),
            "flash": None,
            "development_mode": False,
            "language_url": "/admin/acquisition?lang=en",
            "csrf_token": "token",
            "upload_operation_id": str(uuid4()),
            "track_operation_id": str(uuid4()),
            "group_operation_id": str(uuid4()),
            "queues": queues,
            "agent_online": False,
            "agent_sources": (),
            "action_operation_ids": {
                str(operation_id): {
                    action: str(uuid4())
                    for action in ("run", "pause", "resume", "retry", "retry_not_found", "verify")
                }
            },
            "configure_operation_ids": {str(operation_id): str(uuid4())},
            "search_operation_id": str(uuid4()),
            "artist_search_operation_id": str(uuid4()),
            "selection_operation_id": str(uuid4()),
            "search_results": (),
            "artist_results": (),
            "search_mode": None,
            "notice": None,
            "live": False,
            "discovery_enabled": False,
        },
    )
    assert "Управление загрузкой" in html
    assert "First" not in html and "Second" not in html
    assert f"/admin/acquisition/{operation_id}/pause?lang=ru" in html
    assert f"/admin/acquisition/{operation_id}/configure?lang=ru" in html
    assert "yt_dlp" in html and "Охлаждение" in html
    assert "Отменено" in html
    assert f"/admin/acquisition/{cancelled_id}/" not in html


def test_web_track_form_requires_origin_and_csrf(tmp_path: Path) -> None:
    control = AcquisitionControlService(tmp_path / "control")
    actor = _actor()

    class Web:
        def authenticate_safe_get(self, _bearer: bytes) -> AuthenticatedWebSession:
            return AuthenticatedWebSession(actor, b"x" * 32)

        def authenticate(self, _bearer: bytes, *, mutation: bool) -> AuthenticatedWebSession:
            assert mutation
            return AuthenticatedWebSession(actor, b"x" * 32)

        def validate_csrf(self, current: WebActor, csrf: bytes, _operation_id: object) -> None:
            assert current == actor and csrf == b"x" * 32

    candidate = DiscoveryCandidate(
        "1",
        "2",
        "Song",
        "Artist",
        None,
        180,
        "https://creativecommons.org/licenses/by/4.0/",
        "https://www.jamendo.com/track/1",
        False,
        None,
    )
    provider_artist = ProviderArtist("2", "Artist", "https://www.jamendo.com/artist/2")

    class Discovery:
        def search(
            self, _owner_id: object, _query: str, *, limit: int = 20
        ) -> tuple[DiscoveryCandidate, ...]:
            assert limit == 20
            return (candidate,)

        def resolve_artists(
            self, _owner_id: object, _artists: object
        ) -> tuple[BulkArtistResolution, ...]:
            return (BulkArtistResolution("Artist", 1, "EXACT_MATCH", provider_artist),)

        def preview_artist_tracks(
            self,
            _owner_id: object,
            _artists: object,
            *,
            max_tracks_per_artist: int = 25,
            max_tracks_total: int = 25,
        ) -> tuple[ProviderArtistTracks, ...]:
            return (ProviderArtistTracks("2", 1, (candidate,)),)

    app = FastAPI()
    app.include_router(
        create_acquisition_control_router(
            web=cast(WebAdminHttp, Web()),
            acquisition=control,
            renderer=AdminTemplateRenderer(),
            origin="http://127.0.0.1:8787",
            discovery_enabled=True,
            discovery=cast(ManualDiscoveryHttp, Discovery()),
        )
    )
    client = TestClient(app, base_url="http://127.0.0.1:8787")
    assert client.get("/admin/acquisition").status_code == 200
    client.headers["Accept-Language"] = "en"
    prefilled = client.get(
        "/admin/acquisition",
        params={"lang": "ru", "track_artist": "A & B", "track_title": 'A "song"'},
    )
    assert prefilled.status_code == 200
    for action in ("upload", "track", "artist-group", "search", "artist-search"):
        assert f'action="/admin/acquisition/{action}?lang=ru"' in prefilled.text
    assert 'value="A &amp; B"' in prefilled.text
    assert 'value="A &#34;song&#34;"' in prefilled.text
    fields = {
        "csrf_token": encode_request_integrity_token(b"x" * 32),
        "operation_id": str(uuid4()),
        "artist": "Artist",
        "title": "Song",
        "workers": "2",
        "yt_dlp_concurrency": "1",
        "soundcloud_concurrency": "1",
    }
    denied = client.post("/admin/acquisition/track", data=fields, follow_redirects=False)
    assert denied.status_code == 400
    accepted = client.post(
        "/admin/acquisition/track?lang=ru",
        data=fields,
        headers={"Origin": "http://127.0.0.1:8787"},
        follow_redirects=False,
    )
    assert accepted.status_code == 303
    assert accepted.headers["location"] == "/admin/acquisition?submitted=1&lang=ru"
    assert len(control.queues(actor)) == 1
    upload_fields = {key: value for key, value in fields.items() if key not in {"artist", "title"}}
    upload_fields["operation_id"] = str(uuid4())
    uploaded = client.post(
        "/admin/acquisition/upload?lang=ru",
        data=upload_fields,
        files={"playlist": ("tracks.txt", b"Artist\tAnother\n", "text/plain")},
        headers={"Origin": "http://127.0.0.1:8787"},
        follow_redirects=False,
    )
    assert uploaded.status_code == 303
    assert uploaded.headers["location"] == accepted.headers["location"]
    assert len(control.queues(actor)) == 2
    searched = client.post(
        "/admin/acquisition/search?lang=ru",
        data={
            "csrf_token": fields["csrf_token"],
            "operation_id": str(uuid4()),
            "query": "Song",
        },
        headers={"Origin": "http://127.0.0.1:8787"},
    )
    assert searched.status_code == 200 and "Artist" in searched.text
    assert '<td data-label="Исполнитель">' in searched.text and "<td>" not in searched.text
    assert 'action="/admin/acquisition/selection?lang=ru"' in searched.text
    artist_results = client.post(
        "/admin/acquisition/artist-search?lang=ru",
        data={
            "csrf_token": fields["csrf_token"],
            "operation_id": str(uuid4()),
            "artist": "Artist",
        },
        headers={"Origin": "http://127.0.0.1:8787"},
    )
    assert artist_results.status_code == 200
    assert 'name="selection"' in artist_results.text
    assert 'action="/admin/acquisition/selection?lang=ru"' in artist_results.text
    selected = client.post(
        "/admin/acquisition/selection?lang=ru",
        data={
            "csrf_token": fields["csrf_token"],
            "operation_id": str(uuid4()),
            "selection": "Artist\tSong",
            "workers": "2",
            "yt_dlp_concurrency": "1",
            "soundcloud_concurrency": "1",
        },
        headers={"Origin": "http://127.0.0.1:8787"},
        follow_redirects=False,
    )
    assert selected.status_code == 303 and len(control.queues(actor)) == 3
    assert selected.headers["location"] == accepted.headers["location"]
    assert '<html lang="ru">' in client.get(selected.headers["location"]).text


def test_catalogue_handoff_preserves_long_track_reference() -> None:
    recording = uuid4()
    track = CatalogueAcquisitionTrack(recording, "Artist", "Song", None, 3_876_270)
    assert track.line().split("\t") == [str(recording), "Artist", "Song", "", "3876270"]
    with pytest.raises(ValueError, match="catalogue_acquisition_track_invalid"):
        CatalogueAcquisitionTrack(recording, "Artist", "Song", None, 7_200_001).line()

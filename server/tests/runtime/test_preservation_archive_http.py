"""Archive rendering, isolation and guarded commands at the authenticated HTTP boundary."""

from dataclasses import replace
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, cast
from unittest.mock import ANY, Mock
from uuid import uuid4

import pytest
from autplay.application.acquisition_control import AcquisitionControlService
from autplay.application.preservation_ranking import rank_origins
from autplay.domain.auth import AccountRole
from autplay.entrypoints import acquisition_control_http as http
from autplay.runtime.web_security import encode_request_integrity_token
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy.orm import sessionmaker
from starlette.testclient import TestClient

from .test_admin_web_http import _client, _Web

_ORIGIN = "http://127.0.0.1:8787"
_BASE = "/admin/acquisition"


def archive_app(
    tmp_path: Path, origin: str, monkeypatch: pytest.MonkeyPatch
) -> tuple[FastAPI, _Web, Mock, Mock]:
    renderer = AdminTemplateRenderer()
    client, web = _client(renderer, origin=origin, acquisition_enabled=True)
    app = FastAPI()
    now = datetime.now(UTC)
    first = {
        "event": "demo-1",
        "artist": "Green Moon",
        "title": "North",
        "version": "Original master",
        "status": "unknown",
        "source": "library",
        "duration_ms": 180000,
        "sha256": "a" * 64,
        "metadata": {
            "edition_id": "original-2020",
            "provenance": "trusted_catalog",
            "comparison": ["version"],
            "file_metadata": {"version": "Remastered"},
            "grant_id": "PRIVATE-ID",
        },
        "reason": "version_conflict",
        "verified_at": None,
        "restored_at": None,
        "job_state": "QUEUED",
        "job_id": uuid4(),
        "error_code": None,
        "object_id": None,
        "decision": None,
        "basis": None,
        "needs_review": True,
        "revision": "revision-1",
    }
    second = {
        **first,
        "event": "demo-1",
        "sha256": "b" * 64,
        "revision": "revision-2",
        "version": "Radio edit",
        "needs_review": False,
        "status": "restored",
        "verified_at": now,
        "restored_at": now,
        "object_id": uuid4(),
        "job_id": uuid4(),
        "job_state": "COMPLETED",
        "reason": None,
        "decision": "confirm",
        "basis": r"C:\PRIVATE\old.wav",
        "metadata": {"provenance": "owner_file"},
    }
    candidate = {
        "source": "youtube",
        "object_id": "a1234567890",
        "artist": first["artist"],
        "title": first["title"],
        "version": first["version"],
        "uploaded_at": "2020-03-01",
        "published_at": "2020-03-12",
        "release_date": "2020-04-04",
        "official": True,
        "acoustic_algorithm": "test-audio-v1",
        "acoustic_hash": "b" * 64,
    }
    initial = {
        "source": "library",
        "object_id": "track-001",
        "uploaded_at": "2020-03-01",
        "first_seen": now,
        "last_seen": now,
        "algorithm": "test-audio-v1",
        "digest": "a" * 64,
        "changed": False,
    }
    origin_report = rank_origins(
        candidate,
        [
            {
                **candidate,
                "object_id": "c1234567890",
                "uploaded_at": "",
                "published_at": "2018-01-01",
                "official": False,
            },
            {
                **candidate,
                "object_id": "b1234567890",
                "uploaded_at": "2020-04-20",
                "published_at": "",
                "official": False,
                "acoustic_hash": "",
            },
            candidate,
        ],
        ["musicbrainz"],
    )
    # A legacy record can carry an unsafe URL. The renderer must discard it.
    origin_report["candidates"][1]["link"] = "https://youtu.be/b1234567890?token=PRIVATE"
    first["origin"] = origin_report
    first["audio_changed"] = True
    first["fingerprint_history"] = [initial, {**initial, "digest": "b" * 64, "changed": True}]
    change = {
        "event": "demo-1",
        "sha256": first["sha256"],
        "artist": first["artist"],
        "title": first["title"],
        "version": first["version"],
        "historical": False,
        "sources": ["musicbrainz", "library"],
        "region": "DE",
        "change": "audio_changed",
        "date": "2026-03-01",
        "first_seen": now,
        "last_seen": now,
        "evidence": ["https://musicbrainz.org/release/123", "https://time.com/?token=PRIVATE"],
    }
    report = {
        "mode": "report",
        "worker": "offline",
        "registry": "ok",
        "last_full": None,
        "last_partial": now,
        "versions": [first, second],
        "copies": {
            "total": 2,
            "ready": 1,
            "missing_id": 1,
            "missing_print": 1,
            "recent": [
                dict(
                    provider="youtube",
                    publication_id="a1234567890",
                    proof="receipt",
                    digest="b" * 64,
                    duration_ms=180000,
                    full=True,
                    fingerprint_payload=b"PRIVATE",
                ),
                dict(
                    provider="soundcloud",
                    publication_id="",
                    proof="registry",
                    digest="a" * 64,
                    duration_ms=180000,
                    full=False,
                ),
            ],
        },
        "changes": [
            change,
            {
                **change,
                "historical": True,
                "change": "historical",
                "event": "past",
                "artist": "Another",
                "region": "US",
                "version": "Original mix",
                "date": "2020-03-01",
                "sources": ["archive"],
            },
        ],
        "sources": [
            {
                "source": "musicbrainz",
                "last_success": now,
                "attempts": 2,
                "next_attempt": now,
                "error": "TimeoutError",
            }
        ],
    }
    run = {
        "requested_at": now,
        "finished_at": now,
        "counts": {},
        "sources": {"feed:legacy": "https://example.test?token=PRIVATE"},
        "details": [
            (
                dict(
                    artist="Legacy",
                    title="<script>",
                    first_seen=now,
                    scope="US",
                    version="",
                    date="",
                    confidence="review",
                    reason="api_key=PRIVATE",
                    url="https://time.com/test?secret=PRIVATE",
                ),
                "review",
                "token=PRIVATE",
            )
        ],
    }
    review = Mock(return_value=True)
    source = Mock(return_value=True)

    def report_for_owner(session: object, owner: object) -> dict[str, Any]:
        assert owner == web.actor.user_id and web.actor.role == AccountRole.OWNER
        return report

    monkeypatch.setattr(http, "reports", Mock(return_value=[run]))
    monkeypatch.setattr(http, "archive_report", report_for_owner)
    monkeypatch.setattr(http, "automatic_download_history", Mock(return_value=None))
    monkeypatch.setattr(http, "review_version", review)
    monkeypatch.setattr(http, "request_source", source)
    app.include_router(
        http.create_acquisition_control_router(
            web=web,
            renderer=renderer,
            origin=origin,
            acquisition=AcquisitionControlService(tmp_path),
            preservation_sessions=sessionmaker(),
        )
    )
    app.include_router(cast(FastAPI, client.app).router)
    return app, web, review, source


def test_archive_commands(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    app, web, review, source = archive_app(tmp_path, _ORIGIN, monkeypatch)
    with TestClient(app, base_url=_ORIGIN, follow_redirects=False) as client:
        client.cookies.set("autplay_admin_dev", "session")
        for locale in ("en", "ru"):
            page = client.get(_BASE + "?lang=" + locale)
            assert page.status_code == 200 and "Green Moon" in page.text
            assert "&lt;script&gt;" in page.text and "PRIVATE" not in page.text
            assert "https://musicbrainz.org/release/123" in page.text
            assert 'href="https://youtu.be/a1234567890"' in page.text
            assert "https://youtu.be/b1234567890" not in page.text
        headers = {"origin": _ORIGIN}
        csrf = encode_request_integrity_token(b"c" * 32)
        form = {
            "operation_id": str(uuid4()),
            "csrf_token": csrf,
            "event": "demo-1",
            "decision": "remove",
            "revision": "revision-1",
            "basis": "new release",
        }
        remove = _BASE + "/preservation/remove"
        assert client.post(remove, data=form, headers=headers).status_code >= 400
        form["confirm"] = "yes"
        assert client.post(remove, data=form).status_code == 403
        for changes in (
            {"csrf_token": csrf[::-1]},
            {"basis": ""},
            {"basis": "password=PRIVATE"},
            {"decision": "reject"},
            {"confirm": "no"},
        ):
            assert client.post(remove, data=form | changes, headers=headers).status_code >= 400
        review.assert_not_called()
        assert client.post(remove, data=form, headers=headers).status_code == 303
        review.assert_called_once_with(
            ANY, web.actor.user_id, "demo-1", "remove", "new release", "revision-1"
        )
        review.return_value = False
        assert client.post(remove, data=form, headers=headers).status_code == 409
        web.actor = replace(web.actor, role=AccountRole.USER)
        assert client.get(_BASE).status_code == 403
        assert client.post(remove, data=form, headers=headers).status_code == 403
        assert review.call_count == 2
        retry = {"source": "musicbrainz", "csrf_token": csrf, "operation_id": str(uuid4())}
        response = client.post(_BASE + "/preservation/source", data=retry, headers=headers)
        assert response.status_code == 403
        source.assert_not_called()

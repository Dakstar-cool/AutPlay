"""An authenticated D01 poll queues explicitly allowed records without a client selection."""

import json
import logging
from collections.abc import Callable
from contextlib import nullcontext
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.models import (
    ArtistSubscriptionRow,
    CatalogBrowsePageRow,
    FollowAdditionRow,
    FollowPolicyRow,
    InternetAcquisitionRow,
    JobRow,
    LibraryEntryRow,
)
from autplay.application.artist_subscriptions import ArtistSubscriptions
from autplay.application.catalog_downloads import _BULK_LOCK_NAMESPACE
from autplay.application.follow_refresh import FollowReleaseRefresh
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.subscription_release import follow_consumer
from autplay.domain.music_discovery import (
    MusicDiscoveryCard,
    MusicDiscoveryEntity,
    MusicDiscoveryPage,
)
from autplay.entrypoints.music_discovery_http import create_music_discovery_router
from autplay.ports.music_discovery import MusicDiscoveryProvider
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient
from sqlalchemy import func, select

from .test_acquisition_authority import Provider
from .test_resource_admission_runtime import AdmissionHarness, admission

__all__ = ["admission"]


class Sources(Provider):
    callback: Callable[[], None] | None = None
    calls: int = 0

    def search(self, query: str) -> list[dict[str, Any]]:
        self.calls += 1
        if self.callback:
            self.callback()
        rows = super().search(query)
        return [*rows, dict(rows[0], candidate_id="candidate02", rank=3)]


def test_d01_refresh_is_private_p3_and_reuses_the_same_approval(
    admission: AdmissionHarness, tmp_path: Path, caplog: pytest.LogCaptureFixture
) -> None:
    first = admission.actor()
    second = admission.actor(first.user_id)
    other = admission.actor()
    users = {"one": first, "two": second, "other": other}
    artist, joint = UUID(int=101), UUID(int=102)
    now = datetime.now(UTC)
    release, recording = uuid4(), uuid4()
    source = Sources()
    service = InternetMusicService(admission.sessions, object(), source)
    follows = ArtistSubscriptions(admission.sessions)
    with admission.sessions.begin() as s:
        s.add_all(
            ArtistSubscriptionRow(user_id=first.user_id, artist_mbid=UUID(int=i))
            for i in range(1, 101)
        )
        for actor in (first, other):
            s.add(FollowPolicyRow(user_id=actor.user_id, provider="YouTube", enabled=True))
    for key in artist, joint:
        follows.state(first, key, subscribe=True)
    follows.state(other, artist, subscribe=True)
    assert follows.page(second, UUID(int=100))["artists"] == [str(artist), str(joint)]
    manifest = tmp_path / "rights.json"
    grant = {
        "owner": str(first.user_id),
        "artist": str(artist),
        "release": str(release),
        "recording": str(recording),
        "candidate": "candidate00",
        "provider": "YouTube",
        "guest": False,
        "reissue": False,
        "expires_at": (now + timedelta(minutes=10)).isoformat(),
    }

    def write(*items: dict[str, Any]) -> None:
        manifest.write_text(json.dumps({"version": 1, "approvals": list(items)}), encoding="utf-8")

    catalog = Mock(spec=MusicDiscoveryProvider)
    catalog.artist_tracks.return_value = MusicDiscoveryPage((), 25, 0, 0, 0)
    album = MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE,
        release,
        "Edition",
        release_id=release,
        release_date=now.date().isoformat(),
    )
    catalog.artist_releases.return_value = MusicDiscoveryPage((album,), 25, 0, 1, 1)
    item = MusicDiscoveryCard(
        MusicDiscoveryEntity.RELEASE_TRACK,
        uuid4(),
        "Track 0",
        artist="Artist",
        artist_members=(
            {"mbid": str(artist), "name": "Artist"},
            {"mbid": str(joint), "name": "Joint"},
        ),
        release_id=release,
        recording_id=recording,
        release_date=now.date().isoformat(),
        duration_ms=150000,
    )
    catalog.release_tracks.return_value = MusicDiscoveryPage(
        (item,), 50, 0, 1, 1, edition_items=(item,), edition_title="Edition"
    )
    discovery = MusicDiscoveryService(
        lambda _: nullcontext(catalog), CatalogPageCache(admission.sessions)
    )
    refresh = FollowReleaseRefresh(discovery, service, manifest, bulk_slots=1)
    app = FastAPI()

    def authenticate(request: Request) -> None:
        request.state.principal = users[request.headers["authorization"]]

    app.include_router(
        create_music_discovery_router(
            discovery,
            authenticated=authenticate,
            enabled=True,
            subscriptions=follows,
            follow_refresh=refresh,
        )
    )
    with TestClient(app) as client:

        def poll(auth: str, target: UUID = artist) -> None:
            result = client.get(
                f"/music/discovery/artists/{target}/overview", headers={"Authorization": auth}
            )
            assert result.status_code == 200 and result.json()["artist_mbid"] == str(target)
            assert "approvals" not in result.text

        caplog.set_level(logging.INFO, logger="autplay.application.follow_refresh")
        write(grant)
        poll("other")
        write(dict(grant, expires_at=(now - timedelta(minutes=1)).isoformat()))
        poll("two")
        write(dict(grant, guest=True))
        poll("two")
        write(dict(grant, reissue=True))
        poll("two")
        write(grant)
        with admission.sessions.begin() as s:
            s.execute(select(func.pg_advisory_xact_lock(_BULK_LOCK_NAMESPACE, 0)))
            poll("two")
        assert source.calls == 0
        reasons = {getattr(r, "reason_code", None) for r in caplog.records}
        assert {"approval_missing", "approval_expired", "edition_excluded", "busy"} <= reasons
        assert str(first.user_id) not in caplog.text and "candidate00" not in caplog.text
        with admission.sessions() as s:
            assert not s.scalar(select(JobRow))
            assert not s.scalar(select(LibraryEntryRow))
        write(grant, dict(grant, artist=str(joint)))
        with admission.sessions.begin() as s:
            saved = s.get_one(CatalogBrowsePageRow, f"musicbrainz:artist-overview-v1:{artist}")
            saved.observed_at = now - timedelta(hours=13)
            saved.document = {
                **saved.document,
                "latest": [],
                "baseline_day": (now - timedelta(days=31)).date().isoformat(),
            }
        # The response used an old page. Its deferred D01 update must precede the P3 check.
        poll("two")
        with admission.sessions() as s:
            assert s.scalars(select(JobRow)).one().priority == 4
        poll("one")
        assert source.calls == 1
        poll("two", joint)
        # Replacing the approved source while the recording is pending must not start a copy.
        write(dict(grant, candidate="candidate02"))
        poll("one")
        write(grant)
        with admission.sessions() as s:
            job = s.scalars(select(JobRow)).one()
            acquired = s.scalars(select(InternetAcquisitionRow)).one()
            assert job.user_id == first.user_id and job.priority == 4 and job.state == "QUEUED"
            assert acquired.device_id == second.device_id and acquired.job_id == job.job_id
            assert isinstance(job.checkpoint, dict)
            ids = [
                s.get_one(ArtistSubscriptionRow, (first.user_id, name)).subscription_id
                for name in (artist, joint)
            ]
            assert job.checkpoint["catalogue_consumers"] == [follow_consumer(i) for i in ids]
            assert not s.scalar(select(FollowAdditionRow))
            assert not s.scalar(select(LibraryEntryRow))
        for name, identity in zip((artist, joint), ids, strict=True):
            follows.state(first, name, subscribe=False, expected=identity)
            poll("two", name)
        with admission.sessions() as s:
            assert s.scalars(select(JobRow)).one().state == "CANCELLED"

        # Renewed subscription cannot use a revision superseded during provider I/O.
        follows.state(second, artist, subscribe=True)

        def disable() -> None:
            with admission.sessions.begin() as session:
                row = session.get_one(FollowPolicyRow, first.user_id)
                row.revision += 1
                row.enabled = False

        source.callback = disable
        poll("one")
        with admission.sessions() as s:
            assert not s.get_one(FollowPolicyRow, first.user_id).enabled
            assert s.scalars(select(JobRow)).one().state == "CANCELLED"
            assert not s.scalar(select(FollowAdditionRow))

"""Only synthetic catalogue documents, owner-scoped jobs and a stub operator agent."""

from __future__ import annotations

import json
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Event
from typing import Any
from unittest.mock import MagicMock, Mock, patch
from uuid import uuid4

import httpx2
import pytest
from autplay.adapters.postgresql.personal_release_queue import PersonalReleaseQueue
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseSourceError
from autplay.application.acquisition_control import AcquisitionControlService, CatalogueAgentStatus
from autplay.application.job_worker import JobResourceWait
from autplay.application.personal_release_audience import ReleaseAudienceMember
from autplay.application.personal_release_watcher import PersonalReleaseWatcher
from autplay.application.personal_releases import (
    INTERVAL,
    PERSONAL_RELEASE_JOB,
    PersonalTrack,
    confirm_external_editions,
    edition_tracks,
    eligible_day,
    recent_editions,
)
from autplay.application.shared_acquisition import (
    AgentRecording,
    PublishedRecording,
    SharedAcquisition,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.jobs import JobLease, LeaseFence, RetryableJobError, TerminalJobError
from autplay.ports.track_metadata import MetadataProviderError
from sqlalchemy.exc import SQLAlchemyError

NOW = datetime(2026, 12, 29, 11, 5, tzinfo=UTC)
OWNER = uuid4()
MEMBER = ReleaseAudienceMember(uuid4(), uuid4(), NOW - timedelta(days=4), False)
RELEASE, RECORDING, GROUP = uuid4(), uuid4(), uuid4()
CREDIT = [{"name": "Example", "artist": {"name": "Example", "id": str(MEMBER.artist_mbid)}}]
DAY = "2026-12-28"


def document() -> dict[str, Any]:
    return {
        "id": str(RELEASE),
        "status": "Official",
        "title": "Test Album",
        "date": DAY,
        "artist-credit": CREDIT,
        "release-group": {"id": str(GROUP), "primary-type": "Album", "first-release-date": DAY},
        "media": [
            {
                "position": 1,
                "track-count": 1,
                "tracks": [
                    {
                        "id": str(uuid4()),
                        "title": "Test track",
                        "length": 180000,
                        "position": 1,
                        "recording": {
                            "title": "Test track",
                            "id": str(RECORDING),
                            "first-release-date": DAY,
                            "artist-credit": CREDIT,
                        },
                    }
                ],
            }
        ],
    }


def track() -> PersonalTrack:
    http = Mock()
    http.json.return_value = document()
    [selected] = edition_tracks(http, MEMBER, RELEASE, NOW.date() - timedelta(days=1))
    return selected


def make_watcher(tmp_path: Path) -> tuple[PersonalReleaseWatcher, MagicMock, MagicMock]:
    queue = MagicMock(owner=OWNER)
    queue.audience.return_value = (MEMBER,)
    queue.member.return_value = MEMBER
    queue.present.return_value = False
    queue.enqueue.return_value = 1
    agent = MagicMock(owner=OWNER)
    agent.available.return_value = True
    agent.submitted.return_value = False
    actor = Principal(OWNER, uuid4(), uuid4(), AccountRole.OWNER)
    value = PersonalReleaseWatcher(
        queue,
        tmp_path / "report.json",
        lambda: actor,
        agent=agent,
        jamendo_client_id=None,
        clock=lambda: NOW,
    )
    return value, queue, agent


@pytest.mark.parametrize(
    "release", ["2026-12", "2026", "2026-12-30", "2026-12-24", "2026-12-01", "bad"]
)
def test_date_before_threshold_partial_or_future_is_never_an_audio_grant(release: str) -> None:
    assert eligible_day(release, MEMBER, NOW.date()) is None


@pytest.mark.parametrize(
    "reason",
    [
        "namesake",
        "wrong_track",
        "reissue",
        "old_recording",
        "partial",
        "bootleg",
        "guest",
        "remaster",
    ],
)
def test_exact_artist_album_and_track_are_required(reason: str) -> None:
    row = document()
    bad = [{"artist": {"id": str(uuid4()), "name": "Example"}, "name": "Example"}]
    recording = row["media"][0]["tracks"][0]["recording"]
    if reason == "namesake":
        row["artist-credit"] = bad
    if reason == "wrong_track":
        recording["artist-credit"] = bad
    if reason == "reissue":
        row["release-group"]["first-release-date"] = "2022-06-01"
    if reason == "old_recording":
        recording["first-release-date"] = "2019-10-12"
    if reason == "partial":
        row["release-group"]["first-release-date"] = "2026-12"
    if reason == "bootleg":
        row["status"] = "Bootleg"
    if reason == "guest":
        row["release-group"]["secondary-types"] = ["Compilation"]
    if reason == "remaster":
        row["title"] = "Test Album (2026 Remaster)"
    http = Mock()
    http.json.return_value = row
    assert not list(edition_tracks(http, MEMBER, RELEASE, NOW.date() - timedelta(days=1)))


def test_same_release_via_listenbrainz_and_index_is_one_edition() -> None:
    incoming = {"release_id": str(RELEASE), "release_date": DAY}
    aliases = [
        dict(incoming, artist_mbid=str(MEMBER.artist_mbid), source="listenbrainz"),
        dict(incoming, source="apple", release_id=str(uuid4())),
        dict(incoming, artist_mbid=str(uuid4()), source="listenbrainz", release_id=str(uuid4())),
    ]
    assert recent_editions(
        {"latest": [incoming]}, {"external_releases": aliases}, MEMBER, NOW.date()
    ) == {RELEASE: NOW.date() - timedelta(days=1)}
    assert track().item.recording_mbid == RECORDING


@pytest.mark.parametrize("service", ["apple", "yandex", "jamendo"])
def test_external_needs_an_unambiguous_edition_with_exact_artist(service: str) -> None:
    http = Mock()
    external: dict[str, object] = {
        "external_releases": [
            {
                "artist_mbid": str(MEMBER.artist_mbid),
                "date": DAY,
                "title": "Test Album",
                "source": service,
                "release_id": "123",
            }
        ]
    }
    row = document()
    http.json.return_value = {"releases": [row], "count": 1, "offset": 0}
    assert confirm_external_editions(http, MEMBER, external, NOW.date()) == {
        RELEASE: NOW.date() - timedelta(days=1)
    }
    http.json.return_value = {
        "releases": [row, dict(row, id=str(uuid4()))],
        "count": 2,
        "offset": 0,
    }
    assert not confirm_external_editions(http, MEMBER, external, NOW.date())
    row["artist-credit"] = [{"artist": {"id": str(uuid4()), "name": "Example"}, "name": "Example"}]
    http.json.return_value = {"releases": [row], "count": 1, "offset": 0}
    assert not confirm_external_editions(http, MEMBER, external, NOW.date())


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
def test_six_hours_without_app_restart_and_retry_missing_provider(
    http: Mock, tmp_path: Path
) -> None:
    watcher, queue, agent = make_watcher(tmp_path)
    watcher.catalog = Mock()

    def process(
        transport: object, artist: object, now: object, send: Any, stopping: object
    ) -> None:
        if send:
            send([track()])

    watcher.catalog.check.side_effect = process
    agent.available.return_value = False
    assert watcher.scan(Event()) == 0
    queue.enqueue.assert_not_called()
    report = json.loads(watcher.report.read_text())
    assert report["next_scan_at"] == (NOW + INTERVAL).isoformat()
    second, queue, _ = make_watcher(tmp_path)
    second.catalog = watcher.catalog
    second.clock = lambda: NOW + INTERVAL - timedelta(seconds=1)
    assert second.scan(Event()) is None
    second.clock = lambda: NOW + INTERVAL
    assert second.scan(Event()) == 1
    assert second.scan(Event()) is None
    queue.enqueue.assert_called_once()
    assert http.return_value.close.call_count == 2


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
def test_no_enqueue_when_source_grant_disappears_during_discovery(
    http: Mock, tmp_path: Path
) -> None:
    watcher, queue, agent = make_watcher(tmp_path)
    agent.available.side_effect = [True, False]
    watcher.catalog = Mock()
    watcher.catalog.check.side_effect = lambda client, member, now, send, stop: send([track()])
    assert watcher.scan(Event()) == 0
    queue.enqueue.assert_not_called()
    assert http.return_value.close.called


@pytest.mark.parametrize("case", ["authorized", "absent", "revoked", "added", "revoked_on_receipt"])
def test_shared_agent_checks_permissions_at_submission_resume_and_receipt(
    tmp_path: Path, case: str
) -> None:
    watcher, queue, _ = make_watcher(tmp_path)
    control = MagicMock(spec=AcquisitionControlService)
    agent = SharedAcquisition(tmp_path, OWNER, MagicMock(), control=control)
    watcher.agent = agent
    item = track().item
    lease = lease_for(item)
    context = Mock(fence=lease.fence)
    context.defer_for_agent.side_effect = JobResourceWait()

    def status(*sources: str) -> CatalogueAgentStatus:
        return CatalogueAgentStatus(("bandcamp", "yandex"), (), sources, True)

    control.catalogue_status.return_value = status()
    if case == "absent":
        with pytest.raises(RetryableJobError, match=r"personal_release\.source_unavailable"):
            watcher.acquire(context, lease)
        control.submit_catalogue.assert_not_called()
        return
    control.catalogue_status.return_value = status("bandcamp")
    control.catalogue_receipts.return_value = None
    with pytest.raises(JobResourceWait):
        watcher.acquire(context, lease)
    assert control.submit_catalogue.call_args.kwargs == {
        "shared": True,
        "recording_mbid": RECORDING,
    }
    pass_id = control.submit_catalogue.call_args.args[1]
    (tmp_path / "status").mkdir()
    (tmp_path / "status" / f"{pass_id}.json").write_text("{}")
    control.submitted_sources.return_value = ("bandcamp",)
    queue.present.return_value = True
    if case == "revoked":
        control.catalogue_status.return_value = status("yandex")
        with pytest.raises(TerminalJobError, match="agent_source_not_authorized"):
            watcher.acquire(context, lease)
        control.control_catalogue.assert_called_once()
        control.submit_catalogue.assert_called_once()
        return
    receipt = {
        "provider": "yandex" if case == "added" else "bandcamp",
        "artist": item.artist,
        "title": item.title,
        "duration_ms": item.duration_ms,
        "sha256": "a" * 64,
    }
    control.catalogue_receipts.return_value = (NOW, {str(RECORDING): receipt})
    control.catalogue_status.side_effect = [
        status("bandcamp", "yandex"),
        status("yandex") if case == "revoked_on_receipt" else status("bandcamp", "yandex"),
    ]
    published = PublishedRecording(RECORDING, uuid4(), uuid4(), "bandcamp")
    with patch.object(agent, "_published", return_value=published) as verify:
        if case == "authorized":
            watcher.acquire(context, lease)
            verify.assert_called_once()
            assert context.checkpoint.call_args.args[0]["result"] == "PUBLISHED"
        else:
            with pytest.raises(TerminalJobError, match="agent_source_not_authorized"):
                watcher.acquire(context, lease)
            verify.assert_not_called()
            context.checkpoint.assert_not_called()
    control.submit_catalogue.assert_called_once()


def test_queue_blocks_existing_recordings_and_uses_one_durable_job() -> None:
    sessions = MagicMock()
    session = sessions.begin.return_value.__enter__.return_value
    session.get.return_value = Mock(status="ACTIVE", role="OWNER", deleted_at=None)
    session.execute.return_value.scalar_one_or_none.return_value = uuid4()
    queue = PersonalReleaseQueue(sessions, OWNER)
    cache = MagicMock()
    queue.cache = cache
    item = track()
    cache.available_recordings.return_value = {str(RECORDING): "present"}
    assert queue.enqueue([item], NOW) == 0
    cache.available_recordings.return_value = {}
    session.scalars.return_value = [str(RECORDING)]
    assert queue.enqueue([item], NOW) == 0
    session.scalars.return_value = []
    assert queue.enqueue([item, item], NOW) == 1
    inserted = session.execute.call_args.args[1]
    assert inserted["job_type"] == PERSONAL_RELEASE_JOB.job_type
    assert inserted["user_id"] == OWNER and inserted["priority"] == 3
    assert inserted["payload"]["track"]["recording_mbid"] == str(RECORDING)


def lease_for(item: AgentRecording) -> JobLease:
    return JobLease(
        LeaseFence(uuid4(), "fixture", 1),
        PERSONAL_RELEASE_JOB,
        OWNER,
        3,
        {
            "artist_mbid": str(MEMBER.artist_mbid),
            "subscription": str(MEMBER.subscription_id),
            "day": DAY,
            "release_mbid": str(RELEASE),
            "track": item.model_dump(mode="json"),
        },
        None,
        NOW + timedelta(minutes=1),
        None,
    )


@pytest.mark.parametrize(
    "case", ["present", "removed", "revoked", "foreign", "partial", "resumed", "ok"]
)
def test_worker_rechecks_owner_rights_audience_vault_and_receipt(tmp_path: Path, case: str) -> None:
    watcher, queue, agent = make_watcher(tmp_path)
    lease = lease_for(track().item)
    context = Mock(fence=lease.fence)
    agent.acquire.return_value = Mock(recording=RECORDING, provider="jamendo")
    if case == "present":
        queue.present.return_value = True
    if case == "removed":
        queue.member.return_value = None
    if case == "revoked":
        agent.available.return_value = False
    if case == "foreign":
        agent.owner = uuid4()
    if case == "partial":
        lease.payload["day"] = "2026-12"
    if case == "resumed":
        queue.present.return_value = True
        agent.submitted.return_value = True
    if case in {"foreign", "revoked"}:
        with pytest.raises(TerminalJobError if case == "foreign" else RetryableJobError):
            watcher.acquire(context, lease)
    else:
        watcher.acquire(context, lease)
    if case in {"ok", "resumed"}:
        agent.acquire.assert_called_once()
        assert context.checkpoint.call_args.args[0]["result"] == "PUBLISHED"
    else:
        agent.acquire.assert_not_called()
    if case in {"removed", "partial"}:
        agent.cancel.assert_called_once()


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
@pytest.mark.parametrize("condition", ["published", "offline", "catalog_disabled", "missing_date"])
def test_bridge_refreshes_d01_then_hands_only_verified_metadata_to_queue(
    transport: Mock, tmp_path: Path, condition: str
) -> None:
    watcher, queue, _ = make_watcher(tmp_path)
    queue.cache.saved.return_value = None
    queue.cache.update.side_effect = lambda key, refresh, **kw: refresh(None)
    queue.catalog_enabled.return_value = condition != "catalog_disabled"
    watcher.catalog.index = Mock()
    watcher.catalog.index.supplement.return_value = {"external_releases": []}

    def metadata(url: str) -> dict[str, Any]:
        if condition == "offline":
            raise ReleaseSourceError("network_unavailable")
        if "recording?" in url:
            return {"recordings": [], "recording-count": 0}
        if "release?" in url:
            row = document()
            if condition == "missing_date":
                row["date"] = "2026-12"
            return {"releases": [row], "release-count": 1}
        if str(RELEASE) in url:
            return document()
        raise AssertionError("Unexpected provider call")

    transport.return_value.json.side_effect = metadata
    assert watcher.scan(Event()) == int(condition == "published")
    report = json.loads(watcher.report.read_text())
    if condition == "offline":
        assert report["errors"] == 1
        assert report["error_codes"] == {"network_unavailable": 1}
        assert report["next_scan_at"] == (NOW + timedelta(minutes=15)).isoformat()
    if condition == "published":
        [selected] = queue.enqueue.call_args.args[0]
        assert selected.item.recording_mbid == RECORDING
        assert selected.release == RELEASE
        assert selected.artist == MEMBER.artist_mbid
        assert watcher.catalog.index.supplement.call_count == 1
    else:
        queue.enqueue.assert_not_called()


@pytest.mark.parametrize("status", [429, 503])
def test_http_response_is_counted_once_and_host_cooldowns_separately(
    tmp_path: Path, status: int
) -> None:
    watcher, queue, _ = make_watcher(tmp_path)
    queue.audience.return_value = tuple(
        ReleaseAudienceMember(uuid4(), uuid4(), NOW, False) for _ in range(3)
    )
    queue.cache.saved.return_value = None
    stop = Mock(spec_set=Event)
    stop.is_set.return_value = stop.wait.return_value = False
    handle = Mock(return_value=httpx2.Response(status, headers={"Retry-After": "90"}))
    client = PublicReleaseHttp(
        client=httpx2.Client(transport=httpx2.MockTransport(handle)),
        clock=lambda: 0.0,
        sleep=lambda _: None,
    )
    with patch(
        "autplay.application.personal_release_watcher.PublicReleaseHttp", return_value=client
    ):
        assert watcher.scan(stop) == 0
    handle.assert_called_once()
    report = json.loads(watcher.report.read_text())
    assert report["error_codes"] == {f"http_{status}": 1, f"host_cooldown_{status}": 2}
    assert report["errors"] == 3 and report["checked"] == 0
    assert report["next_scan_at"] == (NOW + timedelta(minutes=15)).isoformat()
    queue.enqueue.assert_not_called()


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
def test_artist_cooldown_never_calls_transport(transport: Mock, tmp_path: Path) -> None:
    watcher, queue, _ = make_watcher(tmp_path)
    retry = NOW + timedelta(minutes=1)
    queue.cache.saved.return_value = ({"retry_at": retry.isoformat()}, NOW)
    assert watcher.scan(Event()) == 0
    transport.return_value.json.assert_not_called()
    assert json.loads(watcher.report.read_text())["error_codes"] == {
        "personal_catalogue_cooldown": 1
    }


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
def test_cooldown_expires_during_scan_without_moving_schedule(
    transport: Mock, tmp_path: Path
) -> None:
    watcher, queue, _ = make_watcher(tmp_path)
    queue.audience.return_value = (MEMBER, ReleaseAudienceMember(uuid4(), uuid4(), NOW, False))
    retry = NOW + timedelta(seconds=5)
    queue.cache.saved.return_value = ({"retry_at": retry.isoformat()}, NOW)
    stop = Mock(spec_set=Event)
    stop.is_set.return_value = False
    clock = [NOW]
    watcher.clock = lambda: clock[0]

    def wait(_: float) -> bool:
        clock[0] += timedelta(seconds=3)
        return False

    stop.wait.side_effect = wait
    transport.return_value.json.side_effect = ReleaseSourceError("network_unavailable")
    assert watcher.scan(stop) == 0
    transport.return_value.json.assert_called_once()
    report = json.loads(watcher.report.read_text())
    assert report["error_codes"] == {"personal_catalogue_cooldown": 1, "network_unavailable": 1}
    assert report["scanned_at"] == NOW.isoformat()
    assert report["next_scan_at"] == (NOW + timedelta(minutes=15)).isoformat()
    queue.enqueue.assert_not_called()


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
def test_report_never_serializes_untrusted_codes_or_details(
    transport: Mock, tmp_path: Path
) -> None:
    watcher, queue, _ = make_watcher(tmp_path)
    secret = f"https://catalogue.invalid/{MEMBER.artist_mbid}?key=private"
    outcomes = [
        MetadataProviderError(secret),
        MetadataProviderError("metadata_response_invalid"),
        ReleaseSourceError(secret),
        SQLAlchemyError(secret),
        OSError(secret),
        KeyError(secret),
        TypeError(secret),
        ValueError(secret),
        None,
    ]
    watcher.catalog = Mock()
    watcher.catalog.check.side_effect = outcomes
    queue.audience.return_value = (MEMBER,) * len(outcomes)
    stop = Mock(spec_set=Event)
    stop.is_set.return_value = stop.wait.return_value = False
    assert watcher.scan(stop) == 0
    raw = watcher.report.read_text()
    assert len(raw) < 4096 and "private" not in raw and str(MEMBER.artist_mbid) not in raw
    report = json.loads(raw)
    assert report["error_codes"] == {
        "metadata_error": 1,
        "metadata_response_invalid": 1,
        "source_error": 1,
        "database_error": 1,
        "io_error": 1,
        "invalid_data": 3,
    }
    assert report["errors"] == sum(report["error_codes"].values()) == 8
    assert report["checked"] == 1 and report["next_scan_at"] == (NOW + INTERVAL).isoformat()
    assert "weekly_error" not in report
    transport.return_value.close.assert_called_once()


@patch("autplay.application.personal_release_watcher.PublicReleaseHttp")
@patch("autplay.application.personal_release_watcher.cache_weekly_releases")
@pytest.mark.parametrize("outcome", ["weekly", "offline", "stopped"])
def test_metadata_scan_uses_configured_route_and_never_queues_weekly_cards(
    fallback: Mock, transport: Mock, tmp_path: Path, outcome: str
) -> None:
    watcher, queue, agent = make_watcher(tmp_path)
    watcher.agent = None
    watcher.catalog = Mock()
    stop = Event()
    if outcome == "stopped":
        watcher.catalog.check.side_effect = lambda *_: stop.set()
    elif outcome == "weekly":
        watcher.catalog.check.side_effect = ReleaseSourceError("temporarily_unavailable")
        fallback.return_value = 2
    else:
        fallback.side_effect = ReleaseSourceError("network_unavailable")
    assert watcher.scan(stop) == (None if outcome == "stopped" else 0)
    assert transport.call_args.kwargs["use_metadata_proxy"] is True
    transport.return_value.close.assert_called_once()
    queue.enqueue.assert_not_called()
    agent.available.assert_not_called()
    assert watcher.catalog.check.call_args.args[3] is None
    if outcome == "stopped":
        fallback.assert_not_called()
        assert not watcher.report.exists()
        return
    fallback.assert_called_once_with(queue.cache, transport.return_value, (MEMBER,), NOW)
    report = json.loads(watcher.report.read_text())
    assert report["weekly_cards"] == (2 if outcome == "weekly" else 0)
    assert report["checked"] == int(outcome == "offline")
    if outcome == "offline":
        assert report["weekly_error"] == "network_unavailable"
        assert report["error_codes"] == {} and report["errors"] == 0
        assert report["next_scan_at"] == (NOW + INTERVAL).isoformat()
    else:
        assert "weekly_error" not in report
        assert report["error_codes"] == {"http_503": 1}
    assert report["queued"] == 0 and not report["vault"]


@patch("autplay.adapters.release_source_http.httpx2.Client")
@patch("autplay.adapters.release_source_http.load_api_settings")
def test_proxy_only_applies_to_the_personal_metadata_client(settings: Mock, client: Mock) -> None:
    route = "http://catalogue.test:8080"
    settings.return_value.metadata_proxy.get_secret_value.return_value = route
    PublicReleaseHttp().close()
    settings.assert_not_called()
    assert client.call_args.kwargs["proxy"] is None
    PublicReleaseHttp(use_metadata_proxy=True).close()
    settings.assert_called_once_with()
    assert client.call_args.kwargs["proxy"] == route
    assert client.call_args.kwargs["trust_env"] is False
    assert client.call_args.kwargs["follow_redirects"] is False


def test_read_recent_editions_beyond_the_visible_strip() -> None:
    extra = uuid4()
    assert recent_editions(
        {
            "recent_editions": {str(RELEASE): DAY, str(extra): DAY, "bad": DAY},
            "latest": [{"release_id": str(RELEASE), "release_date": DAY}],
        },
        {},
        MEMBER,
        NOW.date(),
    ) == {RELEASE: NOW.date() - timedelta(days=1), extra: NOW.date() - timedelta(days=1)}

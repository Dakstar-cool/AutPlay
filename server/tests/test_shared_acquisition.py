"""Synthetic fixtures only. No provider network calls or live operator credentials."""

import json
import time
from dataclasses import replace
from datetime import UTC, datetime, timedelta
from pathlib import Path
from unittest.mock import MagicMock, Mock, patch
from uuid import uuid4

import pytest
from autplay.adapters.popular_release_sources import ReleaseScan
from autplay.application.acquisition_control import DIRECT_HTTP_SOURCES, AcquisitionControlService
from autplay.application.internet_music import INTERNET_ACQUIRE_JOB
from autplay.application.job_worker import JobHandler, JobResourceWait
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.playlist_vault import PLAYLIST_TRACK, PlaylistVaultHandler
from autplay.application.popular_releases import (
    POPULAR_RELEASE_JOB,
    PopularReleaseHandler,
    PopularReleaseWatcher,
)
from autplay.application.shared_acquisition import (
    AgentRecording,
    PublishedRecording,
    SharedAcquisition,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.jobs import JobLease, LeaseFence, RetryableJobError, TerminalJobError
from autplay.domain.popular_releases import ReleaseSignal, ReleaseTrack
from autplay.entrypoints.check_acquisition_agent import ROLLOUT_SOURCES, main
from autplay.entrypoints.music_worker import MusicSourceRouter

SOURCES = (*ROLLOUT_SOURCES, "yandex", *DIRECT_HTTP_SOURCES)


def heartbeat(tmp_path: Path, **fields: object) -> None:
    data = dict(
        schema_version=1,
        last_seen_unix=time.time(),
        catalogue_version=1,
        catalogue_cancel_version=1,
        catalogue_execution_version=1,
        sources=SOURCES,
        shared_acquisition_version=1,
        authorized_sources=fields.get("sources", SOURCES),
    )
    data.update(fields)
    if "direct_http_sources" not in fields:
        names = data["sources"]
        if isinstance(names, (list, tuple)):
            data["direct_http_sources"] = [s for s in DIRECT_HTTP_SOURCES if s in names]
    (tmp_path / "agent.json").write_text(json.dumps(data))


def test_read_only_preflight(
    tmp_path: Path, capsys: pytest.CaptureFixture[str], monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("AUTPLAY_CATALOGUE_ACQUISITION_OWNER_ID", str(uuid4()))
    args = ["--root", str(tmp_path)]
    assert main(args) == 1
    assert not list(tmp_path.iterdir())
    heartbeat(tmp_path, catalogue_execution_version=None, catalogue_cancel_version=None)
    assert main(args) == 1
    failure = json.loads(capsys.readouterr().out.splitlines()[-1])
    assert failure["missing_capabilities"] == [
        "catalogue_execution_version",
        "catalogue_cancel_version",
    ]
    for fields in (
        {"sources": ["hitmo", "hitmo"]},
        {"catalogue_version": True},
        {"last_seen_unix": time.time() - 50},
        {"sources": ["unknown"]},
    ):
        heartbeat(tmp_path, **fields)
        assert not AcquisitionControlService.catalogue_status(tmp_path).ready
    heartbeat(tmp_path, sources=ROLLOUT_SOURCES)
    assert main(args) == 0 and main([*args, "--require-yandex"]) == 1
    heartbeat(tmp_path)
    assert main([*args, "--require-yandex"]) == 0
    assert [p.name for p in tmp_path.iterdir()] == ["agent.json"]


def fixture(tmp_path: Path) -> tuple[Principal, SharedAcquisition]:
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    heartbeat(tmp_path)
    return actor, SharedAcquisition(tmp_path, actor.user_id, Mock())


@pytest.mark.parametrize("source", SOURCES)
@pytest.mark.parametrize("route", ["phone", "playlist", "playlist_missing_duration", "release"])
def test_one_exact_pass_per_route(tmp_path: Path, source: str, route: str) -> None:
    actor, agent = fixture(tmp_path)
    song = AgentRecording(
        artist="Artist",
        title="Song",
        duration_ms=180000,
        recording_mbid=uuid4() if route == "release" else None,
    )
    heartbeat(tmp_path, sources=[source])
    now = datetime.now(UTC)
    which = {
        "phone": INTERNET_ACQUIRE_JOB,
        "playlist": PLAYLIST_TRACK,
        "playlist_missing_duration": PLAYLIST_TRACK,
        "release": POPULAR_RELEASE_JOB,
    }
    lease = JobLease(
        LeaseFence(uuid4(), "fixture", 1),
        which[route],
        actor.user_id,
        2,
        {},
        None,
        now + timedelta(minutes=1),
        None,
    )
    context = Mock(fence=lease.fence)
    context.defer_for_agent.side_effect = JobResourceWait()
    native = Mock(side_effect=AssertionError("unexpected provider"))
    published = PublishedRecording(uuid4(), uuid4(), uuid4(), source)
    handler: JobHandler
    if route == "phone":
        lease.payload.update(agent=True, acquisition_id=str(uuid4()))
        repository = Mock()
        repository.agent_selection.return_value = (
            actor,
            agent.candidates(actor, [song.model_dump()])[0],
        )
        handler = MusicSourceRouter(native, repository, agent)
    elif route.startswith("playlist"):
        lease.payload.update(ref=str(uuid4()), playlist=str(uuid4()))
        sessions = MagicMock()
        session = sessions.return_value.__enter__.return_value
        session.execute.return_value.mappings.return_value.first.return_value = {
            "artist": "Artist",
            "title": "Song",
            "duration": None if route == "playlist_missing_duration" else 180000,
            "recording": None,
        }
        transaction = sessions.begin.return_value.__enter__.return_value
        transaction.execute.return_value.first.return_value = None
        metadata = (
            Mock(return_value=[song.model_dump()])
            if route == "playlist_missing_duration"
            else native
        )
        handler = PlaylistVaultHandler(
            sessions, metadata, native, agent=agent, authorize=lambda: actor
        )
    else:
        track = ReleaseTrack(
            "Artist",
            "Song",
            "apple:1",
            (ReleaseSignal("apple", "apple", rank=1),),
            first_released_on=now.date(),
            duration_ms=180000,
            recording_mbid=str(song.request_id),
        )
        config = tmp_path / "settings.toml"
        config.write_text("[popular_releases]\nauto_download=true\n")
        queue = Mock()
        queue.enqueue.return_value = {track.key: "queued"}
        monitor = PopularReleaseWatcher(
            config,
            tmp_path / "scan/report.json",
            queue,
            lambda: actor,
            scan=lambda *_: ReleaseScan([track], {"apple": {"state": "ok", "observed": 1}}),
            agent=agent,
        )
        monitor.tick(now=now)
        (approved,) = queue.enqueue.call_args.args[0]
        assert approved.agent_route and not approved.verified_youtube_ids
        lease.payload["track"] = approved.document()
        handler = PopularReleaseHandler(
            owner=actor.user_id,
            search=native,
            acquire=native,
            present=lambda _: False,
            authorize=lambda: actor,
            enabled=lambda: True,
            agent=agent,
        )
    with (
        patch("autplay.application.playlist_vault.catalog_match", return_value=None),
        patch.object(agent, "_published", return_value=published) as resolve,
        patch("autplay.application.sync._acquire_sync_owner_publish_lock"),
    ):
        for _ in range(2):
            with pytest.raises(JobResourceWait):
                handler(context, lease)
            if route.startswith("playlist"):
                lease = replace(lease, checkpoint=context.checkpoint.call_args.args[0])
        resolve.assert_not_called()
        (command,) = (tmp_path / "requests").glob("*.json")
        assert json.loads(command.read_bytes())["schema_version"] == 2
        status = json.loads((tmp_path / "status" / command.name).read_bytes())
        assert status["shared_sources"] == [source]
        payload = (tmp_path / "playlists" / command.with_suffix(".txt").name).read_text()
        assert payload.splitlines()[1] == song.track().line() + "\t" + (
            str(song.recording_mbid) if song.recording_mbid else ""
        )
        result = tmp_path / "catalogue-results" / command.name
        result.write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "finished_unix": time.time(),
                    "receipts": {
                        str(song.request_id): dict(
                            provider=source,
                            sha256="a" * 64,
                            artist="Artist",
                            title="Song",
                            duration_ms=180000,
                        )
                    },
                }
            )
        )
        handler(context, lease)
        resolve.assert_called_once_with(song, bytes.fromhex("a" * 64), source)
    native.assert_not_called()
    if route == "playlist_missing_duration":
        metadata.assert_called_once()
    if route == "release":
        assert context.checkpoint.call_args.args[0]["provider"] == source
    if route == "phone":
        assert repository.agent_selection.call_args.kwargs["published"] == (
            published.ref,
            published.variant,
        )


def test_shared_recording_uses_only_declared_active_sources_and_keeps_original_scope(
    tmp_path: Path,
) -> None:
    actor, agent = fixture(tmp_path)
    providers = ["jamendo", "bandcamp", "yandex"]
    heartbeat(tmp_path, sources=providers, authorized_sources=[])
    item = AgentRecording(artist="Artist", title="Song", duration_ms=180000, recording_mbid=uuid4())
    context = Mock(fence=LeaseFence(uuid4(), "fixture", 1))
    context.defer_for_agent.side_effect = JobResourceWait()
    assert not agent.available(actor)
    with pytest.raises(TerminalJobError, match="agent_source_not_authorized"):
        agent.acquire(actor, context, item, waits=0)
    assert not list((tmp_path / "requests").glob("*.json"))
    heartbeat(tmp_path, sources=providers, authorized_sources=["bandcamp"])
    assert agent.available(actor)
    with pytest.raises(JobResourceWait):
        agent.acquire(actor, context, item, waits=0)
    (status,) = (tmp_path / "status").glob("*.json")
    assert json.loads(status.read_bytes())["shared_sources"] == ["bandcamp"]
    heartbeat(tmp_path, sources=providers, authorized_sources=["bandcamp", "yandex"])
    with pytest.raises(JobResourceWait):
        agent.acquire(actor, context, item, waits=1)
    assert json.loads(status.read_bytes())["shared_sources"] == ["bandcamp"]
    heartbeat(tmp_path, sources=providers, authorized_sources=["yandex"])
    with (
        patch.object(agent, "cancel") as cancel,
        pytest.raises(TerminalJobError, match="agent_source_not_authorized"),
    ):
        agent.acquire(actor, context, item, waits=2)
    cancel.assert_called_once()


def test_scope_and_strict_matching(tmp_path: Path) -> None:
    actor, agent = fixture(tmp_path)
    item = AgentRecording(artist="Artist", title="Song", duration_ms=180000)
    rows = [item.model_dump(), item.model_dump()]
    assert agent.candidates(actor, rows) == [item.candidate()]
    assert not agent.candidates(replace(actor, user_id=uuid4()), rows)
    assert not agent.candidates(replace(actor, role=AccountRole.USER), rows)
    for invalid in [None, True, 0, "180000"]:
        assert not AgentRecording.from_metadata("Artist", "Song", invalid)
    assert not AgentRecording.from_metadata("Artist", "Song (live)", 180000)
    assert not AgentRecording.from_metadata("Artist", "Song", 180000, mbid="bad")
    assert not AgentRecording.from_metadata("Artist\tOther", "Song", 180000)
    assert not AgentRecording.from_candidate(dict(item.candidate(), title="Other"))
    context = Mock(fence=LeaseFence(uuid4(), "fixture", 1))
    for fields in ({"catalogue_execution_version": None}, {"shared_acquisition_version": True}):
        heartbeat(tmp_path, **fields)
        with pytest.raises(RetryableJobError):
            agent.acquire(actor, context, item, waits=0)
    for denied in [[], ["bad"], ["hitmo", "hitmo"], ["yandex"], None]:
        heartbeat(tmp_path, sources=["hitmo"], authorized_sources=denied)
        assert not agent.candidates(actor, rows)
        with pytest.raises(TerminalJobError, match="agent_source_not_authorized"):
            agent.acquire(actor, context, item, waits=0)
    assert not list((tmp_path / "requests").iterdir())


def test_preflight_observes_source_rights_without_printing_owner(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    actor, _ = fixture(tmp_path)
    args = ["--root", str(tmp_path)]
    monkeypatch.delenv("AUTPLAY_CATALOGUE_ACQUISITION_OWNER_ID", raising=False)
    assert main(args) == 1
    monkeypatch.setenv("AUTPLAY_CATALOGUE_ACQUISITION_OWNER_ID", str(actor.user_id))
    assert main(args) == 0
    heartbeat(tmp_path, authorized_sources=ROLLOUT_SOURCES[:-1])
    assert main(args) == 1
    output = capsys.readouterr().out
    assert str(actor.user_id) not in output
    assert json.loads(output.splitlines()[-1])["unauthorized_sources"] == ["bandcamp"]


def test_revoking_source_access_cancels_the_existing_pass_only_once(tmp_path: Path) -> None:
    actor, agent = fixture(tmp_path)
    item = AgentRecording(artist="Artist", title="Song", duration_ms=180000)
    context = Mock(fence=LeaseFence(uuid4(), "fixture", 1))
    context.defer_for_agent.side_effect = JobResourceWait()
    with pytest.raises(JobResourceWait):
        agent.acquire(actor, context, item, waits=0)
    heartbeat(tmp_path, authorized_sources=[])
    for _ in range(2):
        with pytest.raises(TerminalJobError, match="agent_source_not_authorized"):
            agent.acquire(actor, context, item, waits=1)
    commands = [json.loads(p.read_bytes()) for p in (tmp_path / "requests").glob("*.json")]
    assert sorted(c["action"] for c in commands) == ["cancel", "submit"]
    assert len({c["queue_id"] for c in commands}) == 1


@pytest.mark.parametrize("reason", ["inactive_source", "wrong_version", "unpublished", "missing"])
def test_no_false_success_from_receipt(tmp_path: Path, reason: str) -> None:
    actor, agent = fixture(tmp_path)
    item = AgentRecording(artist="Artist", title="Song", duration_ms=180000)
    heartbeat(tmp_path, sources=["hitmo"])
    context = Mock(fence=LeaseFence(uuid4(), "fixture", 1))
    context.defer_for_agent.side_effect = JobResourceWait()
    with pytest.raises(JobResourceWait):
        agent.acquire(actor, context, item, waits=0)
    (command,) = (tmp_path / "requests").glob("*.json")
    receipt = {
        "artist": "Artist",
        "title": "Song (live)" if reason == "wrong_version" else "Song",
        "duration_ms": 180000,
        "provider": "yandex" if reason == "inactive_source" else "hitmo",
        "sha256": "e" * 64,
    }
    (tmp_path / "catalogue-results" / command.name).write_text(
        json.dumps(
            {
                "schema_version": 1,
                "finished_unix": time.time(),
                "receipts": {} if reason == "missing" else {str(item.request_id): receipt},
            }
        )
    )
    with patch.object(agent, "_published", return_value=None) as verify:
        with pytest.raises(JobResourceWait if reason == "unpublished" else TerminalJobError):
            agent.acquire(actor, context, item, waits=1)
        assert verify.call_count == int(reason == "unpublished")


def test_recording_lookup_keeps_public_identity_and_filters_invalid_rows(tmp_path: Path) -> None:
    actor, agent = fixture(tmp_path)
    recording = uuid4()
    row = {
        "id": str(recording),
        "title": "Song",
        "artist-credit": [{"name": "Artist"}],
        "length": 180000,
    }
    read = Mock(
        return_value=json.dumps({"recordings": [row, dict(row, id="bad"), {}, None]}).encode()
    )
    discovery = MusicDiscoveryService(Mock(), read_public=read)
    candidates = discovery.recording_candidates(actor, "Artist & Song")
    [candidate] = agent.candidates(actor, candidates)
    item = AgentRecording.from_candidate(candidate)
    assert item and item.recording_mbid == recording and item.request_id == recording
    assert "musicbrainz.org/ws/2/recording/" in read.call_args.args[1]


def test_authorization_cannot_expand_after_submission(tmp_path: Path) -> None:
    actor, agent = fixture(tmp_path)
    item = AgentRecording(artist="Artist", title="Song", duration_ms=180000)
    context = Mock(fence=LeaseFence(uuid4(), "fixture", 1))
    context.defer_for_agent.side_effect = JobResourceWait()
    heartbeat(tmp_path, authorized_sources=["jamendo"])
    with pytest.raises(JobResourceWait):
        agent.acquire(actor, context, item, waits=0)
    heartbeat(tmp_path, authorized_sources=["soundcloud"])
    with pytest.raises(TerminalJobError, match="agent_source_not_authorized"):
        agent.acquire(actor, context, item, waits=1)
    commands = [json.loads(p.read_bytes()) for p in (tmp_path / "requests").glob("*.json")]
    assert sorted(c["action"] for c in commands) == ["cancel", "submit"]


def test_direct_http_source_requires_enablement_and_rights(
    tmp_path: Path, capsys: pytest.CaptureFixture[str], monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setenv("AUTPLAY_CATALOGUE_ACQUISITION_OWNER_ID", str(uuid4()))
    args = ["--root", str(tmp_path), "--require-source", "zvyki"]
    heartbeat(tmp_path, sources=ROLLOUT_SOURCES, declared_sources=(*ROLLOUT_SOURCES, "zvyki"))
    assert main(args) == 1
    assert json.loads(capsys.readouterr().out)["missing_sources"] == ["zvyki"]
    heartbeat(tmp_path, authorized_sources=ROLLOUT_SOURCES)
    assert main(args) == 1
    assert json.loads(capsys.readouterr().out)["unauthorized_sources"] == ["zvyki"]
    heartbeat(tmp_path)
    assert main(args) == 0
    assert set(json.loads(capsys.readouterr().out)["direct_http_sources"]) == set(
        DIRECT_HTTP_SOURCES
    )
    heartbeat(tmp_path, direct_http_sources=[])
    assert not AcquisitionControlService.catalogue_status(tmp_path).shared_ready

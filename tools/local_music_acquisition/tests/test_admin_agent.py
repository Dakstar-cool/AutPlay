from __future__ import annotations

import json
import os
import stat
from uuid import UUID, uuid4

import pytest

from local_music_acquisition.admin_agent import AcquisitionAgent
from local_music_acquisition.playlist import CATALOGUE_HEADER, SHARED_HEADER, parse_playlist
from local_music_acquisition.queue import enqueue
from local_music_acquisition.queue_store import exclusive_lock, write_json


def test_agent_reports_actual_queue_order_without_enabling_other_sources(tmp_path, monkeypatch):
    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    for key in ("HITMO", "YOUTUBE", "SOUNDCLOUD"):
        monkeypatch.setenv(f"ACQUISITION_ENABLE_{key}", "1")
    monkeypatch.setenv("ACQUISITION_JAMENDO_ID", "operator-file")
    launcher = tmp_path / "launcher"
    launcher.touch()
    args = (tmp_path / "control", tmp_path / "queues", tmp_path / "music", launcher)
    agent = AcquisitionAgent(*args)
    assert agent.enabled_sources == ("hitmo", "soundcloud", "jamendo", "yt_dlp")
    monkeypatch.delenv("ACQUISITION_ENABLE_SOUNDCLOUD")
    agent = AcquisitionAgent(*args)
    assert agent.enabled_sources == ("hitmo", "jamendo", "yt_dlp")
    assert agent.source_order == "round-robin"
    monkeypatch.setenv("ACQUISITION_SOURCE_ORDER", "ordered")
    agent = AcquisitionAgent(*args)
    assert agent.enabled_sources == ("jamendo", "hitmo", "yt_dlp")
    assert agent.launcher_environment["ACQUISITION_ENABLE_SOUNDCLOUD"] == "0"


def test_catalogue_result_is_published_only_after_persisted_retry_finishes(tmp_path, monkeypatch):
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    control, queues, output = (tmp_path / name for name in ("control", "queues", "music"))
    for folder in ("status", "handled", "requests", "playlists", "catalogue-results"):
        (control / folder).mkdir(parents=True, exist_ok=True)
    launcher = tmp_path / "launcher.sh"
    launcher.write_text("#!/bin/sh\n")
    queue_id = uuid4()
    root = queues / str(queue_id)
    name = f"{queue_id}.json"
    playlist = control / "playlists" / f"{queue_id}.txt"
    playlist.write_text(f"{CATALOGUE_HEADER}\n{uuid4()}\tArtist\tSong\tAlbum\t10000\n")
    enqueue(playlist, root, output)
    track_key = next(iter(json.loads((root / "queue.json").read_text())["jobs"]))
    track = root / "jobs" / f"{track_key}.json"
    write_json(track, {"state": "retry", "attempts": 1, "next_retry": 160})
    write_json(control / "handled" / name, {"action": "submit"})
    status_path = control / "status" / name
    write_json(
        status_path,
        {"catalogue": True, "workers": 2, "yt_dlp_concurrency": 1, "soundcloud_concurrency": 1},
    )
    now = 100.0
    monkeypatch.setattr("local_music_acquisition.admin_agent.time.time", lambda: now)
    result = control / "catalogue-results" / name

    worker = AcquisitionAgent(control, queues, output, launcher)
    worker._finish_catalogue_pass(queue_id, True)
    assert not result.exists()
    assert json.loads(status_path.read_text())["retry"] == 1

    restarted = AcquisitionAgent(control, queues, output, launcher)
    launches = []

    def launch(_arguments, **kwargs):
        launches.append(kwargs["env"]["ACQUISITION_CATALOGUE_QUEUE_ID"])
        return _Process()

    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", launch)
    restarted.tick()
    assert not launches
    now = 160.0
    write_json(root / "pause", {"paused": True})
    restarted.tick()
    assert not launches
    (root / "pause").unlink()
    restarted.tick()
    assert launches == [str(queue_id)]
    assert not result.exists()
    write_json(track, {"state": "not_found", "attempts": 2})
    restarted.process.returncode = 1
    restarted._finish_active()
    assert json.loads(result.read_text())["receipts"] == {}
    assert json.loads(status_path.read_text())["state"] == "finished"


def test_catalogue_cancel_waits_for_exit_and_blocks_spooled_restart(tmp_path, monkeypatch):
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    control, queues, output = (tmp_path / name for name in ("control", "queues", "music"))
    for folder in ("status", "handled", "requests", "playlists", "catalogue-results"):
        (control / folder).mkdir(parents=True, exist_ok=True)
    launcher = tmp_path / "launcher.sh"
    launcher.write_text("#!/bin/sh\n")
    identity = uuid4()
    status = control / "status" / f"{identity}.json"
    write_json(status, {"catalogue": True, "state": "running"})
    worker = AcquisitionAgent(control, queues, output, launcher)
    worker.active_id = identity
    process = _Process()
    worker.process = process

    def send(action):
        command = control / "requests" / f"{uuid4()}.json"
        write_json(command, {"action": action, "queue_id": str(identity), "schema_version": 1})

    send("cancel")
    worker.tick()
    assert json.loads(status.read_text())["state"] == "cancelling"
    assert (queues / str(identity) / "pause").is_file()
    process.returncode = 0
    worker.tick()
    assert json.loads(status.read_text())["state"] == "cancelled"
    assert json.loads((control / "agent.json").read_text())["catalogue_cancel_version"] == 1
    restarted = AcquisitionAgent(control, queues, output, launcher)
    monkeypatch.setattr(restarted, "_start", lambda *_: pytest.fail("cancelled queue restarted"))
    for action in ("resume", "retry", "submit", "cancel"):
        send(action)
    restarted.tick()
    assert json.loads(status.read_text())["state"] == "cancelled"
    assert not list((control / "requests").iterdir())


def test_cancel_before_submit_and_orphan_lock(tmp_path, monkeypatch):
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    launcher = tmp_path / "test.sh"
    launcher.write_text("#!/bin/sh\n")
    control = tmp_path / "control"
    queues = tmp_path / "queues"
    agent = AcquisitionAgent(control, queues, tmp_path / "output", launcher)
    monkeypatch.setattr(agent, "_start", lambda *_: pytest.fail("launched after cancellation"))
    for folder in ("status", "handled", "requests", "playlists", "catalogue-results"):
        (control / folder).mkdir(parents=True, exist_ok=True)
    identity = uuid4()
    status = control / "status" / f"{identity}.json"
    write_json(status, {"catalogue": True, "state": "queued"})
    for action in ("submit", "cancel"):
        path = control / "requests" / f"{uuid4()}.json"
        write_json(path, {"schema_version": 1, "action": action, "queue_id": str(identity)})
        if action == "submit":
            os.utime(path, (100, 100))
    with exclusive_lock(queues / str(identity) / "queue.lock"):
        agent.tick()
        assert json.loads(status.read_text())["state"] == "cancelling"
    agent.tick()
    assert json.loads(status.read_text())["state"] == "cancelled"
    assert not list((control / "requests").iterdir())


def test_agent_requires_explicit_operator_source_policy(tmp_path, monkeypatch) -> None:
    for provider in ("HITMO", "YOUTUBE", "SOUNDCLOUD", "BANDCAMP"):
        monkeypatch.delenv(f"ACQUISITION_ENABLE_{provider}", raising=False)
    monkeypatch.delenv("ACQUISITION_JAMENDO_ID", raising=False)
    monkeypatch.delenv("ACQUISITION_YANDEX_TOKEN", raising=False)
    launcher = tmp_path / "run-queue.sh"
    launcher.write_text("#!/bin/sh\n")
    with pytest.raises(ValueError, match="acquisition_agent_source_policy_missing"):
        AcquisitionAgent(tmp_path / "control", tmp_path / "queues", tmp_path / "music", launcher)
    token = tmp_path / "yandex-token"
    token.write_text("private")
    monkeypatch.setenv("ACQUISITION_YANDEX_TOKEN", str(token))
    agent = AcquisitionAgent(
        tmp_path / "control", tmp_path / "queues", tmp_path / "music", launcher
    )
    assert agent.enabled_sources == ("yandex",)


def test_agent_applies_bounded_concurrency_without_launching(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    control = tmp_path / "control"
    for name in ("requests", "playlists", "status"):
        (control / name).mkdir(parents=True)
    launcher = tmp_path / "run-queue.sh"
    launcher.write_text("#!/bin/sh\n")
    queue_id = uuid4()
    (control / "status" / f"{queue_id}.json").write_text(
        json.dumps(
            {
                "state": "queued",
                "requested": 0,
                "paused": False,
                "workers": 2,
                "yt_dlp_concurrency": 1,
                "soundcloud_concurrency": 1,
                **dict.fromkeys(
                    (
                        "pending",
                        "running",
                        "retry",
                        "downloaded",
                        "not_found",
                        "failed",
                        "needs_review",
                    ),
                    0,
                ),
            }
        )
    )
    command_id = uuid4()
    (control / "requests" / f"{command_id}.json").write_text(
        json.dumps(
            {
                "schema_version": 1,
                "action": "configure",
                "queue_id": str(queue_id),
                "workers": 4,
                "yt_dlp_concurrency": 2,
                "soundcloud_concurrency": 2,
            }
        )
    )
    AcquisitionAgent(control, tmp_path / "queues", tmp_path / "music", launcher).tick()
    status = json.loads((control / "status" / f"{queue_id}.json").read_text())
    assert (status["workers"], status["yt_dlp_concurrency"], status["soundcloud_concurrency"]) == (
        4,
        2,
        2,
    )


class _Process:
    returncode: int | None = None

    def poll(self) -> int | None:
        return self.returncode


@pytest.mark.parametrize(
    "authorized", ["hitmo", "jamendo", "soundcloud", "yt_dlp", "bandcamp", "yandex", ""]
)
def test_shared_pass_uses_only_operator_authorized_sources(tmp_path, monkeypatch, authorized):
    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    flags = {
        "hitmo": "HITMO",
        "yt_dlp": "YOUTUBE",
        "soundcloud": "SOUNDCLOUD",
        "bandcamp": "BANDCAMP",
    }
    for flag in flags.values():
        monkeypatch.setenv(f"ACQUISITION_ENABLE_{flag}", "1")
    monkeypatch.setenv("ACQUISITION_JAMENDO_ID", "operator-file")
    monkeypatch.setenv("ACQUISITION_YANDEX_TOKEN", "operator-file")
    monkeypatch.setenv("ACQUISITION_SOUNDCLOUD_CLIENT_ID", "operator-file")
    if authorized:
        monkeypatch.setenv("ACQUISITION_AUTHORIZED_SOURCES", authorized)
    control = tmp_path / "control"
    for folder in ("status", "handled", "requests", "playlists", "catalogue-results"):
        (control / folder).mkdir(parents=True)
    launcher = tmp_path / "launcher"
    launcher.touch()
    worker = AcquisitionAgent(control, tmp_path / "queues", tmp_path / "music", launcher)
    launches = []

    def launch(_arguments, **kwargs):
        launches.append(kwargs["env"])
        return _Process()

    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", launch)
    queue, request = uuid4(), uuid4()
    options = dict(workers=2, yt_dlp_concurrency=1, soundcloud_concurrency=1)
    write_json(
        control / "status" / f"{queue}.json",
        dict(options, catalogue=True, shared_sources=list(worker.enabled_sources)),
    )
    write_json(
        control / "requests" / f"{queue}.json",
        dict(options, schema_version=2, queue_id=str(queue), action="submit"),
    )
    playlist = control / "playlists" / f"{queue}.txt"
    playlist.write_bytes(f"{SHARED_HEADER}\n{request}\tArtist\tSong\t\t180000\t\n".encode())
    worker.tick()
    state = json.loads((control / "agent.json").read_bytes())
    assert state["shared_acquisition_version"] == 1
    assert state["authorized_sources"] == ([authorized] if authorized else [])
    if not authorized:
        assert not launches
        assert (worker.queues / str(queue) / "cancelled").exists()
        return
    (env,) = launches
    assert env["ACQUISITION_AUTHORIZED_SOURCES"] == authorized
    for name, flag in flags.items():
        assert env[f"ACQUISITION_ENABLE_{flag}"] == ("1" if name == authorized else "0")
    assert ("ACQUISITION_JAMENDO_ID" in env) == (authorized == "jamendo")
    assert ("ACQUISITION_YANDEX_TOKEN" in env) == (authorized == "yandex")
    assert ("ACQUISITION_SOUNDCLOUD_CLIENT_ID" in env) == (authorized == "soundcloud")
    root = worker.queues / str(queue)
    enqueue(playlist, root, worker.output, normalize=True)
    (job,) = json.loads((root / "queue.json").read_bytes())["jobs"].values()
    assert job["request_id"] == str(request)
    assert job["expected_duration_seconds"] == 180
    assert "catalogue_id" not in job


def test_shared_request_keeps_musicbrainz_identity_separate():
    request, recording = uuid4(), uuid4()
    payload = f"{SHARED_HEADER}\n{request}\tArtist\tSong\tAlbum\t180000\t{recording}\n"
    (item,) = parse_playlist(payload.encode()).rows
    assert item.pass_id == str(request)
    assert item.catalogue_id == str(recording)


def test_agent_uses_fixed_launcher_and_operator_paths(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    control = tmp_path / "control"
    for name in ("requests", "playlists", "status"):
        (control / name).mkdir(parents=True)
    launcher = tmp_path / "run-queue.sh"
    launcher.write_text("#!/bin/sh\n")
    queue_id = uuid4()
    (control / "playlists" / f"{queue_id}.txt").write_text("Artist\tSong\n")
    (control / "status" / f"{queue_id}.json").write_text(
        json.dumps(
            {
                "state": "queued",
                "requested": 0,
                "paused": False,
                "workers": 2,
                "yt_dlp_concurrency": 1,
                "soundcloud_concurrency": 2,
                **dict.fromkeys(
                    (
                        "pending",
                        "running",
                        "retry",
                        "downloaded",
                        "not_found",
                        "failed",
                        "needs_review",
                    ),
                    0,
                ),
            }
        )
    )
    (control / "requests" / f"{queue_id}.json").write_text(
        json.dumps(
            {
                "schema_version": 1,
                "action": "submit",
                "queue_id": str(queue_id),
                "workers": 2,
                "yt_dlp_concurrency": 1,
                "soundcloud_concurrency": 2,
            }
        )
    )
    calls: list[list[str]] = []
    environments: list[dict[str, str]] = []

    def start(arguments: list[str], **kwargs: object) -> _Process:
        calls.append(arguments)
        environment = kwargs["env"]
        assert isinstance(environment, dict)
        environments.append(environment)
        return _Process()

    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", start)
    agent = AcquisitionAgent(control, tmp_path / "queues", tmp_path / "music", launcher)
    agent.tick()
    assert calls == [
        [
            str(launcher),
            str(control / "playlists" / f"{queue_id}.txt"),
            str(tmp_path / "queues" / str(queue_id)),
            str(tmp_path / "music"),
            "--workers",
            "2",
            "--yt-dlp-concurrency",
            "1",
            "--soundcloud-concurrency",
            "2",
        ]
    ]
    assert environments[0]["ACQUISITION_ENABLE_HITMO"] == "1"
    assert environments[0]["ACQUISITION_ENABLE_YOUTUBE"] == "0"
    assert (control / "handled" / f"{queue_id}.json").is_file()
    assert json.loads((control / "status" / f"{queue_id}.json").read_text())["state"] == "running"
    assert json.loads((control / "agent.json").read_text())["active_queue"] == str(queue_id)
    assert json.loads((control / "agent.json").read_text())["sources"] == ["hitmo"]
    if os.name != "nt":
        assert stat.S_IMODE((control / "agent.json").stat().st_mode) == 0o660
    enqueue(
        control / "playlists" / f"{queue_id}.txt",
        tmp_path / "queues" / str(queue_id),
        tmp_path / "music",
    )
    write_json(
        tmp_path / "queues" / str(queue_id) / "runtime.json",
        {
            "providers": {
                "yt_dlp": {
                    "requests": 3,
                    "downloaded": 1,
                    "misses": 1,
                    "failures": 1,
                    "deferred": 0,
                    "circuit_open": True,
                    "private_url": "do-not-publish",
                },
                "unapproved": {"private_url": "do-not-publish"},
            },
        },
    )
    pause_id = uuid4()
    (control / "requests" / f"{pause_id}.json").write_text(
        json.dumps(
            {
                "schema_version": 1,
                "action": "pause",
                "queue_id": str(queue_id),
            }
        )
    )
    agent.tick()
    assert (tmp_path / "queues" / str(queue_id) / "pause").is_file()
    assert json.loads((control / "status" / f"{queue_id}.json").read_text())["paused"] is True
    published = (control / "status" / f"{queue_id}.json").read_text()
    assert "do-not-publish" not in published
    assert json.loads(published)["providers"]["yt_dlp"]["circuit_open"] is True
    another = uuid4()
    (control / "playlists" / f"{another}.txt").write_text("Artist\tOther\n")
    enqueue(
        control / "playlists" / f"{another}.txt",
        tmp_path / "queues" / str(another),
        tmp_path / "music",
    )
    (control / "status" / f"{another}.json").write_text(
        json.dumps(
            {
                "state": "queued",
                "requested": 1,
                "paused": False,
                "workers": 2,
                "yt_dlp_concurrency": 1,
                "soundcloud_concurrency": 1,
                **dict.fromkeys(
                    (
                        "pending",
                        "running",
                        "retry",
                        "downloaded",
                        "not_found",
                        "failed",
                        "needs_review",
                    ),
                    0,
                ),
            }
        )
    )
    run_request = uuid4()
    request_path = control / "requests" / f"{run_request}.json"
    request_path.write_text(
        json.dumps(
            {
                "schema_version": 1,
                "action": "run",
                "queue_id": str(another),
            }
        )
    )
    agent.tick()
    assert request_path.is_file() and len(calls) == 1


def test_agent_starts_submissions_in_arrival_order(tmp_path, monkeypatch) -> None:
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    control = tmp_path / "control"
    for name in ("requests", "playlists", "status"):
        (control / name).mkdir(parents=True)
    launcher = tmp_path / "run-queue.sh"
    launcher.write_text("#!/bin/sh\n")
    earlier = UUID("ffffffff-ffff-4fff-8fff-ffffffffffff")
    later = UUID("00000000-0000-4000-8000-000000000000")
    for index, queue_id in enumerate((earlier, later)):
        (control / "playlists" / f"{queue_id}.txt").write_text("Artist\tSong\n")
        (control / "status" / f"{queue_id}.json").write_text(
            json.dumps(
                {
                    "state": "queued",
                    "requested": 0,
                    "paused": False,
                    "workers": 2,
                    "yt_dlp_concurrency": 1,
                    "soundcloud_concurrency": 1,
                    **dict.fromkeys(
                        (
                            "pending",
                            "running",
                            "retry",
                            "downloaded",
                            "not_found",
                            "failed",
                            "needs_review",
                        ),
                        0,
                    ),
                }
            )
        )
        request = control / "requests" / f"{queue_id}.json"
        request.write_text(
            json.dumps(
                {
                    "schema_version": 1,
                    "action": "submit",
                    "queue_id": str(queue_id),
                    "workers": 2,
                    "yt_dlp_concurrency": 1,
                    "soundcloud_concurrency": 1,
                }
            )
        )
        timestamp = 1_000_000_000 + index * 1_000_000_000
        os.utime(request, ns=(timestamp, timestamp))

    started: list[str] = []

    def start(arguments: list[str], **_kwargs: object) -> _Process:
        started.append(arguments[1])
        return _Process()

    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", start)
    agent = AcquisitionAgent(control, tmp_path / "queues", tmp_path / "music", launcher)
    agent.tick()
    assert started == [str(control / "playlists" / f"{earlier}.txt")]
    assert (control / "requests" / f"{later}.json").is_file()


def test_catalogue_pause_waits_for_child_exit_and_orphan_lock(tmp_path, monkeypatch):
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    launcher = tmp_path / "launcher"
    launcher.touch()
    control, queues = tmp_path / "control", tmp_path / "queues"
    agent = AcquisitionAgent(control, queues, tmp_path / "audio", launcher)
    identity = uuid4()
    status = control / "status" / f"{identity}.json"
    write_json(status, {"catalogue": True, "state": "running"})
    queue = queues / str(identity)
    queue.mkdir()
    process = _Process()
    agent.active_id, agent.process = identity, process
    write_json(
        control / "requests" / f"{uuid4()}.json",
        {"schema_version": 1, "action": "pause", "queue_id": str(identity)},
    )
    agent.tick()
    assert (queue / "pause").is_file()
    assert json.loads(status.read_text())["state"] == "running"
    assert not json.loads(status.read_text()).get("paused")
    with exclusive_lock(queue / "queue.lock"):
        process.returncode = 75
        agent.tick()
        assert json.loads(status.read_text())["state"] == "running"
    agent.tick()
    paused = json.loads(status.read_text())
    assert paused["state"] == "paused" and paused["paused"] is True
    assert json.loads((control / "agent.json").read_text())["catalogue_execution_version"] == 1


def test_catalogue_restart_waits_for_previous_child_before_relaunch_or_result(
    tmp_path, monkeypatch
):
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    launcher = tmp_path / "launcher"
    launcher.touch()
    control, queues, output = (tmp_path / name for name in ("control", "queues", "audio"))
    agent = AcquisitionAgent(control, queues, output, launcher)
    identity = uuid4()
    name = f"{identity}.json"
    queue = queues / str(identity)
    status = control / "status" / name
    result = control / "catalogue-results" / name
    result.parent.mkdir()
    playlist = control / "playlists" / f"{identity}.txt"
    playlist.parent.mkdir()
    playlist.write_text(f"{CATALOGUE_HEADER}\n{uuid4()}\tArtist\tSong\tAlbum\t10000\n")
    enqueue(playlist, queue, output)
    track_key = next(iter(json.loads((queue / "queue.json").read_text())["jobs"]))
    job = queue / "jobs" / f"{track_key}.json"
    write_json(
        control / "requests" / name,
        {"schema_version": 1, "action": "submit", "queue_id": str(identity)},
    )
    write_json(status, {"catalogue": True, "state": "running"})
    monkeypatch.setattr(agent, "_start", lambda *_: pytest.fail("launched a duplicate child"))
    with exclusive_lock(queue / "queue.lock"):
        write_json(job, {"state": "running", "attempts": 1})
        agent.tick()
        assert (control / "handled" / name).is_file()
        write_json(job, {"state": "not_found", "attempts": 1})
        agent.tick()
        assert not result.exists()
        assert json.loads(status.read_text())["state"] == "running"
    agent.tick()
    assert json.loads(result.read_text())["receipts"] == {}
    assert json.loads(status.read_text())["state"] == "finished"

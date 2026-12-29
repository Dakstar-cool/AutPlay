"""Agent and launcher version transitions without Docker or external traffic."""

from __future__ import annotations

import os
from types import SimpleNamespace
from uuid import uuid4

import pytest

from local_music_acquisition import cli, network_budget
from local_music_acquisition.admin_agent import AcquisitionAgent
from local_music_acquisition.playlist import CATALOGUE_HEADER, SHARED_HEADER
from local_music_acquisition.queue_store import read_json, write_json


@pytest.fixture
def spool(tmp_path, monkeypatch):
    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    monkeypatch.setenv("ACQUISITION_AUTHORIZED_SOURCES", "hitmo")
    monkeypatch.setenv(network_budget.ENV, str(tmp_path / "budget"))
    launcher = tmp_path / "launcher"
    launcher.touch()
    control = tmp_path / "control"
    for folder in ("status", "requests", "playlists", "catalogue-results"):
        (control / folder).mkdir(parents=True)
    identity = uuid4()
    name = f"{identity}.json"
    options = dict(workers=2, yt_dlp_concurrency=1, soundcloud_concurrency=1)
    args = (control, tmp_path / "queues", tmp_path / "music", launcher)
    launches = []
    clock = [100.0]
    monkeypatch.setattr("local_music_acquisition.admin_agent.time.time", lambda: clock[0])

    def launch(argv, **kwargs):
        process = SimpleNamespace(returncode=None)
        process.poll = lambda: process.returncode
        launches.append((argv, kwargs["env"], process))
        return process

    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", launch)

    def submit(*, catalogue=True, shared=False):
        status = dict(options, state="queued", catalogue=catalogue)
        text = "Artist - Song\n"
        if shared:
            status["shared_sources"] = ["hitmo"]
            text = f"{SHARED_HEADER}\n{uuid4()}\tArtist\tSong\t\t180000\t\n"
        elif catalogue:
            text = f"{CATALOGUE_HEADER}\n{uuid4()}\tArtist\tSong\tAlbum\t180000\n"
        (control / "playlists" / f"{identity}.txt").write_text(text, encoding="utf-8")
        write_json(control / "status" / name, status)
        write_json(
            control / "requests" / name,
            dict(
                options, schema_version=2 if shared else 1, queue_id=str(identity), action="submit"
            ),
        )
        worker = AcquisitionAgent(*args)
        worker.tick()
        return worker

    def request(action):
        write_json(
            control / "requests" / f"{uuid4()}.json",
            dict(schema_version=1, queue_id=str(identity), action=action),
        )

    return SimpleNamespace(
        launches=launches,
        submit=submit,
        request=request,
        restart=lambda: AcquisitionAgent(*args),
        queue=args[1] / str(identity),
        now=clock,
        status=lambda: read_json(control / "status" / name),
        result=control / "catalogue-results" / name,
    )


@pytest.mark.parametrize("shared", [False, True])
def test_preflight_does_not_exhaust_catalogue_launch_budget(spool, shared):
    agent = spool.submit(shared=shared)
    for count in range(1, 5):
        assert len(spool.launches) == count
        argv, env, process = spool.launches[-1]
        assert "--require-network-budget-v1" in argv[4:]
        assert env[network_budget.ENV] == os.environ[network_budget.ENV]
        assert env[network_budget.ENV] not in argv
        process.returncode = 78
        agent.tick()
        status = spool.status()
        assert status["state"] == "queued"
        assert status["last_error"] == "network_budget_unavailable"
        assert status["catalogue_restart_at"] == spool.now[0] + 60
        assert not status.get("catalogue_launch_failures")
        assert not spool.result.exists()
        assert not (spool.queue / "queue.json").exists()
        agent = spool.restart()
        spool.now[0] += 59
        agent.tick()
        assert len(spool.launches) == count
        spool.now[0] += 1
        agent.tick()
    assert len(spool.launches) == 5
    assert spool.status()["state"] == "running"
    assert spool.status()["last_error"] is None


def test_legacy_launcher_dropping_env_is_rejected_by_current_cli(spool, monkeypatch, capsys):
    agent = spool.submit()
    argv, _env, process = spool.launches[0]
    monkeypatch.delenv(network_budget.ENV)
    # Model the forwarded argv of an older launcher. No Docker or provider is needed.
    process.returncode = cli.main(
        [
            argv[1],
            "--output-dir",
            argv[3],
            "--queue-dir",
            argv[2],
            "--disable-jamendo",
            "--disable-yt-dlp",
            *argv[4:],
        ]
    )
    assert process.returncode == 78
    assert "network_budget_unavailable" in capsys.readouterr().err
    agent.tick()
    assert not (spool.queue / "queue.json").exists()
    assert not spool.result.exists()
    assert spool.status()["state"] == "queued"


def test_shared_review_marker_survives_without_admitting_other_sources(spool, monkeypatch):
    worker = spool.submit(shared=True)
    (spool.queue / "queue.json").touch()
    reviews = {
        "deferred": {"needs_review": True},
        "wrong_source": {"provider": "jamendo", "needs_review": True},
        "accepted": {"provider": "hitmo"},
    }
    monkeypatch.setattr(
        "local_music_acquisition.admin_agent.catalogue_pass_receipts", lambda *a, **k: reviews
    )
    worker._complete_catalogue(worker.active_id)
    assert read_json(spool.result)["receipts"] == {
        "deferred": {"needs_review": True},
        "accepted": {"provider": "hitmo"},
    }


def test_rejected_handshake_requires_explicit_resume(spool):
    agent = spool.submit()
    argv, _env, process = spool.launches[0]
    # The preceding run-queue.sh forwards "$@" but never forwards the budget directory.
    assert "--require-network-budget-v1" in argv[4:]
    process.returncode = 2
    agent.tick()
    assert spool.status()["state"] == "paused"
    assert spool.status()["last_error"] == "network_budget_launch_failed"
    assert (spool.queue / "pause").is_file()
    restarted = spool.restart()
    spool.now[0] += 300
    restarted.tick()
    assert len(spool.launches) == 1
    assert not spool.result.exists()
    spool.request("resume")
    restarted.tick()
    assert len(spool.launches) == 2
    assert not (spool.queue / "pause").exists()
    assert spool.status()["last_error"] is None


@pytest.mark.parametrize("code", [2, 78])
def test_manual_run_after_local_failure_before_queue_creation(spool, code):
    agent = spool.submit(catalogue=False)
    argv, _env, process = spool.launches[0]
    assert "--require-network-budget-v1" in argv[4:]
    process.returncode = code
    agent.tick()
    assert spool.status()["state"] == "failed"
    assert not (spool.queue / "queue.json").exists()
    spool.request("run")
    agent.tick()
    assert len(spool.launches) == 2
    assert spool.status()["state"] == "running"


def test_cancellation_takes_precedence_over_budget_retry(spool):
    agent = spool.submit()
    spool.launches[0][-1].returncode = 78
    spool.request("cancel")
    agent.tick()
    spool.now[0] += 600
    agent.tick()
    assert spool.status()["state"] == "cancelled"
    assert not spool.result.exists()
    assert len(spool.launches) == 1


def test_disabled_budget_keeps_original_launch_failure_policy(spool, monkeypatch):
    monkeypatch.delenv(network_budget.ENV)
    agent = spool.submit()
    for _ in range(3):
        argv, _env, process = spool.launches[-1]
        assert "--require-network-budget-v1" not in argv
        process.returncode = 2
        agent.tick()
        spool.now[0] += 60
        agent.tick()
    assert spool.status()["catalogue_launch_failures"] == 3
    assert spool.status()["state"] == "failed"
    assert spool.result.exists()

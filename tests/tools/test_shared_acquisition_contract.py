"""Wire tests using the real Sona writer and agent reader. No audio or provider I/O."""

from __future__ import annotations

import json
import os
from pathlib import Path
from unittest.mock import Mock
from uuid import uuid4

import pytest


@pytest.mark.parametrize("release", [False, True])
@pytest.mark.parametrize("mode", ["normal", "revoke", "downgrade"])
def test_source_scope_survives_the_spool(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, release: bool, mode: str
) -> None:
    monkeypatch.syspath_prepend(
        str(Path(__file__).resolve().parents[2] / "tools/local_music_acquisition/src")
    )
    from autplay.application.acquisition_control import AcquisitionControlService
    from autplay.application.shared_acquisition import AgentRecording
    from autplay.domain.auth import AccountRole, Principal
    from local_music_acquisition.admin_agent import AcquisitionAgent
    from local_music_acquisition.queue import enqueue

    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    for name in ("HITMO", "YOUTUBE", "SOUNDCLOUD", "BANDCAMP"):
        monkeypatch.setenv("ACQUISITION_ENABLE_" + name, "1")
    monkeypatch.setenv("ACQUISITION_JAMENDO_ID", "operator-file")
    monkeypatch.setenv("ACQUISITION_AUTHORIZED_SOURCES", "jamendo,bandcamp")
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    control = tmp_path / "control"
    service = AcquisitionControlService(control, catalogue_owner=actor.user_id)
    launcher = tmp_path / "launcher"
    launcher.touch()
    args = (control, tmp_path / "queues", tmp_path / "output", launcher)
    worker = AcquisitionAgent(*args)
    spawn = Mock()
    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", spawn)
    worker.tick()
    assert service.catalogue_status(control).authorized_sources == ("jamendo", "bandcamp")
    queue = uuid4()
    song = AgentRecording(
        artist="Artist",
        title="Song",
        duration_ms=180000,
        recording_mbid=uuid4() if release else None,
    )
    assert service.submit_catalogue(
        actor, queue, [song.track()], shared=True, recording_mbid=song.recording_mbid
    )
    command = control / "requests" / f"{queue}.json"
    document = json.loads(command.read_bytes())
    assert document["schema_version"] == 2
    if mode == "downgrade":
        command.write_text(json.dumps({**document, "schema_version": 1}))
    monkeypatch.setenv(
        "ACQUISITION_AUTHORIZED_SOURCES", "hitmo" if mode == "revoke" else "jamendo,hitmo"
    )
    worker = AcquisitionAgent(*args)
    worker.tick()
    if mode == "downgrade":
        spawn.assert_not_called()
        assert (control / "rejected" / command.name).is_file()
        return
    if mode == "revoke":
        spawn.assert_not_called()
        assert service.catalogue_cancelled(actor, queue)
        return
    spawn.assert_called_once()
    assert spawn.call_args.args[0][-2:] == ["--source-order", "round-robin"]
    child = spawn.call_args.kwargs["env"]
    assert child["ACQUISITION_AUTHORIZED_SOURCES"] == "jamendo"
    assert child["ACQUISITION_ENABLE_HITMO"] == child["ACQUISITION_ENABLE_BANDCAMP"] == "0"
    playlist, root, output = map(Path, spawn.call_args.args[0][1:4])
    enqueue(playlist, root, output, normalize=True)
    (entry,) = json.loads((root / "queue.json").read_bytes())["jobs"].values()
    assert entry["request_id"] == str(song.request_id)
    assert entry.get("catalogue_id") == (str(song.recording_mbid) if release else None)
    assert entry["expected_duration_seconds"] == 180


@pytest.mark.parametrize("source", ["zvyki", "zvukofon", "lightaudio", "morsmusic"])
@pytest.mark.parametrize("scenario", ["enabled", "not_granted", "disabled", "revoked"])
def test_direct_http_source_negotiation(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, source: str, scenario: str
) -> None:
    monkeypatch.syspath_prepend(
        str(Path(__file__).resolve().parents[2] / "tools/local_music_acquisition/src")
    )
    from autplay.application.acquisition_control import AcquisitionControlService
    from autplay.application.shared_acquisition import AgentRecording
    from autplay.domain.auth import AccountRole, Principal
    from local_music_acquisition.admin_agent import AcquisitionAgent

    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    variable = f"ACQUISITION_ENABLE_{source.upper()}"
    monkeypatch.setenv(variable, "0" if scenario == "disabled" else "1")
    if scenario != "not_granted":
        monkeypatch.setenv("ACQUISITION_AUTHORIZED_SOURCES", source)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    control = tmp_path / "control"
    service = AcquisitionControlService(control, catalogue_owner=actor.user_id)
    launcher = tmp_path / "launcher"
    launcher.touch()
    worker = AcquisitionAgent(control, tmp_path / "queues", tmp_path / "output", launcher)
    spawn = Mock()
    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", spawn)
    worker.tick()
    status = service.catalogue_status(control)
    assert (source in status.direct_http_sources) == (scenario != "disabled")
    assert (source in status.declared_sources) == (scenario != "not_granted")
    song = AgentRecording(artist="Fixture", title="Silence", duration_ms=95000)
    queue = uuid4()
    assert service.submit_catalogue(actor, queue, [song.track()], shared=True) == (
        scenario in {"enabled", "revoked"}
    )
    if scenario == "revoked":
        monkeypatch.setenv("ACQUISITION_AUTHORIZED_SOURCES", "hitmo")
        worker = AcquisitionAgent(control, tmp_path / "queues", tmp_path / "output", launcher)
    worker.tick()
    if scenario == "revoked":
        assert service.catalogue_cancelled(actor, queue)
    if scenario == "enabled":
        spawn.assert_called_once()
        child = spawn.call_args.kwargs["env"]
        assert child[variable] == "1"
        assert child["ACQUISITION_AUTHORIZED_SOURCES"] == source
        assert child["ACQUISITION_ENABLE_HITMO"] == "0"
    else:
        spawn.assert_not_called()


def test_search_bar_round_trip_uses_all_grants_and_no_download_commands(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    import threading

    monkeypatch.syspath_prepend(
        str(Path(__file__).resolve().parents[2] / "tools/local_music_acquisition/src")
    )
    from autplay.application.internet_music import InternetMusicService
    from autplay.application.shared_acquisition import SharedAcquisition
    from autplay.domain.auth import AccountRole, Principal
    from local_music_acquisition.admin_agent import AcquisitionAgent
    from local_music_acquisition.search_inbox import SearchInbox

    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    actor = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)
    shared = SharedAcquisition(tmp_path, actor.user_id, Mock())
    names = ("hitmo", "zvyki", "zvukofon", "lightaudio", "morsmusic", "soundcloud", "bandcamp")
    for name in (*names, "youtube"):
        monkeypatch.setenv(f"ACQUISITION_ENABLE_{name.upper()}", "1")
    monkeypatch.setenv("ACQUISITION_JAMENDO_ID", "operator-file")
    monkeypatch.setenv("ACQUISITION_YANDEX_TOKEN", "operator-file")
    names = (*names, "jamendo", "yandex")
    monkeypatch.setenv("ACQUISITION_AUTHORIZED_SOURCES", ",".join((*names, "yt_dlp")))
    launcher = tmp_path / "launcher"
    launcher.touch()
    worker = AcquisitionAgent(tmp_path, tmp_path / "queues", tmp_path / "output", launcher)
    worker.tick()
    seen = []

    def lookup(source: str, query: str, *_: object) -> list[dict[str, object]]:
        assert query == "Fixture"
        seen.append(source)
        if source == "bandcamp":
            raise TimeoutError("sensitive provider details")
        return [dict(artist="Fixture", title=source, duration_ms=155000)]

    monkeypatch.setattr("local_music_acquisition.search_inbox.lookup", lookup)
    inbox = SearchInbox(
        tmp_path, worker.authorized_sources, worker.launcher_environment, worker._write_control_json
    )
    stopped = threading.Event()
    polling = threading.Thread(target=inbox.run, args=(stopped,))
    youtube = Mock()
    youtube.search_interactive.return_value = [
        dict(artist="Fixture", title="other", duration_ms=155000)
    ]
    service = InternetMusicService(Mock(), Mock(), youtube, agent=shared)
    polling.start()
    try:
        results = service._agent_search(shared, actor, "Fixture", search_bar=True)
    finally:
        stopped.set()
        polling.join(timeout=3)
    assert not polling.is_alive()
    assert sorted(seen) == sorted(names)
    youtube.search_interactive.assert_called_once_with("Fixture")
    assert results[0]["_search_source"] == "hitmo"
    assert {row["_search_source"] for row in results} == (set(names) - {"bandcamp"}) | {"yt_dlp"}
    assert not list((tmp_path / "search").iterdir())
    assert not list((tmp_path / "requests").iterdir())
    assert not list((tmp_path / "queues").iterdir())

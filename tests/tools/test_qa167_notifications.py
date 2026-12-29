"""One owner and short transactions for the optional persistent QA167 watcher."""

import io
import json
import runpy
import signal
import sys
import time
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import MagicMock, Mock
from uuid import UUID

import pytest

from scripts import qa167_watch as watch

OWNER = str(UUID(int=24))
BRIDGE = Path(__file__).resolve().parents[2] / "scripts" / "qa167_control.py"


@pytest.fixture
def bridge(monkeypatch: pytest.MonkeyPatch) -> dict[str, Any]:
    for module in (
        "sqlalchemy",
        "sqlalchemy.orm",
        "autplay.application.qa167_import",
        "autplay.domain.qa167",
    ):
        monkeypatch.setitem(sys.modules, module, MagicMock())
    monkeypatch.setattr(signal, "alarm", Mock(), raising=False)
    namespace = runpy.run_path(str(BRIDGE))["serve"].__globals__
    assert isinstance(namespace, dict)
    return namespace


def feed(monkeypatch: pytest.MonkeyPatch, *rows: dict[str, Any]) -> None:
    data = b"".join(json.dumps({"owner": OWNER, **r}).encode() + b"\n" for r in rows)
    monkeypatch.setattr(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(data)))


def test_listen_before_scan_coalesce_hints_and_timeout(
    bridge: dict[str, Any], monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    sequence = []
    connection = MagicMock()
    connection.in_transaction.return_value = False

    def subscribe(conn: Any) -> bool:
        assert conn is connection
        sequence.append("listen")
        return True

    def scan(conn: Any, owner: UUID, request: dict[str, Any]) -> dict[str, Any]:
        assert conn is connection and str(owner) == OWNER
        sequence.append(request["action"])
        return dict(tasks=[])

    def notified(*, timeout: int, stop_after: int) -> list[str]:
        assert (timeout, stop_after) == (30, 1)
        sequence.append("wait")
        return ["one", "two"] if sequence.count("wait") == 1 else []

    connection.connection.driver_connection.notifies = notified
    bridge["subscribe"] = subscribe
    bridge["execute"] = scan
    pending = dict(action="pending", skip=[])
    wait = dict(action="wait")
    feed(monkeypatch, wait, pending, wait, pending, wait)
    bridge["serve"](connection)
    assert sequence == ["listen", "pending", "wait", "pending", "wait"]
    assert list(map(json.loads, capsys.readouterr().out.splitlines())) == [
        dict(event=False, rescan=True),
        dict(tasks=[], listening=True),
        dict(event=True, rescan=False),
        dict(tasks=[], listening=True),
        dict(event=False, rescan=False),
    ]
    alarm = signal.alarm
    assert isinstance(alarm, Mock)
    alarm.assert_called_with(0)


def test_subscription_refused_still_scans_and_tries_again(
    bridge: dict[str, Any], monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    bridge["subscribe"] = Mock(side_effect=[False, True])
    bridge["execute"] = Mock(return_value={"tasks": []})
    feed(monkeypatch, dict(action="pending"), dict(action="pending"))
    bridge["serve"](MagicMock())
    assert [json.loads(row)["listening"] for row in capsys.readouterr().out.splitlines()] == [
        False,
        True,
    ]
    assert bridge["execute"].call_count == 2


def test_bad_framing_owner_change_and_open_transaction_fail_closed(
    bridge: dict[str, Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    monkeypatch.setattr(sys, "stdin", SimpleNamespace(buffer=io.BytesIO(b"{}")))
    with pytest.raises(ValueError, match="framing"):
        bridge["serve"](MagicMock())
    feed(monkeypatch, dict(action="wait"), dict(action="wait", owner=str(UUID(int=1))))
    with pytest.raises(ValueError, match="owner"):
        bridge["serve"](MagicMock())
    with pytest.raises(RuntimeError, match="open transaction"):
        bridge["wait_for_vault"](MagicMock())


@pytest.mark.parametrize(
    ("reply", "expected"),
    [
        ({"event": True, "rescan": False}, "event"),
        ({"event": False, "rescan": False}, "timeout"),
        ({"event": False, "rescan": True}, "reconnect"),
    ],
)
def test_watch_wait_is_only_a_hint(
    monkeypatch: pytest.MonkeyPatch, tmp_path: Path, reply: dict[str, bool], expected: str
) -> None:
    config = {"owner": OWNER}
    pipe = Mock()
    pipe.request.side_effect = [
        {"tasks": [], "listening": True},
        reply,
        {"tasks": [{}], "listening": True},
    ]
    status = watch.step(config, tmp_path, False, pipe=pipe)
    assert status["status"] == "idle" and status["listening"]
    assert watch.wait_for_work(config, status, pipe) == expected
    assert watch.step(config, tmp_path, False, pipe=pipe)["status"] == "pending"
    assert [c.args[0]["action"] for c in pipe.request.call_args_list] == [
        "pending",
        "wait",
        "pending",
    ]


def test_no_spin_during_io_pause_or_connection_loss(monkeypatch: pytest.MonkeyPatch) -> None:
    sleep = Mock()
    monkeypatch.setattr(time, "sleep", sleep)
    pipe = Mock()
    config = {"owner": OWNER}
    for status in ("io_busy", "retry", "gpu_busy", "idle"):
        assert watch.wait_for_work(config, dict(status=status), pipe) == "timer"
        sleep.assert_called_with(30)
    pipe.request.assert_not_called()
    pipe.request.side_effect = BrokenPipeError
    assert watch.wait_for_work(config, dict(status="idle", listening=True), pipe) == "reconnect"
    sleep.assert_called_with(1)
    pipe.close.assert_called_once()

"""QA167 Linux pipe framing, deadlines and cleanup without Docker or a database."""

import subprocess
import traceback
from unittest.mock import Mock, call

import pytest

from scripts import qa167_pipe as bridge


@pytest.fixture
def io(monkeypatch: pytest.MonkeyPatch) -> Mock:
    transport = Mock()
    transport.write.side_effect = lambda fd, data: len(data)
    transport.read.return_value = b'{"ok":true}\n'
    transport.select.side_effect = lambda read, write, err, left: ([] if write else read, write, [])
    monkeypatch.setattr(bridge, "os", transport)
    monkeypatch.setattr(bridge, "select", transport)
    return transport


@pytest.fixture(autouse=True)
def launch(monkeypatch: pytest.MonkeyPatch) -> Mock:
    child = Mock()
    child.poll.return_value = None
    child.stdin.fileno.return_value = 7
    child.stdout.fileno.return_value = 8
    popen = Mock(return_value=child)
    monkeypatch.setattr(subprocess, "Popen", popen)
    return popen


def test_lazy_start_compact_utf8_and_reuse(launch: Mock, io: Mock) -> None:
    pipe = bridge.ControlPipe("api", "source")
    assert not pipe.ready and not pipe.starts
    launch.assert_not_called()
    assert pipe.request({"action": "pending", "skip": ["тест"]}) == {"ok": True}
    assert pipe.request({"action": "wait"}) == {"ok": True}
    assert pipe.ready and pipe.starts == 1
    launch.assert_called_once_with(
        ["docker", "exec", "-i", "api", "python", "-B", "-u", "-c", "source", "--serve"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        bufsize=0,
    )
    assert io.set_blocking.call_args_list == [call(7, False), call(8, False)]
    assert io.write.call_args_list == [
        call(7, '{"action":"pending","skip":["тест"]}\n'.encode()),
        call(7, b'{"action":"wait"}\n'),
    ]
    pipe.close()
    pipe.close()
    assert not pipe.ready
    launch.return_value.stdin.close.assert_called_once()
    launch.return_value.stdout.close.assert_called_once()
    launch.return_value.wait.assert_called_once()


def test_large_skip_list_and_fragmented_reply(launch: Mock, io: Mock) -> None:
    pipe = bridge.ControlPipe("api", "source")
    io.write.side_effect = [BlockingIOError(), 8192, bridge.MAX_REQUEST - 8192]
    io.read.side_effect = [BlockingIOError(), b'{"tasks":', b"[]}\n"]
    overhead = len(b'{"skip":[""]}\n')
    assert pipe.request({"skip": ["a" * (bridge.MAX_REQUEST - overhead)]}) == {"tasks": []}
    assert [len(c.args[1]) for c in io.write.call_args_list] == [
        bridge.MAX_REQUEST,
        bridge.MAX_REQUEST,
        bridge.MAX_REQUEST - 8192,
    ]
    with pytest.raises(ValueError):
        pipe.request({"skip": ["a" * (bridge.MAX_REQUEST - overhead + 1)]})
    assert io.write.call_count == 3 and not pipe.ready
    launch.assert_called_once()


@pytest.mark.parametrize("value", [float("nan"), float("inf"), "\ud800", object()])
def test_invalid_payload_never_starts_process(launch: Mock, value: object) -> None:
    with pytest.raises(ValueError):
        bridge.ControlPipe("api", "source").request({"score": value})
    launch.assert_not_called()


@pytest.mark.parametrize(
    "bad",
    [b"private\n", b"[]\n", b"{}\n{}\n", b"{}\nx", b'{"x":NaN}\n', b'{"x":"\xff"}\n', b""],
)
def test_bad_reply_drops_connection_without_replaying_publish(
    launch: Mock, io: Mock, bad: bytes
) -> None:
    pipe = bridge.ControlPipe("api", "private source")
    io.read.side_effect = [bad, b'{"tasks":[]}\n']
    payload = {"action": "publish", "owner": "private owner"}
    with pytest.raises(ValueError if bad else OSError) as exc:
        pipe.request(payload)
    assert "private" not in "".join(traceback.format_exception(exc.value))
    assert not pipe.ready and pipe.starts == io.write.call_count == 1
    launch.return_value.wait.assert_called_once()
    assert pipe.request({"action": "pending"}) == {"tasks": []}
    assert pipe.ready and pipe.starts == launch.call_count == 2
    pipe.close()


def test_reply_byte_limit_includes_newline(io: Mock) -> None:
    pipe = bridge.ControlPipe("api", "source")
    data = b"{}" + b" " * (bridge.MAX_REPLY - 3)
    io.read.side_effect = [data, b"\n", data, b" \n"]
    assert pipe.request({}) == {}
    with pytest.raises(ValueError):
        pipe.request({})
    assert not pipe.ready


@pytest.mark.parametrize(("action", "limit"), [("wait", 40), ("publish", 35)])
def test_deadline_includes_partial_writes_and_reads(
    io: Mock, monkeypatch: pytest.MonkeyPatch, action: str, limit: int
) -> None:
    pipe = bridge.ControlPipe("api", "source")
    clock = Mock()
    clock.monotonic.side_effect = [0, 1, 2, 3, limit]
    monkeypatch.setattr(bridge, "time", clock)
    io.write.side_effect = [1, len(action) + 13]
    io.read.return_value = b"{"
    with pytest.raises(TimeoutError):
        pipe.request({"action": action})
    assert [c.args[3] for c in io.select.call_args_list] == [
        limit - 1,
        limit - 2,
        limit - 3,
    ]
    assert not pipe.ready and io.read.call_count == 1


def test_stalled_writer_kills_only_local_child(launch: Mock, io: Mock) -> None:
    pipe = bridge.ControlPipe("api", "private")
    child = launch.return_value
    child.wait.side_effect = [subprocess.TimeoutExpired("private", 1), 0]
    io.select.side_effect = [([], [], [])]
    with pytest.raises(TimeoutError):
        pipe.request({"action": "publish"})
    child.stdin.close.assert_called_once()
    child.stdout.close.assert_called_once()
    child.kill.assert_called_once()
    assert child.wait.call_count == 2 and not pipe.ready


def test_sigterm_during_read_reaps_process(launch: Mock, io: Mock) -> None:
    pipe = bridge.ControlPipe("api", "source")
    io.read.side_effect = SystemExit(0)
    with pytest.raises(SystemExit):
        pipe.request({"action": "wait"})
    assert not pipe.ready
    launch.return_value.wait.assert_called_once()

"""Host adapter tests with scripted CLI output, local fixtures and a virtual clock."""

import json
import os
import re
import subprocess
from pathlib import Path
from types import SimpleNamespace
from typing import Any
from unittest.mock import Mock, call

import pytest
from autplay.runtime import service_docker
from autplay.runtime.service_docker import DockerServices, PostgresVolume, ServiceError

_IDS = dict(
    zip(("postgres", "api", "admin", "worker", "stream"), (c * 64 for c in "abcde"), strict=True)
)
_WORKER = _IDS["worker"]
_OLD = "2026-02-01T10:00:00.152464239Z"
_NEW = "2026-02-01T10:00:12.179843337Z"
_TERM = ("kill", "--signal=TERM", _WORKER)
_START = ("start", _WORKER)


def _row(
    status: str = "running",
    health: str = "healthy",
    *,
    cid: str = _WORKER,
    started: str = _OLD,
    pid: int | None = None,
    mount: Path | None = None,
    flag: str = "yes",
) -> bytes:
    if pid is None:
        pid = 124 if status == "running" else 0
    fields = [cid, status, started, str(pid), health]
    if mount is not None:
        fields.extend((flag, "source=" + json.dumps(str(mount))))
    return ("\t".join(fields) + "\n").encode()


class _Docker:
    def __init__(self, path: Path) -> None:
        self.gate = path
        self.gate.touch()
        locked = self.gate.lstat()
        self.lock = (locked.st_dev, locked.st_ino)
        self.mounted = Mock(return_value=path.lstat())
        self.now = 0.0
        self.inspections: list[bytes] = []
        self.changes: list[tuple[str, ...]] = []
        self.formats: list[str] = []
        self.failure = ""
        self.services = DockerServices(_IDS, gate=path)

    def monotonic(self) -> float:
        return self.now

    def sleep(self, duration: float) -> None:
        assert 0 < duration <= 0.5
        self.now += duration

    def run(self, args: tuple[str, ...], **options: Any) -> subprocess.CompletedProcess[bytes]:
        assert args[:3] == ("/usr/bin/docker", "--host", "unix:///var/run/docker.sock")
        command = args[3:]
        inspect = command[0] == "inspect"
        assert options["shell"] is False
        assert options["cwd"] == "/"
        assert options["env"] == {"PATH": "/usr/bin:/bin", "HOME": "/nonexistent", "LC_ALL": "C"}
        assert options["stdin"] == options["stderr"] == subprocess.DEVNULL
        assert options["stdout"] == (subprocess.PIPE if inspect else subprocess.DEVNULL)
        assert 0 < options["timeout"] <= (2.5 if inspect else 5)
        if inspect:
            assert command[:4] == ("inspect", "--type", "container", "--format")
            assert command[5:] == tuple(_IDS.values()) or (
                len(command) == 6 and command[5] in _IDS.values()
            )
            self.formats.append(command[4])
            output = self.inspections.pop(0)
        else:
            self.changes.append(command)
            output = b""
        return subprocess.CompletedProcess(args, int(command[0] == self.failure), output)


@pytest.fixture
def docker(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> _Docker:
    fake = _Docker(tmp_path / "worker.lock")
    monkeypatch.setattr(service_docker, "sys", SimpleNamespace(platform="linux"))
    monkeypatch.setattr(service_docker, "time", fake)
    monkeypatch.setattr(service_docker, "_mounted_gate", fake.mounted)
    monkeypatch.setattr(subprocess, "run", fake.run)
    return fake


@pytest.mark.parametrize(
    "ids",
    [
        {"unknown": _WORKER},
        {"worker": "abcd"},
        {"worker": _WORKER + "\n"},
        {"api": "--help"},
        {"stream": "g" * 64},
        {"api": _WORKER, "worker": _WORKER},
    ],
)
def test_invalid_bindings_rejected(ids: dict[str, str]) -> None:
    with pytest.raises(ServiceError, match="unavailable"):
        DockerServices(ids)


def test_batch_snapshot_associates_by_exact_id_and_separates_health(docker: _Docker) -> None:
    ids = dict(_IDS)
    services = DockerServices(ids)
    ids["api"] = "replacement"
    docker.inspections = [
        _row("exited", "unhealthy", cid=_IDS["admin"])
        + _row(health="none", cid=_IDS["api"])
        + _row(health="starting", cid=_IDS["stream"])
        + _row(health="unhealthy", cid=_IDS["postgres"])
        + _row()
    ]
    assert services.snapshot() == {
        "postgres": "unhealthy",
        "api": "running",
        "admin": "stopped",
        "worker": "healthy",
        "stream": "starting",
    }
    assert len(docker.formats) == 1
    assert ".State.Health.Status" in docker.formats[0]
    assert ".Config" not in docker.formats[0] and ".Log" not in docker.formats[0]
    assert not docker.changes


def test_partial_docker_failure_does_not_hide_existing_containers(docker: _Docker) -> None:
    docker.inspections = [_row("restarting") + _row("created", cid=_IDS["api"])]
    docker.failure = "inspect"
    assert docker.services.snapshot() == {
        "postgres": "unavailable",
        "api": "unknown",
        "admin": "unavailable",
        "worker": "starting",
        "stream": "unavailable",
    }


@pytest.mark.parametrize(
    "data",
    [
        b"private details",
        _row(pid=0),
        _row("exited", pid=1),
        _row(started="malformed"),
        _row(cid="0" * 64),
        _row() + _row(),
        _row(health="unexpected"),
        b"\xff",
    ],
)
def test_untrusted_inspection_never_enables_a_change(docker: _Docker, data: bytes) -> None:
    docker.inspections = [data, data]
    assert docker.services.snapshot()["worker"] == "unavailable"
    with pytest.raises(ServiceError) as problem:
        docker.services.start("worker")
    assert problem.value.code in {"changed", "unavailable"}
    assert not docker.changes


def test_unsupported_host_or_missing_id_never_reaches_docker(
    docker: _Docker,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    for service in ("--help", "worker"):
        with pytest.raises(ServiceError, match="unavailable"):
            DockerServices({}).start(service)
    monkeypatch.setattr(service_docker, "sys", SimpleNamespace(platform="win32"))
    assert set(docker.services.snapshot().values()) == {"unavailable"}
    with pytest.raises(ServiceError, match="unavailable"):
        docker.services.start("worker")
    assert not docker.formats and not docker.changes


@pytest.mark.parametrize(
    "exc,code",
    [
        (PermissionError("private path"), "unavailable"),
        (
            subprocess.TimeoutExpired("private arguments", 1, stderr=b"private diagnostics"),
            "timeout",
        ),
    ],
)
def test_subprocess_failure_is_sanitized(
    docker: _Docker,
    monkeypatch: pytest.MonkeyPatch,
    exc: Exception,
    code: str,
) -> None:
    monkeypatch.setattr(subprocess, "run", Mock(side_effect=exc))
    with pytest.raises(ServiceError) as error:
        docker.services.start("worker")
    assert str(error.value) == error.value.code == code
    assert set(docker.services.snapshot().values()) == {"unavailable"}


@pytest.mark.parametrize("second", [_row(), _row("exited", started=_NEW)])
def test_start_rechecks_stopped_generation(docker: _Docker, second: bytes) -> None:
    docker.inspections = [_row("exited"), second]
    with pytest.raises(ServiceError, match="changed"):
        docker.services.start("worker")
    assert not docker.changes


@pytest.mark.parametrize("status", ["running", "restarting", "paused", "created", "dead"])
def test_only_exited_can_be_started(docker: _Docker, status: str) -> None:
    docker.inspections = [_row(status)]
    with pytest.raises(ServiceError, match="changed"):
        docker.services.start("worker")
    assert not docker.changes


@pytest.mark.parametrize("health", ["none", "healthy"])
@pytest.mark.parametrize("service", tuple(name for name in _IDS if name != "postgres"))
def test_start_stopped_without_gate_observes_health_if_present(
    docker: _Docker, health: str, service: str
) -> None:
    cid = _IDS[service]
    docker.inspections = [_row("exited", "none", cid=cid)] * 2
    if health != "none":
        docker.inspections.append(_row(health="starting", started=_NEW, cid=cid))
    docker.inspections.append(_row(health=health, started=_NEW, cid=cid))
    DockerServices({service: cid}).start(service)
    assert docker.changes == [("start", cid)] and not docker.inspections
    docker.mounted.assert_not_called()


def test_health_wait_has_one_deadline_for_all_polls(docker: _Docker) -> None:
    docker.inspections = [_row("exited")] * 2 + [_row(health="starting", started=_NEW)] * 120
    with pytest.raises(ServiceError, match="timeout"):
        docker.services.start("worker")
    assert docker.now == 60 and docker.changes == [_START]


@pytest.mark.parametrize("failure,code", [("start", "start_failed"), ("", "unhealthy")])
def test_start_does_not_retry_failure(docker: _Docker, failure: str, code: str) -> None:
    docker.failure = failure
    docker.inspections = [_row("exited")] * 2 + [_row(health="unhealthy", started=_NEW)]
    with pytest.raises(ServiceError, match=code):
        docker.services.start("worker")
    assert docker.changes == [_START]


def test_snapshot_can_disable_restart_without_hiding_status_or_caching_gate(
    docker: _Docker,
) -> None:
    response = _row(mount=docker.gate) + _row(cid=_IDS["api"])
    docker.inspections = [response, response, _row() + _row(cid=_IDS["api"])]
    statuses, enabled = docker.services.snapshot_with_gate()
    assert statuses["worker"] == statuses["api"] == "healthy" and enabled
    assert len(docker.formats) == 1
    assert 'if eq .Id "' + _WORKER + '"' in docker.formats[0]
    docker.mounted.side_effect = PermissionError()
    assert docker.services.snapshot_with_gate() == (statuses, False)
    assert DockerServices(_IDS).snapshot_with_gate() == (statuses, False)
    assert ".Config" not in docker.formats[-1]
    assert not docker.changes


def test_host_and_mount_must_match_the_actual_locked_file(docker: _Docker) -> None:
    docker.inspections = [_row(mount=docker.gate)]
    with pytest.raises(ServiceError, match="changed"):
        docker.services.restart_worker(expected_gate=(docker.lock[0], docker.lock[1] + 1))
    assert not docker.changes


def test_replacement_during_shutdown_prevents_start(
    docker: _Docker,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    docker.inspections = [_row(mount=docker.gate)] * 2 + [_row("exited")] * 2
    identity = Mock(side_effect=[docker.lock, docker.lock, (docker.lock[0], docker.lock[1] + 1)])
    monkeypatch.setattr(docker.services, "_host_identity", identity)
    with pytest.raises(ServiceError, match="changed"):
        docker.services.restart_worker(expected_gate=docker.lock)
    assert docker.changes == [_TERM]


def test_no_restart_without_gate_or_exact_opt_in_and_mount(docker: _Docker) -> None:
    with pytest.raises(ServiceError, match="unavailable"):
        DockerServices(_IDS).restart_worker(expected_gate=docker.lock)
    for row in [
        _row(mount=docker.gate, flag=""),
        _row(mount=docker.gate, flag="yesinvalid"),
        _row(mount=docker.gate.with_name("different")),
        _row().rstrip(b"\n") + b"\tyes\tsource=\n",
    ]:
        docker.inspections = [row]
        with pytest.raises(ServiceError, match="unavailable"):
            docker.services.restart_worker(expected_gate=docker.lock)
    template = docker.formats[0]
    assert "AUTPLAY_SERVICE_GATE_FILE=/run/autplay-control/worker.lock" in template
    assert 'eq .Destination "/run/autplay-control/worker.lock"' in template
    assert 'eq .Type "bind"' in template and "eq .RW false" in template
    assert "json .Config" not in template and "json .Source" in template
    docker.mounted.assert_not_called()
    assert not docker.changes


def test_gate_replaced_or_unreadable_or_container_changed_prevents_term(docker: _Docker) -> None:
    other = docker.gate.with_name("other")
    other.touch()
    current = _row(mount=docker.gate)
    docker.mounted.side_effect = [
        PermissionError("private"),
        docker.gate.lstat(),
        other.lstat(),
        docker.gate.lstat(),
    ]
    docker.inspections = [current] * 4 + [_row(mount=docker.gate, pid=234)]
    for code in ("unavailable", "changed", "changed"):
        with pytest.raises(ServiceError, match=code):
            docker.services.restart_worker(expected_gate=docker.lock)
    assert not docker.changes


@pytest.mark.parametrize("auto", [True, False])
def test_term_waits_for_restart_policy_or_stable_exit_then_checks_new_worker(
    docker: _Docker,
    auto: bool,
) -> None:
    docker.inspections = [_row(mount=docker.gate)] * 2 + [_row()]
    if auto:
        docker.inspections += [_row("restarting"), _row(health="starting", started=_NEW, pid=222)]
    else:
        docker.inspections += [_row("exited")] * 2
    docker.inspections += [
        _row(health="starting", started=_NEW, pid=222, mount=docker.gate),
        _row(started=_NEW, pid=222, mount=docker.gate),
    ]
    docker.services.restart_worker(expected_gate=docker.lock)
    assert docker.changes == ([_TERM] if auto else [_TERM, _START])
    assert not docker.inspections
    assert docker.mounted.call_args_list == [call(124), call(124), call(222)]


def test_restart_refuses_different_generation_or_missing_gate_after_term(docker: _Docker) -> None:
    for last in [
        _row(mount=docker.gate),
        _row(started=_NEW, mount=docker.gate, flag="invalid"),
    ]:
        docker.inspections = [_row(mount=docker.gate)] * 2 + [_row(started=_NEW), last]
        with pytest.raises(ServiceError):
            docker.services.restart_worker(expected_gate=docker.lock)
    assert docker.changes == [_TERM, _TERM]


@pytest.mark.parametrize("failure,code", [("kill", "stop_failed"), ("", "timeout")])
def test_never_escalates_or_claims_success_with_unchanged_start(
    docker: _Docker,
    failure: str,
    code: str,
) -> None:
    docker.failure = failure
    docker.inspections = [_row(mount=docker.gate)] * 2 + [_row()] * 50
    with pytest.raises(ServiceError, match=code):
        docker.services.restart_worker(expected_gate=docker.lock)
    assert docker.changes == [_TERM]
    assert docker.now == (0 if failure else 20)


def test_proc_walk_uses_directory_handles_and_rejects_symlink_traversal(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    fs = Mock(O_PATH=1, O_CLOEXEC=2, O_DIRECTORY=4, O_NOFOLLOW=8, path=os.path)
    fs.open.side_effect = [11, 12, 13, 14, OSError()]
    monkeypatch.setattr(service_docker, "os", fs)
    assert service_docker._mounted_gate(99) == fs.stat.return_value
    assert fs.open.call_args_list == [
        call(Path("/proc/99/root"), 7),
        call("run", 15, dir_fd=11),
        call("autplay-control", 15, dir_fd=12),
    ]
    fs.stat.assert_called_once_with("worker.lock", dir_fd=13, follow_symlinks=False)
    with pytest.raises(OSError):
        service_docker._mounted_gate(99)
    assert fs.close.call_args_list == [call(11), call(12), call(13), call(14)]


@pytest.mark.parametrize(
    "change",
    [
        "none",
        "no-pin",
        "missing",
        "wrong-source",
        "nested",
        "readonly",
        "pgdata",
        "id",
        "wrong-cluster",
    ],
)
def test_restart_existing_postgres_requires_verified_data_volume(
    docker: _Docker, tmp_path: Path, monkeypatch: pytest.MonkeyPatch, change: str
) -> None:
    from autplay.runtime import service_cluster

    cid = _IDS["postgres"]
    pin = PostgresVolume(source=tmp_path, system_id="123456")
    services = DockerServices({"postgres": cid}, postgres=pin if change != "no-pin" else None)
    verify = Mock(return_value=change != "wrong-cluster")
    monkeypatch.setattr(service_cluster, "verify_cluster", verify)
    stopped = _row("exited", "unhealthy", cid=cid)
    identity = cid if change != "id" else "0" * 64
    marker = "invalid" if change == "pgdata" else "yes"
    source = tmp_path if change != "wrong-source" else tmp_path.parent
    rw = "false" if change == "readonly" else "true"
    mount = f'{identity}\texited\t{marker}\n"/run/secrets/pg"\n'
    if change != "missing":
        mount += f'"/var/lib/postgresql"\tvolume\t{rw}\t{json.dumps(str(source))}\n'
    if change == "nested":
        mount += '"/var/lib/postgresql/18"\n'
    cluster = [] if change == "no-pin" else [mount.encode()]
    docker.inspections = [stopped, *cluster]
    state = services.snapshot()["postgres"]
    assert state == ("stopped" if change == "none" else "blocked")
    docker.inspections = [stopped, stopped, *cluster]
    if change == "none":
        docker.inspections.append(_row(health="healthy", started=_NEW, cid=cid))
        services.start("postgres")
        assert verify.call_args_list == [call(tmp_path, "123456")] * 2
        assert docker.changes == [("start", cid)]
    else:
        with pytest.raises(ServiceError, match="cluster"):
            services.start("postgres")
        assert not docker.changes
        if change != "wrong-cluster":
            verify.assert_not_called()


def _batch(**changes: bytes) -> bytes:
    return b"".join(changes.get(name, _row(cid=cid)) for name, cid in _IDS.items())


def _generation(docker: _Docker, service: str) -> str:
    failed = _row(health="unhealthy", cid=_IDS[service])
    docker.inspections = [_batch(**{service: failed})]
    return docker.services.failures()[service]


def test_failures_expose_only_opaque_failed_process_generations(docker: _Docker) -> None:
    failed = {name: _row(health="unhealthy", cid=cid) for name, cid in _IDS.items()}
    docker.inspections = [
        _batch(**failed),
        b"".join(reversed(failed.values())),
        _batch(
            postgres=failed["postgres"],
            worker=_row("exited", "unhealthy"),
            admin=_row("restarting", "unhealthy", cid=_IDS["admin"]),
            stream=_row(health="starting", cid=_IDS["stream"]),
            api=_row(health="none", cid=_IDS["api"]),
        ),
    ]
    initial = docker.services.failures()
    assert set(initial) == {"api", "admin", "stream", "worker"}
    assert len(set(initial.values())) == 4
    assert all(re.fullmatch("[0-9a-f]{32}", value) for value in initial.values())
    assert docker.services.failures() == initial
    assert docker.services.failures() == {}
    assert DockerServices({}).failures() == {}
    assert all(".Config" not in template and ".Log" not in template for template in docker.formats)
    assert not docker.changes


def test_partial_snapshots_are_not_a_successful_recovery_probe(docker: _Docker) -> None:
    docker.inspections = [_batch(api=b""), _batch()]
    with pytest.raises(ServiceError, match="unavailable"):
        docker.services.failures()
    docker.failure = "inspect"
    with pytest.raises(ServiceError, match="unavailable"):
        docker.services.failures()
    assert not docker.changes


def test_invalid_recovery_targets_and_gate_combinations_fail_before_inspection(
    docker: _Docker,
) -> None:
    generation = "a" * 32
    for service, key, gate in (
        ("postgres", generation, None),
        ("--help", generation, None),
        ("api", generation.upper(), None),
        ("admin", "a" * 31, None),
        ("stream", generation + "\n", None),
        ("api", generation, docker.lock),
        ("worker", generation, None),
    ):
        with pytest.raises(ServiceError, match="unavailable"):
            docker.services.restart_unhealthy(service, key, expected_gate=gate)
    with pytest.raises(ServiceError, match="unavailable"):
        DockerServices(_IDS).restart_unhealthy("worker", generation, expected_gate=docker.lock)
    with pytest.raises(ServiceError, match="unavailable"):
        DockerServices({"api": _IDS["api"]}).restart_unhealthy("api", generation)
    assert not docker.formats and not docker.changes


@pytest.mark.parametrize("observation", [1, 2])
@pytest.mark.parametrize(
    "change",
    [
        {"api": _row(cid=_IDS["api"])},
        {"api": _row("exited", "unhealthy", cid=_IDS["api"])},
        {"api": _row("paused", "unhealthy", cid=_IDS["api"])},
        {"api": _row(health="starting", cid=_IDS["api"])},
        {"api": _row(health="unhealthy", cid=_IDS["api"], pid=555)},
        {"api": _row(health="unhealthy", cid=_IDS["api"], started=_OLD[:-2] + "8Z")},
        {"postgres": _row(health="none", cid=_IDS["postgres"])},
        {"postgres": _row(health="unhealthy", cid=_IDS["postgres"])},
        {"admin": _row("exited", "healthy", cid=_IDS["admin"])},
        {"stream": _row(health="unhealthy", cid=_IDS["stream"])},
        {"worker": _row(health="starting")},
    ],
)
def test_recovery_rechecks_failed_generation_and_dependencies_before_term(
    docker: _Docker, observation: int, change: dict[str, bytes]
) -> None:
    generation = _generation(docker, "api")
    failed = {"api": _row(health="unhealthy", cid=_IDS["api"])}
    docker.inspections = [_batch(**failed)] * (observation - 1) + [_batch(**(failed | change))]
    with pytest.raises(ServiceError, match="changed"):
        docker.services.restart_unhealthy("api", generation)
    assert not docker.inspections and not docker.changes


@pytest.mark.parametrize("service", ["api", "admin", "stream", "worker"])
@pytest.mark.parametrize("auto", [True, False])
def test_recovery_accepts_only_a_new_healthy_generation_with_one_term(
    docker: _Docker, service: str, auto: bool
) -> None:
    generation = _generation(docker, service)
    worker = service == "worker"
    mount = docker.gate if worker else None
    cid = _IDS[service]
    failed = _row(health="unhealthy", cid=cid, mount=mount)
    peer = "admin" if service == "api" else "api"
    batch = _batch(**{service: failed, peer: _row(cid=_IDS[peer], health="none")})
    docker.inspections = [batch, batch]
    if auto:
        docker.inspections += [_row(health="starting", started=_NEW, cid=cid, pid=543)]
    else:
        docker.inspections += [_row("exited", cid=cid)] * 2
    docker.inspections += [
        _row(health="starting", started=_NEW, cid=cid, pid=543, mount=mount),
        _row(started=_NEW, cid=cid, pid=543, mount=mount),
    ]
    docker.services.restart_unhealthy(
        service, generation, expected_gate=docker.lock if worker else None
    )
    expected: list[tuple[str, ...]] = [("kill", "--signal=TERM", cid)]
    if not auto:
        expected.append(("start", cid))
    assert docker.changes == expected and not docker.inspections
    if worker:
        assert docker.mounted.call_args_list == [call(124), call(124), call(543)]
    else:
        docker.mounted.assert_not_called()
        assert all(".Config" not in template for template in docker.formats)


@pytest.mark.parametrize("stage", [1, 2, 3])
def test_worker_recovery_rechecks_the_locked_inode(docker: _Docker, stage: int) -> None:
    generation = _generation(docker, "worker")
    batch = _batch(worker=_row(health="unhealthy", mount=docker.gate))
    other = docker.gate.with_name("replacement")
    other.touch()
    docker.mounted.side_effect = [docker.gate.lstat()] * (stage - 1) + [other.lstat()]
    docker.inspections = [batch, batch, _row(started=_NEW), _row(started=_NEW, mount=docker.gate)]
    with pytest.raises(ServiceError, match="changed"):
        docker.services.restart_unhealthy("worker", generation, expected_gate=docker.lock)
    assert docker.changes == ([_TERM] if stage == 3 else [])


@pytest.mark.parametrize(
    ("issue", "reason"),
    [("no_exit", "timeout"), ("none", "timeout"), ("unhealthy", "unhealthy"), ("pid", "changed")],
)
def test_recovery_never_escalates_or_accepts_an_unconfirmed_restart(
    docker: _Docker, issue: str, reason: str
) -> None:
    generation = _generation(docker, "stream")
    cid = _IDS["stream"]
    failed = _row(health="unhealthy", cid=cid)
    docker.inspections = [_batch(stream=failed)] * 2
    if issue == "no_exit":
        docker.inspections += [failed] * 40
    else:
        docker.inspections.append(_row(health="starting", started=_NEW, cid=cid))
        if issue == "pid":
            docker.inspections.append(_row(started=_NEW, cid=cid, pid=456))
        else:
            docker.inspections += [_row(health=issue, started=_NEW, cid=cid)] * 120
    with pytest.raises(ServiceError, match=reason):
        docker.services.restart_unhealthy("stream", generation)
    assert docker.changes == [("kill", "--signal=TERM", cid)]

"""Exercise the actual queue launcher with a private PATH and no Docker daemon."""

import os
import shutil
import subprocess
from pathlib import Path
from uuid import uuid4

import pytest

from local_music_acquisition.admin_agent import AcquisitionAgent
from local_music_acquisition.queue_store import write_json

KEY = "ACQUISITION_NETWORK_BUDGET"
LAUNCHER = Path(__file__).parents[1] / "docker" / "run-queue.sh"


def test_agent_forwards_operator_directory(tmp_path, monkeypatch):
    for key in list(os.environ):
        if key.startswith("ACQUISITION_"):
            monkeypatch.delenv(key)
    budget = str(tmp_path / "budget")
    monkeypatch.setenv(KEY, budget)
    monkeypatch.setenv("ACQUISITION_ENABLE_HITMO", "1")
    agent = AcquisitionAgent(tmp_path / "control", tmp_path / "queues", tmp_path / "out", LAUNCHER)
    queue = uuid4()
    (agent.control / "playlists").mkdir()
    (agent.control / "status").mkdir()
    (agent.control / "playlists" / f"{queue}.txt").write_text("fixture\n")
    write_json(agent.control / "status" / f"{queue}.json", {"catalogue": True})
    passed = {}

    def capture(_args, **kwargs):
        passed.update(kwargs["env"])

    monkeypatch.setattr("local_music_acquisition.admin_agent.subprocess.Popen", capture)
    monkeypatch.setattr(agent, "_publish", lambda *_args, **_kwargs: None)
    agent._start(queue, {"workers": 2, "yt_dlp_concurrency": 1, "soundcloud_concurrency": 1})
    assert passed[KEY] == budget


@pytest.fixture
def launch(tmp_path):
    windows = os.name == "nt"
    bash = Path("C:/Program Files/Git/bin/bash.exe" if windows else "/bin/bash")
    if not bash.is_file():
        pytest.skip("Bash is required for launcher checks")
    root = tmp_path.resolve()
    (root / "list").touch()
    (root / "budget").mkdir(mode=0o700)
    (root / "budget" / "budget.sqlite3").touch(mode=0o600)
    shutil.copyfile(LAUNCHER, root / "launch.sh")
    stub = root / "bin"
    stub.mkdir()
    docker = stub / "docker"
    docker.write_bytes(b'#!/bin/bash\nprintf "%s\\n" "$@" > docker.args\n')
    docker.chmod(0o700)
    if windows:
        # Git Bash maps NTFS directories to 0755. Simulate only the two POSIX stat fields.
        (stub / "stat").write_bytes(
            b'#!/bin/bash\nif [[ "$2" == "%u:%a" ]]; then echo "$EUID:700"; '
            b'else echo "$EUID:1:600"; fi\n'
        )
    else:
        (stub / "stat").symlink_to(shutil.which("stat"))
    for tool in ("realpath", "mkdir", "id"):
        if windows:
            (stub / tool).write_bytes(f'#!/bin/bash\nexec /usr/bin/{tool} "$@"\n'.encode())
        else:
            (stub / tool).symlink_to(shutil.which(tool))

    def run(directory="budget", **extra):
        env = {"ACQUISITION_IMAGE": "test-image", **extra}
        if windows:
            env["SYSTEMROOT"] = os.environ["SYSTEMROOT"]
        if directory is not None:
            env[KEY] = directory
        setup = """
            export PATH="$PWD/bin"
            if [[ ${ACQUISITION_NETWORK_BUDGET:-} == budget* ||
                  ${ACQUISITION_NETWORK_BUDGET:-} == queue* ]]; then
                export ACQUISITION_NETWORK_BUDGET="$PWD/$ACQUISITION_NETWORK_BUDGET"
            fi
            exec /bin/bash launch.sh list queue music
        """
        result = subprocess.run(
            [str(bash), "--noprofile", "--norc", "-c", setup],
            cwd=root,
            env=env,
            capture_output=True,
            text=True,
            timeout=15,
        )
        args = root / "docker.args"
        if result.returncode:
            assert result.returncode == 78, result.stderr
            assert "Invalid acquisition network budget directory" in result.stderr
            assert not args.exists()
            return None
        return args.read_text().splitlines()

    return run


def test_budget_disabled_by_default(launch):
    args = launch(None)
    assert args.count("--mount") == 3
    assert "--require-network-budget-v1" not in args
    assert all(KEY not in arg and "/network-budget" not in arg for arg in args)


def test_bind_only_private_budget_directory(launch, tmp_path):
    for suffix in ("-shm", "-wal", "-journal"):
        (tmp_path / "budget" / f"budget.sqlite3{suffix}").touch(mode=0o600)
    args = launch()
    assert args.count("--mount") == 4
    assert args.index("--require-network-budget-v1") > args.index("test-image")
    (mount,) = [a for a in args if "dst=/network-budget" in a]
    assert mount.startswith("type=bind,src=/") and mount.endswith("/budget,dst=/network-budget")
    assert args[args.index(mount) - 1] == "--mount"
    assert args[args.index(f"{KEY}=/network-budget") - 1] == "--env"
    assert "--read-only" in args
    assert not any(a.startswith(KEY + "=") for a in args[args.index("test-image") :])


@pytest.mark.parametrize(
    "path", ["", "/", "relative", "budget/.", "budget/", "budget,x", "budget2"]
)
def test_noncanonical_or_missing_directory_is_rejected(launch, path):
    assert launch(path) is None


@pytest.mark.parametrize("path", ["queue", "queue/budget"])
def test_shared_queue_path_is_rejected(launch, tmp_path, path):
    (tmp_path / path).mkdir(parents=True, mode=0o700)
    (tmp_path / path / "budget.sqlite3").touch(mode=0o600)
    assert launch(path) is None


def test_budget_cannot_alias_a_secret_mount(launch):
    assert launch(ACQUISITION_JAMENDO_ID="budget/budget.sqlite3") is None


@pytest.mark.parametrize("case", ["missing", "directory", "extra", "uid"])
def test_budget_must_be_an_isolated_existing_database(launch, tmp_path, case):
    database = tmp_path / "budget" / "budget.sqlite3"
    if case in {"missing", "directory"}:
        database.unlink()
    if case == "directory":
        database.mkdir()
    if case == "extra":
        (database.parent / ".other").touch()
    assert launch(**({"ACQUISITION_UID": "987654321"} if case == "uid" else {})) is None


@pytest.mark.skipif(os.name == "nt", reason="Requires native POSIX permissions and links")
@pytest.mark.parametrize(
    "case", ["mode", "read_only", "shared", "alias", "link", "hardlink", "wal_link"]
)
def test_budget_requires_owner_permissions_and_unlinked_files(launch, tmp_path, case):
    root = tmp_path / "budget"
    database = root / "budget.sqlite3"
    if case == "mode":
        root.chmod(0o750)
    elif case == "read_only":
        database.chmod(0o400)
    elif case == "shared":
        database.chmod(0o640)
    elif case == "alias":
        (tmp_path / "budget-alias").symlink_to(root)
    elif case == "link":
        database.unlink()
        database.symlink_to(tmp_path / "list")
    elif case == "hardlink":
        (tmp_path / "second").hardlink_to(database)
    else:
        (root / "budget.sqlite3-wal").symlink_to(tmp_path / "list")
    assert launch("budget-alias" if case == "alias" else "budget") is None

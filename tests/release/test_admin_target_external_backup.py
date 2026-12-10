from __future__ import annotations

import hashlib
import importlib
import json
import subprocess
import sys
from dataclasses import asdict
from pathlib import Path
from types import ModuleType

import pytest


def _load_tool() -> ModuleType:
    repository_root = Path(__file__).resolve().parents[2]
    sys.path.insert(0, str(repository_root))
    try:
        return importlib.import_module("scripts.admin_target_external_backup")
    finally:
        sys.path.remove(str(repository_root))


tool = _load_tool()


def test_default_mode_is_read_only() -> None:
    options = tool._parser().parse_args(["--destination-root", r"E:\AutPlayBackups"])

    assert options.execute is False
    assert options.leave_stopped is False
    assert options.vault_compression == "none"
    assert options.ssh_target == tool.DEFAULT_SSH_TARGET


def test_remote_command_is_single_fail_closed_shell_argument() -> None:
    command = tool._remote_shell("docker image save 'image:name' | gzip -1")

    assert command.startswith("bash -o pipefail -c ")
    assert "docker image save" in command
    assert "gzip -1" in command


def test_volume_stream_disables_docker_binary_logging(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    observed: list[str] = []

    def remote_to_file(
        ssh_target: str,
        command: str,
        destination: Path,
        *,
        budget: object,
        minimum_bytes: int = 1,
    ) -> None:
        del ssh_target, destination, budget, minimum_bytes
        observed.append(command)

    monkeypatch.setattr(tool, "_remote_to_file", remote_to_file)
    tool._archive_remote_volume(
        "operator@example",
        "autplay-production_vault-data",
        tmp_path / "vault-volume.tar",
        tool.TransferBudget(1024**3, 90, 0),
        compress=False,
        helper_image="autplay-admin-acceptance:current",
    )

    assert len(observed) == 1
    assert "docker run --rm --log-driver none" in observed[0]
    assert " -cf - ." in observed[0]


def test_backup_id_is_strict() -> None:
    assert tool.BACKUP_ID.fullmatch("admin-target-20260920T180629Z")
    assert tool.BACKUP_ID.fullmatch(r"..\production") is None


def test_existing_incomplete_generation_is_never_overwritten(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    backup_id = "admin-target-20260920T180629Z"
    incomplete = tmp_path / f".{backup_id}.incomplete"
    incomplete.mkdir()
    marker = incomplete / "preserve.bin"
    marker.write_bytes(b"existing partial generation")
    baseline = tool._default_baseline()
    remote = tool.RemotePreflightRecord(
        1,
        "2026-09-20T18:06:29Z",
        "operator@example",
        baseline.migration_head,
        baseline.live_image_sha256,
        baseline.container_set_sha256,
        baseline.candidate_archive_sha256,
        baseline.candidate_image_sha256,
        False,
        {},
        "PASS",
    )
    volume = tool.ExternalVolumeRecord(
        "E", 1, "USB", "NTFS", False, False, 2 * 1024**4, 2 * 1024**4
    )
    record = tool.ExternalPreflightRecord(
        1,
        "2026-09-20T18:06:29Z",
        str(tmp_path),
        volume,
        1024**3,
        remote,
        "PASS",
    )
    monkeypatch.setattr(tool, "preflight", lambda *args, **kwargs: record)

    with pytest.raises(tool.ExternalBackupError, match="backup_target_already_exists"):
        tool.execute_backup(
            tmp_path,
            "operator@example",
            backup_id,
            1024**3,
            128 * 1024**3,
            90,
            leave_stopped=False,
        )

    assert marker.read_bytes() == b"existing partial generation"


def test_hash_manifest_is_stable_and_read_back(tmp_path: Path) -> None:
    (tmp_path / "b.bin").write_bytes(b"b")
    (tmp_path / "a.bin").write_bytes(b"a")
    (tmp_path / "COMPLETED.json").write_text("ignored", encoding="utf-8")

    budget = tool.TransferBudget(1024**3, 90, 0)
    digest = tool._write_hash_manifest(tmp_path, budget)

    expected = (
        f"{hashlib.sha256(b'a').hexdigest()}  a.bin\n{hashlib.sha256(b'b').hexdigest()}  b.bin\n"
    ).encode("ascii")
    assert (tmp_path / "SHA256SUMS").read_bytes() == expected
    assert digest == hashlib.sha256(expected).hexdigest()


def test_baseline_file_is_strict_and_round_trips(tmp_path: Path) -> None:
    path = tmp_path / "baseline.json"
    expected = tool._default_baseline()
    path.write_text(json.dumps(asdict(expected)), encoding="utf-8")

    assert tool._load_baseline(path) == expected

    value = asdict(expected)
    value["live_image_sha256"] = "not-a-digest"
    path.write_text(json.dumps(value), encoding="utf-8")
    with pytest.raises(tool.ExternalBackupError, match="backup_baseline_invalid"):
        tool._load_baseline(path)


def test_transfer_budget_warns_once_and_enforces_hard_cap() -> None:
    updates: list[tuple[int, bool]] = []
    budget = tool.TransferBudget(
        1024**3,
        90,
        0,
        lambda written, warned: updates.append((written, warned)),
    )

    budget.accept(900 * 1024**2)
    budget.accept(100 * 1024**2)

    assert budget.warned is True
    assert any(warned for _, warned in updates)
    with pytest.raises(tool.ExternalBackupError, match="backup_size_limit_exceeded"):
        budget.accept(25 * 1024**2)


def test_execute_requires_explicit_size_cap(tmp_path: Path) -> None:
    with pytest.raises(tool.ExternalBackupError, match="max_backup_bytes_required"):
        tool.main(["--destination-root", str(tmp_path), "--execute"])


def test_leave_stopped_requires_execute(tmp_path: Path) -> None:
    with pytest.raises(tool.ExternalBackupError, match="leave_stopped_requires_execute"):
        tool.main(
            [
                "--destination-root",
                str(tmp_path),
                "--leave-stopped",
            ]
        )


def test_run_requested_requires_remote_control(tmp_path: Path) -> None:
    with pytest.raises(tool.ExternalBackupError, match="run_requested_requires_remote_control"):
        tool.main(["--destination-root", str(tmp_path), "--run-requested"])


def test_execute_modes_are_mutually_exclusive(tmp_path: Path) -> None:
    with pytest.raises(tool.ExternalBackupError, match="execute_modes_mutually_exclusive"):
        tool.main(
            [
                "--destination-root",
                str(tmp_path),
                "--execute",
                "--run-requested",
            ]
        )


def test_remote_control_helper_image_requires_root(tmp_path: Path) -> None:
    with pytest.raises(tool.ExternalBackupError, match="remote_control_helper_image_requires_root"):
        tool.main(
            [
                "--destination-root",
                str(tmp_path),
                "--remote-control-helper-image",
                "autplay-admin-acceptance:504cf8310f3f",
            ]
        )


def test_run_requested_noops_when_admin_status_is_not_requested(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    monkeypatch.setattr(tool.RemoteControlReporter, "resolve_run", lambda self, now: None)

    assert (
        tool.main(
            [
                "--destination-root",
                str(tmp_path),
                "--run-requested",
                "--remote-control-root",
                "/srv/autplay/operator/backup-control",
                "--target-id",
                "windows-usb-e",
            ]
        )
        == 0
    )

    output = capsys.readouterr().out
    assert '"status": "NOOP"' in output
    assert '"reason": "no_due_backup"' in output


def test_automatic_schedule_claims_one_weekly_slot(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    reporter = tool.RemoteControlReporter(
        "operator@example",
        "/srv/autplay/operator/backup-control",
        "windows-usb-e",
        "admin-target-20260920T180629Z",
    )
    documents: dict[str, dict[str, object] | None] = {
        "status.json": {"state": "COMPLETED", "target_id": "windows-usb-e"},
        "policy.json": {
            "target_id": "windows-usb-e",
            "max_backup_bytes": 140 * 1024**3,
            "warning_percent": 90,
            "schedule_mode": "automatic",
            "schedule_weekday": 7,
            "schedule_hour": 3,
        },
        "automatic-slot.json": None,
    }
    writes: list[tuple[str, dict[str, object]]] = []
    monkeypatch.setattr(reporter, "_read_optional_document", lambda name: documents.get(name))
    monkeypatch.setattr(
        reporter, "_write_document", lambda name, payload: writes.append((name, payload))
    )

    run = reporter.resolve_run(tool.datetime(2026, 9, 20, 3, 15, tzinfo=tool.UTC))

    assert run == tool.AgentRunPolicy(140 * 1024**3, 90, "automatic", "2026-09-20T03")
    assert writes[0][0] == "automatic-slot.json"
    assert writes[0][1]["schedule_slot"] == "2026-09-20T03"


def test_automatic_schedule_does_not_repeat_claimed_slot(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    reporter = tool.RemoteControlReporter(
        "operator@example",
        "/srv/autplay/operator/backup-control",
        "windows-usb-e",
        "admin-target-20260920T180629Z",
    )
    documents: dict[str, dict[str, object] | None] = {
        "status.json": {"state": "COMPLETED", "target_id": "windows-usb-e"},
        "policy.json": {
            "target_id": "windows-usb-e",
            "max_backup_bytes": 140 * 1024**3,
            "warning_percent": 90,
            "schedule_mode": "automatic",
            "schedule_weekday": 7,
            "schedule_hour": 3,
        },
        "automatic-slot.json": {
            "target_id": "windows-usb-e",
            "schedule_slot": "2026-09-20T03",
        },
    }
    monkeypatch.setattr(reporter, "_read_optional_document", lambda name: documents.get(name))

    assert reporter.resolve_run(tool.datetime(2026, 9, 20, 3, 59, tzinfo=tool.UTC)) is None


def test_remote_control_helper_reads_owner_only_spool(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    observed: list[str] = []

    def remote_output(ssh_target: str, command: str) -> str:
        assert ssh_target == "operator@example"
        observed.append(command)
        return '{"state":"REQUESTED","target_id":"windows-usb-e"}'

    monkeypatch.setattr(tool, "_remote_output", remote_output)
    reporter = tool.RemoteControlReporter(
        "operator@example",
        "/srv/autplay/operator/backup-control",
        "windows-usb-e",
        "admin-target-20260920T180629Z",
        "autplay-admin-acceptance:504cf8310f3f",
    )

    assert reporter.request_is_pending() is True
    assert len(observed) == 1
    assert observed[0].startswith(
        "docker run --rm --log-driver none --network none --user 999:999 --volume "
    )
    assert "--entrypoint cat autplay-admin-acceptance:504cf8310f3f" in observed[0]


def test_remote_control_missing_status_is_an_idle_noop(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    def missing(ssh_target: str, command: str) -> str:
        raise subprocess.CalledProcessError(
            1,
            command,
            stderr=(
                "cat: /srv/autplay/operator/backup-control/status.json: No such file or directory"
            ),
        )

    monkeypatch.setattr(tool, "_remote_output", missing)
    reporter = tool.RemoteControlReporter(
        "operator@example",
        "/srv/autplay/operator/backup-control",
        "windows-usb-e",
        "admin-target-20260920T180629Z",
        "autplay-admin-acceptance:504cf8310f3f",
    )

    assert reporter.request_is_pending() is False


def test_remote_reporter_preserves_completion_across_runs(monkeypatch: pytest.MonkeyPatch) -> None:
    old_success = "2026-09-20T18:06:29Z"
    new_success = "2026-09-21T18:06:29Z"
    documents = {
        "status.json": {"state": "COMPLETED", "backup_id": "previous", "updated_at": old_success}
    }
    reporter = tool.RemoteControlReporter("operator@example", "/srv/backup-control", "usb", "test")
    monkeypatch.setattr(reporter, "_read_optional_document", documents.get)
    monkeypatch.setattr(reporter, "_write_document", documents.__setitem__)
    monkeypatch.setattr(tool, "_utc_now", lambda: new_success)
    fields = dict(
        bytes_written=100,
        available_bytes=1024**3,
        max_backup_bytes=1024**3,
        warning_percent=90,
        message_code=None,
    )
    reporter.update("RUNNING", **fields)
    previous_marker = documents["last-success.json"]
    recorded_success = tool.datetime.fromisoformat(previous_marker["completed_at"])
    assert recorded_success == tool.datetime.fromisoformat(old_success)
    reporter.update("FAILED", **fields)
    assert documents["last-success.json"] == previous_marker
    reporter.update("COMPLETED", **fields)
    assert documents["last-success.json"]["completed_at"] == new_success


def test_agent_can_consume_interrupted_publication(monkeypatch: pytest.MonkeyPatch) -> None:
    reporter = tool.RemoteControlReporter("operator@example", "/srv/spool", "usb", "fixture")
    before = {"state": "COMPLETED", "target_id": "usb", "backup_id": "prior"}

    request = {
        "target_id": "usb",
        "prior_status_sha256": hashlib.sha256(
            json.dumps(before, sort_keys=True).encode()
        ).hexdigest(),
    }
    documents = {"status.json": before, "request.json": request}
    monkeypatch.setattr(reporter, "_read_optional_document", documents.get)
    assert reporter.request_is_pending()
    documents["status.json"] = {**before, "backup_id": "new"}
    assert not reporter.request_is_pending()

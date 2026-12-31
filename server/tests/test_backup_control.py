from __future__ import annotations

import json
from concurrent.futures import ProcessPoolExecutor
from datetime import datetime
from pathlib import Path
from uuid import uuid4

import pytest
from autplay.application.backup_control import (
    BackupControlService,
    BackupSnapshot,
    BackupStatus,
    BackupTarget,
    parse_backup_targets,
)
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.web.presentation import navigation
from autplay.web.renderer import AdminTemplateRenderer


def _actor(role: AccountRole = AccountRole.OWNER) -> WebActor:
    return WebActor(uuid4(), uuid4(), uuid4(), role, 1)


def _targets() -> tuple[BackupTarget, ...]:
    return parse_backup_targets(
        json.dumps(
            [
                {
                    "id": "workstation-usb-e",
                    "label": "External USB E",
                    "kind": "external-agent",
                },
                {"id": "nas-primary", "label": "Primary NAS", "kind": "mounted"},
            ]
        )
    )


def test_registry_rejects_paths_and_duplicate_or_unknown_targets() -> None:
    with pytest.raises(ValueError, match="entry"):
        parse_backup_targets('[{"id":"usb","label":"USB","kind":"mounted","path":"/media/usb"}]')
    with pytest.raises(ValueError, match="identifier"):
        parse_backup_targets(
            '[{"id":"usb","label":"One","kind":"mounted"},'
            '{"id":"usb","label":"Two","kind":"mounted"}]'
        )


def test_owner_configures_policy_and_requests_agent_without_storage_authority(
    tmp_path: Path,
) -> None:
    service = BackupControlService(tmp_path / "control", _targets())
    actor = _actor()
    policy = service.configure(
        actor,
        target_id="workstation-usb-e",
        max_backup_bytes=140 * 1024**3,
        warning_percent=90,
        expected_revision=0,
    )
    operation_id = uuid4()

    service.request(actor, operation_id, policy.revision)
    service.request(actor, operation_id, policy.revision)

    request = json.loads((service.root / "request.json").read_text(encoding="utf-8"))
    status = service.snapshot(actor).status
    assert request["target_id"] == "workstation-usb-e"
    assert "path" not in request
    assert request["max_backup_bytes"] == 140 * 1024**3
    assert status.state == "REQUESTED"
    assert status.message_code == "backup_waiting_for_agent"
    assert policy.schedule_mode == "manual"
    assert policy.schedule_weekday is None and policy.schedule_hour is None


def test_owner_configures_weekly_automatic_schedule(tmp_path: Path) -> None:
    service = BackupControlService(tmp_path / "control", _targets())

    policy = service.configure(
        _actor(),
        target_id="workstation-usb-e",
        max_backup_bytes=140 * 1024**3,
        warning_percent=90,
        expected_revision=0,
        schedule_mode="automatic",
        schedule_weekday=7,
        schedule_hour=3,
    )

    assert (policy.schedule_mode, policy.schedule_weekday, policy.schedule_hour) == (
        "automatic",
        7,
        3,
    )
    persisted = json.loads((service.root / "policy.json").read_text(encoding="utf-8"))
    assert persisted["schedule_mode"] == "automatic"
    assert persisted["schedule_weekday"] == 7
    assert persisted["schedule_hour"] == 3


def test_last_success_survives_next_request_and_failed_agent_status(tmp_path: Path) -> None:
    service = BackupControlService(tmp_path / "control", _targets())
    actor = _actor()
    policy = service.configure(
        actor,
        target_id="workstation-usb-e",
        max_backup_bytes=140 * 1024**3,
        warning_percent=90,
        expected_revision=0,
    )
    assert service.last_successful_backup_at(actor) is None
    completed = "2026-09-20T18:06:29Z"
    path = service.root / "status.json"
    status = {
        "state": "COMPLETED",
        "backup_id": "admin-target-20260920T180629Z",
        "target_id": policy.target_id,
        "bytes_written": 100,
        "updated_at": completed,
    }
    path.write_text(json.dumps(status), encoding="utf-8")
    assert service.last_successful_backup_at(actor) == datetime.fromisoformat(completed)
    service.request(actor, uuid4(), policy.revision)
    assert service.snapshot(actor).status.state == "REQUESTED"
    path.write_text(json.dumps({**status, "state": "FAILED"}), encoding="utf-8")
    assert service.last_successful_backup_at(actor) == datetime.fromisoformat(completed)
    with pytest.raises(WebAdminError, match="forbidden"):
        service.last_successful_backup_at(_actor(AccountRole.ADMIN))


@pytest.mark.parametrize(
    ("mode", "weekday", "hour"),
    [
        ("automatic", None, 3),
        ("automatic", 8, 3),
        ("automatic", 1, 24),
        ("manual", 1, 3),
        ("sometimes", None, None),
    ],
)
def test_invalid_schedule_fails_closed(
    tmp_path: Path, mode: str, weekday: int | None, hour: int | None
) -> None:
    service = BackupControlService(tmp_path / "control", _targets())

    with pytest.raises(WebAdminError, match="backup_schedule_invalid"):
        service.configure(
            _actor(),
            target_id="workstation-usb-e",
            max_backup_bytes=140 * 1024**3,
            warning_percent=90,
            expected_revision=0,
            schedule_mode=mode,
            schedule_weekday=weekday,
            schedule_hour=hour,
        )


def test_non_owner_and_stale_revision_fail_closed(tmp_path: Path) -> None:
    service = BackupControlService(tmp_path / "control", _targets())
    with pytest.raises(WebAdminError, match="forbidden"):
        service.snapshot(_actor(AccountRole.ADMIN))
    policy = service.configure(
        _actor(),
        target_id="nas-primary",
        max_backup_bytes=128 * 1024**3,
        warning_percent=85,
        expected_revision=0,
    )
    with pytest.raises(WebAdminError, match="backup_policy_stale"):
        service.configure(
            _actor(),
            target_id="nas-primary",
            max_backup_bytes=128 * 1024**3,
            warning_percent=85,
            expected_revision=policy.revision - 1,
        )


def test_status_threshold_renders_assertive_alert_without_paths(tmp_path: Path) -> None:
    service = BackupControlService(tmp_path / "control", _targets())
    actor = _actor()
    policy = service.configure(
        actor,
        target_id="workstation-usb-e",
        max_backup_bytes=100 * 1024**3,
        warning_percent=90,
        expected_revision=0,
    )
    snapshot = service.snapshot(actor)
    status = BackupStatus(
        "RUNNING",
        "workstation-usb-e",
        "admin-target-20260920T180629Z",
        91 * 1024**3,
        20 * 1024**3,
        policy.max_backup_bytes,
        policy.warning_percent,
        "backup_limit_approaching",
        "2026-09-20T18:06:29Z",
    )
    warned = BackupSnapshot(snapshot.targets, policy, status, True)
    context = {
        "authenticated": True,
        "development_mode": False,
        "flash": None,
        "language_url": "/admin/recovery?lang=en",
        "navigation": navigation("recovery"),
        "page_title": "Backups",
        "unavailable": False,
        "snapshot": warned,
        "policy": policy,
        "policy_operation_id": str(uuid4()),
        "request_operation_id": str(uuid4()),
        "csrf_token": "safe-token",
    }

    html = AdminTemplateRenderer().render("backup_control.html", locale="ru", context=context)

    assert 'role="alert"' in html
    assert 'http-equiv="refresh"' not in html
    assert 'href="/admin/recovery?lang=ru">Обновить сейчас' in html
    assert html.count("Выполняется") == 1
    assert "workstation-usb-e" in html
    assert "E:\\" not in html and "/srv/" not in html
    assert html.count("91,0 GiB") == 1 and "91,0 GiB / 100,0 GiB" in html


def test_malformed_agent_status_fails_closed(tmp_path: Path) -> None:
    service = BackupControlService(tmp_path / "control", _targets())
    (service.root / "status.json").write_text(
        '{"state":"RUNNING","bytes_written":-1}', encoding="utf-8"
    )

    with pytest.raises(WebAdminError, match="backup_control_unavailable"):
        service.snapshot(_actor())


def _contend(root: Path) -> str:
    service = BackupControlService(root, _targets())
    try:
        service.configure(
            _actor(),
            target_id="nas-primary",
            max_backup_bytes=1024**3,
            warning_percent=90,
            expected_revision=0,
        )
        return "updated"
    except WebAdminError as error:
        return error.code


def test_competing_processes_share_policy_revision(tmp_path: Path) -> None:
    with ProcessPoolExecutor(max_workers=2) as pool:
        assert sorted(pool.map(_contend, [tmp_path, tmp_path])) == [
            "backup_policy_stale",
            "updated",
        ]


def test_interrupted_request_recovers_once(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    actor, operation = _actor(), uuid4()
    service = BackupControlService(tmp_path, _targets())
    assert _contend(tmp_path) == "updated"
    write = service._write

    def interrupt(name: str, value: dict[str, object]) -> None:
        if name == "status.json":
            raise RuntimeError("interrupted")
        write(name, value)

    monkeypatch.setattr(service, "_write", interrupt)
    with pytest.raises(RuntimeError, match="interrupted"):
        service.request(actor, operation, 1)
    restarted = BackupControlService(tmp_path, _targets())
    restarted.request(actor, operation, 1)
    assert restarted.snapshot(actor).status.state == "REQUESTED"
    status_file = tmp_path / "status.json"
    status = json.loads(status_file.read_text())
    status["state"] = "COMPLETED"
    status_file.write_text(json.dumps(status))
    restarted.request(actor, operation, 1)
    assert restarted.snapshot(actor).status.state == "COMPLETED"

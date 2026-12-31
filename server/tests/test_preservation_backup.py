import hashlib
import sys
from pathlib import Path

import pytest
from autplay.application.preservation_backup import restore_backup, verify_backup
from autplay.entrypoints.preservation_backup import main


def _backup(root: Path) -> Path:
    payload = b"test-original" * 100000
    digest = hashlib.sha256(payload).hexdigest()
    folder = root / "backups"
    folder.mkdir(parents=True)
    path = folder / digest
    path.write_bytes(payload)
    return path


def test_trial_restore_and_explicit_recovery_are_isolated(tmp_path: Path) -> None:
    root = tmp_path / "source"
    source = _backup(root)
    digest = source.name
    destination = tmp_path / "restored"
    assert verify_backup(root, digest)
    assert list(root.iterdir()) == [root / "backups"]
    assert restore_backup(root, digest, destination)
    restored = destination / "objects" / digest[:2] / digest[2:4] / digest
    assert not restored.samefile(source)
    assert restored.read_bytes() == source.read_bytes()
    assert not list((destination / "staging").iterdir())
    assert not restore_backup(root, digest, destination)
    assert not restore_backup(root, digest, root / "backups/restore")
    source.write_bytes(b"damage")
    assert not verify_backup(root, digest)
    assert hashlib.sha256(restored.read_bytes()).hexdigest() == digest
    failed = tmp_path / "failed"
    assert not restore_backup(root, digest, failed)
    assert not list((failed / "objects").rglob(digest))
    assert not list((failed / "staging").iterdir())


def test_missing_invalid_or_shared_backup_cannot_pass(tmp_path: Path) -> None:
    root = tmp_path / "source"
    source = _backup(root)
    assert not verify_backup(root, "../escape")
    assert not verify_backup(root, "b" * 64)
    (tmp_path / "link").hardlink_to(source)
    assert not verify_backup(root, source.name)
    source.unlink()
    assert not verify_backup(root, source.name)


def test_restore_cli(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]
) -> None:
    root = tmp_path / "source"
    source = _backup(root)
    args = ["preservation_backup", "--root", str(root), "--sha256", source.name]
    monkeypatch.setattr(sys, "argv", args)
    main()
    assert capsys.readouterr().out.strip() == "backup_verified"
    args.extend(["--destination", str(tmp_path / "recovery")])
    main()
    assert capsys.readouterr().out.strip() == "backup_verified"
    with pytest.raises(SystemExit) as failure:
        main()
    assert failure.value.code == 1
    assert capsys.readouterr().err.strip() == "backup_restore_failed"

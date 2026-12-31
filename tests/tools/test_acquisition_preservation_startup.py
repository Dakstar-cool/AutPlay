"""Use a real Vault layout and no database, media provider or network."""

import hashlib
import importlib.util
import sys
import threading
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, Mock
from uuid import uuid4

import pytest
import sqlalchemy
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.application.preservation_vault import verified
from autplay.domain.vault import OpaqueStorageKey, VaultError
from autplay.entrypoints import composition
from autplay.runtime import settings

_PATH = Path(__file__).resolve().parents[2] / "tools/acquisition_vault_bridge.py"
_SPEC = importlib.util.spec_from_file_location("acquisition_preservation_startup", _PATH)
assert _SPEC and _SPEC.loader
bridge = importlib.util.module_from_spec(_SPEC)
sys.modules[_SPEC.name] = bridge
_SPEC.loader.exec_module(bridge)


@pytest.fixture
def operator(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> SimpleNamespace:
    cfg = SimpleNamespace(
        vault_root=tmp_path / "vault",
        vault_low_disk_bytes=12345,
        vault_max_object_bytes=4096,
        vault_max_chunk_bytes=1024,
        direct_vault_upload_enabled=True,
        internet_music_enabled=False,
        yandex_artist_lookup=False,
        jamendo_client_id=None,
        database_url=Mock(),
        catalogue_acquisition_control_root=None,
    )
    engine, sessions, factory, auth = Mock(), MagicMock(), Mock(), Mock()
    monkeypatch.setattr(settings, "load_api_settings", lambda: cfg)
    monkeypatch.setattr(sqlalchemy, "create_engine", Mock(return_value=engine))
    monkeypatch.setattr(sqlalchemy.orm, "sessionmaker", Mock(return_value=sessions))
    monkeypatch.setattr(bridge.Backend, "authorize", auth)
    monkeypatch.setattr(composition, "build_vault_http_service", factory)
    return SimpleNamespace(
        cfg=cfg, engine=engine, auth=auth, factory=factory, state=tmp_path / "state"
    )


def test_read_only_startup_and_same_store_after_mode_switch(
    operator: SimpleNamespace, monkeypatch: pytest.MonkeyPatch
) -> None:
    root = operator.cfg.vault_root
    FilesystemVaultStorage(root)
    payload = b"sample"
    digest = hashlib.sha256(payload).hexdigest()
    obj = root / "objects" / digest[:2] / digest[2:4] / digest
    obj.parent.mkdir(parents=True)
    obj.write_bytes(payload)
    operator.state.mkdir()
    with monkeypatch.context() as locked:
        # A read-only filesystem can reject even mkdir(exist_ok=True) or fsync.
        locked.setattr(Path, "mkdir", Mock(side_effect=PermissionError))
        locked.setattr(FilesystemVaultStorage, "_fsync_parent", Mock(side_effect=PermissionError))
        backend = bridge.Backend(uuid4())
        operator.factory.assert_not_called()
        watcher = bridge.preservation_watcher(backend, operator.state)
        assert not watcher.heartbeat()
        assert not watcher.provider_enabled
        assert watcher.store.minimum_free == 12345 and watcher.store.chunk_bytes == 1024
        assert verified(watcher.store.storage, digest)
        assert not list((root / "staging").iterdir())
    store = watcher.store
    obj.write_bytes(b"damage")
    assert not verified(store.storage, digest)
    mode = operator.state / "mode.txt"
    mode.write_text("enabled")
    assert watcher.heartbeat() and watcher.store is store
    key = OpaqueStorageKey("preserve-" + uuid4().hex)
    store.storage.create_staging(key)
    store.storage.cleanup_staging(key)
    mode.write_text("paused")
    assert not watcher.heartbeat()
    operator.factory.assert_not_called()
    backend.close()


def test_missing_layout_and_denied_owner_do_not_initialize_vault(operator: SimpleNamespace) -> None:
    operator.auth.side_effect = bridge.ReceiptError("owner_not_active")
    with pytest.raises(bridge.ReceiptError, match="owner_not_active"):
        bridge.Backend(uuid4())
    operator.factory.assert_not_called()
    operator.engine.dispose.assert_called_once_with()
    operator.auth.side_effect = None
    backend = bridge.Backend(uuid4())
    with pytest.raises(VaultError):
        bridge.preservation_watcher(backend, operator.state)
    assert not operator.cfg.vault_root.exists()
    operator.factory.assert_not_called()
    backend.close()


def test_concurrent_first_receipts_share_a_single_upload_service(operator: SimpleNamespace) -> None:
    backend = bridge.Backend(uuid4())
    operator.factory.assert_not_called()
    barrier = threading.Barrier(8)
    entered, finish = threading.Event(), threading.Event()

    def build(*args: object) -> object:
        entered.set()
        assert finish.wait(5)
        return object()

    def use_service() -> object:
        barrier.wait(timeout=5)
        return backend.vault

    operator.factory.side_effect = build
    with ThreadPoolExecutor(max_workers=8) as pool:
        futures = [pool.submit(use_service) for _ in range(8)]
        assert entered.wait(5)
        finish.set()
        assert all(future.result(timeout=5) is backend.vault for future in futures)
    operator.factory.assert_called_once_with(operator.cfg, operator.engine)
    backend.close()

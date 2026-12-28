"""Restore process logging after tests exercise real server entry points."""

from __future__ import annotations

import logging
from collections.abc import Iterator
from pathlib import Path

import pytest

POSTGRESQL_TESTS = Path(__file__).parent / "postgresql"
CI_SHARDS = ("core", "access", "device", "self", "sync", "history", "media", "concurrency")
MEDIA_PREFIXES = (
    "test_catalog_",
    "test_discovery_",
    "test_dispatch_",
    "test_ingest_",
    "test_internet_",
    "test_media_source",
    "test_metadata",
    "test_provider_",
    "test_resource_",
    "test_track_",
    "test_upload_",
    "test_vault_",
)


@pytest.fixture(autouse=True)
def restore_root_logging() -> Iterator[None]:
    """An entry point's captured stderr must not outlive its owning test."""
    root = logging.getLogger()
    handlers = root.handlers[:]
    level = root.level
    try:
        yield
    finally:
        root.handlers[:] = handlers
        root.setLevel(level)


def pytest_addoption(parser: pytest.Parser) -> None:
    parser.addoption("--ci-shard", choices=CI_SHARDS, help="Select a CI shard")


def _ci_shard(path: Path) -> str:
    """Keep whole files together and spread the slowest PostgreSQL suites across runners."""
    name = path.name
    # Only core installs Chromium. Keep browser tests ahead of all prefix matches.
    if path.parent != POSTGRESQL_TESTS or name.endswith(("_browser.py", "_playwright.py")):
        return "core"
    if name in {"test_sync_binding_v2_concurrency.py", "test_device_self_v2_authority_recheck.py"}:
        return "concurrency"
    if name == "test_sync_binding_v2_deletion_history.py":
        return "history"
    if name.startswith("test_sync_binding_v2"):
        return "sync"
    if name.startswith(MEDIA_PREFIXES):
        return "media"
    if name == "test_device_admission_v2.py" or name.startswith(
        ("test_portable_", "test_public_access_")
    ):
        return "access"
    if name.startswith(("test_device_self_", "test_device_recovery_")):
        return "self"
    if name.startswith("test_device_"):
        return "device"
    return "core"


def pytest_collection_modifyitems(config: pytest.Config, items: list[pytest.Item]) -> None:
    shard = config.getoption("--ci-shard")
    if shard is None:
        return

    selected = []
    deselected = []
    for item in items:
        owner = _ci_shard(item.path)
        if owner not in CI_SHARDS:
            raise pytest.UsageError(f"Unknown CI shard {owner!r} for {item.nodeid}")
        if owner == shard:
            selected.append(item)
        else:
            deselected.append(item)
    items[:] = selected
    config.hook.pytest_deselected(items=deselected)

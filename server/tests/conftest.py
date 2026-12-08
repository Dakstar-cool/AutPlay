"""Restore process logging after tests exercise real server entry points."""

from __future__ import annotations

import logging
from collections.abc import Iterator
from pathlib import Path

import pytest

POSTGRESQL_TESTS = Path(__file__).parent / "postgresql"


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
    parser.addoption("--ci-shard", choices=("core", "device", "sync"), help="Select a CI shard")


def _ci_shard(path: Path) -> str:
    if path.parent == POSTGRESQL_TESTS:
        if path.name.startswith("test_sync_binding_v2"):
            return "sync"
        # Run admission in core to balance the measured PostgreSQL runtimes.
        if path.name.startswith("test_device_") and path.name != "test_device_admission_v2.py":
            return "device"
    return "core"


def pytest_collection_modifyitems(config: pytest.Config, items: list[pytest.Item]) -> None:
    shard = config.getoption("--ci-shard")
    if shard is None:
        return

    selected = []
    deselected = []
    for item in items:
        if _ci_shard(item.path) == shard:
            selected.append(item)
        else:
            deselected.append(item)
    items[:] = selected
    config.hook.pytest_deselected(items=deselected)

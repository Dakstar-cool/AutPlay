"""Single-slot manual game control. Only the local agent can open its private budget."""

from __future__ import annotations

import json
import os
import stat
import time
from contextlib import suppress
from pathlib import Path
from uuid import UUID

from . import network_budget

_MAX_BYTES = 4096


def _parse(path: Path, info: os.stat_result) -> network_budget.GameRequest | None:
    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > _MAX_BYTES:
        return None
    flags = os.O_RDONLY | getattr(os, "O_NONBLOCK", 0) | getattr(os, "O_NOFOLLOW", 0)
    with os.fdopen(os.open(path, flags), "rb") as stream:
        if not os.path.samestat(info, os.fstat(stream.fileno())):
            return None
        payload = stream.read(_MAX_BYTES + 1)
    if len(payload) > _MAX_BYTES:
        return None
    value = json.loads(payload.decode("utf-8"))
    if not isinstance(value, dict):
        return None
    operation = value.get("operation_id")
    if not isinstance(operation, str) or str(UUID(operation)) != operation:
        return None
    issued, minutes = value.get("issued_at"), value.get("minutes")
    if (
        set(value) != {"version", "operation_id", "issued_at", "minutes"}
        or type(value["version"]) is not int
        or value["version"] != 1
        or type(issued) is not int
        or not 0 <= issued < (1 << 63)
        or type(minutes) is not int
        or not 0 <= minutes <= 1440
    ):
        # A known operation should get a rejection even if its payload is invalid.
        return network_budget.GameRequest(operation, -1, -1)
    return network_budget.GameRequest(operation, issued, minutes)


def poll(path: Path, budget: str | None) -> tuple[dict[str, object] | None, os.stat_result | None]:
    request = None
    captured = None
    if not (path.parent.is_symlink() or path.parent.is_junction()):
        with suppress(OSError, ValueError, RecursionError):
            captured = path.lstat()
            # The API links a completed temporary file into the slot, then unlinks
            # its temporary name. Don't consume a command between those two steps.
            if captured.st_nlink > 1 and abs(time.time() - captured.st_mtime) < 30:
                captured = None
            else:
                request = _parse(path, captured)
    if budget:
        with suppress(network_budget.BudgetUnavailable, OSError, ValueError):
            return network_budget.admin_game(Path(budget), request), captured
    return None, captured


def acknowledge(path: Path, captured: os.stat_result | None) -> None:
    # The API creates the slot with exclusive publication and never removes it.
    # Keep it busy until the heartbeat includes the result, even after a crash.
    if captured is None:
        return
    with suppress(OSError):
        current = path.lstat()
        if (
            os.path.samestat(captured, current)
            and captured.st_mtime_ns == current.st_mtime_ns
            and captured.st_nlink == current.st_nlink
        ):
            path.unlink()

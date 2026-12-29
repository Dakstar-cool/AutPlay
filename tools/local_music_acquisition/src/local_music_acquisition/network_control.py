"""Operate a single host's acquisition budget without starting any downloads."""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
from collections.abc import Sequence
from pathlib import Path

from . import network_budget as budget


def _tx_bytes(interface: str) -> int:
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,14}", interface):
        raise ValueError("invalid interface")
    return int((Path("/sys/class/net") / interface / "statistics/tx_bytes").read_text())


def watch(directory: Path, interface: str, tx_kib_s: int, seconds: int) -> int:
    """Observe only a local Linux interface. No probes or changes to the interface."""
    if tx_kib_s < 1 or not 1 <= seconds <= 86400:
        raise ValueError("invalid threshold or duration")
    budget.configure(directory, observer=True)
    prior = _tx_bytes(interface)
    started = previous = time.monotonic()
    hits = 0
    while previous - started < seconds:
        time.sleep(1)
        current = _tx_bytes(interface)
        now = time.monotonic()
        if current - prior >= tx_kib_s * 1024 * (now - previous):
            # Keep the lower rate for 10s after the last high sample. Never
            # shorten a longer explicit hold. Recovery needs no live monitor.
            budget.configure(directory, protect=10, observer=True)
            hits += 1
        previous, prior = now, current
    return hits


def main(arguments: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path, help="Absolute path, local private directory")
    commands = parser.add_subparsers(dest="action", required=True)
    for name in ("init", "set"):
        sub = commands.add_parser(name)
        sub.add_argument("--kib-s", type=int, required=True)
        sub.add_argument("--quiet-kib-s", type=int, required=True)
    commands.add_parser("init-home", help="Create a shared home budget (02:00-08:00 MSK night)")
    commands.add_parser("home", help="Switch an existing budget to the automatic home schedule")
    commands.add_parser("status")
    commands.add_parser("resume")
    hold = commands.add_parser("protect", aliases=["game"], help="Manually enable the low rate")
    hold.add_argument("--seconds", type=int, required=True)
    monitor = commands.add_parser("watch")
    monitor.add_argument("--interface", required=True)
    monitor.add_argument("--tx-kib-s", type=int, required=True)
    monitor.add_argument("--seconds", type=int, required=True)
    args = parser.parse_args(arguments)
    hits = None
    rates, protect = None, None
    try:
        if args.action == "init":
            budget.initialize(args.directory, args.kib_s, args.quiet_kib_s)
        elif args.action == "init-home":
            budget.initialize_home(args.directory)
        elif args.action == "set":
            rates = (args.kib_s, args.quiet_kib_s)
        elif args.action == "resume":
            protect = 0
        elif args.action in ("protect", "game"):
            if args.seconds <= 0:
                raise ValueError("use resume")
            protect = args.seconds
        elif args.action == "watch":
            hits = watch(args.directory, args.interface, args.tx_kib_s, args.seconds)
        status = budget.configure(
            args.directory, rates=rates, protect=protect, home=args.action == "home"
        )
        result: dict[str, int | str] = {**status}
        if "day_kib_s" in status:
            result["profile"] = "home"
            result["period"] = "night" if status["kib_s"] == status["night_kib_s"] else "day"
            result["mode"] = "game" if status["effective_kib_s"] != status["kib_s"] else "auto"
        if hits is not None:
            result["high_samples"] = hits
    except (budget.BudgetUnavailable, OSError, ValueError):
        print('{"error":"network_budget_unavailable_or_invalid"}', file=sys.stderr)
        return 2
    print(json.dumps(result, sort_keys=True))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

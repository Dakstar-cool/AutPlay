"""Print one anonymous observation from an explicitly selected Linux QA host."""

import argparse
import json
import re
from collections.abc import Sequence
from pathlib import Path
from time import time

from autplay.runtime.host_observations import pressure_file


def _lines(path: Path) -> list[str]:
    try:
        with path.open(encoding="ascii") as stream:
            raw = stream.read(65537)
        return raw.splitlines() if len(raw) <= 65536 else []
    except OSError, UnicodeError:
        return []


def _bytes(rows: list[str], key: str | None, *, network: bool = False) -> list[int] | None:
    if key is None:
        return None
    try:
        if network:
            (line,) = [row for row in rows if row.partition(":")[0].strip() == key]
            counters = line.partition(":")[2].split()
            pair = [int(counters[0]), int(counters[8])]
        else:
            (line,) = [row for row in rows if row.split()[:1] == [key]]
            stats = dict(x.split("=", 1) for x in line.split()[1:])
            pair = [int(stats["rbytes"]), int(stats["wbytes"])]
        return pair if min(pair) >= 0 else None
    except IndexError, KeyError, ValueError:
        return None


def collect(
    proc: Path, io_stat: Path, interface: str, generation: int, vault: str | None, nas: str | None
) -> dict[str, object]:
    if not 0 <= generation < 2**64 or not interface or interface == "lo":
        raise ValueError("invalid generation or interface")
    for device in (vault, nas):
        if device is not None and not re.fullmatch(r"[0-9]+:[0-9]+", device):
            raise ValueError("use major:minor")
    if vault is not None and nas == vault:
        raise ValueError("cannot attribute a shared device to two scopes")
    now = time()
    available = None
    for line in _lines(proc / "meminfo"):
        if match := re.fullmatch(r"MemAvailable:\s+([0-9]+)\s+kB", line):
            available = int(match[1]) * 1024
    devices = _lines(io_stat)
    return {
        "sampled_at": now,
        "generation": generation,
        "memory_free_bytes": available,
        **{
            f"{name}_stall_percent": pressure_file(proc / "pressure" / name)
            for name in ("cpu", "memory", "io")
        },
        "host_network": _bytes(_lines(proc / "net/dev"), interface, network=True),
        "vault": _bytes(devices, vault),
        "nas": _bytes(devices, nas),
    }


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--interface", required=True)
    parser.add_argument("--generation", type=int, required=True)
    parser.add_argument("--io-stat", type=Path, required=True)
    parser.add_argument("--vault-device")
    parser.add_argument("--nas-device")
    args = parser.parse_args(argv)
    try:
        sample = collect(
            Path("/proc"),
            args.io_stat,
            args.interface,
            args.generation,
            args.vault_device,
            args.nas_device,
        )
    except ValueError as exc:
        parser.error(str(exc))
    print(json.dumps(sample, allow_nan=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

"""Operator observations cannot cross attribution or freshness boundaries."""

import json
from pathlib import Path

import pytest
from autplay.entrypoints.dispatch_host import collect
from autplay.runtime.host_observations import HostObservations


def test_host_io_and_network_do_not_use_the_api_or_missing_counters(tmp_path: Path) -> None:
    (tmp_path / "pressure").mkdir()
    (tmp_path / "net").mkdir()
    (tmp_path / "meminfo").write_text("MemAvailable:     500 kB")
    (tmp_path / "pressure/cpu").write_text("some avg10=2.14 avg60=4.2 avg300=0.1 total=450")
    (tmp_path / "net/dev").write_text("wan: 100 0 0 0 0 0 0 0 200\nother: 900 0 0 0 0 0 0 0 700")
    io = tmp_path / "io.stat"
    io.write_text("8:0 rbytes=50 wbytes=200\n8:1 rbytes=100 wbytes=120")
    with pytest.raises(ValueError, match="shared"):
        collect(tmp_path, io, "wan", 1, "8:0", "8:0")
    doc = collect(tmp_path, io, "wan", 1, "8:0", "8:1")
    assert doc["memory_free_bytes"] == 512000 and doc["cpu_stall_percent"] == 2.14
    assert doc["memory_stall_percent"] is None
    assert doc["host_network"] == [100, 200] and doc["nas"] == [100, 120]
    sample = tmp_path / "host.json"
    meter = HostObservations()
    read, write = "read_bytes_per_second", "write_bytes_per_second"

    def send(at: float, **fields: object) -> dict[tuple[str, str], float | None]:
        doc.update(fields, sampled_at=at)
        sample.write_text(json.dumps(doc))
        return meter.read(sample, at + 1)

    assert send(100)[read, "vault"] is None
    active = send(130, vault=[50, 350], host_network=[190, 500], nas=[130, 120])
    assert (active[read, "vault"], active[write, "vault"]) == (0, 5)
    assert (active[read, "host_network"], active[write, "host_network"]) == (3, 10)
    assert (active[read, "nas"], active[write, "nas"]) == (1, 0)
    assert meter.read(sample, 140)[write, "vault"] == 5
    assert send(160, nas=None, vault=[0, 800])[write, "vault"] is None
    assert send(190, nas=[200, 200])[read, "nas"] is None
    assert send(220, generation=2)[read, "host_network"] is None
    assert set(meter.read(sample, 280).values()) == {None}
    assert set(meter.read(sample, 219).values()) == {None}
    for invalid in ({"nas": [False, 0]}, {"cpu_stall_percent": 121}, {"device": "redacted"}):
        assert set(send(220, **invalid).values()) == {None}

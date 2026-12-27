"""Joint budget evidence is only checked offline. There is no policy writer here."""

import hashlib
import json
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.readiness import EXPECTED_MIGRATION_HEAD
from autplay.domain.internal_io import TRAINING_IO_PATHS
from autplay.domain.resource_measurements import MEASUREMENT_PATHS
from autplay.entrypoints.resource_evidence import main, sustained, verify


def document(server: UUID) -> dict[str, Any]:
    metrics = {
        "cpu_peak_percent": 35,
        "disk_busy_peak_percent": 20,
        "network_busy_peak_percent": 20,
        "disk_read_mib_per_second": 5,
        "disk_write_mib_per_second": 5,
        "network_receive_mib_per_second": 5,
        "network_send_mib_per_second": 5,
        "database_p95_ms": 10,
        "queue_wait_p95_ms": 10,
        "queue_depth_max": 1,
        "playback_mib_per_second": 1,
        "transfer_mib_per_second": 5,
        "successful_operations": 10,
        "failed_operations": 0,
        "timed_out_operations": 0,
    }
    return {
        "version": 1,
        "measurement_id": str(uuid4()),
        "server_instance_id": str(server),
        "identity_epoch": 1,
        "environment_sha256": "a" * 64,
        "workload_sha256": "b" * 64,
        "measured_at": (datetime.now(UTC) - timedelta(minutes=2))
        .isoformat()
        .replace("+00:00", "Z"),
        "duration_seconds": 120,
        "sample_count": 20,
        "simultaneous_playbacks": 4,
        "simultaneous_transfers": 4,
        "metrics": metrics,
        "acceptance_maxima": {
            name: 0 if name in {"failed_operations", "timed_out_operations"} else 100
            for name in metrics
        },
        "acceptance_minima": {
            "duration_seconds": 60,
            "sample_count": 10,
            "playback_mib_per_second": 0.1,
            "transfer_mib_per_second": 0.1,
            "successful_operations": 10,
        },
        "workload_paths": sorted(MEASUREMENT_PATHS),
    }


def _raw(data: object) -> bytes:
    return json.dumps(data, sort_keys=True).encode()


def fixture() -> tuple[dict[str, Any], ...]:
    base = document(uuid4())
    base["metrics"].update(
        successful_operations=22, playback_mib_per_second=2, transfer_mib_per_second=4
    )
    env = dict(
        server_instance_id=base["server_instance_id"],
        identity_epoch=base["identity_epoch"],
        migration=EXPECTED_MIGRATION_HEAD,
        isolated=True,
        direct_upload=False,
        direct_ingest=False,
    )
    paths = sorted(MEASUREMENT_PATHS | TRAINING_IO_PATHS)
    minima = dict(minimum_internal_mib_per_second=0.5, minimum_successful_internal_operations=10)
    recipe = dict(
        acceptance_maxima=base["acceptance_maxima"],
        acceptance_minima=base["acceptance_minima"],
        workload_paths=paths,
        **minima,
    )
    base.update(
        environment_sha256=hashlib.sha256(_raw(env)).hexdigest(),
        workload_sha256=hashlib.sha256(_raw(recipe)).hexdigest(),
        simultaneous_playbacks=1,
        simultaneous_transfers=4,
    )
    joint = dict(
        version=3,
        resource_measurement=base,
        simultaneous_internal_io=11,
        workload_paths=sorted(TRAINING_IO_PATHS),
        internal_mib_per_second=11,
        successful_internal_operations=16,
        worst_permitted_mix=True,
        **minima,
    )
    trace = {
        k: base[k] for k in ("measurement_id", "duration_seconds", "sample_count", "measured_at")
    }
    trace["operations"] = [
        dict(
            id=str(i),
            slot="same" if path in {"PLAYBACK_CURRENT_NEXT", "RANGE_SEEK"} else str(i),
            path=path,
            result="successful",
            start_ms=-10,
            end_ms=121000,
            useful_bytes=120 * 1048576,
        )
        for i, path in enumerate(paths)
    ]
    # Six sequential maintenance tickets occupy one place. Five independent ingest
    # executions keep the declared 11 internal places and 11 MiB/s throughout.
    by_path = {r["path"]: r for r in trace["operations"]}
    for i, path in enumerate(
        (
            "PROVIDER_STAGING_CLEANUP",
            "PROVIDER_SCRATCH_RETIREMENT",
            "ORPHAN_RETIREMENT",
            "ORPHAN_MISSING_CHECK",
            "VAULT_INVENTORY",
            "DEVICE_UPLOAD_CLEANUP",
        )
    ):
        by_path[path].update(start_ms=20000 * i, end_ms=20000 * (i + 1), useful_bytes=20 * 1048576)
    for i in range(5):
        extra = dict(by_path["INGEST_ANALYSIS_PUBLICATION"], id=f"bg{i}", slot=f"bg{i}")
        trace["operations"].append(extra)
    return env, recipe, base, joint, trace


def test_sweep_never_adds_a_duplicate_slot_or_ignores_a_gap() -> None:
    assert sustained([(0, 50, "a"), (50, 100, "b"), (-1, 15, "a")], 100) == 1
    assert sustained([(0, 50, "a"), (51, 100, "b")], 100) == 0
    assert sustained([(0, 100, "a"), (1, 99, "b")], 100) == 1
    assert sustained([(0, 100, "a"), (0, 100, "a")], 100) == 1
    assert sustained([(0, 100, "a"), (0, 100, "b")], 100) == 2


def test_report_pair_and_trace_must_match_the_frozen_inputs() -> None:
    env, workload, resource, joint, trace = fixture()
    inputs = [_raw(obj) for obj in (env, workload, resource, joint, trace)]
    output = verify(*inputs)
    assert output["sustained"] == {"playback": 1, "transfer": 4, "internal": 11}
    with pytest.raises(ValueError, match="digest"):
        verify(inputs[0] + b" ", *inputs[1:])
    for value, expected in (
        (dict(start_ms=1), "concurrency"),
        (dict(id="1"), "duplicate"),
        (dict(useful_bytes=0), "rate"),
        (dict(result="timed_out", useful_bytes=0), "missing"),
    ):
        altered = [dict(row) for row in trace["operations"]]
        altered[0].update(value)
        with pytest.raises(ValueError, match=expected):
            verify(
                inputs[0], inputs[1], inputs[2], inputs[3], _raw(dict(trace, operations=altered))
            )
    env["direct_upload"] = True
    resource["environment_sha256"] = hashlib.sha256(_raw(env)).hexdigest()
    with pytest.raises(ValueError, match="topology"):
        verify(_raw(env), _raw(workload), _raw(resource), _raw(joint), _raw(trace))


def _fixed_inputs(targets: object) -> list[bytes]:
    env, workload, resource, joint, trace = fixture()
    workload["active_targets"] = targets
    resource["workload_sha256"] = hashlib.sha256(_raw(workload)).hexdigest()
    return [_raw(obj) for obj in (env, workload, resource, joint, trace)]


@pytest.mark.parametrize(
    "targets",
    [
        {"playback": 4, "transfer": 4, "internal": 11},
        {"playback": 1, "transfer": 5, "internal": 11},
        {"playback": 1, "transfer": 4, "internal": 12},
        {"playback": 1, "transfer": 3, "internal": 11},
        {"playback": True, "transfer": 4, "internal": 11},
        {"playback": 1, "transfer": 4.0, "internal": 11},
        {"playback": 1, "transfer": 4},
        {"playback": 1, "transfer": 4, "internal": 11, "other": 1},
        None,
    ],
)
def test_frozen_targets_must_match_each_sustained_group(targets: object) -> None:
    # Both reports and all 17 successful paths agree on 1/4/11. The recipe is independent.
    with pytest.raises(ValueError, match="active targets"):
        verify(*_fixed_inputs(targets))


def test_fixed_load_requires_targets_without_reclassifying_legacy_reports(
    tmp_path: Path, capsys: pytest.CaptureFixture[str]
) -> None:
    paths = [tmp_path / f"{i}.json" for i in range(5)]
    args = [str(p) for p in paths]
    legacy = [_raw(obj) for obj in fixture()]
    for path, content in zip(paths, legacy, strict=True):
        path.write_bytes(content)
    assert main(args) == 0
    assert json.loads(capsys.readouterr().out)["active_targets_verified"] is False
    assert main(["--fixed-load", *args]) == 2
    assert "active targets" in capsys.readouterr().err
    valid = _fixed_inputs({"transfer": 4, "internal": 11, "playback": 1})
    for path, content in zip(paths, valid, strict=True):
        path.write_bytes(content)
    assert main(["--fixed-load", *args]) == 0
    result = json.loads(capsys.readouterr().out)
    assert result["active_targets_verified"] is True
    assert result["sustained"] == {"playback": 1, "transfer": 4, "internal": 11}


@pytest.mark.parametrize("require_flag", [True, False])
def test_declared_step_rejects_an_extra_listener_even_with_the_same_floor(
    require_flag: bool,
) -> None:
    targets = {"playback": 1, "transfer": 4, "internal": 11}
    env, workload, resource, joint, raw_trace = _fixed_inputs(targets)
    trace = json.loads(raw_trace)
    seek = next(row for row in trace["operations"] if row["path"] == "RANGE_SEEK")
    seek.update(slot="another-listener", start_ms=60000)
    with pytest.raises(ValueError, match="playback concurrency"):
        verify(env, workload, resource, joint, _raw(trace), fixed_load=require_flag)


@pytest.mark.parametrize(
    ("path", "group"), [("DOWNLOAD", "transfer"), ("METADATA_ENRICHMENT", "internal")]
)
def test_right_replacement_is_atomic_but_one_millisecond_of_overlap_changes_the_step(
    path: str, group: str
) -> None:
    env, workload, resource, joint, trace = fixture()
    targets = {"playback": 1, "transfer": 4, "internal": 11}
    workload["active_targets"] = targets
    resource["workload_sha256"] = hashlib.sha256(_raw(workload)).hexdigest()
    first = next(row for row in trace["operations"] if row["path"] == path)
    first.update(end_ms=60000, useful_bytes=60 * 1048576)
    second = dict(first, id="replacement", slot="new-right", start_ms=60000, end_ms=120000)
    trace["operations"].insert(0, second)
    resource["metrics"]["successful_operations"] += 1
    if group == "internal":
        joint["successful_internal_operations"] += 1
    inputs = (_raw(env), _raw(workload), _raw(resource), _raw(joint))
    assert verify(*inputs, _raw(trace), fixed_load=True)["sustained"] == targets
    second["start_ms"] -= 1
    with pytest.raises(ValueError, match=f"{group} concurrency"):
        verify(*inputs, _raw(trace), fixed_load=True)


def test_legacy_trace_still_reports_the_floor_of_a_varying_load() -> None:
    env, workload, resource, joint, trace = fixture()
    seek = next(row for row in trace["operations"] if row["path"] == "RANGE_SEEK")
    seek.update(slot="another-listener", start_ms=60000)
    output = verify(*[_raw(obj) for obj in (env, workload, resource, joint, trace)])
    assert output["active_targets_verified"] is False
    assert output["sustained"] == {"playback": 1, "transfer": 4, "internal": 11}


type _ReportInputs = tuple[bytes, bytes, bytes, bytes]


def _extra_interval(
    owner: str, other: str
) -> tuple[_ReportInputs, dict[str, Any], dict[str, Any], dict[str, Any]]:
    env, workload, resource, joint, trace = fixture()
    workload["active_targets"] = {"playback": 1, "transfer": 4, "internal": 11}
    resource["workload_sha256"] = hashlib.sha256(_raw(workload)).hexdigest()
    paths = {row["path"]: row for row in reversed(trace["operations"])}
    first = paths[owner]
    paths[other]["useful_bytes"] -= 1
    start = max(first["start_ms"], 0) + 10
    extra = dict(first, id="extra", path=other, start_ms=start, end_ms=start + 1, useful_bytes=1)
    trace["operations"].insert(0, extra)
    resource["metrics"]["successful_operations"] += 1
    if other in TRAINING_IO_PATHS:
        joint["successful_internal_operations"] += 1
    inputs = (_raw(env), _raw(workload), _raw(resource), _raw(joint))
    return inputs, trace, first, extra


@pytest.mark.parametrize(
    ("owner", "other", "group"),
    [
        ("DOWNLOAD", "UPLOAD", "transfer"),
        ("INTERNET_ACQUISITION", "A1_ACQUISITION", "transfer"),
        ("INGEST_ANALYSIS_PUBLICATION", "FINALIZED_STAGING_CLEANUP", "internal"),
        ("PROVIDER_STAGING_CLEANUP", "PROVIDER_SCRATCH_RETIREMENT", "internal"),
        ("ORPHAN_RETIREMENT", "ORPHAN_MISSING_CHECK", "internal"),
        ("VAULT_INVENTORY", "DEVICE_UPLOAD_CLEANUP", "internal"),
        ("METADATA_ENRICHMENT", "TRAINING_ROOT_CLEANUP", "internal"),
    ],
)
def test_reused_slot_cannot_hide_a_distinct_right(owner: str, other: str, group: str) -> None:
    inputs, trace, first, extra = _extra_interval(owner, other)
    with pytest.raises(ValueError, match=f"variable {group} concurrency"):
        verify(*inputs, _raw(trace), fixed_load=True)

    # The same label can pass to a different right at an exact half-open boundary.
    extra["end_ms"] = first["end_ms"]
    first["end_ms"] = extra["start_ms"] = (first["start_ms"] + first["end_ms"]) // 2
    assert verify(*inputs, _raw(trace), fixed_load=True)["active_targets_verified"] is True
    extra["start_ms"] += 1
    with pytest.raises(ValueError, match=f"unverified {group} concurrency"):
        verify(*inputs, _raw(trace), fixed_load=True)


@pytest.mark.parametrize(
    ("owner", "path"),
    [
        ("PLAYBACK_CURRENT_NEXT", "RANGE_SEEK"),
        ("UPLOAD", "UPLOAD"),
        ("VAULT_INVENTORY", "VAULT_INVENTORY"),
        ("TRAINING_DATASET_CHECKPOINT", "TRAINING_ROOT_CLEANUP"),
    ],
)
def test_multiple_intervals_of_one_right_still_count_once(owner: str, path: str) -> None:
    inputs, trace, _, _ = _extra_interval(owner, path)
    assert verify(*inputs, _raw(trace), fixed_load=True)["active_targets_verified"] is True


@pytest.mark.parametrize(
    ("path", "same_slot"),
    [
        ("DEVICE_UPLOAD_CLEANUP", False),
        ("DEVICE_UPLOAD_CLEANUP", True),
        ("VAULT_INVENTORY", False),
    ],
)
def test_fixed_step_rejects_two_maintenance_rights_at_constant_total(
    path: str, same_slot: bool
) -> None:
    env, workload, resource, joint, trace = fixture()
    paths = {row["path"]: row for row in trace["operations"]}
    inventory = paths["VAULT_INVENTORY"]
    donor = paths["METADATA_ENRICHMENT"]
    # Replace one millisecond of metadata work with a second active ticket.
    start = inventory["start_ms"]
    slot = inventory["slot"] if same_slot else "another"
    overlap = dict(inventory, id="overlap", path=path, slot=slot, end_ms=start + 1, useful_bytes=1)
    tail = dict(donor, id="tail", start_ms=start + 1, useful_bytes=40 * 1048576 - 1)
    donor.update(end_ms=start, useful_bytes=80 * 1048576)
    trace["operations"].extend([tail, overlap])
    resource["metrics"]["successful_operations"] += 2
    joint["successful_internal_operations"] += 2
    legacy = [_raw(obj) for obj in (env, workload, resource, joint, trace)]
    assert verify(*legacy)["active_targets_verified"] is False
    workload["active_targets"] = {"playback": 1, "transfer": 4, "internal": 11}
    resource["workload_sha256"] = hashlib.sha256(_raw(workload)).hexdigest()
    fixed = [_raw(obj) for obj in (env, workload, resource, joint, trace)]
    with pytest.raises(ValueError, match="overlapping maintenance rights"):
        verify(*fixed)
    with pytest.raises(ValueError, match="overlapping maintenance rights"):
        verify(*fixed, fixed_load=True)

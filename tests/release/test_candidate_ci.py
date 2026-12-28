import re
from copy import deepcopy
from pathlib import Path
from typing import Any

import pytest

from scripts import candidate_ci as ci

REPO = "Dakstar-cool/AutPlay"
SHA = "a" * 40
RUNS = f"repos/{REPO}/actions/runs"
QUERY = f"{RUNS}?branch=master&event=push&head_sha={SHA}&per_page=100"
OK = {"status": "completed", "conclusion": "success"}
MATRIX_WORKFLOWS = ("ci-server.yml", "ci-android.yml")
type Record = dict[str, Any]


class Actions:
    def __init__(self) -> None:
        self.calls: list[str] = []
        self.jobs: dict[str, Record] = {}
        self.by_workflow: dict[str, Record] = {}
        self.expected: dict[str, tuple[int, int]] = {}
        runs: list[Record] = []
        for run_id, (file, required) in enumerate(ci.REQUIRED.items(), start=101):
            self.expected[file] = (run_id, 2)
            runs.append(
                {
                    **OK,
                    "id": run_id,
                    "run_attempt": 2,
                    "path": f".github/workflows/{file}",
                    "event": "push",
                    "head_branch": "master",
                    "head_sha": SHA,
                    "repository": {"full_name": REPO},
                    "head_repository": {"full_name": REPO},
                }
            )
            jobs = [
                {
                    **OK,
                    "name": name,
                    "run_id": run_id,
                    "run_attempt": 2,
                    "head_sha": SHA,
                    "steps": [{**OK, "name": step} for step in steps],
                }
                for name, steps in required.items()
            ]
            path = f"{RUNS}/{run_id}/attempts/2/jobs?per_page=100"
            self.jobs[path] = {"total_count": len(jobs), "jobs": jobs}
            self.by_workflow[file] = self.jobs[path]
            if file == "ci-server.yml":
                self.run = runs[-1]
        self.first: Record = {"total_count": len(runs), "workflow_runs": runs}
        self.last = deepcopy(self.first)

    def get(self, path: str) -> Record:
        self.calls.append(path)
        if path == QUERY:
            return self.first if self.calls.count(QUERY) == 1 else self.last
        return self.jobs[path]


def test_reuses_only_verified_attempts_between_two_snapshots() -> None:
    assert {file: set(jobs) for file, jobs in ci.REQUIRED.items()} == {
        "ci-android.yml": {
            "Android build / Linux / debug",
            "Android build / Linux / release",
            "Android host / Linux",
        },
        "ci-server.yml": {
            "Server tests / Linux / core",
            "Server tests / Linux / access",
            "Server tests / Linux / device",
            "Server tests / Linux / self",
            "Server tests / Linux / sync",
            "Server tests / Linux / history",
            "Server tests / Linux / media",
            "Server tests / Linux / concurrency",
            "Server / Linux",
        },
        "ci-acquisition.yml": {"Acquisition / Linux"},
        "ci-training.yml": {"SONA training / Linux CUDA environment"},
        "ci-gpu-static.yml": {"GPU project / CPU runner"},
    }
    assert all(steps for jobs in ci.REQUIRED.values() for steps in jobs.values())
    api = Actions()
    assert ci.verify(REPO, SHA, api.get) == api.expected
    assert api.calls[0] == api.calls[-1] == QUERY
    assert sorted(api.calls[1:-1]) == sorted(api.jobs)


@pytest.mark.parametrize("file", MATRIX_WORKFLOWS)
def test_required_jobs_and_steps_match_workflow_matrix(file: str) -> None:
    root = Path(__file__).resolve().parents[2]
    workflow = (root / ".github/workflows" / file).read_text(encoding="utf-8")
    template, aggregate = re.findall(r"^    name: (.+)$", workflow, re.MULTILINE)
    # Keep this check limited to a single inline shard list. Extra matrix axes,
    # includes or exclusions would also change the set of jobs required for delivery.
    (matrix,) = re.findall(r"^      matrix:\n((?:        .+\n)+)", workflow, re.MULTILINE)
    shards = re.fullmatch(r"shard: \[([a-z, ]+)\]", matrix.strip())
    assert shards is not None
    jobs = [
        template.replace("${{ matrix.shard }}", shard.strip()) for shard in shards[1].split(",")
    ]
    required = ci.REQUIRED[file]
    assert sorted([*jobs, aggregate]) == sorted(required)
    build, gate = workflow.split(f"    name: {aggregate}\n")
    for job, steps in required.items():
        section = gate if job == aggregate else build
        actual = re.findall(r"^      - name: (.+)$", section, re.MULTILINE)
        assert set(steps).issubset(actual), job


@pytest.mark.parametrize(
    ("file", "missing"),
    [(file, job) for file in MATRIX_WORKFLOWS for job in ci.REQUIRED[file]],
)
def test_rejects_missing_job_even_when_count_matches(file: str, missing: str) -> None:
    api = Actions()
    page = api.by_workflow[file]
    jobs = [job for job in page["jobs"] if job["name"] != missing]
    page.update(jobs=jobs, total_count=len(jobs))
    with pytest.raises(ValueError, match="Incomplete or ambiguous job set"):
        ci.verify(REPO, SHA, api.get)


@pytest.mark.parametrize(
    ("file", "name", "missing"),
    [
        (file, job, step)
        for file in MATRIX_WORKFLOWS
        for job, steps in ci.REQUIRED[file].items()
        for step in steps
    ],
)
def test_rejects_missing_step_in_successful_job(file: str, name: str, missing: str) -> None:
    api = Actions()
    jobs = api.by_workflow[file]["jobs"]
    job = next(item for item in jobs if item["name"] == name)
    job["steps"] = [step for step in job["steps"] if step["name"] != missing]
    with pytest.raises(ValueError, match="Unverified job or test step"):
        ci.verify(REPO, SHA, api.get)


@pytest.mark.parametrize(
    ("target", "field", "value"),
    [
        ("first", "total_count", 101),
        ("run", "path", ".github/workflows/other.yml"),
        ("run", "event", "pull_request"),
        ("run", "head_branch", "feature"),
        ("run", "head_sha", "b" * 40),
        ("run", "repository", {"full_name": "other/AutPlay"}),
        ("run", "head_repository", {"full_name": "other/AutPlay"}),
        ("run", "conclusion", "cancelled"),
        ("server", "total_count", len(ci.REQUIRED["ci-server.yml"]) + 1),
        ("job", "run_id", 999),
        ("job", "run_attempt", 1),
        ("job", "head_sha", "c" * 40),
        ("job", "status", "in_progress"),
        ("job", "conclusion", "failure"),
        ("job", "steps", []),
        ("step", "conclusion", "skipped"),
    ],
)
def test_rejects_untrusted_or_partial_ci(target: str, field: str, value: object) -> None:
    api = Actions()
    server = api.by_workflow["ci-server.yml"]
    job = server["jobs"][0]
    records = {"first": api.first, "run": api.run, "server": server, "job": job}
    records["step"] = job["steps"][0]
    records[target][field] = value
    api.last = deepcopy(api.first)
    with pytest.raises(ValueError):
        ci.verify(REPO, SHA, api.get)


@pytest.mark.parametrize("file", MATRIX_WORKFLOWS)
def test_rejects_duplicate_job_in_place_of_missing_shard(file: str) -> None:
    api = Actions()
    jobs = api.by_workflow[file]["jobs"]
    jobs[0] = deepcopy(jobs[1])
    with pytest.raises(ValueError):
        ci.verify(REPO, SHA, api.get)


def test_rejects_rerun_during_verification() -> None:
    api = Actions()
    api.last["workflow_runs"][0]["run_attempt"] += 1
    with pytest.raises(ValueError):
        ci.verify(REPO, SHA, api.get)


@pytest.mark.parametrize("available", [True, False])
def test_only_positive_evidence_sets_output(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch, available: bool
) -> None:
    api = Actions()
    output = tmp_path / "output"
    output.touch()
    monkeypatch.setenv("SOURCE_COMMIT", SHA)
    monkeypatch.setenv("GITHUB_REPOSITORY", REPO)
    monkeypatch.setenv("GITHUB_OUTPUT", str(output))

    def get(path: str) -> Record:
        if not available:
            raise TimeoutError
        return api.get(path)

    monkeypatch.setattr(ci, "_get", get)
    ci.main()
    assert output.read_text() == ("reuse=true\n" if available else "")


def test_delivery_keeps_full_fallback_and_rebuilds_both_artifacts() -> None:
    root = Path(__file__).resolve().parents[2]
    workflow = (root / ".github/workflows/release-candidate.yml").read_text(encoding="utf-8")
    assert 'source_commit="$(git rev-parse HEAD)"' in workflow
    assert "python3 -I scripts/candidate_ci.py" in workflow
    assert (
        "if: steps.master_ci.outputs.reuse != 'true'\n        run: bash scripts/check.sh"
        in workflow
    )
    fast = workflow.split("if: steps.master_ci.outputs.reuse == 'true'", 1)[1]
    apk, common = fast.split("      - name: Build CPU server image", 1)
    assert "bash scripts/bootstrap.sh" in apk
    assert "--dependency-verification=strict :apps:android:assembleRelease" in apk
    assert "docker build" in common and "master_ci" not in common
    assert "scripts.release_audit_gate generate" in common
    assert "scripts.release_audit_gate verify" in common

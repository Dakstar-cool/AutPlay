"""Identify a complete master push for the exact commit checked out for delivery."""

import json
import os
import re
import subprocess
from collections.abc import Callable
from typing import Any

ANDROID_BUILD_STEPS = ("Run Android host checks", "Upload Android build results")
REQUIRED: dict[str, dict[str, tuple[str, ...]]] = {
    "ci-server.yml": {
        "Server tests / Linux / core": ("Run server checks for this shard",),
        "Server tests / Linux / access": ("Run server checks for this shard",),
        "Server tests / Linux / device": ("Run server checks for this shard",),
        "Server tests / Linux / self": ("Run server checks for this shard",),
        "Server tests / Linux / sync": ("Run server checks for this shard",),
        "Server tests / Linux / history": ("Run server checks for this shard",),
        "Server tests / Linux / media": ("Run server checks for this shard",),
        "Server tests / Linux / concurrency": ("Run server checks for this shard",),
        "Server / Linux": ("Require all server shards to pass",),
    },
    "ci-android.yml": {
        "Android build / Linux / debug": ANDROID_BUILD_STEPS,
        "Android build / Linux / release": ANDROID_BUILD_STEPS,
        "Android host / Linux": (
            "Require all Android builds to pass",
            "Collect Android build results",
            "Verify Android build evidence",
            "Upload short-lived Android build evidence",
        ),
    },
    "ci-acquisition.yml": {
        "Acquisition / Linux": ("Check acquisition lock and static gates", "Run acquisition tests"),
    },
    "ci-training.yml": {
        "SONA training / Linux CUDA environment": (
            "Check training lock and static gates",
            "Run training tests without hardware claims",
        ),
    },
    "ci-gpu-static.yml": {
        "GPU project / CPU runner": (
            "Check isolated GPU lock",
            "Lint isolated GPU project",
            "Check isolated GPU formatting",
            "Type-check isolated GPU project",
            "Test isolated GPU project without accelerator claims",
        ),
    },
}

Record = dict[str, Any]


def _page(data: Record, key: str) -> list[Record]:
    rows: list[Record] = data[key]
    if not isinstance(rows, list) or data["total_count"] != len(rows):
        raise ValueError("Incomplete Actions response")
    return rows


def _success(item: Record) -> bool:
    return item.get("status") == "completed" and item.get("conclusion") == "success"


def _runs(data: Record, repo: str, sha: str) -> dict[str, tuple[int, int]]:
    found: dict[str, tuple[int, int]] = {}
    paths = {f".github/workflows/{name}": name for name in REQUIRED}
    for run in _page(data, "workflow_runs"):
        name = paths.get(run["path"])
        if name is None:
            continue
        run_id, attempt = run["id"], run["run_attempt"]
        if (
            name in found
            or not _success(run)
            or run["event"] != "push"
            or run["head_branch"] != "master"
            or run["head_sha"] != sha
            or run["repository"]["full_name"] != repo
            or run["head_repository"]["full_name"] != repo
            or any(type(n) is not int or n <= 0 for n in (run_id, attempt))
        ):
            raise ValueError(f"Unverified master push for {name}")
        found[name] = (run_id, attempt)
    if found.keys() != REQUIRED.keys() or len({pair[0] for pair in found.values()}) != len(found):
        raise ValueError("Missing or ambiguous CI workflows")
    return found


def verify(repository: str, sha: str, get: Callable[[str], Record]) -> dict[str, tuple[int, int]]:
    if not re.fullmatch(r"[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.-]+", repository) or not re.fullmatch(
        "[0-9a-f]{40}", sha
    ):
        raise ValueError("Invalid source identity")
    base = f"repos/{repository}/actions/runs"
    query = f"{base}?branch=master&event=push&head_sha={sha}&per_page=100"
    runs = _runs(get(query), repository, sha)
    for workflow, (run_id, attempt) in runs.items():
        reply = get(f"{base}/{run_id}/attempts/{attempt}/jobs?per_page=100")
        jobs = _page(reply, "jobs")
        required = REQUIRED[workflow]
        if sorted(job["name"] for job in jobs) != sorted(required):
            raise ValueError(f"Incomplete or ambiguous job set in {workflow}")
        for job in jobs:
            steps = job["steps"]
            if (
                not _success(job)
                or job["run_id"] != run_id
                or job["run_attempt"] != attempt
                or job["head_sha"] != sha
                or not all(_success(step) for step in steps)
                or not set(required[job["name"]]).issubset(step["name"] for step in steps)
            ):
                raise ValueError(f"Unverified job or test step in {workflow}")
    if _runs(get(query), repository, sha) != runs:
        raise ValueError("CI changed during verification")
    return runs


def _get(path: str) -> Record:
    result: Record = json.loads(
        subprocess.check_output(["gh", "api", path], timeout=15, stderr=subprocess.DEVNULL)
    )
    return result


def main() -> None:
    try:
        sha = os.environ["SOURCE_COMMIT"]
        runs = verify(os.environ["GITHUB_REPOSITORY"], sha, _get)
    except (
        KeyError,
        TypeError,
        AttributeError,
        OSError,
        ValueError,
        subprocess.SubprocessError,
    ) as e:
        reason = str(e) if type(e) is ValueError else type(e).__name__
        print(f"Using full release checks ({reason})")
        return
    print(f"Verified master CI for {sha}")
    for workflow, (run_id, attempt) in sorted(runs.items()):
        print(f"{workflow} run {run_id} attempt {attempt}")
    with open(os.environ["GITHUB_OUTPUT"], "a", encoding="utf-8") as output:
        print("reuse=true", file=output)


if __name__ == "__main__":
    main()

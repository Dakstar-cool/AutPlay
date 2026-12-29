"""Operator-run acquisition controller for the private Admin Web spool."""

from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import tempfile
import threading
import time
from pathlib import Path
from uuid import UUID

from . import network_budget, network_game
from .orchestrator import PlaylistDownloadError
from .playlist import SHARED_HEADER
from .providers.base import HTTP_SOURCES, queue_source_order
from .queue import catalogue_pass_receipts, queue_status, retry_unsuccessful, verify_downloads
from .queue_store import exclusive_lock, make_directory, read_json, sync_directory, write_json

_COUNTS = ("pending", "running", "retry", "downloaded", "not_found", "failed", "needs_review")
_PROVIDERS = frozenset(
    {"jamendo", "hitmo", "yt_dlp", "soundcloud", "bandcamp", "yandex", *HTTP_SOURCES}
)
_PROVIDER_COUNTS = ("requests", "downloaded", "misses", "failures", "deferred")
_CATALOGUE_LAUNCH_FAILURE_LIMIT = 3
_CATALOGUE_LAUNCH_RETRY_SECONDS = 60
_BUDGET_PREFLIGHT_EXIT = 78
_BUDGET_UNAVAILABLE = "network_budget_unavailable"
_BUDGET_LAUNCH_FAILED = "network_budget_launch_failed"


class AcquisitionAgent:
    """Execute fixed commands with operator-owned paths and provider configuration."""

    def __init__(self, control: Path, queues: Path, output: Path, launcher: Path) -> None:
        for path in (control, queues, output):
            if not path.is_absolute() or any(
                part.is_symlink() or part.is_junction() for part in (path, *path.parents)
            ):
                raise ValueError("acquisition_agent_path_invalid")
            path.mkdir(parents=True, exist_ok=True, mode=0o700)
        if not launcher.is_absolute() or launcher.is_symlink() or not launcher.is_file():
            raise ValueError("acquisition_agent_launcher_invalid")
        self.control = control
        self.queues = queues
        self.output = output
        self.launcher = launcher
        self.launcher_environment = os.environ.copy()
        enabled_sources: list[str] = []
        for provider in ("HITMO", "YOUTUBE", "SOUNDCLOUD", "BANDCAMP"):
            key = f"ACQUISITION_ENABLE_{provider}"
            value = self.launcher_environment.get(key, "0")
            if value not in {"0", "1"}:
                raise ValueError("acquisition_agent_source_policy_invalid")
            self.launcher_environment[key] = value
            if value == "1":
                enabled_sources.append("yt_dlp" if provider == "YOUTUBE" else provider.casefold())
        if self.launcher_environment.get("ACQUISITION_JAMENDO_ID"):
            enabled_sources.insert(0, "jamendo")
        if self.launcher_environment.get("ACQUISITION_YANDEX_TOKEN"):
            enabled_sources.append("yandex")
        for name in HTTP_SOURCES:
            key = f"ACQUISITION_ENABLE_{name.upper()}"
            flag = self.launcher_environment.setdefault(key, "0")
            if flag not in {"0", "1"}:
                raise ValueError("acquisition_agent_source_policy_invalid")
            if flag == "1":
                enabled_sources.append(name)
        if not enabled_sources:
            raise ValueError("acquisition_agent_source_policy_missing")
        self.source_order = self.launcher_environment.get("ACQUISITION_SOURCE_ORDER", "round-robin")
        self.enabled_sources = queue_source_order(enabled_sources, self.source_order)
        configured = self.launcher_environment.get("ACQUISITION_AUTHORIZED_SOURCES", "").strip()
        rights = {name.strip() for name in configured.split(",")} if configured else set()
        if not rights.issubset(_PROVIDERS):
            raise ValueError("acquisition_agent_authorization_invalid")
        self.declared_sources = frozenset(rights)
        search_bar = self.launcher_environment.get("ACQUISITION_SEARCH_BAR", "1")
        if search_bar not in {"0", "1"}:
            raise ValueError("invalid_search_bar_setting")
        self.search_bar = search_bar == "1" and bool(self.authorized_sources)
        self.active_id: UUID | None = None
        self.process: subprocess.Popen[bytes] | None = None
        self._stopping = False

    @property
    def authorized_sources(self) -> list[str]:
        return [name for name in self.enabled_sources if name in self.declared_sources]

    def run(self, *, interval: float = 10.0) -> None:
        if not 0.2 <= interval <= 60:
            raise ValueError("acquisition_agent_interval_invalid")
        signal.signal(signal.SIGTERM, self._stop)
        signal.signal(signal.SIGINT, self._stop)
        with exclusive_lock(self.control / "agent.lock"):
            stopped = threading.Event()
            search = None
            if self.search_bar:
                from .search_inbox import SearchInbox

                inbox = SearchInbox(
                    self.control,
                    self.authorized_sources,
                    self.launcher_environment,
                    self._write_control_json,
                )
                search = threading.Thread(target=inbox.run, args=(stopped,), name="search-inbox")
                search.start()
            try:
                while not self._stopping:
                    self.tick()
                    time.sleep(interval)
                self._finish_active()
            finally:
                stopped.set()
                if search is not None:
                    search.join()

    def tick(self) -> None:
        if self.process is not None and self.process.poll() is not None:
            self._finish_active()

        # A queued cancellation takes precedence even if submit arrived first.
        def order(path: Path) -> tuple[bool, int, str]:
            try:
                cancellation = read_json(path, max_bytes=4096).get("action") == "cancel"
            except (OSError, PlaylistDownloadError, ValueError, TypeError):
                cancellation = False
            return (not cancellation, path.stat().st_mtime_ns, path.name)

        requests = sorted(
            (self.control / "requests").glob("*.json"),
            key=order,
        )
        for request in requests:
            self._handle_request(request)
        if self.active_id is None:
            self._resume_catalogue_work()
        if self.active_id is not None:
            self._publish(self.active_id)
        enabled = self.enabled_sources
        game_path = self.control / "requests" / "network-game.request"
        game, captured = network_game.poll(
            game_path, self.launcher_environment.get(network_budget.ENV)
        )
        self._write_control_json(
            self.control / "agent.json",
            {
                "schema_version": 1,
                "last_seen_unix": time.time(),
                "active_queue": str(self.active_id) if self.active_id is not None else None,
                "sources": enabled,
                "source_order": self.source_order,
                "search_bar_version": int(self.search_bar),
                "direct_http_sources": [name for name in enabled if name in HTTP_SOURCES],
                "declared_sources": sorted(self.declared_sources),
                "shared_acquisition_version": 1,
                "authorized_sources": [name for name in enabled if name in self.declared_sources],
                "catalogue_version": 1,
                "catalogue_cancel_version": 1,
                "catalogue_execution_version": 1,
                **({"network_game": game} if game is not None else {}),
            },
        )
        network_game.acknowledge(game_path, captured)

    def _handle_request(self, path: Path) -> None:
        queue_id: UUID | None = None
        try:
            request_id = UUID(path.stem)
            if str(request_id) != path.stem:
                raise ValueError("invalid request id")
            value = read_json(path, max_bytes=4_096)
            if (
                set(value)
                not in (
                    {"schema_version", "action", "queue_id"},
                    {
                        "schema_version",
                        "action",
                        "queue_id",
                        "workers",
                        "yt_dlp_concurrency",
                        "soundcloud_concurrency",
                    },
                )
                or type(value["schema_version"]) is not int
                or value["schema_version"] not in (1, 2)
            ):
                raise ValueError("invalid request")
            queue_id = UUID(value["queue_id"])
            if str(queue_id) != value["queue_id"]:
                raise ValueError("invalid queue id")
            action = value["action"]
            # Older agents reject v2 before touching a shared job. Never downgrade a
            # queued shared pass if a different binary takes over the control directory.
            if action == "submit":
                status = read_json(self.control / "status" / f"{queue_id}.json", max_bytes=16_384)
                if (value["schema_version"] == 2) != ("shared_sources" in status):
                    raise ValueError("shared acquisition version mismatch")
            elif value["schema_version"] != 1:
                raise ValueError("invalid action version")
            queue = self.queues / str(queue_id)
            if action == "cancel":
                if set(value) != {"schema_version", "action", "queue_id"} or not self._is_catalogue(
                    queue_id
                ):
                    raise ValueError("invalid cancellation")
                make_directory(queue)
                write_json(queue / "cancelled", {"version": 1})
                write_json(queue / "pause", {"paused": True})
                self._publish(queue_id)
            elif (queue / "cancelled").exists():
                # Even a submit left in the spool while the agent was busy is terminal.
                self._publish(queue_id)
            elif (
                action == "submit"
                and ((queue / "pause").exists() or (queue / "queue.json").is_file())
                and self._is_catalogue(queue_id)
            ):
                # A crash can leave submit in the spool after the first launch.
                # Archive it and let the locked recovery path inspect the queue.
                if (queue / "pause").exists():
                    self._publish(queue_id)
            elif action == "submit":
                if self.active_id is not None:
                    return
                try:
                    self._start(queue_id, value)
                except OSError:
                    if self.active_id is not None or not self._is_catalogue(queue_id):
                        raise
                    self._finish_catalogue_pass(queue_id, False)
            elif action == "configure":
                if self.active_id == queue_id:
                    return
                if set(value) != {
                    "schema_version",
                    "action",
                    "queue_id",
                    "workers",
                    "yt_dlp_concurrency",
                    "soundcloud_concurrency",
                }:
                    raise ValueError("invalid configuration request")
                self._configure(queue_id, value)
            elif action in {"run", "pause", "resume", "retry", "retry_not_found", "verify"}:
                if set(value) != {"schema_version", "action", "queue_id"}:
                    raise ValueError("invalid action request")
                if action == "run" and self.active_id is not None and self.active_id != queue_id:
                    return
                if action in {"pause", "resume"} and self._is_catalogue(queue_id):
                    if not (self.queues / str(queue_id)).is_dir():
                        return
                    if action == "resume" and (queue / "pause").exists():
                        if self.active_id is not None:
                            return
                        try:
                            with exclusive_lock(queue / "queue.lock"):
                                pass
                        except PlaylistDownloadError:
                            return  # The previous agent's child is still draining.
                if self.active_id == queue_id and action in {"retry", "retry_not_found", "verify"}:
                    return
                self._action(queue_id, action)
            else:
                raise ValueError("invalid action")
            handled = self.control / "handled"
            handled.mkdir(parents=True, exist_ok=True, mode=0o700)
            os.replace(path, handled / path.name)
            sync_directory(handled)
            sync_directory(path.parent)
        except (OSError, ValueError, TypeError, KeyError, PlaylistDownloadError):
            # A malformed command cannot block later commands. Error detail is never
            # copied from an exception that might contain a host path or provider URL.
            try:
                if queue_id is not None:
                    self._publish(queue_id, last_error="acquisition_request_invalid")
            except (ValueError, OSError, PlaylistDownloadError):
                pass
            rejected = self.control / "rejected"
            rejected.mkdir(parents=True, exist_ok=True, mode=0o700)
            os.replace(path, rejected / path.name)
            sync_directory(rejected)

    def _shared_sources(self, status: dict[str, object]) -> set[str]:
        submitted = status.get("shared_sources")
        if (
            status.get("catalogue") is not True
            or not isinstance(submitted, list)
            or not submitted
            or not all(isinstance(s, str) and s in _PROVIDERS for s in submitted)
            or len(set(submitted)) != len(submitted)
        ):
            raise ValueError("invalid shared source policy")
        return set(self.authorized_sources).intersection(submitted)

    @staticmethod
    def _restrict_sources(environment: dict[str, str], allowed: set[str]) -> None:
        # run-queue.sh derives the CLI rights switches from the child environment.
        for provider in ("HITMO", "YOUTUBE", "SOUNDCLOUD", "BANDCAMP"):
            name = "yt_dlp" if provider == "YOUTUBE" else provider.casefold()
            if name not in allowed:
                environment[f"ACQUISITION_ENABLE_{provider}"] = "0"
        for name, key in (
            ("jamendo", "ACQUISITION_JAMENDO_ID"),
            ("soundcloud", "ACQUISITION_SOUNDCLOUD_CLIENT_ID"),
            ("yandex", "ACQUISITION_YANDEX_TOKEN"),
        ):
            if name not in allowed:
                environment.pop(key, None)
        for name in HTTP_SOURCES:
            if name not in allowed:
                environment[f"ACQUISITION_ENABLE_{name.upper()}"] = "0"
        environment["ACQUISITION_AUTHORIZED_SOURCES"] = ",".join(sorted(allowed))

    def _start(self, queue_id: UUID, value: dict[str, object]) -> None:
        workers = self._bounded(value.get("workers"), 1, 4)
        youtube = self._bounded(value.get("yt_dlp_concurrency"), 1, 2)
        soundcloud = self._bounded(value.get("soundcloud_concurrency"), 1, 2)
        playlist = self.control / "playlists" / f"{queue_id}.txt"
        if playlist.is_symlink() or not playlist.is_file() or playlist.stat().st_size > 2 * 1024**2:
            raise ValueError("playlist invalid")
        queue = self.queues / str(queue_id)
        queue.mkdir(parents=True, exist_ok=True, mode=0o700)
        if queue.is_symlink():
            raise ValueError("queue invalid")
        environment = self.launcher_environment.copy()
        # Also restrict manual/catalogue launches before passing the environment to the launcher.
        for name in HTTP_SOURCES:
            if name not in self.declared_sources:
                environment[f"ACQUISITION_ENABLE_{name.upper()}"] = "0"
        status = read_json(self.control / "status" / f"{queue_id}.json", max_bytes=16_384)
        with playlist.open("rb") as stream:
            header = stream.readline(256).removeprefix(b"\xef\xbb\xbf").rstrip(b"\r\n")
            shared = header == SHARED_HEADER.encode()
        if shared != ("shared_sources" in status) or (
            shared and status.get("catalogue") is not True
        ):
            raise ValueError("shared acquisition policy missing")
        if status.get("catalogue") is True:
            environment = {k: v for k, v in environment.items() if k != "ACQUISITION_EXPAND_SOURCE"}
            environment["ACQUISITION_CATALOGUE_QUEUE_ID"] = str(queue_id)
            if shared:
                allowed = self._shared_sources(status)
                if not allowed:
                    write_json(queue / "cancelled", {"version": 1})
                    self._publish(queue_id)
                    return
                self._restrict_sources(environment, allowed)
        ordering = []
        if (
            self.source_order != "ordered"
            and len(self.enabled_sources) > 1
            and not environment.get("ACQUISITION_EXPAND_SOURCE")
        ):
            ordering = ["--source-order", self.source_order]
        # Older launchers forward argv but drop the new container environment.
        # Require the CLI handshake here too, before any provider can be used.
        budget = ["--require-network-budget-v1"] if network_budget.ENV in environment else []
        self.process = subprocess.Popen(
            [
                str(self.launcher),
                str(playlist),
                str(queue),
                str(self.output),
                "--workers",
                str(workers),
                "--yt-dlp-concurrency",
                str(youtube),
                "--soundcloud-concurrency",
                str(soundcloud),
                *ordering,
                *budget,
            ],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            start_new_session=True,
            env=environment,
        )
        self.active_id = queue_id
        self._publish(queue_id, state="running", clear_error=bool(budget))

    def _action(self, queue_id: UUID, action: str) -> None:
        queue = self.queues / str(queue_id)
        status = read_json(self.control / "status" / f"{queue_id}.json", max_bytes=16_384)
        catalogue = status.get("catalogue") is True
        if catalogue and action == "resume" and not (queue / "pause").exists():
            return  # Do not relaunch a queue on replay of the same resume.
        # Both a pause and a local budget error can precede the first queue.json.
        retry_manual = (
            not catalogue
            and action == "run"
            and status.get("last_error") in (_BUDGET_UNAVAILABLE, _BUDGET_LAUNCH_FAILED)
        )
        early_control = catalogue and (
            action == "pause" or (action == "resume" and (queue / "pause").is_file())
        )
        if not (queue / "queue.json").is_file() and not (early_control or retry_manual):
            raise ValueError("queue missing")
        if action == "run":
            if self.active_id is not None:
                return
            self._start(queue_id, self._configuration(queue_id))
        elif action == "pause":
            write_json(queue / "pause", {"paused": True})
        elif action == "resume":
            (queue / "pause").unlink(missing_ok=True)
            sync_directory(queue)
            if catalogue and self.active_id is None:
                self._start(queue_id, self._configuration(queue_id))
        elif action in {"retry", "retry_not_found"}:
            retry_unsuccessful(queue, include_not_found=action == "retry_not_found")
        elif action == "verify":
            verify_downloads(queue, output=self.output)
        self._publish(queue_id)

    def _configuration(self, queue_id: UUID) -> dict[str, object]:
        status = read_json(self.control / "status" / f"{queue_id}.json", max_bytes=16_384)
        return {
            "workers": status.get("workers"),
            "yt_dlp_concurrency": status.get("yt_dlp_concurrency"),
            "soundcloud_concurrency": status.get("soundcloud_concurrency"),
        }

    def _is_catalogue(self, queue_id: UUID) -> bool:
        status = read_json(self.control / "status" / f"{queue_id}.json", max_bytes=16_384)
        return status.get("catalogue") is True

    def _configure(self, queue_id: UUID, value: dict[str, object]) -> None:
        status_path = self.control / "status" / f"{queue_id}.json"
        status = read_json(status_path, max_bytes=16_384)
        status["workers"] = self._bounded(value["workers"], 1, 4)
        status["yt_dlp_concurrency"] = self._bounded(value["yt_dlp_concurrency"], 1, 2)
        status["soundcloud_concurrency"] = self._bounded(value["soundcloud_concurrency"], 1, 2)
        self._write_control_json(status_path, status)

    def _publish(
        self,
        queue_id: UUID,
        *,
        state: str | None = None,
        last_error: str | None = None,
        clear_error: bool = False,
    ) -> None:
        status_path = self.control / "status" / f"{queue_id}.json"
        status = read_json(status_path, max_bytes=16_384)
        queue = self.queues / str(queue_id)
        if (queue / "queue.json").is_file():
            summary = queue_status(queue)
            status.update({key: summary[key] for key in _COUNTS})
            status["requested"] = summary["requested"]
            status["paused"] = summary["paused"]
            if state is None:
                state = (
                    "paused"
                    if summary["paused"]
                    else "running"
                    if self.active_id == queue_id
                    else "finished"
                    if summary["state"] == "finished"
                    else "queued"
                )
            runtime_path = queue / "runtime.json"
            if runtime_path.is_file():
                runtime = read_json(runtime_path, max_bytes=65_536)
                raw_providers = runtime.get("providers")
                if isinstance(raw_providers, dict):
                    providers: dict[str, dict[str, int | bool]] = {}
                    for name, metrics in raw_providers.items():
                        if (
                            not isinstance(name, str)
                            or name not in _PROVIDERS
                            or not isinstance(metrics, dict)
                        ):
                            continue
                        counts: dict[str, int] = {}
                        for key in _PROVIDER_COUNTS:
                            number = metrics.get(key)
                            if type(number) is not int or not 0 <= number <= 10_000_000:
                                break
                            counts[key] = number
                        circuit = metrics.get("circuit_open")
                        if len(counts) == len(_PROVIDER_COUNTS) and isinstance(circuit, bool):
                            providers[name] = {**counts, "circuit_open": circuit}
                    status["providers"] = providers
        if status.get("catalogue") is True:
            cancelled = (queue / "cancelled").exists()
            if cancelled or (queue / "pause").exists():
                # A stop file expresses intent. The previous child may still hold the queue.
                state = "cancelling" if cancelled else "running"
                if self.active_id != queue_id:
                    try:
                        with exclusive_lock(queue / "queue.lock"):
                            state = "cancelled" if cancelled else "paused"
                    except PlaylistDownloadError:
                        pass
                status["paused"] = state == "paused"
                if cancelled:
                    status["cancel_version"] = 1
            elif self.active_id == queue_id:
                status["paused"] = False
        if state is not None:
            status["state"] = state
        if last_error is not None or clear_error:
            status["last_error"] = last_error
        self._write_control_json(status_path, status)

    def _catalogue_result(self, queue_id: UUID) -> Path:
        return self.control / "catalogue-results" / f"{queue_id}.json"

    def _complete_catalogue(self, queue_id: UUID) -> None:
        path = self._catalogue_result(queue_id)
        if path.parent.is_symlink() or path.parent.is_junction() or not path.parent.is_dir():
            raise ValueError("catalogue results directory invalid")
        queue = self.queues / str(queue_id)
        receipts = (
            catalogue_pass_receipts(queue, output=self.output)
            if (queue / "queue.json").is_file()
            else {}
        )
        status = read_json(self.control / "status" / f"{queue_id}.json", max_bytes=16_384)
        if "shared_sources" in status:
            allowed = self._shared_sources(status)
            # A local rejection carries no provider or audio. Do not lose that marker:
            # absence of a receipt can send the same item to another download path.
            receipts = {
                key: row
                for key, row in receipts.items()
                if row == {"needs_review": True} or row.get("provider") in allowed
            }
        self._write_control_json(
            path, {"schema_version": 1, "finished_unix": time.time(), "receipts": receipts}
        )

    def _resume_catalogue_work(self) -> None:
        now = time.time()
        for path in sorted((self.control / "status").glob("*.json")):
            try:
                queue_id = UUID(path.stem)
                if str(queue_id) != path.stem:
                    continue
                status = read_json(path, max_bytes=16_384)
                queue = self.queues / str(queue_id)
                if status.get("catalogue") is True and (queue / "cancelled").exists():
                    if status.get("state") != "cancelled":
                        write_json(queue / "pause", {"paused": True})
                        self._publish(queue_id)
                    continue
                if status.get("catalogue") is True and (queue / "pause").exists():
                    if status.get("state") != "paused":
                        self._publish(queue_id)
                    continue
                if (
                    status.get("catalogue") is not True
                    or not (self.control / "handled" / path.name).is_file()
                    or self._catalogue_result(queue_id).exists()
                    or status.get("catalogue_restart_at", 0) > now
                ):
                    continue
                # A child can outlive the agent. Do not publish a result or retry
                # its job while it still owns the queue. Release before spawning.
                with exclusive_lock(queue / "queue.lock"):
                    if (queue / "queue.json").is_file():
                        summary = queue_status(queue)
                        if summary["state"] == "finished":
                            self._complete_catalogue(queue_id)
                            self._publish(queue_id, clear_error=True)
                            continue
                        if (
                            not summary["pending"]
                            and not summary["running"]
                            and summary["next_retry_unix"] > now
                        ):
                            continue
                try:
                    self._start(queue_id, self._configuration(queue_id))
                except OSError:
                    if self.active_id is not None:
                        raise
                    self._finish_catalogue_pass(queue_id, False)
                return
            except (OSError, ValueError, TypeError, PlaylistDownloadError):
                # Leave the spool intact for recovery after a transient local failure.
                if self.active_id is not None:
                    return
                continue

    def _finish_catalogue_pass(self, queue_id: UUID, successful: bool) -> None:
        queue = self.queues / str(queue_id)
        if self._stopping or (queue / "pause").exists() or (queue / "cancelled").exists():
            self._publish(queue_id)
            return
        summary = queue_status(queue) if (queue / "queue.json").is_file() else None
        if summary is not None and summary["state"] == "finished":
            self._complete_catalogue(queue_id)
            self._publish(queue_id, state="finished", clear_error=True)
            return
        if successful and summary is not None:
            self._publish(queue_id, state="queued", clear_error=True)
            return
        path = self.control / "status" / f"{queue_id}.json"
        status = read_json(path, max_bytes=16_384)
        failures = status.get("catalogue_launch_failures", 0) + 1
        status.update(
            catalogue_launch_failures=failures,
            catalogue_restart_at=time.time() + _CATALOGUE_LAUNCH_RETRY_SECONDS,
        )
        self._write_control_json(path, status)
        exhausted = failures >= _CATALOGUE_LAUNCH_FAILURE_LIMIT
        if exhausted:
            self._complete_catalogue(queue_id)
        self._publish(
            queue_id,
            state="failed" if exhausted else "queued",
            last_error="acquisition_run_failed",
        )

    def _budget_launch_error(self, queue_id: UUID, *, transient: bool) -> None:
        # A completed catalogue receipt would allow the server to try other sources.
        # Local configuration failures must never produce such a receipt.
        path = self.control / "status" / f"{queue_id}.json"
        status = read_json(path, max_bytes=16_384)
        error = _BUDGET_UNAVAILABLE if transient else _BUDGET_LAUNCH_FAILED
        if status.get("catalogue") is not True:
            self._publish(queue_id, state="failed", last_error=error)
            return
        queue = self.queues / str(queue_id)
        if transient:
            status["catalogue_restart_at"] = time.time() + _CATALOGUE_LAUNCH_RETRY_SECONDS
            self._write_control_json(path, status)
        elif not (queue / "cancelled").exists():
            # Exit 2 includes an older image rejecting the required CLI switch.
            # Wait for explicit resume after the operator has fixed the configuration.
            write_json(queue / "pause", {"paused": True})
        self._publish(queue_id, state="queued", last_error=error)

    def _finish_active(self) -> None:
        process, queue_id = self.process, self.active_id
        if process is None or queue_id is None:
            return
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(timeout=210)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
        result = process.returncode
        self.process = None
        self.active_id = None
        if network_budget.ENV in self.launcher_environment and result in (
            2,
            _BUDGET_PREFLIGHT_EXIT,
        ):
            self._budget_launch_error(queue_id, transient=result == _BUDGET_PREFLIGHT_EXIT)
            return
        successful_pass = result in {0, 1, 75}
        if self._is_catalogue(queue_id):
            self._finish_catalogue_pass(queue_id, successful_pass)
            return
        self._publish(
            queue_id,
            state=None if successful_pass else "failed",
            last_error=None if successful_pass else "acquisition_run_failed",
            clear_error=successful_pass,
        )

    def _stop(self, _signal: int, _frame: object) -> None:
        self._stopping = True

    @staticmethod
    def _write_control_json(path: Path, value: object) -> None:
        """Publish status readable by the API's shared private Unix group."""
        # A reply expires in seconds and cannot be consumed after a restart.
        # Keep atomic visibility. All durable control records still sync to disk.
        transient = path.parent.name == "search" and path.suffix in {".reply", ".thumb"}
        descriptor, name = tempfile.mkstemp(prefix=".acquisition-", dir=path.parent)
        temporary = Path(name)
        try:
            with os.fdopen(descriptor, "w", encoding="utf-8") as handle:
                if os.name != "nt":
                    os.fchmod(handle.fileno(), 0o660)
                json.dump(value, handle, ensure_ascii=False, sort_keys=True)
                handle.write("\n")
                handle.flush()
                if not transient:
                    os.fsync(handle.fileno())
            os.replace(temporary, path)
            if not transient:
                sync_directory(path.parent)
        finally:
            temporary.unlink(missing_ok=True)

    @staticmethod
    def _bounded(value: object, lower: int, upper: int) -> int:
        if not isinstance(value, int) or isinstance(value, bool) or not lower <= value <= upper:
            raise ValueError("invalid concurrency")
        return value


def main() -> None:
    parser = argparse.ArgumentParser(description="Run the operator-owned acquisition web agent.")
    parser.add_argument("--control-root", type=Path, required=True)
    parser.add_argument("--queue-root", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--launcher", type=Path, required=True)
    args = parser.parse_args()
    AcquisitionAgent(args.control_root, args.queue_root, args.output_dir, args.launcher).run()


if __name__ == "__main__":
    main()

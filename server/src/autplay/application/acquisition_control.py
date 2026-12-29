"""Owner-only handoff to the independently deployed file acquisition agent."""

from __future__ import annotations

import base64
import json
import math
import os
import re
import stat
import tempfile
import time
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path
from typing import Any, TypedDict
from uuid import UUID, uuid4

from autplay.domain.acquisition_policy import MAX_REFERENCE_SECONDS
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.web_admin import WebActor, WebAdminError

MAX_PLAYLIST_BYTES = 2 * 1024 * 1024
MAX_CATALOGUE_ROWS = 10_000
_CATALOGUE_HEADER = "recording_mbid\tartist\ttitle\talbum\tduration_ms"
_SHARED_HEADER = "request_id\tartist\ttitle\talbum\tduration_ms\trecording_mbid"
_IDENTITY = re.compile(r"^[^\x00-\x1f\x7f]{1,200}$")
_ACTIONS = frozenset({"run", "pause", "resume", "retry", "retry_not_found", "verify"})
_COUNTS = ("pending", "running", "retry", "downloaded", "not_found", "failed", "needs_review")
DIRECT_HTTP_SOURCES = ("zvyki", "zvukofon", "lightaudio", "morsmusic")
_PROVIDERS = frozenset(
    {"jamendo", "hitmo", "yt_dlp", "soundcloud", "bandcamp", "yandex", *DIRECT_HTTP_SOURCES}
)
_PROVIDER_COUNTS = ("requests", "downloaded", "misses", "failures", "deferred")
_GAME_REQUEST = "network-game.request"
CATALOGUE_CAPABILITIES = (
    "catalogue_version",
    "catalogue_execution_version",
    "catalogue_cancel_version",
)


@dataclass(frozen=True, slots=True)
class CatalogueAgentStatus:
    sources: tuple[str, ...]
    missing: tuple[str, ...]
    authorized_sources: tuple[str, ...] = ()
    shared_supported: bool = False
    declared_sources: tuple[str, ...] = ()
    direct_http_sources: tuple[str, ...] = ()
    search_bar: bool = False
    source_order: str = "ordered"

    @property
    def shared_ready(self) -> bool:
        return self.ready and self.shared_supported and bool(self.authorized_sources)

    @property
    def ready(self) -> bool:
        return bool(self.sources) and not self.missing


def _valid_identity(value: str) -> bool:
    cleaned = value.strip()
    return _IDENTITY.fullmatch(cleaned) is not None and all(char.isprintable() for char in cleaned)


@dataclass(frozen=True, slots=True)
class AcquisitionProviderView:
    name: str
    counts: dict[str, int]
    circuit_open: bool


class GameModeStatus(TypedDict):
    available: bool
    pending: bool
    base_kib_s: int
    remaining_ms: int
    operation_id: str
    last_operation_id: str | None
    result: str | None


@dataclass(frozen=True, slots=True)
class AcquisitionQueueView:
    queue_id: UUID
    state: str
    counts: dict[str, int]
    requested: int
    paused: bool
    workers: int
    yt_dlp_concurrency: int
    soundcloud_concurrency: int
    last_error: str | None
    providers: tuple[AcquisitionProviderView, ...]


@dataclass(frozen=True, slots=True)
class CatalogueAcquisitionTrack:
    recording: UUID
    artist: str
    title: str
    album: str | None
    duration_ms: int

    def line(self) -> str:
        if not (
            self.artist.strip()
            and self.title.strip()
            and all(
                len(text) <= 1000 and (not text or text.isprintable())
                for text in (self.artist, self.title, self.album or "")
            )
            and 1 <= self.duration_ms <= MAX_REFERENCE_SECONDS * 1000
        ):
            raise ValueError("catalogue_acquisition_track_invalid")
        return "\t".join(
            (str(self.recording), self.artist, self.title, self.album or "", str(self.duration_ms))
        )


class AcquisitionControlService:
    """Write bounded commands only; the API never opens Docker or provider credentials."""

    def __init__(self, root: Path, *, catalogue_owner: UUID | None = None) -> None:
        if not root.is_absolute() or root == Path(root.anchor):
            raise ValueError("acquisition control root must be a bounded absolute path")
        if any(part.is_symlink() or part.is_junction() for part in (root, *root.parents)):
            raise ValueError("acquisition control root cannot traverse links")
        self._root = root
        self._catalogue_owner = catalogue_owner
        names: tuple[str, ...] = ("requests", "playlists", "status")
        if catalogue_owner is not None:
            names += ("catalogue-results", "search")
        for name in names:
            directory = root / name
            if directory.is_symlink() or directory.is_junction():
                raise ValueError("acquisition control directory cannot be a link")
            created = not directory.exists()
            directory.mkdir(parents=True, exist_ok=True, mode=0o2770)
            if created and os.name != "nt":
                directory.chmod(0o2770)

    def queues(self, actor: WebActor) -> tuple[AcquisitionQueueView, ...]:
        self._owner(actor)
        result: list[AcquisitionQueueView] = []
        for path in sorted((self._root / "status").glob("*.json"), reverse=True)[:50]:
            try:
                queue_id = UUID(path.stem)
                value = self._read(path)
                counts = {key: self._number(value.get(key), 0, 10_000) for key in _COUNTS}
                state = value.get("state")
                if state not in {
                    "queued",
                    "running",
                    "paused",
                    "finished",
                    "failed",
                    "cancelling",
                    "cancelled",
                }:
                    raise ValueError("invalid state")
                raw_error = value.get("last_error")
                last_error = (
                    raw_error
                    if isinstance(raw_error, str) and re.fullmatch(r"[a-z0-9_.-]{1,100}", raw_error)
                    else None
                )
                raw_providers = value.get("providers", {})
                if not isinstance(raw_providers, dict):
                    raise ValueError("provider metrics invalid")
                providers: list[AcquisitionProviderView] = []
                for name, raw_metrics in sorted(raw_providers.items()):
                    if name not in _PROVIDERS or not isinstance(raw_metrics, dict):
                        raise ValueError("provider metrics invalid")
                    circuit_open = raw_metrics.get("circuit_open")
                    if not isinstance(circuit_open, bool):
                        raise ValueError("provider metrics invalid")
                    providers.append(
                        AcquisitionProviderView(
                            name,
                            {
                                key: self._number(raw_metrics.get(key), 0, 10_000_000)
                                for key in _PROVIDER_COUNTS
                            },
                            circuit_open,
                        )
                    )
                result.append(
                    AcquisitionQueueView(
                        queue_id=queue_id,
                        state=state,
                        counts=counts,
                        requested=self._number(value.get("requested"), 0, 10_000),
                        paused=value.get("paused") is True,
                        workers=self._number(value.get("workers"), 1, 4),
                        yt_dlp_concurrency=self._number(value.get("yt_dlp_concurrency"), 1, 2),
                        soundcloud_concurrency=self._number(
                            value.get("soundcloud_concurrency"), 1, 2
                        ),
                        last_error=last_error,
                        providers=tuple(providers),
                    )
                )
            except (OSError, ValueError, TypeError) as error:
                raise WebAdminError("acquisition_control_unavailable") from error
        return tuple(result)

    def agent_online(self, actor: WebActor) -> bool:
        self._owner(actor)
        return self._online_agent() is not None

    def game_mode(self, actor: WebActor) -> GameModeStatus:
        """Only report an acknowledged, fresh home profile. The agent owns its database."""
        self._owner(actor)
        status: GameModeStatus = {
            "available": False,
            "pending": False,
            "base_kib_s": 0,
            "remaining_ms": 0,
            "operation_id": str(uuid4()),
            "last_operation_id": None,
            "result": None,
        }
        requests = self._root / "requests"
        if requests.is_symlink() or requests.is_junction() or not requests.is_dir():
            return status
        # The agent leaves the slot occupied until the matching heartbeat is published.
        pending = os.path.lexists(requests / _GAME_REQUEST)
        heartbeat = self._online_agent()
        if heartbeat is None:
            return status
        game = heartbeat.get("network_game")
        seen = heartbeat["last_seen_unix"]
        if not isinstance(seen, int | float) or not isinstance(game, dict):
            return status
        if set(game) != {"version", "operation_id", "result", "base_kib_s", "remaining_ms"}:
            return status
        base, remaining = game["base_kib_s"], game["remaining_ms"]
        operation, result = game["operation_id"], game["result"]
        if (
            type(game["version"]) is not int
            or game["version"] != 1
            or type(base) is not int
            or base not in (1024, 2048)
            or type(remaining) is not int
            or not 0 <= remaining <= 86_400_000
            or (operation is None) != (result is None)
            or result not in (None, "applied", "rejected")
        ):
            return status
        if operation is not None:
            try:
                if not isinstance(operation, str) or str(UUID(operation)) != operation:
                    return status
            except ValueError:
                return status
        age = time.time() - seen
        if not 0 <= age <= 30:
            return status
        return {
            "available": True,
            "pending": pending,
            "base_kib_s": base,
            "remaining_ms": max(0, remaining - int(age * 1000)),
            "operation_id": status["operation_id"],
            "last_operation_id": operation,
            "result": result,
        }

    def request_game_mode(
        self, actor: WebActor, operation_id: UUID, *, minutes: int
    ) -> GameModeStatus:
        """Queue one explicit start or stop. Never replace a request awaiting acknowledgement."""
        self._owner(actor)
        self._number(minutes, 0, 1440)
        status = self.game_mode(actor)
        if not status["available"]:
            raise WebAdminError("game_mode_unavailable")
        if (
            status["pending"]
            or status["last_operation_id"] == str(operation_id)
            or (minutes > 0) == (status["remaining_ms"] > 0)
        ):
            raise WebAdminError("game_mode_conflict")
        command = {
            "version": 1,
            "operation_id": str(operation_id),
            "issued_at": int(time.time()),
            "minutes": minutes,
        }
        try:
            self._write_new(
                self._root / "requests" / _GAME_REQUEST,
                json.dumps(command, separators=(",", ":")).encode("ascii"),
            )
        except WebAdminError as error:
            if isinstance(error.__cause__, FileExistsError):
                raise WebAdminError("game_mode_conflict") from error
            raise
        status["pending"] = True
        return status

    def _online_agent(self) -> dict[str, object] | None:
        return self.read_heartbeat(self._root)

    @classmethod
    def read_heartbeat(cls, root: Path) -> dict[str, object] | None:
        path = root / "agent.json"
        try:
            if not path.is_file() or path.is_symlink():
                return None
            document = cls._read(path)
            seen = document.get("last_seen_unix")
            if (
                type(document.get("schema_version")) is int
                and document["schema_version"] == 1
                and isinstance(seen, int | float)
                and not isinstance(seen, bool)
                and 0 <= time.time() - seen <= 30
            ):
                return document
        except OSError, ValueError, TypeError, OverflowError, RecursionError:
            pass
        return None

    def agent_sources(self, actor: WebActor) -> tuple[str, ...]:
        self._owner(actor)
        return self._agent_sources(self._online_agent())

    @staticmethod
    def _agent_sources(document: dict[str, object] | None) -> tuple[str, ...]:
        values = document.get("sources") if document is not None else None
        if (
            not isinstance(values, list)
            or not 1 <= len(values) <= len(_PROVIDERS)
            or any(not isinstance(name, str) or name not in _PROVIDERS for name in values)
            or len(set(values)) != len(values)
        ):
            return ()
        return tuple(values)

    @classmethod
    def catalogue_status(cls, root: Path) -> CatalogueAgentStatus:
        """Read only. Use the same negotiation for rollout checks and live requests."""
        agent = cls.read_heartbeat(root)
        if agent is None:
            return CatalogueAgentStatus((), ("heartbeat",))
        missing = tuple(
            key
            for key in CATALOGUE_CAPABILITIES
            if type(agent.get(key)) is not int or agent[key] != 1
        )
        sources = cls._agent_sources(agent)
        version = agent.get("shared_acquisition_version")
        supported = type(version) is int and version == 1
        authorized = cls._agent_sources({"sources": agent.get("authorized_sources")})
        declared = cls._agent_sources({"sources": agent.get("declared_sources", list(authorized))})
        direct_http = cls._agent_sources({"sources": agent.get("direct_http_sources")})
        if (
            not supported
            or not set(authorized).issubset(sources)
            or not set(authorized).issubset(declared)
            or set(direct_http) != set(sources).intersection(DIRECT_HTTP_SOURCES)
        ):
            authorized = ()
        return CatalogueAgentStatus(
            sources,
            missing if sources else (*missing, "sources"),
            authorized,
            supported,
            declared,
            direct_http,
            type(agent.get("search_bar_version")) is int and agent["search_bar_version"] == 1,
            "round-robin" if agent.get("source_order") == "round-robin" else "ordered",
        )

    def search_sources(
        self,
        actor: Principal,
        query: str,
        sources: tuple[str, ...],
        *,
        progress: Callable[[dict[str, list[dict[str, Any]]]], None] | None = None,
        artwork_only: bool = False,
    ) -> dict[str, list[dict[str, Any]]]:
        """One short-lived owner request. Never pass URLs or credentials to the API."""
        self._require_catalogue_owner(actor)
        status = self.catalogue_status(self._root)
        if not status.shared_ready or not status.search_bar or not _valid_identity(query):
            return {}
        names = [s for s in status.authorized_sources if s != "yt_dlp" and s in sources]
        if not names or (
            artwork_only and (names not in (["soundcloud"], ["lightaudio"]) or progress is not None)
        ):
            return {}
        directory = self._root / "search"
        if directory.is_symlink() or directory.is_junction():
            return {}
        # A visible cover must never occupy the inbox for a new search.
        request = directory / (str(uuid4()) + (".cover" if artwork_only else ".query"))
        reply = request.with_suffix(".thumb" if artwork_only else ".reply")
        budget = 3.8 if artwork_only else 5.0
        deadline = time.monotonic() + budget
        try:
            self._write_new(
                request,
                json.dumps(
                    {
                        "version": 1,
                        "query": query,
                        "sources": names,
                        **({"progressive": True} if progress else {}),
                        **({"artwork_only": True} if artwork_only else {}),
                        "expires": time.time() + budget,
                    }
                ).encode(),
            )
            seen: set[str] = set()
            eager_until = time.monotonic() + 0.4
            revision = None
            while time.monotonic() < deadline:
                # The agent atomically replaces a cumulative page. Poll for a new
                # revision without repeatedly decoding the same (up to 1 MiB) JSON.
                try:
                    info = reply.stat(follow_symlinks=False)
                except FileNotFoundError:
                    current = None
                else:
                    if not stat.S_ISREG(info.st_mode):
                        break
                    current = (info.st_ino, info.st_mtime_ns, info.st_size)
                if current is not None and current != revision:
                    revision = current
                    document = self._read(reply, max_bytes=1024**2)
                    results = document.get("results")
                    if document.get("version") != 1 or not isinstance(results, dict):
                        break
                    page = {
                        name: [row for row in rows[:25] if isinstance(row, dict)]
                        for name, rows in results.items()
                        if name in names and isinstance(rows, list)
                    }
                    if document.get("pending") is not True:
                        return page
                    if progress and page.keys() - seen:
                        seen.update(page)
                        progress(page)
                if not request.exists():
                    break
                eager = not seen and time.monotonic() < eager_until
                time.sleep((0.012 if eager else 0.02) if progress else 0.05)
        except OSError, ValueError, WebAdminError:
            return {}
        finally:
            request.unlink(missing_ok=True)
            reply.unlink(missing_ok=True)
        return {}

    def search_cover(self, actor: Principal, source: str, ref: str) -> bytes | None:
        self._require_catalogue_owner(actor)
        status = self.catalogue_status(self._root)
        directory = self._root / "search"
        if (
            not status.shared_ready
            or not status.search_bar
            or source not in status.authorized_sources
            or source == "yt_dlp"
            or not re.fullmatch("[0-9a-f]{64}", ref)
            or directory.is_symlink()
            or directory.is_junction()
        ):
            return None
        request = directory / f"{uuid4()}.cover"
        reply = request.with_suffix(".thumb")
        deadline = time.monotonic() + 5.5
        try:
            self._write_new(
                request,
                json.dumps(
                    {
                        "version": 1,
                        "source": source,
                        "ref": ref,
                        "expires": time.time() + 5.5,
                    }
                ).encode(),
            )
            while time.monotonic() < deadline and request.is_file():
                if reply.is_file():
                    doc = self._read(reply, max_bytes=720000)
                    data = doc.get("data")
                    if (
                        doc.get("version") == 1
                        and doc.get("ref") == ref
                        and isinstance(data, str)
                        and data
                    ):
                        return base64.b64decode(data, validate=True)
                    break
                time.sleep(0.06)
        except OSError, ValueError, WebAdminError:
            return None
        finally:
            request.unlink(missing_ok=True)
            reply.unlink(missing_ok=True)
        return None

    def catalogue_available(self, actor: Principal) -> bool:
        return (
            actor.user_id == self._catalogue_owner
            and actor.role is AccountRole.OWNER
            and self.catalogue_status(self._root).ready
        )

    def submit_catalogue(
        self,
        actor: Principal,
        queue: UUID,
        tracks: list[CatalogueAcquisitionTrack],
        *,
        shared: bool = False,
        recording_mbid: UUID | None = None,
    ) -> bool:
        self._require_catalogue_owner(actor)
        agent = self.catalogue_status(self._root)
        if not agent.ready or not 1 <= len(tracks) <= MAX_CATALOGUE_ROWS:
            return False
        if shared:
            if not agent.shared_ready or len(tracks) != 1:
                return False
            line = tracks[0].line() + "\t" + (str(recording_mbid) if recording_mbid else "")
            payload = f"{_SHARED_HEADER}\n{line}\n".encode()
        else:
            payload = (
                "\n".join([_CATALOGUE_HEADER, *(track.line() for track in tracks)]) + "\n"
            ).encode()
        if len(payload) > MAX_PLAYLIST_BYTES:
            return False
        playlist = self._root / "playlists" / f"{queue}.txt"
        status = self._root / "status" / f"{queue}.json"
        command = self._root / "requests" / f"{queue}.json"
        if playlist.exists() or playlist.is_symlink():
            if (
                playlist.is_symlink()
                or playlist.stat().st_size != len(payload)
                or playlist.read_bytes() != payload
            ):
                raise WebAdminError("operation_conflict")
        else:
            self._write_new(playlist, payload)
        options = {"workers": 2, "yt_dlp_concurrency": 1, "soundcloud_concurrency": 1}
        if not status.exists():
            self._write_new(
                status,
                self._queued_status(
                    options, catalogue=True, authorized=agent.authorized_sources if shared else ()
                ),
            )
        else:
            previous = self._read(status)
            if previous.get("catalogue") is not True or ("shared_sources" in previous) != shared:
                raise WebAdminError("operation_conflict")
        if not (command.exists() or (self._root / "handled" / command.name).exists()):
            self._write_new(command, self._submit_command(queue, options, shared=shared))
        return True

    def submitted_sources(self, actor: Principal, queue: UUID) -> tuple[str, ...]:
        self._require_catalogue_owner(actor)
        status = self._read(self._root / "status" / f"{queue}.json")
        if status.get("catalogue") is not True:
            return ()
        return self._agent_sources({"sources": status.get("shared_sources")})

    def catalogue_progress(self, actor: Principal, queue: UUID) -> dict[str, int] | None:
        self._require_catalogue_owner(actor)
        value = self._read(self._root / "status" / f"{queue}.json")
        if value.get("catalogue") is not True or value.get("state") != "running":
            return None
        total = self._number(value.get("requested"), 0, MAX_CATALOGUE_ROWS)
        processed = sum(
            self._number(value.get(name), 0, total)
            for name in ("downloaded", "not_found", "failed", "needs_review")
        )
        if not 0 <= processed < total:
            return None
        return {"total": total, "processed": processed}

    def catalogue_receipts(
        self,
        actor: Principal,
        queue: UUID,
    ) -> tuple[float, dict[str, object]] | None:
        self._require_catalogue_owner(actor)
        path = self._root / "catalogue-results" / f"{queue}.json"
        if not path.exists():
            return None
        result = self._read(path, max_bytes=32 * 1024**2)
        finished = result.get("finished_unix")
        receipts = result.get("receipts")
        if (
            result.get("schema_version") != 1
            or type(finished) not in {int, float}
            or not isinstance(finished, int | float)
            or not math.isfinite(finished)
            or not isinstance(receipts, dict)
            or len(receipts) > MAX_CATALOGUE_ROWS
        ):
            raise ValueError("catalogue_acquisition_result_invalid")
        return float(finished), receipts

    def _require_catalogue_owner(self, actor: Principal) -> None:
        if actor.user_id != self._catalogue_owner or actor.role is not AccountRole.OWNER:
            raise WebAdminError("forbidden")

    def catalogue_cancelled(self, actor: Principal, queue: UUID) -> bool:
        self._require_catalogue_owner(actor)
        status = self._read(self._root / "status" / f"{queue}.json")
        if status.get("catalogue") is not True:
            raise WebAdminError("acquisition_queue_missing")
        return status.get("state") == "cancelled" and status.get("cancel_version") == 1

    def control_catalogue(self, actor: Principal, request: UUID, queue: UUID, action: str) -> None:
        self._require_catalogue_owner(actor)
        if action not in {"pause", "resume", "cancel"}:
            raise WebAdminError("acquisition_action_invalid")
        status = self._root / "status" / f"{queue}.json"
        if self._read(status).get("catalogue") is not True:
            raise WebAdminError("acquisition_queue_missing")
        if action != "cancel":
            self._require_open_queue(queue)
        command = self._root / "requests" / f"{request}.json"
        if action == "cancel":
            if self.catalogue_cancelled(actor, queue):
                return
            agent = self._online_agent()
            if not agent or agent.get("catalogue_cancel_version") != 1:
                raise WebAdminError("acquisition_cancel_unsupported")
        if not (command.exists() or (self._root / "handled" / command.name).exists()):
            self._write_new(
                command,
                json.dumps(
                    {"schema_version": 1, "action": action, "queue_id": str(queue)},
                    separators=(",", ":"),
                ).encode("ascii"),
            )

    @staticmethod
    def _queued_status(
        options: dict[str, int], *, catalogue: bool = False, authorized: tuple[str, ...] = ()
    ) -> bytes:
        return json.dumps(
            {
                "state": "queued",
                "requested": 0,
                **dict.fromkeys(_COUNTS, 0),
                "paused": False,
                **options,
                "last_error": None,
                **({"catalogue": True} if catalogue else {}),
                **({"shared_sources": authorized} if authorized else {}),
            },
            separators=(",", ":"),
        ).encode("ascii")

    @staticmethod
    def _submit_command(queue: UUID, options: dict[str, int], *, shared: bool = False) -> bytes:
        return json.dumps(
            {
                "schema_version": 2 if shared else 1,
                "action": "submit",
                "queue_id": str(queue),
                **options,
            },
            separators=(",", ":"),
        ).encode("ascii")

    def submit(
        self,
        actor: WebActor,
        operation_id: UUID,
        payload: bytes,
        *,
        workers: int,
        yt_dlp_concurrency: int,
        soundcloud_concurrency: int,
    ) -> None:
        self._owner(actor)
        if not 1 <= len(payload) <= MAX_PLAYLIST_BYTES or b"\x00" in payload:
            raise WebAdminError("acquisition_input_invalid")
        self._number(workers, 1, 4)
        self._number(yt_dlp_concurrency, 1, 2)
        self._number(soundcloud_concurrency, 1, 2)
        try:
            payload.decode("utf-8-sig")
        except UnicodeDecodeError:
            try:
                payload.decode("cp1251")
            except UnicodeDecodeError as error:
                raise WebAdminError("acquisition_input_invalid") from error
        playlist = self._root / "playlists" / f"{operation_id}.txt"
        command = self._root / "requests" / f"{operation_id}.json"
        if playlist.exists() or command.exists():
            raise WebAdminError("operation_conflict")
        self._write_new(playlist, payload)
        options = {
            "workers": workers,
            "yt_dlp_concurrency": yt_dlp_concurrency,
            "soundcloud_concurrency": soundcloud_concurrency,
        }
        self._write_new(
            self._root / "status" / f"{operation_id}.json",
            self._queued_status(options),
        )
        self._write_new(command, self._submit_command(operation_id, options))

    def submit_track(
        self,
        actor: WebActor,
        operation_id: UUID,
        *,
        artist: str,
        title: str,
        workers: int,
        yt_dlp_concurrency: int,
        soundcloud_concurrency: int,
    ) -> None:
        if not _valid_identity(artist) or not _valid_identity(title):
            raise WebAdminError("acquisition_input_invalid")
        self.submit(
            actor,
            operation_id,
            f"{artist.strip()}\t{title.strip()}\n".encode(),
            workers=workers,
            yt_dlp_concurrency=yt_dlp_concurrency,
            soundcloud_concurrency=soundcloud_concurrency,
        )

    def submit_artist_group(
        self,
        actor: WebActor,
        operation_id: UUID,
        *,
        artist: str,
        titles: str,
        workers: int,
        yt_dlp_concurrency: int,
        soundcloud_concurrency: int,
    ) -> None:
        if not _valid_identity(artist):
            raise WebAdminError("acquisition_input_invalid")
        rows = [line.strip() for line in titles.splitlines() if line.strip()]
        if not 1 <= len(rows) <= 500 or any(not _valid_identity(row) for row in rows):
            raise WebAdminError("acquisition_input_invalid")
        payload = "".join(f"{artist.strip()}\t{row}\n" for row in rows).encode("utf-8")
        self.submit(
            actor,
            operation_id,
            payload,
            workers=workers,
            yt_dlp_concurrency=yt_dlp_concurrency,
            soundcloud_concurrency=soundcloud_concurrency,
        )

    def _require_open_queue(self, queue_id: UUID) -> None:
        path = self._root / "status" / f"{queue_id}.json"
        try:
            state = self._read(path).get("state")
        except (OSError, ValueError) as error:
            raise WebAdminError("acquisition_queue_missing") from error
        if state in {"cancelling", "cancelled"}:
            raise WebAdminError("acquisition_action_invalid")

    def action(self, actor: WebActor, operation_id: UUID, queue_id: UUID, action: str) -> None:
        self._owner(actor)
        if action not in _ACTIONS:
            raise WebAdminError("acquisition_action_invalid")
        self._require_open_queue(queue_id)
        self._write_new(
            self._root / "requests" / f"{operation_id}.json",
            json.dumps(
                {"schema_version": 1, "action": action, "queue_id": str(queue_id)},
                separators=(",", ":"),
            ).encode("ascii"),
        )

    def configure(
        self,
        actor: WebActor,
        operation_id: UUID,
        queue_id: UUID,
        *,
        workers: int,
        yt_dlp_concurrency: int,
        soundcloud_concurrency: int,
    ) -> None:
        self._owner(actor)
        self._require_open_queue(queue_id)
        self._number(workers, 1, 4)
        self._number(yt_dlp_concurrency, 1, 2)
        self._number(soundcloud_concurrency, 1, 2)
        self._write_new(
            self._root / "requests" / f"{operation_id}.json",
            json.dumps(
                {
                    "schema_version": 1,
                    "action": "configure",
                    "queue_id": str(queue_id),
                    "workers": workers,
                    "yt_dlp_concurrency": yt_dlp_concurrency,
                    "soundcloud_concurrency": soundcloud_concurrency,
                },
                separators=(",", ":"),
            ).encode("ascii"),
        )

    @staticmethod
    def _owner(actor: WebActor) -> None:
        if actor.role is not AccountRole.OWNER:
            raise WebAdminError("forbidden")

    @staticmethod
    def _number(value: object, minimum: int, maximum: int) -> int:
        if not isinstance(value, int) or isinstance(value, bool) or not minimum <= value <= maximum:
            raise WebAdminError("acquisition_input_invalid")
        return value

    @staticmethod
    def _read(path: Path, *, max_bytes: int = 16_384) -> dict[str, object]:
        if path.is_symlink() or path.stat().st_size > max_bytes:
            raise ValueError("status invalid")
        value = json.loads(path.read_text(encoding="utf-8"))
        if not isinstance(value, dict):
            raise ValueError("status invalid")
        return value

    @staticmethod
    def _write_new(path: Path, payload: bytes) -> None:
        descriptor, temporary_name = tempfile.mkstemp(prefix=".acquisition-", dir=path.parent)
        temporary = Path(temporary_name)
        try:
            with os.fdopen(descriptor, "wb") as handle:
                if os.name != "nt":
                    os.fchmod(handle.fileno(), 0o660)
                handle.write(payload)
                handle.flush()
                # Only short-lived search IPC can be lost on reboot. Queue
                # commands, submissions and playlists must remain durable.
                if path.parent.name != "search" or path.suffix not in {".query", ".cover"}:
                    os.fsync(handle.fileno())
            os.link(temporary, path)
        except OSError as error:
            raise WebAdminError("acquisition_control_unavailable") from error
        finally:
            temporary.unlink(missing_ok=True)

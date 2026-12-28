"""Fresh chart discovery and durable job handoff without recommendation feedback."""

from __future__ import annotations

import hashlib
import json
import os
import subprocess
import tempfile
import tomllib
from collections.abc import Callable, Iterable
from dataclasses import asdict, dataclass, field, replace
from datetime import UTC, date, datetime, timedelta
from pathlib import Path
from typing import Any, Protocol
from uuid import UUID

from autplay.adapters.popular_release_sources import (
    PopularReleaseSources,
    ReleaseCredentials,
    ReleaseScan,
)
from autplay.adapters.release_source_http import PublicReleaseHttp
from autplay.application.job_worker import JobExecutionContext
from autplay.application.playlist_vault import choose_candidates
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.domain.auth import Principal
from autplay.domain.jobs import JobKey, JobLease, RetryableJobError, TerminalJobError
from autplay.domain.popular_releases import RELEASE_SOURCES, ReleasePolicy, ReleaseTrack

POPULAR_RELEASE_JOB = JobKey("music.popular-release.track", 1)


@dataclass(frozen=True)
class ReleaseSettings:
    policy: ReleasePolicy = field(default_factory=ReleasePolicy)
    auto_download: bool = False


def read_release_settings(path: Path) -> ReleaseSettings:
    with path.open("rb") as stream:
        raw = stream.read(65537)
    if len(raw) > 65536:
        raise ValueError("release_config_too_large")
    document = tomllib.loads(raw.decode())
    if set(document) != {"popular_releases"}:
        raise ValueError("release_config_invalid")
    values = dict(document["popular_releases"])
    enabled = values.pop("auto_download", False)
    if type(enabled) is not bool:
        raise ValueError("release_config_invalid")
    for key in ("countries", "sources", "spotify_artist_ids"):
        if key in values:
            if not isinstance(values[key], list) or not all(
                isinstance(v, str) for v in values[key]
            ):
                raise ValueError("release_config_invalid")
            values[key] = tuple(values[key])
    return ReleaseSettings(ReleasePolicy(**values), enabled)


def scan_releases(
    settings: ReleaseSettings, today: date, *, stop: Callable[[], bool] = lambda: False
) -> ReleaseScan:
    credentials = ReleaseCredentials.from_environment(strict=False)
    http = PublicReleaseHttp(stop=stop)
    try:
        return PopularReleaseSources(http, settings.policy, credentials).scan(today)
    finally:
        http.close()


def scan_document(scan: ReleaseScan, policy: ReleasePolicy, today: date) -> dict[str, Any]:
    return {
        "schema_version": 1,
        "date": str(today),
        "sources": scan.sources,
        "candidates": [
            {
                **track.document(),
                "key": track.key,
                "score": round(track.score, 5),
                "decision": policy.queue_reason(track, today),
            }
            for track in scan.tracks
        ],
    }


class PopularReleaseQueue(Protocol):
    def enqueue(
        self, tracks: list[ReleaseTrack], policy: ReleasePolicy, now: datetime
    ) -> dict[str, str]: ...


def _replace_json(path: Path, document: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    descriptor, name = tempfile.mkstemp(dir=path.parent)
    try:
        with os.fdopen(descriptor, "w", encoding="utf-8") as stream:
            json.dump(document, stream, ensure_ascii=False)
            stream.flush()
            os.fsync(stream.fileno())
        os.replace(name, path)
    finally:
        Path(name).unlink(missing_ok=True)


def _retry_at(value: object) -> datetime | None:
    if isinstance(value, str):
        try:
            parsed = datetime.fromisoformat(value)
            if parsed.tzinfo is not None:
                return parsed.astimezone(UTC)
        except ValueError, OverflowError:
            pass
    return None


def _read_deadlines(path: Path) -> dict[str, datetime]:
    try:
        with path.open("rb") as stream:
            raw = stream.read(4097)
    except FileNotFoundError:
        return {}
    if len(raw) > 4096:
        raise ValueError("release_retry_state_invalid")
    values = json.loads(raw)
    if not isinstance(values, dict):
        raise ValueError("release_retry_state_invalid")
    result = {}
    for source, value in values.items():
        until = _retry_at(value)
        if source not in RELEASE_SOURCES or until is None:
            raise ValueError("release_retry_state_invalid")
        result[source] = until
    return result


class PopularReleaseWatcher:
    """One bridge-owned scanner; PostgreSQL owns the budget and enqueue idempotency."""

    def __init__(
        self,
        config: Path,
        report: Path,
        queue: PopularReleaseQueue,
        authorize: Callable[[], object],
        scan: Callable[[ReleaseSettings, date], ReleaseScan] = scan_releases,
        downloads_enabled: Callable[[], bool] = lambda: True,
        agent: SharedAcquisition | None = None,
    ) -> None:
        self.config, self.report, self.queue = config, report, queue
        self.authorize, self.scan = authorize, scan
        self.downloads_enabled = downloads_enabled
        self.agent = agent
        self.stage = "idle"
        self.last_success_at: datetime | None = None

    def tick(self, *, now: datetime | None = None, force: bool = False) -> dict[str, Any] | None:
        fixed_time = now is not None
        now = now or datetime.now(UTC)
        if now.tzinfo is None or now.utcoffset() is None:
            raise ValueError("release_clock_invalid")
        now = now.astimezone(UTC)
        self.stage = "config"
        settings = read_release_settings(self.config)
        signature = hashlib.sha256(
            json.dumps(asdict(settings), sort_keys=True).encode()
        ).hexdigest()
        self.stage = "read_report"
        previous_invalid = False
        previous: dict[str, Any] = {}
        if self.report.exists():
            try:
                with self.report.open("rb") as stream:
                    raw = stream.read(4 * 1024 * 1024 + 1)
                if len(raw) > 4 * 1024 * 1024:
                    raise ValueError("release_report_invalid")
                previous = json.loads(raw)
                next_scan = datetime.fromisoformat(previous["next_scan_at"])
                if next_scan.tzinfo is None:
                    raise ValueError("release_report_invalid")
                if previous.get("last_success_at") is not None:
                    observed_success = datetime.fromisoformat(previous["last_success_at"])
                    if observed_success.tzinfo is None:
                        raise ValueError("release_report_invalid")
                    self.last_success_at = observed_success
                if not force and next_scan > now and previous.get("config_signature") == signature:
                    self.stage = "idle"
                    return None
            except ValueError, TypeError, KeyError, AttributeError:
                # Reports are replaceable observations; the DB owns replay protection.
                previous_invalid = True
                previous = {}
        self.stage = "authorize"
        self.authorize()
        # Older installations only recorded deadlines in the last successful report.
        retry_path = self.report.with_name(self.report.name + ".retry.json")
        stored = _read_deadlines(retry_path)
        deadlines: dict[str, datetime] = {}
        paused: dict[str, dict[str, Any]] = {}
        prior_sources = previous.get("sources", {})
        if not isinstance(prior_sources, dict):
            prior_sources = {}
        for source in RELEASE_SOURCES:
            prior = prior_sources.get(source)
            status = prior if isinstance(prior, dict) else {}
            reported = _retry_at(status.get("retry_at"))
            until = max(stored.get(source, now), reported or now)
            if until <= now:
                continue
            deadlines[source] = until
            if source in settings.policy.sources:
                paused[source] = {
                    **(status if reported == until else {}),
                    "state": "cooldown",
                    "observed": 0,
                    "retry_at": until.isoformat(),
                }
        active = tuple(source for source in settings.policy.sources if source not in paused)
        self.stage = "sources"
        if active:
            scan_settings = replace(settings, policy=replace(settings.policy, sources=active))
            result = self.scan(scan_settings, now.date())
        else:
            result = ReleaseScan()
        now = now if fixed_time else datetime.now(UTC)
        for source, status in result.sources.items():
            if status.get("error") in {"rate_limited", "temporarily_unavailable"}:
                seconds = min(86400, max(1, int(status.get("retry_after", 60))))
                until = now + timedelta(seconds=seconds)
                status["retry_at"] = until.isoformat()
                if source in active:
                    deadlines[source] = until
        # A failed queue transaction must leave the previous report intact. Persist
        # only provider deadlines before any further calls to the bridge or queue.
        if deadlines != stored:
            _replace_json(retry_path, {key: value.isoformat() for key, value in deadlines.items()})
        result.sources.update(paused)
        # A discovery feed cannot select an execution route or grant access.
        shared = (
            self.agent is not None
            and self.agent.control.catalogue_status(self.agent.root).shared_ready
        )
        result.tracks = [
            replace(
                t,
                agent_route=bool(
                    shared
                    and t.recording_mbid
                    and AgentRecording.from_metadata(
                        t.artist, t.title, t.duration_ms, mbid=t.recording_mbid
                    )
                ),
            )
            for t in result.tracks
        ]
        document = scan_document(result, settings.policy, now.date())
        if self.agent is not None:
            for candidate in document["candidates"]:
                if candidate["decision"] == "eligible" and not candidate.get("agent_route"):
                    candidate["decision"] = (
                        "agent_unavailable" if not shared else "insufficient_match_evidence"
                    )
        eligible = [
            track
            for track in result.tracks
            if settings.policy.queue_reason(track, now.date()) == "eligible"
        ]
        document["auto_download"] = settings.auto_download
        document["config_signature"] = signature
        document["previous_report_invalid"] = previous_invalid
        self.stage = "queue_policy"
        document["queue_enabled"] = (
            settings.auto_download
            and self.downloads_enabled()
            and read_release_settings(self.config) == settings
        )
        if document["queue_enabled"]:
            self.stage = "authorize"
            self.authorize()
            self.stage = "enqueue"
            if self.agent is not None:
                # Never silently fall back to a native download after source denial.
                eligible = [track for track in eligible if track.agent_route]
            document["queue"] = self.queue.enqueue(eligible, settings.policy, now)
        else:
            document["queue"] = {}
        useful = any(
            result.sources.get(source, {}).get("state") in {"ok", "partial", "empty"}
            for source in settings.policy.sources
        )
        delay = timedelta(hours=settings.policy.interval_hours if useful else 1)
        if not active and paused:
            delay = min(datetime.fromisoformat(s["retry_at"]) for s in paused.values()) - now
        document.update(scanned_at=now.isoformat(), next_scan_at=(now + delay).isoformat())
        self.stage = "write_report"
        last_success = now if useful else self.last_success_at
        document["last_success_at"] = last_success.isoformat() if last_success else None
        _replace_json(self.report, document)
        self.last_success_at = last_success
        self.stage = "idle"
        return document


class AcquireReleaseCandidate(Protocol):
    def __call__(
        self, candidate: dict[str, Any], context: JobExecutionContext, *, track: ReleaseTrack
    ) -> UUID | None: ...


def verified_candidates(
    rows: Iterable[dict[str, Any]], track: ReleaseTrack
) -> list[dict[str, Any]]:
    return choose_candidates(
        (
            row
            for row in rows
            if row.get("candidate_id") in track.verified_youtube_ids
            and (track.explicit is None or row.get("explicit") is track.explicit)
            and row.get("recording_mbid") in (None, track.recording_mbid)
            and (not track.isrcs or row.get("isrc") is None or row["isrc"] in track.isrcs)
        ),
        track.artist,
        title=track.title,
        duration=track.duration_ms,
        present=lambda _artist, _title: False,
    )


class PopularReleaseHandler:
    """Match one exact provider recording, then reuse the verified Vault publisher."""

    def __init__(
        self,
        *,
        owner: UUID,
        search: Callable[[str], Iterable[dict[str, Any]]],
        acquire: AcquireReleaseCandidate,
        present: Callable[[ReleaseTrack], bool],
        authorize: Callable[[], object],
        enabled: Callable[[], bool],
        policy: Callable[[], ReleasePolicy] = ReleasePolicy,
        today: Callable[[], date] = lambda: datetime.now(UTC).date(),
        agent: SharedAcquisition | None = None,
    ) -> None:
        self.owner, self.search, self.acquire = owner, search, acquire
        self.present, self.authorize, self.enabled = present, authorize, enabled
        self.policy, self.today = policy, today
        self.agent = agent

    def __call__(self, context: JobExecutionContext, lease: JobLease) -> None:
        if lease.user_id != self.owner:
            raise TerminalJobError("popular_release.owner_mismatch")
        if not self.enabled():
            raise RetryableJobError("popular_release.downloads_disabled")
        self.authorize()
        try:
            raw = lease.payload["track"]
            if not isinstance(raw, dict):
                raise ValueError
            track = ReleaseTrack.parse(raw)
        except ValueError, TypeError, KeyError:
            raise TerminalJobError("popular_release.invalid_job") from None
        context.raise_if_cancelled()
        reason = self.policy().queue_reason(track, self.today())
        if reason != "eligible":
            context.checkpoint({"result": "NO_LONGER_ELIGIBLE", "reason": reason})
            return
        if self.present(track):
            context.checkpoint({"result": "ALREADY_PRESENT"})
            return
        if track.agent_route:
            if self.agent is None or self.agent.owner != self.owner or not track.recording_mbid:
                raise TerminalJobError("agent_recording_not_authorized")
            item = AgentRecording.from_metadata(
                track.artist, track.title, track.duration_ms, mbid=track.recording_mbid
            )
            actor = self.authorize()
            if not isinstance(actor, Principal):
                raise TerminalJobError("agent_recording_not_authorized")
            if item is None:
                self.agent.cancel(actor, lease.fence.job_id, UUID(track.recording_mbid))
                raise TerminalJobError("agent_recording_not_authorized")
            if not self.enabled():
                raise RetryableJobError("popular_release.downloads_disabled")
            result = self.agent.acquire(actor, context, item, waits=lease.resource_wait_count)
            context.raise_if_cancelled()
            context.checkpoint(
                {
                    "result": "PUBLISHED",
                    "recording_id": str(result.recording),
                    "provider": result.provider,
                }
            )
            return
        query = f"{track.artist} {track.title}"
        if len(query) > 200 or track.duration_ms is None:
            context.checkpoint({"result": "INSUFFICIENT_MATCH_EVIDENCE"})
            return
        saved = (lease.checkpoint or {}).get("candidate")
        if saved is None:
            try:
                candidates = verified_candidates(self.search(query), track)
            except (
                OSError,
                subprocess.SubprocessError,
                RuntimeError,
                ValueError,
                KeyError,
                TypeError,
            ):
                raise RetryableJobError("popular_release.search_unavailable") from None
            if len(candidates) != 1:
                context.checkpoint({"result": "NO_CONFIDENT_MATCH"})
                return
            saved = candidates[0]
            context.checkpoint({"candidate": saved})
        if not isinstance(saved, dict):
            raise TerminalJobError("popular_release.invalid_checkpoint")
        try:
            verified = verified_candidates([saved], track)
            if not verified:
                raise ValueError
        except ValueError, KeyError, TypeError:
            raise TerminalJobError("popular_release.invalid_checkpoint") from None
        context.raise_if_cancelled()
        self.authorize()
        if not self.enabled():
            raise RetryableJobError("popular_release.downloads_disabled")
        recording = self.acquire(saved, context, track=track)
        context.checkpoint(
            {
                "candidate": saved,
                "result": "PUBLISHED" if recording else "UNAVAILABLE",
                "recording_id": str(recording) if recording else None,
            }
        )

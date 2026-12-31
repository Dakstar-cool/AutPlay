"""Six-hour discovery for the explicitly enrolled owner of a running Vault bridge."""

from __future__ import annotations

import json
import logging
import os
import time
from collections import Counter
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from pathlib import Path
from threading import Event
from uuid import UUID

from sqlalchemy.exc import SQLAlchemyError

from autplay.adapters.artist_release_sources import ArtistReleaseSources
from autplay.adapters.postgresql.personal_release_queue import PersonalReleaseQueue
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseSourceError
from autplay.application.job_worker import JobExecutionContext
from autplay.application.personal_releases import (
    INTERVAL,
    CatalogueTransportError,
    PersonalCatalog,
    PersonalTrack,
    eligible_day,
    source_error_code,
)
from autplay.application.popular_releases import _replace_json, _retry_at
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.application.weekly_release_metadata import cache_weekly_releases
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.jobs import JobLease, RetryableJobError, TerminalJobError
from autplay.ports.track_metadata import MetadataProviderError

_LOG = logging.getLogger(__name__)
_METADATA_CODES = frozenset(
    {
        "invalid_catalogue_url",
        "metadata_artist_missing",
        "metadata_provider_busy",
        "metadata_provider_unavailable",
        "metadata_release_missing",
        "metadata_response_invalid",
        "personal_catalogue_cooldown",
        "personal_catalogue_unavailable",
    }
)


def _failure_code(error: Exception, *, cooldown: bool = False) -> str:
    # Provider details, exception text and database statements can contain
    # credentials or private artist IDs. Never derive a label from their content.
    if isinstance(error, CatalogueTransportError):
        return error.report_code
    if isinstance(error, ReleaseSourceError):
        return source_error_code(error, cooldown=cooldown)
    if isinstance(error, MetadataProviderError):
        if type(error.code) is str and error.code in _METADATA_CODES:
            return error.code
        return "metadata_error"
    if isinstance(error, SQLAlchemyError):
        return "database_error"
    if isinstance(error, OSError):
        return "io_error"
    return "invalid_data"


def _now() -> datetime:
    return datetime.now(UTC)


class PersonalReleaseWatcher:
    def __init__(
        self,
        queue: PersonalReleaseQueue,
        report: Path,
        authorize: Callable[[], Principal],
        *,
        agent: SharedAcquisition | None,
        jamendo_client_id: str | None,
        local_vault: bool | None = None,
        yandex_enabled: bool = True,
        clock: Callable[[], datetime] = _now,
    ) -> None:
        self.queue = queue
        self.report = report
        self.authorize = authorize
        self.agent = agent
        if local_vault is None:
            local_vault = os.environ.get("AUTPLAY_PERSONAL_RELEASES_LOCAL_VAULT") == "true"
        if local_vault and agent is not None:
            raise ValueError("local_vault_requires_no_external_agent")
        self.local_vault = local_vault
        self.clock = clock
        self.catalog = PersonalCatalog(
            queue.cache,
            ArtistReleaseSources(
                jamendo_client_id=jamendo_client_id, yandex_enabled=yandex_enabled
            ),
        )

    def _owner(self) -> Principal:
        actor = self.authorize()
        if actor.user_id != self.queue.owner or actor.role is not AccountRole.OWNER:
            raise ValueError("personal_release_owner_inactive")
        self.queue.authorize(actor, self.clock())
        return actor

    def _deadline(self, path: Path, now: datetime) -> datetime | None:
        try:
            with path.open("rb") as stream:
                report = json.loads(stream.read(4097))
        except FileNotFoundError, ValueError:
            return None
        if not isinstance(report, dict) or report.get("owner") != str(self.queue.owner):
            return None
        if report.get("vault") != (self.agent is not None):
            return None
        deadline = _retry_at(report.get("next_scan_at"))
        return deadline if deadline and now < deadline <= now + INTERVAL else None

    def _due(self, now: datetime) -> bool:
        return self._deadline(self.report, now) is None

    def scan_library(self, stop: Event) -> None:
        if not self.local_vault or stop.is_set():
            return
        from autplay.application.local_vault_releases import check_library

        now = self.clock()
        path = self.report.with_name("local-vault.json")
        if self._deadline(path, now):
            return
        self._owner()
        members = self.queue.audience(now)
        http = PublicReleaseHttp(max_requests=150, stop=stop.is_set, use_metadata_proxy=True)
        try:
            result = check_library(self.queue, members, http, stop, self._owner, self.clock)
        finally:
            http.close()
        if stop.is_set():
            return
        self._owner()
        # A first local pass can happen between scheduled artist checks. Keep
        # the previous deadline, then follow the regular six-hour cadence.
        deadline = self._deadline(self.report, now) or now + INTERVAL
        if result["errors"]:
            deadline = min(deadline, now + timedelta(minutes=15))
        _replace_json(
            path,
            {
                "owner": str(self.queue.owner),
                "vault": False,
                "local_vault": True,
                "scanned_at": now.isoformat(),
                "next_scan_at": deadline.isoformat(),
                **result,
            },
        )

    def scan(self, stop: Event) -> int | None:
        now = self.clock()
        if stop.is_set() or not self._due(now):
            return None
        self._owner()
        members = self.queue.audience(now)
        queued = checked = 0
        error_codes: Counter[str] = Counter()
        weekly_error = None

        def enqueue(tracks: list[PersonalTrack]) -> None:
            nonlocal queued
            agent = self.agent
            if agent is None or stop.is_set() or not self.queue.catalog_enabled():
                return
            # Catalogue lookups can outlive a provider grant. Recheck before enqueue.
            if agent.available(self._owner()):
                queued += self.queue.enqueue(tracks, self.clock())

        # One bounded metadata client per round. Keep per-host cooldowns between
        # artists, but discard response bodies as soon as the artist is done.
        http = PublicReleaseHttp(
            max_requests=max(500, len(members) * 40),
            stop=stop.is_set,
            use_metadata_proxy=True,
        )
        weekly_cards = 0
        try:
            next_artist = 0.0
            for member in members:
                if stop.is_set():
                    return None
                # Apple's and Jamendo's 20/min ceilings apply across artists, including
                # warm-cache scans. Never starve the same tail of a large library.
                if stop.wait(max(0.0, next_artist - time.monotonic())):
                    return None
                next_artist = time.monotonic() + 3.1
                try:
                    actor = self._owner()
                    enabled = (
                        self.agent is not None
                        and self.agent.available(actor)
                        and self.queue.catalog_enabled()
                    )
                    # The mobile API can set a short retry_at while a large scan
                    # is in progress. Evaluate it when we reach this artist.
                    self.catalog.check(
                        http, member, self.clock(), enqueue if enabled else None, stop.is_set
                    )
                    checked += 1
                except (
                    MetadataProviderError,
                    ReleaseSourceError,
                    ValueError,
                    TypeError,
                    OSError,
                    KeyError,
                    SQLAlchemyError,
                ) as exc:
                    error_codes[_failure_code(exc)] += 1
                finally:
                    http.cache.clear()
            # Fill gaps only after the normal lookups. A display-only page must
            # never prevent the first attempt at a complete artist overview.
            if self.agent is None and members and not stop.is_set():
                self._owner()
                before = getattr(http, "remaining", None)
                try:
                    weekly_cards = cache_weekly_releases(
                        self.queue.cache, http, members, self.clock()
                    )
                except (
                    ReleaseSourceError,
                    MetadataProviderError,
                    SQLAlchemyError,
                    ValueError,
                    OSError,
                ) as exc:
                    # The single public feed is independent of the per-artist
                    # totals and never influences the normal retry schedule.
                    skipped = type(before) is int and http.remaining == before
                    weekly_error = _failure_code(exc, cooldown=skipped)
                    _LOG.warning("Weekly release metadata temporarily unavailable")
        finally:
            http.close()
        if stop.is_set():
            return None
        self._owner()
        errors = error_codes.total()
        delay = timedelta(minutes=15) if errors and not checked else INTERVAL
        _replace_json(
            self.report,
            {
                "owner": str(self.queue.owner),
                "vault": self.agent is not None,
                "scanned_at": now.isoformat(),
                "next_scan_at": (now + delay).isoformat(),
                "checked": checked,
                "queued": queued,
                "weekly_cards": weekly_cards,
                "errors": errors,
                "error_codes": dict(error_codes),
                **({"weekly_error": weekly_error} if weekly_error is not None else {}),
            },
        )
        return queued

    def run(self, stop: Event) -> None:
        while not stop.is_set():
            if self.local_vault:
                try:
                    self.scan_library(stop)
                except Exception:
                    _LOG.warning("Local release check could not finish")
            try:
                self.scan(stop)
            except Exception:
                # A failed catalogue never stops the main receipt publisher.
                _LOG.warning("Personal release scan could not finish")
            stop.wait(60)

    def acquire(self, context: JobExecutionContext, lease: JobLease) -> None:
        if (
            lease.user_id != self.queue.owner
            or self.agent is None
            or self.agent.owner != lease.user_id
        ):
            raise TerminalJobError("personal_release.owner_mismatch")
        context.raise_if_cancelled()
        actor = self._owner()
        try:
            artist = UUID(str(lease.payload["artist_mbid"]))
            subscription = UUID(str(lease.payload["subscription"]))
            UUID(str(lease.payload["release_mbid"]))
            item = AgentRecording.model_validate(lease.payload["track"])
            if item.recording_mbid is None or item != AgentRecording.from_metadata(
                item.artist,
                item.title,
                item.duration_ms,
                mbid=str(item.recording_mbid),
                album=item.album,
            ):
                raise ValueError
        except ValueError, KeyError, TypeError:
            raise TerminalJobError("personal_release.invalid_job") from None
        now = self.clock()
        member = self.queue.member(artist, now)
        if (
            member is None
            or member.subscription_id != subscription
            or not eligible_day(lease.payload.get("day"), member, now.date())
        ):
            self.agent.cancel(actor, lease.fence.job_id, item.request_id)
            context.checkpoint({"result": "NO_LONGER_ELIGIBLE"})
            return
        submitted = self.agent.submitted(actor, lease.fence.job_id, item.request_id)
        if not submitted and self.queue.present(item.request_id):
            context.checkpoint({"result": "ALREADY_PRESENT"})
            return
        if not submitted and (not self.agent.available(actor) or not self.queue.catalog_enabled()):
            raise RetryableJobError("personal_release.source_unavailable")
        # No fallback to a direct download. The agent checks source permissions
        # at submission and on receipt, and verifies the published Vault variant.
        context.raise_if_cancelled()
        result = self.agent.acquire(actor, context, item, waits=lease.resource_wait_count)
        context.raise_if_cancelled()
        context.checkpoint(
            {
                "result": "PUBLISHED",
                "recording_id": str(result.recording),
                "provider": result.provider,
            }
        )

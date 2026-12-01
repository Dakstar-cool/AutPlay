"""Resumable owner-scoped previews and selection of exact catalogue recording sources."""

import re
from copy import deepcopy
from datetime import UTC, datetime, timedelta
from math import ceil
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import DateTime, cast, func, select
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.models import CatalogDownloadRow, UserTrackRefRow
from autplay.adapters.postgresql.models.catalogue_context import (
    InternetCatalogueContextRow,
    InternetSearchContextRow,
)
from autplay.adapters.postgresql.models.internet_music import InternetAcquisitionRow
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.catalogue_context import (
    CatalogueContextService,
    catalogue_track_ref,
    check_catalogue_selection_rate,
)
from autplay.application.internet_music import InternetMusicService
from autplay.application.music_discovery import MusicDiscoveryService
from autplay.application.music_library import MusicError
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.application.vault_uploads import VaultNotFoundError
from autplay.domain.auth import Principal
from autplay.domain.catalogue_context import (
    CatalogueContextEntity,
    CatalogueTrackCard,
    parse_catalogue_card,
)
from autplay.domain.music_discovery import song_version, source_title
from autplay.domain.track_metadata import version_markers

_ACTIVE_PHASES = frozenset({"discovery", "inspect", "downloading"})


def _items(page: dict[str, object]) -> list[dict[str, Any]]:
    items = page.get("items")
    if not isinstance(items, list) or not all(isinstance(item, dict) for item in items):
        raise MusicError("music_catalogue_unavailable", "Invalid catalogue page.", 503)
    return items


_PERFORMANCE = re.compile(
    r"\b(?:cover|кавер|лайв|концертная версия|концертное исполнение|с концерта)\b"  # noqa: RUF001
    r"|\blive(?:$|[,;:]|\s+(?:at|in|from|version|performance|recording|session|on|acoustic|unplugged|\d{2,4})\b|\s+@)",
    re.I,
)
_VERSION_NOTE = re.compile(r"[\[(]([^\])]+)[\])]|[ \t]+[-\u2013\u2014][ \t]+(.+)$")
_DOWNLOAD_IDLE_TIMEOUT = timedelta(hours=1)
_QUEUE_POLL_SECONDS = 2
_QUEUE_TURN_GRACE = timedelta(seconds=15)
_QUEUE_WAIT_ERRORS = {
    "music_catalogue_busy": _QUEUE_POLL_SECONDS,
    "music_discovery_busy": _QUEUE_POLL_SECONDS,
    "music_search_rate_limit": 60,
    "music_queue_full": 4,
}
_VAULT_BATCH_SIZE = 50
_BULK_LOCK_NAMESPACE = 1803122344


def _studio_recording(card: dict[str, Any]) -> bool:
    if card.get("performance_types") or _PERFORMANCE.search(card.get("disambiguation") or ""):
        return False
    title = card.get("recording_title") or card["title"]
    return not any(
        _PERFORMANCE.search(match[1] or match[2]) for match in _VERSION_NOTE.finditer(title)
    )


class CatalogDownloads:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        discovery: MusicDiscoveryService,
        contexts: CatalogueContextService,
        sources: InternetMusicService,
        *,
        bulk_slots: int = 1,
    ) -> None:
        self.sessions, self.discovery, self.contexts, self.sources = (
            sessions,
            discovery,
            contexts,
            sources,
        )
        self.bulk_slots = bulk_slots

    def preview(
        self, actor: Principal, operation: UUID, kind: str, target: UUID, alternatives: bool
    ) -> dict[str, Any]:
        scope = {"kind": kind, "id": str(target), "alternatives": alternatives}
        if kind not in {"artist", "release", "recording"}:
            raise MusicError("catalog_download_target_invalid", "Unknown catalogue target.", 422)
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, actor.user_id)
            row = session.get(CatalogDownloadRow, operation)
            if row is None:
                self._check_capacity(session, actor, datetime.now(UTC))
                state = {
                    "scope": scope,
                    "phase": "discovery",
                    "offset": 0,
                    "recordings": {},
                    "editions": {},
                    "pending_editions": [],
                    "step": "all_recordings" if kind == "artist" else kind,
                    "poll": 0,
                }
                row = CatalogDownloadRow(
                    operation_id=operation, user_id=actor.user_id, document=state
                )
                session.add(row)
            if row.user_id != actor.user_id or row.document["scope"] != scope:
                raise MusicError("music_operation_conflict", "The operation conflicts.", 409)
            return self._view(row)

    @staticmethod
    def _check_capacity(session: Session, actor: Principal, now: datetime) -> None:
        active = session.scalar(
            select(func.count())
            .select_from(CatalogDownloadRow)
            .where(
                CatalogDownloadRow.user_id == actor.user_id,
                CatalogDownloadRow.document["phase"].astext.in_(_ACTIVE_PHASES),
                CatalogDownloadRow.updated_at > now - _DOWNLOAD_IDLE_TIMEOUT,
            )
        )
        if active is not None and active >= 20:
            raise MusicError(
                "music_catalogue_busy", "Finish an active download first.", 429, retryable=True
            )

    def command(self, actor: Principal, operation: UUID, action: str) -> dict[str, Any]:
        with self.sessions.begin() as session:
            query = select(CatalogDownloadRow).where(
                CatalogDownloadRow.user_id == actor.user_id,
                CatalogDownloadRow.operation_id == operation,
            )
            row = session.scalar(query if action == "status" else query.with_for_update())
            if row is None:
                raise MusicError("catalog_download_missing", "The download is unavailable.", 404)
            if action == "status":
                return self._view(row)
            state = deepcopy(row.document)
            phase = state["phase"]
            if action in {"pause", "resume", "cancel"}:
                if action == "pause" and phase in _ACTIVE_PHASES | {"preview"}:
                    state.update(phase="paused", resume_phase=phase)
                elif action == "resume" and phase == "paused":
                    resumed = state.pop("resume_phase")
                    if resumed in _ACTIVE_PHASES:
                        _acquire_sync_owner_publish_lock(session, actor.user_id)
                        self._check_capacity(session, actor, datetime.now(UTC))
                    state["phase"] = resumed
                elif action == "cancel" and phase not in {"cancelled", "complete"}:
                    state.pop("resume_phase", None)
                    state["phase"] = "cancelled"
                if state["phase"] in {"paused", "cancelled"}:
                    state.pop("queued_at", None)
                    state.pop("retry_at", None)
                    state.pop("wait_reason", None)
            elif action == "start":
                if phase == "preview":
                    _acquire_sync_owner_publish_lock(session, actor.user_id)
                    self._check_capacity(session, actor, datetime.now(UTC))
                    state["phase"] = "downloading"
                elif phase not in {"downloading", "complete", "paused", "cancelled"}:
                    raise MusicError(
                        "catalog_preview_incomplete", "Wait for the complete preview.", 409
                    )
            elif action == "advance":
                now = datetime.now(UTC)
                if phase in _ACTIVE_PHASES and row.updated_at <= now - _DOWNLOAD_IDLE_TIMEOUT:
                    # Re-admit this checkpoint in a short transaction. The following
                    # advance can call the provider without holding the owner's lock.
                    _acquire_sync_owner_publish_lock(session, actor.user_id)
                    self._check_capacity(session, actor, now)
                    row.updated_at = now
                    return self._view(row)
                if phase in _ACTIVE_PHASES:
                    state = self._advance(session, actor, row, state, now)
            else:
                raise MusicError("catalog_download_action_invalid", "Unknown command.", 422)
            if state != row.document:
                row.document, row.updated_at = state, datetime.now(UTC)
            return self._view(row)

    def _advance(
        self,
        session: Session,
        actor: Principal,
        row: CatalogDownloadRow,
        state: dict[str, Any],
        now: datetime,
    ) -> dict[str, Any]:
        retry_at = state.get("retry_at")
        if retry_at and datetime.fromisoformat(retry_at) > now:
            return state
        bulk = state["scope"]["kind"] != "recording"
        if bulk and not self._take_turn(session, row, state, now):
            return self._wait(
                row.document, _QUEUE_POLL_SECONDS, now, "catalog_download_waiting_for_turn"
            )
        phase = state["phase"]
        try:
            if phase == "discovery":
                self._discover(actor, state)
            elif phase == "inspect":
                self._inspect(actor, row.operation_id, state)
            else:
                self._download(actor, row.operation_id, state)
        except MusicError as error:
            fallback = _QUEUE_WAIT_ERRORS.get(error.code)
            if not bulk or not error.retryable or fallback is None:
                raise
            return self._wait(
                row.document, error.retry_after_seconds or fallback, datetime.now(UTC), error.code
            )
        state.pop("retry_at", None)
        state.pop("queued_at", None)
        state.pop("wait_reason", None)
        return state

    def _take_turn(
        self,
        session: Session,
        row: CatalogDownloadRow,
        state: dict[str, Any],
        now: datetime,
    ) -> bool:
        retry_at = cast(CatalogDownloadRow.document["retry_at"].astext, DateTime(timezone=True))
        queued_at = cast(CatalogDownloadRow.document["queued_at"].astext, DateTime(timezone=True))
        since = datetime.fromisoformat(state["queued_at"]) if state.get("queued_at") else now
        # A due operation that stopped polling can hold its place only for a short grace period.
        if (
            session.scalar(
                select(CatalogDownloadRow.operation_id)
                .where(
                    CatalogDownloadRow.user_id == row.user_id,
                    CatalogDownloadRow.operation_id != row.operation_id,
                    CatalogDownloadRow.document["phase"].astext.in_(_ACTIVE_PHASES),
                    CatalogDownloadRow.updated_at >= now - _DOWNLOAD_IDLE_TIMEOUT,
                    retry_at.between(now - _QUEUE_TURN_GRACE, now),
                    (queued_at < since)
                    | ((queued_at == since) & (CatalogDownloadRow.operation_id < row.operation_id)),
                )
                .limit(1)
            )
            is not None
        ):
            return False
        # A waiter that yields must not briefly lock out the operation it is yielding to.
        owner_lock = func.hashtextextended(f"catalog-download-turn:{row.user_id}", 0)
        if not session.scalar(select(func.pg_try_advisory_xact_lock(owner_lock))):
            return False
        return any(
            session.scalar(select(func.pg_try_advisory_xact_lock(_BULK_LOCK_NAMESPACE, slot)))
            for slot in range(self.bulk_slots)
        )

    @staticmethod
    def _wait(state: dict[str, Any], seconds: int, now: datetime, reason: str) -> dict[str, Any]:
        return {
            **state,
            "queued_at": state.get("queued_at") or now.isoformat(),
            "retry_at": (now + timedelta(seconds=seconds)).isoformat(),
            "wait_reason": reason,
        }

    def device_files(self, actor: Principal, operation: UUID, offset: int) -> dict[str, Any]:
        """Resolve a stable page of the completed selection for download on this device."""
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, actor.user_id)
            row = session.get(CatalogDownloadRow, operation)
            if row is None or row.user_id != actor.user_id:
                raise MusicError("catalog_download_missing", "The download is unavailable.", 404)
            if row.document["phase"] != "complete":
                raise MusicError("catalog_download_incomplete", "Wait for the download.", 409)
            ready = sorted(
                (key, item)
                for key, item in row.document["recordings"].items()
                if item["state"] == "vault"
            )
            page = ready[offset : offset + 50]
            files = []
            unavailable = []
            vault = PostgresVaultRuntime(session)
            for mbid, item in page:
                if item.get("acquisition"):
                    source = session.get(InternetAcquisitionRow, UUID(item["acquisition"]))
                    ref = (
                        session.get(UserTrackRefRow, source.user_track_ref_id)
                        if source
                        and source.user_id == actor.user_id
                        and source.user_track_ref_id
                        and source.state == "READY"
                        else None
                    )
                else:
                    card = CatalogueTrackCard(
                        CatalogueContextEntity.RECORDING,
                        UUID(mbid),
                        UUID(mbid),
                        item["title"],
                        item["artist"],
                        duration_ms=item["duration_ms"],
                    )
                    ref = catalogue_track_ref(session, actor.user_id, card)
                if ref is None or ref.user_id != actor.user_id or ref.deleted_at is not None:
                    unavailable.append(item["title"])
                    continue
                try:
                    variant = vault.resolve_owner_playback_variant(
                        actor.user_id, ref.user_track_ref_id, include_catalog=True
                    )
                except VaultNotFoundError:
                    unavailable.append(item["title"])
                    continue
                files.append(
                    {
                        "user_track_ref_id": str(ref.user_track_ref_id),
                        "audio_variant_id": str(variant),
                        "row_version": ref.row_version,
                        "recording_id": str(ref.recording_id) if ref.recording_id else None,
                        "resolution_status": ref.resolution_status,
                        "title": ref.raw_title or item["title"],
                        "artist": ref.raw_artist,
                        "album": ref.raw_album,
                        "duration_ms": ref.raw_duration_ms,
                    }
                )
            end = offset + len(page)
            return {
                "files": files,
                "unavailable": unavailable,
                "next_offset": end if end < len(ready) else None,
            }

    @staticmethod
    def _add(
        state: dict[str, Any],
        card: dict[str, Any],
        *,
        official: bool = False,
        album: str | None = None,
    ) -> None:
        mbid = card.get("recording_id")
        if mbid:
            versioned = source_title(
                card["title"], card.get("recording_title"), card.get("disambiguation")
            )
            item = state["recordings"].setdefault(
                mbid,
                {
                    "title": card.get("recording_title") or card["title"],
                    "artist": card.get("artist"),
                    "duration_ms": card.get("duration_ms"),
                    "query": card.get("download_search_query"),
                    "source_title": versioned,
                    "state": "pending",
                },
            )
            if (
                album
                and not item.get("edition")
                and card.get("release_id")
                and card.get("entity_id")
                and card.get("artist")
                and card.get("duration_ms")
                and card.get("download_search_query")
            ):
                item["edition"] = CatalogueTrackCard(
                    CatalogueContextEntity.RELEASE_TRACK,
                    UUID(card["entity_id"]),
                    UUID(mbid),
                    card["title"],
                    card["artist"],
                    UUID(card["release_id"]),
                    album,
                    release_date=card.get("release_date"),
                    duration_ms=card["duration_ms"],
                    disc_number=card.get("disc_number"),
                    track_number=card.get("track_number"),
                    recording_title=card.get("recording_title"),
                    disambiguation=card.get("disambiguation"),
                ).document()
                item.update(
                    artist=card["artist"],
                    duration_ms=card["duration_ms"],
                    source_title=versioned,
                    query=card["download_search_query"],
                )
            if state["scope"]["kind"] == "artist":
                variant = song_version(versioned or card["title"])[1] or version_markers(
                    card.get("disambiguation") or ""
                )
                priority = 2 * bool(variant) + int(not official)
                item["priority"] = min(priority, item.get("priority", priority))

    def _discover(self, actor: Principal, state: dict[str, Any]) -> None:
        scope, step, offset = state["scope"], state["step"], state["offset"]
        target = UUID(scope["id"])
        if step == "recording":
            result = self.contexts.create(actor, CatalogueContextEntity.RECORDING, target)
            card = result["lookup_metadata"]
            if not isinstance(card, dict):
                raise MusicError("music_catalogue_unavailable", "Invalid catalogue receipt.", 503)
            title = source_title(
                card["title"], card.get("recording_title"), card.get("disambiguation")
            )
            self._add(
                state,
                {
                    **card,
                    "recording_id": str(target),
                    "download_search_query": (str(card["artist"]) + " " + title)[:200]
                    if card["artist"] and title
                    else None,
                },
            )
            state["phase"] = "inspect"
            return
        if step == "all_recordings":
            page = self.discovery.artist_tracks(actor, target, limit=50, offset=offset)
            for card in _items(page):
                self._add(state, card)
            if page["next_offset"] is None:
                state["step"] = "all_releases"
        elif step == "all_releases":
            page = self.discovery.artist_releases(actor, target, limit=50, offset=offset)
            for card in _items(page):
                state["editions"][card["entity_id"]] = card.get("release_date") or "9999"
            if page["next_offset"] is None:
                state["pending_editions"] = sorted(
                    state["editions"], key=lambda key: (state["editions"][key], key)
                )
                if state["pending_editions"]:
                    state["step"] = "edition_tracks"
                else:
                    state["phase"] = "inspect"
        elif step == "studio_recordings":
            page = self.discovery.artist_tracks(actor, target, limit=50, offset=offset)
            cards = [
                card
                for card in _items(page)
                if _studio_recording(card) and card.get("recording_id")
            ]
            official = self.discovery.official_recordings(
                actor, [UUID(card["recording_id"]) for card in cards]
            )
            for card in cards:
                self._add(state, card, official=card["recording_id"] in official)
            if page["next_offset"] is None:
                state["phase"] = "inspect"
        elif step == "artist":
            # Resume previews created before the studio-discography scope was introduced.
            page = self.discovery.artist_releases(actor, target, limit=50, offset=offset)
            for card in _items(page):
                group = (
                    card["entity_id"]
                    if scope["alternatives"]
                    else card.get("release_group_id") or card["entity_id"]
                )
                edition = [card.get("release_date") or "9999", card["entity_id"]]
                if group not in state["editions"] or edition < state["editions"][group]:
                    state["editions"][group] = edition
            if page["next_offset"] is None:
                state["pending_editions"] = sorted(v[1] for v in state["editions"].values())
                state["step"] = "guests"
        elif step == "guests":
            page = self.discovery.artist_tracks(actor, target, limit=50, offset=offset)
            for card in _items(page):
                if str(target) in card.get("guest_artist_ids", []):
                    self._add(state, card)
            if page["next_offset"] is None:
                state["step"] = "editions"
        else:
            bulk_editions = step in {"editions", "edition_tracks"}
            if bulk_editions and not state["pending_editions"]:
                state["phase"] = "inspect"
                return
            release = UUID(state["pending_editions"][0]) if bulk_editions else target
            try:
                page = self.discovery.release_tracks(actor, release, limit=50, offset=offset)
            except MusicError as error:
                if not bulk_editions or error.code != "music_discovery_entity_not_found":
                    raise
                # An edition can disappear between the artist browse and its track lookup.
                state["pending_editions"].pop(0)
                state["offset"] = 0
                return
            for card in _items(page):
                recording = card.get("recording_id")
                if (
                    step == "edition_tracks"
                    and recording not in state["recordings"]
                    and not any(
                        member["mbid"] == scope["id"] for member in card.get("artist_members", [])
                    )
                ):
                    continue
                album_title = page.get("edition_title")
                self._add(
                    state,
                    card,
                    official=bulk_editions,
                    album=album_title if isinstance(album_title, str) else None,
                )
            if page["next_offset"] is None:
                if bulk_editions:
                    state["pending_editions"].pop(0)
                else:
                    state["phase"] = "inspect"
        if page.get("truncated"):
            raise MusicError(
                "catalog_discography_incomplete",
                "The provider returned an incomplete discography.",
                503,
                retryable=True,
            )
        state["offset"] = page["next_offset"] or 0

    def _inspect(self, actor: Principal, operation: UUID, state: dict[str, Any]) -> None:
        pending = [
            (key, item) for key, item in state["recordings"].items() if item["state"] == "pending"
        ]
        if not pending:
            state["phase"] = "preview"
            return
        cache = self.discovery.page_cache
        offset = state.get("vault_scan_offset", 0)
        recordings = state["recordings"]
        if cache is not None and offset < len(recordings):
            keys = sorted(recordings)[offset : offset + _VAULT_BATCH_SIZE]
            batch = [key for key in keys if recordings[key]["state"] == "pending"]
            for key in cache.available_recordings(actor.user_id, batch):
                recordings[key]["state"] = "vault"
            state["vault_scan_offset"] = offset + len(keys)
            return
        mbid, item = min(pending, key=lambda entry: (entry[1].get("priority", 1), entry[0]))
        expected = item.get("source_title", item["title"])
        if (
            not expected
            or len(expected) > 500
            or not item["artist"]
            or not item["query"]
            or not item["duration_ms"]
        ):
            item.update(state="missing", reason="catalogue_match_evidence_missing")
            return
        attempt = item.get("attempt", 0)
        search_id = uuid5(operation, f"search:{mbid}:{attempt}")
        context_id = uuid5(operation, f"context:{mbid}:{attempt}")
        edition = item.get("edition")
        if edition:
            card = parse_catalogue_card(edition)
        else:
            card = CatalogueTrackCard(
                CatalogueContextEntity.RECORDING,
                UUID(mbid),
                UUID(mbid),
                expected,
                item["artist"],
                duration_ms=item["duration_ms"],
                recording_title=item["title"] if item["title"] != expected else None,
            )
        bulk = state["scope"]["kind"] != "recording"
        excluded = frozenset(item.get("failed_candidates", ()))
        try:
            result = (
                self.sources.reusable_catalogue_search(actor, item["query"], card, excluded)
                if bulk
                else None
            )
            if result is None:
                with self.sessions.begin() as session:
                    if session.get(InternetCatalogueContextRow, context_id) is None:
                        if bulk:
                            _acquire_sync_owner_publish_lock(session, actor.user_id)
                            check_catalogue_selection_rate(
                                session, actor.user_id, datetime.now(UTC), bulk=True
                            )
                        PostgresCatalogueContextRepository(session).create(
                            actor.user_id, context_id, card, datetime.now(UTC)
                        )
                result = self.sources.search(actor, item["query"], search_id, context_id)
        except MusicError as exc:
            if exc.code == "music_catalogue_context_expired":
                item["attempt"] = attempt + 1
                return
            if exc.retryable or exc.status_code in {401, 403, 429}:
                raise
            item.update(state="failed", reason=exc.code)
            return
        matches = [
            c
            for c in result["candidates"]
            if c["candidate_id"] not in excluded
            and card.corroborates(
                title=c["title"], artist=c["artist"], measured_duration_ms=c["duration_ms"]
            )
        ]
        if not matches:
            item.update(state="missing", reason="source_not_found")
            return
        candidate = matches[0]
        item.update(
            state="available",
            search=result["search_id"],
            candidate=candidate["candidate_id"],
            alternate_candidates=[c["candidate_id"] for c in matches[1:]],
        )
        with self.sessions() as session:
            prior = session.scalars(
                select(InternetAcquisitionRow)
                .join(
                    InternetSearchContextRow,
                    InternetSearchContextRow.search_id == InternetAcquisitionRow.search_id,
                )
                .join(
                    InternetCatalogueContextRow,
                    InternetCatalogueContextRow.context_id == InternetSearchContextRow.context_id,
                )
                .where(
                    InternetCatalogueContextRow.user_id == actor.user_id,
                    InternetCatalogueContextRow.card["recording_mbid"].astext == mbid,
                    InternetAcquisitionRow.user_id == actor.user_id,
                    InternetAcquisitionRow.candidate_id == candidate["candidate_id"],
                    InternetAcquisitionRow.selected_snapshot["provider"].astext
                    == candidate["provider"],
                    InternetAcquisitionRow.state != "FAILED",
                )
                .order_by(InternetAcquisitionRow.created_at.desc())
                .limit(1)
            ).first()
            if prior:
                status = self.sources.status(actor, prior.acquisition_id)
                if status["state"] != "FAILED":
                    item.update(
                        state="vault" if status["state"] == "READY" else "queued",
                        acquisition=str(prior.acquisition_id),
                    )

    def _download(self, actor: Principal, operation: UUID, state: dict[str, Any]) -> None:
        items = state["recordings"].values()
        if any(item["state"] == "pending" for item in items):
            self._inspect(actor, operation, state)
            return
        available = min(
            ((key, it) for key, it in state["recordings"].items() if it["state"] == "available"),
            key=lambda entry: entry[1].get("priority", 1),
            default=None,
        )
        if available is not None:
            source_mbid, item = available
            try:
                status = self.sources.select(
                    actor,
                    UUID(item["search"]),
                    item["candidate"],
                    recording_mbid=UUID(source_mbid),
                    bulk=state["scope"]["kind"] != "recording",
                )
            except MusicError as exc:
                if exc.code == "music_search_expired":
                    item.update(state="pending", attempt=item.get("attempt", 0) + 1)
                    return
                if exc.retryable or exc.status_code in {401, 403, 429}:
                    raise
                item.update(state="failed", reason=exc.code)
                return
        else:
            queued = [it for it in items if it["state"] == "queued"]
            if not queued:
                state["phase"] = "complete"
                return
            item = queued[state["poll"] % len(queued)]
            state["poll"] += 1
            status = self.sources.status(actor, UUID(item["acquisition"]))
        if (
            status["state"] == "FAILED"
            and status.get("error_code")
            in {
                "provider_source_unavailable",
                "provider_format_unsupported",
                "provider_download_too_large",
            }
            and item.get("alternate_candidates")
        ):
            item.setdefault("failed_candidates", []).append(item["candidate"])
            item.update(state="available", candidate=item["alternate_candidates"].pop(0))
            item.pop("acquisition", None)
            return
        item.update(
            acquisition=status["acquisition_id"],
            reason=status.get("error_code"),
            state={"READY": "vault", "FAILED": "failed"}.get(status["state"], "queued"),
        )

    @staticmethod
    def _view(row: CatalogDownloadRow) -> dict[str, Any]:
        state = row.document
        items = state["recordings"]
        counts = dict.fromkeys(("pending", "vault", "queued", "available", "missing", "failed"), 0)
        for item in items.values():
            counts[item["state"]] += 1
        retry_at = state.get("retry_at")
        retry_after = (
            ceil((datetime.fromisoformat(retry_at) - datetime.now(UTC)).total_seconds())
            if retry_at
            else 0
        )
        wait_reason = state.get("wait_reason") if retry_after > 0 else None
        if (
            wait_reason is None
            and state["phase"] == "downloading"
            and counts["queued"]
            and not (counts["pending"] or counts["available"])
        ):
            wait_reason = "catalog_download_waiting_for_acquisition"
        return {
            "operation_id": str(row.operation_id),
            **({"retry_after_seconds": retry_after} if retry_after > 0 else {}),
            **({"wait_reason": wait_reason} if wait_reason else {}),
            "phase": state["phase"],
            "counts": counts,
            "total": len(items),
            "scope": state["scope"],
            "issues": [
                {"recording_id": key, "title": item["title"], "reason": item["reason"]}
                for key, item in items.items()
                if item["state"] in {"failed", "missing"}
            ],
        }

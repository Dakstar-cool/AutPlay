"""Resumable owner-scoped previews and selection of exact catalogue recording sources."""

import hashlib
import json
import re
from copy import deepcopy
from datetime import UTC, datetime, timedelta
from math import ceil
from typing import Any
from uuid import UUID, uuid5

from sqlalchemy import DateTime, and_, cast, func, select
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.catalog_pages import CatalogPageCache
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.dispatch_limits import background_allowed
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    CatalogDownloadRow,
    LibraryEntryRow,
    RecordingCanonicalVariantRow,
    UserTrackRefRow,
    VaultObjectRow,
)
from autplay.adapters.postgresql.models.catalogue_context import (
    InternetCatalogueContextRow,
    InternetSearchContextRow,
)
from autplay.adapters.postgresql.models.internet_music import InternetAcquisitionRow
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.acquisition_control import (
    AcquisitionControlService,
    CatalogueAcquisitionTrack,
)
from autplay.application.acquisition_progress import cancel_consumers, cancellation_pending
from autplay.application.catalogue_context import (
    CatalogueContextService,
    catalogue_track_ref,
    check_catalogue_selection_rate,
)
from autplay.application.discography import advance_discography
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
from autplay.domain.vault import VaultError
from autplay.domain.web_admin import WebAdminError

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
_FILE_QUEUE_POLL_SECONDS = 10
_FILE_QUEUE_PUBLICATION_TIMEOUT = timedelta(minutes=15)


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
        catalogue_acquisition: AcquisitionControlService | None = None,
    ) -> None:
        self.sessions, self.discovery, self.contexts, self.sources = (
            sessions,
            discovery,
            contexts,
            sources,
        )
        self.bulk_slots = bulk_slots
        self.catalogue_acquisition = catalogue_acquisition

    def preview(
        self,
        actor: Principal,
        operation: UUID,
        kind: str,
        target: UUID,
        alternatives: bool,
        *,
        deep_check: bool = False,
    ) -> dict[str, Any]:
        scope = {"kind": kind, "id": str(target), "alternatives": alternatives}
        if deep_check:
            if kind != "artist":
                raise MusicError("catalog_download_target_invalid", "Expected an artist.", 422)
            scope["deep_check"] = True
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
                if kind == "artist" and isinstance(
                    getattr(self.discovery, "page_cache", None), CatalogPageCache
                ):
                    state["step"] = "discography"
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
            state = deepcopy(row.document)
            phase = state["phase"]
            if phase == "cancelling":
                if action == "status":
                    row = session.execute(
                        query.with_for_update().execution_options(populate_existing=True)
                    ).scalar_one()
                    state = deepcopy(row.document)
                self._confirm_cancel(session, actor, operation, state)
                if state != row.document:
                    row.document, row.updated_at = state, datetime.now(UTC)
                return self._view(row, state)
            if action == "status":
                for item in state["recordings"].values():
                    if item["state"] == "queued" and item.get("acquisition"):
                        acquisition = session.get(InternetAcquisitionRow, UUID(item["acquisition"]))
                        if acquisition and acquisition.user_id == actor.user_id:
                            status = self.sources._status_view(session, acquisition)
                            if status["state"] in {"READY", "FAILED"}:
                                item.update(
                                    state="vault" if status["state"] == "READY" else "failed",
                                    reason=status.get("error_code"),
                                )
                return self._view(row, state)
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
                    state["phase"] = "cancelling"
                    state["cancel_jobs"] = cancel_consumers(
                        session,
                        actor.user_id,
                        operation,
                        {
                            UUID(item["acquisition"])
                            for item in state["recordings"].values()
                            if item.get("acquisition") and item["state"] == "queued"
                        },
                    )
                if state["phase"] in {"paused", "cancelling", "cancelled"}:
                    state.pop("queued_at", None)
                    state.pop("retry_at", None)
                    state.pop("wait_reason", None)
                if phase != state["phase"] and state.get("operator_submitted"):
                    self._control_operator(actor, operation, state, action)
                if state["phase"] == "cancelling":
                    self._confirm_cancel(session, actor, operation, state)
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
            if phase == "discovery" and state["step"] == "discography":
                advance_discography(session, self.discovery, actor, state, now, self._add)
            elif phase == "discovery":
                self._discover(actor, state)
            elif phase == "inspect":
                self._inspect(actor, row.operation_id, state)
            else:
                wait = self._download(actor, row.operation_id, state)
                if wait is not None:
                    reason, seconds = wait
                    return self._wait(state, seconds, datetime.now(UTC), reason)
        except VaultError as error:
            raise MusicError(
                "vault_unavailable", "Vault is unavailable.", 503, retryable=True
            ) from error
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
        if not background_allowed(session, 2):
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
            if any(not (item.get("operator_ref") or item.get("acquisition")) for _, item in page):
                _acquire_sync_owner_publish_lock(session, actor.user_id)
            references: dict[str, UserTrackRefRow] = {}
            for mbid, item in page:
                if item.get("operator_ref"):
                    ref = session.get(UserTrackRefRow, UUID(item["operator_ref"]))
                elif item.get("acquisition"):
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
                    continue
                # Retain this snapshot after the write transaction closes.
                session.expunge(ref)
                references[mbid] = ref

        # Handle creation is committed. Audio lookup no longer holds the owner publication lock.
        with self.sessions() as session:
            vault = PostgresVaultRuntime(session)
            variants = vault.resolve_device_playback_variants(
                actor.user_id, [ref.user_track_ref_id for ref in references.values()]
            )
            self._resolve_device_files_from_vault(
                actor.user_id, page, references, variants, session
            )
            files = []
            unavailable = []
            for mbid, item in page:
                ref = references.get(mbid)
                variant = variants.get(ref.user_track_ref_id) if ref is not None else None
                if ref is None or variant is None:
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

    def _resolve_device_files_from_vault(
        self,
        owner: UUID,
        page: list[tuple[str, dict[str, Any]]],
        references: dict[str, UserTrackRefRow],
        variants: dict[UUID, UUID],
        session: Session,
    ) -> None:
        # Older imports can have a confirmed MBID in owner metadata without an identity link.
        missing = [
            mbid
            for mbid, item in page
            if not (item.get("operator_ref") or item.get("acquisition"))
            and (mbid not in references or references[mbid].user_track_ref_id not in variants)
        ]
        cache = self.discovery.page_cache
        if not missing or cache is None:
            return
        recordings = cache.available_recordings(owner, missing)
        if not recordings:
            return
        refs = session.scalars(
            select(UserTrackRefRow)
            .join(
                LibraryEntryRow,
                LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .where(
                UserTrackRefRow.user_id == owner,
                UserTrackRefRow.recording_id.in_({UUID(value) for value in recordings.values()}),
                UserTrackRefRow.resolution_status == "RESOLVED",
                UserTrackRefRow.deleted_at.is_(None),
                LibraryEntryRow.user_id == owner,
                LibraryEntryRow.removed_at.is_(None),
            )
            .distinct(UserTrackRefRow.recording_id)
            .order_by(UserTrackRefRow.recording_id, UserTrackRefRow.user_track_ref_id)
        ).all()
        by_recording = {str(ref.recording_id): ref for ref in refs}
        variants.update(
            PostgresVaultRuntime(session).resolve_device_playback_variants(
                owner, [ref.user_track_ref_id for ref in refs]
            )
        )
        references.update(
            {
                mbid: by_recording[recording]
                for mbid, recording in recordings.items()
                if recording in by_recording
            }
        )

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
            if state.get("step") == "discography":
                visible, _ = cache.download_availability(actor.user_id, batch)
            else:
                visible = set(cache.available_recordings(actor.user_id, batch))
            for key in visible:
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
        if (
            not item.get("operator_tried")
            and self.catalogue_acquisition is not None
            and self.catalogue_acquisition.catalogue_available(actor)
        ):
            track = self._operator_track(card, item)
            try:
                track.line()
            except ValueError:
                pass
            else:
                item.update(state="available", operator_card=card.document())
                return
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
                status = self.sources.status(
                    actor, prior.acquisition_id, catalog_operation=operation
                )
                if status["state"] == "READY" and state.get("step") == "discography":
                    # An old receipt alone cannot establish current owner access or file presence.
                    assert cache is not None
                    if mbid not in cache.download_availability(actor.user_id, [mbid])[0]:
                        return
                if status["state"] != "FAILED":
                    item.update(
                        state="vault" if status["state"] == "READY" else "queued",
                        acquisition=str(prior.acquisition_id),
                    )

    @staticmethod
    def _operator_track(
        card: CatalogueTrackCard,
        item: dict[str, Any],
    ) -> CatalogueAcquisitionTrack:
        return CatalogueAcquisitionTrack(
            card.recording_mbid,
            card.artist or "",
            item.get("source_title") or card.title,
            card.album,
            card.duration_ms or 0,
        )

    def _confirm_cancel(
        self, session: Session, actor: Principal, operation: UUID, state: dict[str, Any]
    ) -> None:
        if cancellation_pending(session, actor.user_id, state.get("cancel_jobs", [])):
            return
        if state.get("operator_cancel_pending"):
            control = self.catalogue_acquisition
            try:
                if not control or not control.catalogue_cancelled(
                    actor, uuid5(operation, "catalogue-acquisition-v1")
                ):
                    return
            except OSError, ValueError, WebAdminError:
                return
        state.pop("operator_cancel_pending", None)
        state.pop("cancel_jobs", None)
        state["phase"] = "cancelled"

    def _control_operator(
        self,
        actor: Principal,
        operation: UUID,
        state: dict[str, Any],
        action: str,
    ) -> None:
        control = self.catalogue_acquisition
        if not any(item.get("operator_card") for item in state["recordings"].values()):
            return
        if control is None:
            raise MusicError(
                "catalog_download_control_unavailable",
                "The source queue is unavailable.",
                503,
                retryable=True,
            )
        sequence = int(state.get("operator_control_sequence", 0)) + 1
        queue = uuid5(operation, "catalogue-acquisition-v1")
        try:
            control.control_catalogue(
                actor,
                uuid5(queue, "cancel:v1" if action == "cancel" else f"control:{sequence}"),
                queue,
                action,
            )
        except (OSError, ValueError, WebAdminError) as error:
            raise MusicError(
                "catalog_download_control_unavailable",
                "The source queue is unavailable.",
                503,
                retryable=True,
            ) from error
        if action == "cancel":
            state["operator_cancel_pending"] = True
        state["operator_control_sequence"] = sequence

    def _operator_pass(self, actor: Principal, operation: UUID, state: dict[str, Any]) -> bool:
        items = [item for item in state["recordings"].values() if item.get("operator_card")]
        if not items:
            state.pop("source_progress", None)
            return False
        control = self.catalogue_acquisition
        queue = uuid5(operation, "catalogue-acquisition-v1")
        cards = [(parse_catalogue_card(item["operator_card"]), item) for item in items]
        result = None
        try:
            if control is not None:
                if not state.get("operator_submitted") and control.submit_catalogue(
                    actor,
                    queue,
                    [self._operator_track(card, item) for card, item in cards],
                ):
                    state["operator_submitted"] = True
                if state.get("operator_submitted"):
                    result = control.catalogue_receipts(actor, queue)
                    if result is None:
                        source_progress = control.catalogue_progress(actor, queue)
                        if source_progress is None:
                            state.pop("source_progress", None)
                        else:
                            state["source_progress"] = source_progress
                        return True
        except OSError, ValueError, WebAdminError:
            if state.get("operator_submitted"):
                state.pop("source_progress", None)
                return True
        state.pop("source_progress", None)
        finished_at, receipts = result or (0.0, {})
        unlinked: list[tuple[str, CatalogueTrackCard, dict[str, Any]]] = []
        waiting = False
        for card, item in cards:
            track = self._operator_track(card, item)
            receipt = receipts.get(str(card.recording_mbid))
            stored = isinstance(receipt, dict) and receipt.get("stored_in_vault") is True
            if isinstance(receipt, dict) and receipt.get("needs_review") is True:
                item.pop("operator_card")
                item.update(state="failed", reason="catalogue_publication_needs_review")
                continue
            library_id = self._operator_library_id(actor, card, track, receipt)
            if library_id is not None and isinstance(receipt, dict):
                reference = self._operator_ready_ref(actor, library_id)
                if reference is not None:
                    item.update(state="vault", operator_ref=str(reference))
                    item.pop("operator_card")
                    continue
                if not stored:
                    unlinked.append((receipt["sha256"], card, item))
                    continue
            item.pop("operator_card")
            if stored:
                # Never turn a retired staging file into a fresh provider request.
                item.update(state="failed", reason="catalogue_publication_needs_review")
            else:
                item.update(state="pending", operator_tried=True)
        existing = self._operator_existing_refs(
            actor, [(digest, card) for digest, card, _ in unlinked]
        )
        elapsed = datetime.now(UTC).timestamp() - finished_at
        for _, card, item in unlinked:
            reference = existing.get(card.recording_mbid)
            if reference is not None:
                item.pop("operator_card")
                item.update(state="vault", operator_ref=str(reference))
            elif 0 <= elapsed < _FILE_QUEUE_PUBLICATION_TIMEOUT.total_seconds():
                waiting = True
            else:
                item.pop("operator_card")
                item.update(state="pending", operator_tried=True)
        if waiting:
            state["source_progress"] = {"total": len(items), "processed": len(items)}
        return waiting

    def _operator_existing_refs(
        self, actor: Principal, candidates: list[tuple[str, CatalogueTrackCard]]
    ) -> dict[UUID, UUID]:
        if not candidates:
            return {}
        refs: dict[UUID, UUID] = {}
        with self.sessions() as session:
            rows = session.execute(
                select(
                    VaultObjectRow.sha256,
                    UserTrackRefRow.user_track_ref_id,
                    UserTrackRefRow.raw_title,
                    UserTrackRefRow.raw_artist,
                    AudioVariantRow.duration_ms,
                )
                .select_from(VaultObjectRow)
                .join(
                    AudioVariantRow,
                    AudioVariantRow.vault_object_id == VaultObjectRow.vault_object_id,
                )
                .join(
                    RecordingCanonicalVariantRow,
                    and_(
                        RecordingCanonicalVariantRow.audio_variant_id
                        == AudioVariantRow.audio_variant_id,
                        RecordingCanonicalVariantRow.recording_id == AudioVariantRow.recording_id,
                    ),
                )
                .join(UserTrackRefRow, UserTrackRefRow.recording_id == AudioVariantRow.recording_id)
                .join(
                    LibraryEntryRow,
                    LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
                )
                .where(
                    VaultObjectRow.sha256.in_({bytes.fromhex(digest) for digest, _ in candidates}),
                    VaultObjectRow.commit_status == "COMMITTED",
                    AudioVariantRow.validation_status == "VALID",
                    AudioVariantRow.deleted_at.is_(None),
                    UserTrackRefRow.user_id == actor.user_id,
                    UserTrackRefRow.resolution_status == "RESOLVED",
                    UserTrackRefRow.deleted_at.is_(None),
                    LibraryEntryRow.user_id == actor.user_id,
                    LibraryEntryRow.removed_at.is_(None),
                    LibraryEntryRow.availability_status == "VAULT",
                )
            )
            by_digest: dict[str, list[tuple[UUID, str, str, int]]] = {}
            for digest, ref, title, artist, duration in rows:
                if title and artist:
                    by_digest.setdefault(bytes(digest).hex(), []).append(
                        (ref, title, artist, duration)
                    )
            vault = PostgresVaultRuntime(session)
            for digest, card in candidates:
                matching = {
                    ref
                    for ref, title, artist, duration in by_digest.get(digest, [])
                    if card.corroborates(title=title, artist=artist, measured_duration_ms=duration)
                }
                if len(matching) != 1:
                    continue
                ref = matching.pop()
                try:
                    vault.resolve_owner_playback_variant(actor.user_id, ref)
                except VaultNotFoundError:
                    continue
                refs[card.recording_mbid] = ref
        return refs

    @staticmethod
    def _operator_library_id(
        actor: Principal,
        card: CatalogueTrackCard,
        track: CatalogueAcquisitionTrack,
        receipt: object,
    ) -> UUID | None:
        if not isinstance(receipt, dict):
            return None
        title, artist, duration, digest = (
            receipt.get(key) for key in ("title", "artist", "duration_ms", "sha256")
        )
        if (
            not isinstance(digest, str)
            or re.fullmatch(r"[0-9a-f]{64}", digest) is None
            or not isinstance(title, str)
            or not isinstance(artist, str)
            or type(duration) is not int
            or not card.corroborates(title=title, artist=artist, measured_duration_ms=duration)
        ):
            return None
        fields = {"title": track.title, "artist": track.artist, "album": track.album}
        identity = hashlib.sha256(
            json.dumps([digest, fields], sort_keys=True, ensure_ascii=False).encode()
        ).hexdigest()
        return uuid5(actor.user_id, identity)

    def _operator_ready_ref(self, actor: Principal, library_id: UUID) -> UUID | None:
        with self.sessions() as session:
            entry = session.get(LibraryEntryRow, library_id)
            if (
                entry is None
                or entry.user_id != actor.user_id
                or entry.removed_at is not None
                or entry.availability_status != "VAULT"
            ):
                return None
            try:
                PostgresVaultRuntime(session).resolve_owner_playback_variant(
                    actor.user_id,
                    entry.user_track_ref_id,
                )
            except VaultNotFoundError:
                return None
            return entry.user_track_ref_id

    def _download(
        self, actor: Principal, operation: UUID, state: dict[str, Any]
    ) -> tuple[str, int] | None:
        if self._operator_pass(actor, operation, state):
            return "catalog_download_waiting_for_acquisition", _FILE_QUEUE_POLL_SECONDS
        items = state["recordings"].values()
        if any(item["state"] == "pending" for item in items):
            self._inspect(actor, operation, state)
            return None
        queued = [item for item in items if item["state"] == "queued"]
        available = min(
            ((key, it) for key, it in state["recordings"].items() if it["state"] == "available"),
            key=lambda entry: entry[1].get("priority", 1),
            default=None,
        )
        if available is not None:
            source_mbid, item = available
            bulk = state["scope"]["kind"] != "recording"
            try:
                status = self.sources.select(
                    actor,
                    UUID(item["search"]),
                    item["candidate"],
                    recording_mbid=UUID(source_mbid),
                    bulk=bulk,
                    catalog_operation=operation,
                )
            except MusicError as exc:
                if exc.code == "music_search_expired":
                    item.update(state="pending", attempt=item.get("attempt", 0) + 1)
                    return None
                if bulk and queued and exc.code == "music_queue_full" and exc.retryable:
                    # The next admission can wait while this operation records completed work.
                    self._poll_download(actor, state, queued)
                    return exc.code, exc.retry_after_seconds or _QUEUE_WAIT_ERRORS[exc.code]
                if exc.retryable or exc.status_code in {401, 403, 429}:
                    raise
                item.update(state="failed", reason=exc.code)
                return None
            self._apply_download_status(item, status)
        elif queued:
            self._poll_download(actor, state, queued)
        else:
            state["phase"] = "complete"
        return None

    def _poll_download(
        self, actor: Principal, state: dict[str, Any], queued: list[dict[str, Any]]
    ) -> None:
        item = queued[state["poll"] % len(queued)]
        status = self.sources.status(actor, UUID(item["acquisition"]))
        state["poll"] += 1
        self._apply_download_status(item, status)

    @staticmethod
    def _apply_download_status(item: dict[str, Any], status: dict[str, Any]) -> None:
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
    def _view(row: CatalogDownloadRow, state: dict[str, Any] | None = None) -> dict[str, Any]:
        state = row.document if state is None else state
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
        if state["phase"] == "cancelling":
            retry_after = 10
        wait_reason = state.get("wait_reason") if retry_after > 0 else None
        source_progress = state.get("source_progress") if state["phase"] == "downloading" else None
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
            **({"source_progress": source_progress} if source_progress else {}),
            "phase": state["phase"],
            **({"discography": state["comparison"]} if "comparison" in state else {}),
            "counts": counts,
            "total": len(items),
            "scope": state["scope"],
            "issues": [
                {"recording_id": key, "title": item["title"], "reason": item["reason"]}
                for key, item in items.items()
                if item["state"] in {"failed", "missing"}
            ],
        }

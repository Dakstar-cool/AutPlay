"""Immutable Internet lookup and durable explicit candidate acquisition."""

from __future__ import annotations

import hashlib
import tempfile
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from functools import partial
from pathlib import Path
from typing import Any
from uuid import NAMESPACE_URL, UUID, uuid4, uuid5

import rfc8785
from sqlalchemy import String, exists, func, select, text
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.internet_music import InternetMusicProvider, InternetMusicProviderError
from autplay.adapters.postgresql.acquisition_authority import permits_consumer
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.library_runtime import LibraryRepository
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    JobRow,
    LibraryEntryRow,
    SyncEventRow,
    UploadSessionRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.catalogue_context import (
    InternetCatalogueContextRow,
    InternetSearchContextRow,
)
from autplay.adapters.postgresql.models.internet_music import (
    InternetAcquisitionRow,
    InternetSearchRow,
)
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.adapters.postgresql.resource_authority import ResourceAuthorityGate
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.adapters.postgresql.vault_track_match import (
    attach_published_match,
    owned_match,
    same_track,
)
from autplay.adapters.search_artwork import SearchArtwork
from autplay.application.acquisition_progress import (
    AcquisitionProgress,
    reconcile,
    register_consumer,
)
from autplay.application.job_worker import JobExecutionContext, JobLeaseLost, JobResourceWait
from autplay.application.music_library import MusicError, MusicLibraryService
from autplay.application.search_bar import LABELS, Preview, original_cover_links, search_tracks
from autplay.application.shared_acquisition import AGENT_PROVIDER, AgentRecording, SharedAcquisition
from autplay.application.source_selection import ReleaseLookup, ranked_sources
from autplay.application.subscription_release import ApprovedReleaseTrack
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.application.vault_uploads import VaultNotFoundError, VaultPrincipal
from autplay.domain.acquisition_policy import (
    MAX_TRACK_SECONDS,
    has_non_track_label,
    track_review_reasons,
)
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.catalogue_context import CatalogueTrackCard
from autplay.domain.jobs import (
    JobCancellationRequested,
    JobKey,
    JobLease,
    ResourceWaitTransition,
    RetryableJobError,
    TerminalJobError,
)
from autplay.domain.music_search import (
    ACQUISITION_POLICIES,
    RELEASED_PERFORMANCE_POLICY,
    SEARCH_POLICY,
)
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.ports.jobs import EnqueueJob

INTERNET_ACQUIRE_JOB = JobKey("music.internet.acquire", 1)
_PENDING_JOBS = ("QUEUED", "RUNNING", "RETRY_WAIT", "PAUSED")
_DISCOVERY_FIELDS = frozenset(
    {
        "_search_source",
        "_search_art",
        "_search_original",
        "_search_portrait",
        "_search_album",
        "_preview_of",
        "_search_duration_ms",
        "_search_artist",
        "_search_title",
    }
)


def _selection(item: dict[str, Any]) -> dict[str, Any]:
    return {k: v for k, v in item.items() if k not in _DISCOVERY_FIELDS}


def _display(item: dict[str, Any]) -> dict[str, Any]:
    # Keep the canonical selection intact for the agent, but show and match
    # artwork against the most recent catalogue evidence.
    return {
        **item,
        **{
            k: item["_search_" + k]
            for k in ("artist", "title", "duration_ms")
            if "_search_" + k in item
        },
    }


def _page_id(operation: UUID, owner: UUID, size: int) -> UUID:
    return uuid5(operation, f"autplay:bar-page:{owner}:{size}")


def _early_pages(
    session: Session, owner: UUID, operation: UUID, query: str, *, from_bar: bool
) -> list[InternetSearchRow]:
    """Bind the unfinished operation to its owner, request and original route."""
    keys = [_page_id(operation, owner, n) for n in range(1, 9)]
    pages = list(
        session.scalars(
            select(InternetSearchRow)
            .where(
                InternetSearchRow.search_id.in_(keys),
                InternetSearchRow.user_id == owner,
                InternetSearchRow.candidates[0]["_preview_of"].astext == str(operation),
                InternetSearchRow.expires_at > datetime.now(UTC),
            )
            .order_by(InternetSearchRow.created_at)
        )
    )
    if pages and (not from_bar or any(page.query != query for page in pages)):
        raise MusicError("music_operation_conflict", "The operation conflicts.", 409)
    return pages


def _preserve_choices(
    candidates: list[dict[str, Any]],
    early: list[dict[str, Any]],
    allowed: tuple[str, ...],
) -> list[dict[str, Any]]:
    """Keep the original validated acquisition, not just its hash, across pages."""
    anchors = [
        recording
        for item in early
        if item.get("_search_source") in allowed
        and (recording := AgentRecording.from_candidate(_selection(item))) is not None
    ]
    if not anchors:
        return candidates
    result = []
    for current in candidates:
        row = current
        if current.get("_search_source") in allowed and current.get("provider") == AGENT_PROVIDER:
            for old in anchors:
                if not old.matches(current["artist"], current["title"], current["duration_ms"]):
                    continue
                if old.album and current.get("_album") and old.album != current["_album"]:
                    continue
                original = old.candidate()
                if original != _selection(current):
                    # Preserve the source/cover of the winning row, never copy a
                    # provisional image, album hint or receipt into the final page.
                    row = {
                        **original,
                        **{k: v for k, v in current.items() if k in _DISCOVERY_FIELDS},
                    }
                    for field in ("artist", "title", "duration_ms"):
                        if original[field] != current[field]:
                            row["_search_" + field] = current[field]
                break
        result.append(row)
    return result


class InternetMusicService:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        vault: Any,
        provider: InternetMusicProvider | None = None,
        *,
        release_lookup: ReleaseLookup | None = None,
        recording_lookup: Callable[[Principal, str], list[dict[str, Any]]] | None = None,
        agent: SharedAcquisition | None = None,
    ) -> None:
        self.sessions = sessions
        self.vault = vault
        self.library = MusicLibraryService(sessions, vault)
        self.provider = provider or InternetMusicProvider(release_details=True)
        self.release_lookup = release_lookup
        self.recording_lookup = recording_lookup
        self.search_artwork = SearchArtwork()
        self.agent = agent

    def warm_search_bar(self) -> None:
        if self.agent is None:
            return
        status = self.agent.control.catalogue_status(self.agent.root)
        if status.shared_ready and status.search_bar and "yt_dlp" in status.authorized_sources:
            self.provider.warm_interactive()

    def close_search_bar(self) -> None:
        self.provider.close_interactive()

    def _agent_search(
        self,
        agent: SharedAcquisition,
        principal: Principal,
        query: str,
        *,
        search_bar: bool = False,
        progress: Preview | None = None,
        replay: tuple[dict[str, Any], ...] = (),
    ) -> list[dict[str, Any]]:
        if not agent.available(principal):
            raise MusicError(
                "music_search_unavailable", "No authorized source available.", 503, retryable=True
            )
        if search_bar:
            combined = search_tracks(agent, principal, query, self.provider, progress, replay)
            if combined is not None:
                if not combined and self.recording_lookup is not None:
                    return agent.candidates(principal, self.recording_lookup(principal, query))
                return combined
        # These are metadata lookups only. The operator chooses the audio source later.
        try:
            rows = self.provider.search(query)
        except Exception:
            if self.recording_lookup is None:
                raise
            rows = []
        results = agent.candidates(principal, rows)
        if not results and self.recording_lookup is not None:
            results = agent.candidates(principal, self.recording_lookup(principal, query))
        return results

    def search(
        self,
        principal: Principal,
        query: str,
        operation_id: UUID,
        catalogue_context_id: UUID | None = None,
        *,
        search_bar: bool = False,
        progress: Preview | None = None,
    ) -> dict[str, Any]:
        query = " ".join(query.split())
        if not 1 <= len(query) <= 200:
            raise MusicError("music_query_invalid", "Enter a music query.", 422)
        performance = None
        card = None
        with self.sessions() as session:
            row = session.get(InternetSearchRow, operation_id)
            if row is not None:
                if (
                    row.user_id != principal.user_id
                    or row.query != query
                    or (row.candidates and "_preview_of" in row.candidates[0])
                ):
                    raise MusicError("music_operation_conflict", "The operation conflicts.", 409)
                PostgresCatalogueContextRepository(session).replay(
                    principal.user_id, operation_id, query, catalogue_context_id
                )
                return self._search_view(row)
            from_bar = search_bar and catalogue_context_id is None
            pages = _early_pages(session, principal.user_id, operation_id, query, from_bar=from_bar)
            cutoff = datetime.now(UTC) - timedelta(minutes=1)
            if catalogue_context_id is not None:
                receipt = PostgresCatalogueContextRepository(session).load(
                    principal.user_id, catalogue_context_id, admission=True
                )
                card = receipt.card
                if card.release_mbid and "live_performance_label" in track_review_reasons(
                    1, card.title, card.recording_title, card.album, card.disambiguation
                ):
                    performance = card
            # The final search and its immutable early selections share one rate-limit slot.
            request_id = func.coalesce(
                InternetSearchRow.candidates[0]["_preview_of"].astext,
                InternetSearchRow.search_id.cast(String),
            )
            count = session.scalar(
                select(func.count(request_id.distinct()))
                .select_from(InternetSearchRow)
                .where(
                    InternetSearchRow.user_id == principal.user_id,
                    InternetSearchRow.created_at > cutoff,
                )
            )
            # A committed preview already occupies the slot. A retry in a new
            # window, a different principal or a new operation must still be admitted.
            if count is not None and count >= 15 and not any(p.created_at > cutoff for p in pages):
                raise MusicError(
                    "music_search_rate_limit",
                    "Please wait before searching again.",
                    429,
                    retryable=True,
                )
        # Only standard phone searches use automatic source selection. A bulk
        # catalogue pass and explicit provider selections retain their own contracts.
        shared = (
            self.agent
            if (
                self.agent is not None
                and catalogue_context_id is None
                and self.agent.owner == principal.user_id
                and principal.role is AccountRole.OWNER
            )
            else None
        )
        try:
            if shared is not None:
                # Earlier committed choices must participate before the one-row-per-
                # edition filter. They are evidence only, never a new candidate source.
                replay = tuple(
                    item
                    for page in pages
                    for item in page.candidates
                    if item.get("_preview_of") == str(operation_id)
                    and AgentRecording.from_candidate(_selection(item)) is not None
                )
                candidates = self._agent_search(
                    shared,
                    principal,
                    query,
                    search_bar=search_bar,
                    progress=progress,
                    replay=replay,
                )
            elif performance is None:
                candidates = [
                    dict(item, policy=SEARCH_POLICY)
                    for item in self.provider.search(query)
                    if not has_non_track_label(item.get("title"))
                ]
            else:
                candidates = [
                    dict(item, policy=RELEASED_PERFORMANCE_POLICY)
                    for item in self.provider.search_released_performance(query)
                    if not has_non_track_label(item.get("title"))
                    and performance.corroborates(
                        title=item["title"],
                        artist=item["artist"],
                        measured_duration_ms=item["duration_ms"],
                    )
                ]
            if shared is None:
                candidates = ranked_sources(candidates, card, principal, self.release_lookup)
        except MusicError:
            raise
        except Exception as error:
            raise MusicError(
                "music_search_unavailable",
                "Internet search is temporarily unavailable.",
                503,
                retryable=True,
            ) from error
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, principal.user_id)
            existing = session.get(InternetSearchRow, operation_id)
            if existing is not None:
                if (
                    existing.user_id != principal.user_id
                    or existing.query != query
                    or (existing.candidates and "_preview_of" in existing.candidates[0])
                ):
                    raise MusicError("music_operation_conflict", "The operation conflicts.", 409)
                PostgresCatalogueContextRepository(session).replay(
                    principal.user_id, operation_id, query, catalogue_context_id
                )
                return self._search_view(existing)
            context_repository = PostgresCatalogueContextRepository(session)
            catalogue_context = (
                context_repository.load(principal.user_id, catalogue_context_id, admission=True)
                if catalogue_context_id
                else None
            )
            # A concurrent replica may have committed the first preview since admission.
            pages = _early_pages(session, principal.user_id, operation_id, query, from_bar=from_bar)
            if shared is not None and search_bar and candidates:
                early = [
                    item
                    for page in pages
                    for item in page.candidates
                    if item.get("_preview_of") == str(operation_id)
                ]
                if early:
                    state = shared.control.catalogue_status(shared.root)
                    if state.search_bar and state.shared_ready:
                        candidates = _preserve_choices(candidates, early, state.authorized_sources)
            row = self._snapshot(principal, operation_id, query, candidates)
            session.add(row)
            session.flush()
            context_repository.bind_search(
                principal.user_id, operation_id, query, catalogue_context
            )
            return self._search_view(row)

    @staticmethod
    def _snapshot(
        actor: Principal, identity: UUID, query: str, candidates: list[dict[str, Any]]
    ) -> InternetSearchRow:
        return InternetSearchRow(
            search_id=identity,
            user_id=actor.user_id,
            query=query,
            candidates=candidates,
            snapshot_sha256=hashlib.sha256(rfc8785.dumps(candidates)).digest(),
            expires_at=datetime.now(UTC) + timedelta(hours=24),
        )

    def save_search_page(
        self,
        actor: Principal,
        operation_id: UUID,
        query: str,
        size: int,
        rows: list[dict[str, Any]],
    ) -> UUID | None:
        """Commit just the new choices before exposing actions, even across API replicas."""
        agent = self.agent
        if not (1 <= len(rows) <= size <= 8) or agent is None or not agent.available(actor):
            return None
        state = agent.control.catalogue_status(agent.root)
        if (
            not state.shared_ready
            or not state.search_bar
            or any(
                item.get("_search_source") not in state.authorized_sources
                or AgentRecording.from_candidate(_selection(item)) is None
                or has_non_track_label(item.get("title"))
                for item in rows
            )
        ):
            return None
        # A retry cannot mint more than eight receipts or repoint an existing choice.
        identity = _page_id(operation_id, actor.user_id, size)
        items = [dict(item, _preview_of=str(operation_id)) for item in rows]
        page = self._snapshot(actor, identity, " ".join(query.split()), items)
        with self.sessions.begin() as session:
            _acquire_sync_owner_publish_lock(session, actor.user_id)
            if session.get(InternetSearchRow, operation_id) is not None:
                return None
            _early_pages(session, actor.user_id, operation_id, page.query, from_bar=True)
            previous = session.get(InternetSearchRow, identity)
            if previous is None:
                session.add(page)
            elif (
                previous.user_id != actor.user_id
                or previous.query != page.query
                or previous.snapshot_sha256 != page.snapshot_sha256
                or previous.expires_at <= datetime.now(UTC)
            ):
                return None
        return identity

    def reusable_catalogue_search(
        self,
        principal: Principal,
        query: str,
        card: CatalogueTrackCard,
        excluded: frozenset[str],
    ) -> dict[str, Any] | None:
        """Reuse the owner's immutable search only for an identical catalogue receipt."""
        now = datetime.now(UTC)
        digest = hashlib.sha256(rfc8785.dumps(card.document())).digest()
        with self.sessions() as session:
            previous = session.scalar(
                select(InternetSearchRow)
                .join(
                    InternetSearchContextRow,
                    InternetSearchContextRow.search_id == InternetSearchRow.search_id,
                )
                .join(
                    InternetCatalogueContextRow,
                    InternetCatalogueContextRow.context_id == InternetSearchContextRow.context_id,
                )
                .where(
                    InternetSearchRow.user_id == principal.user_id,
                    InternetCatalogueContextRow.user_id == principal.user_id,
                    InternetSearchRow.query == " ".join(query.split()),
                    InternetSearchRow.expires_at > now,
                    InternetSearchRow.created_at >= now - timedelta(hours=6),
                    InternetCatalogueContextRow.context_sha256 == digest,
                )
                .order_by(InternetSearchRow.created_at.desc())
                .limit(1)
            )
            if previous is None:
                return None
            result = self._search_view(previous)
            acquisitions = session.scalars(
                select(InternetAcquisitionRow).where(
                    InternetAcquisitionRow.user_id == principal.user_id,
                    InternetAcquisitionRow.search_id == previous.search_id,
                )
            )
            # A provider or ingest job can fail while the acquisition is still in progress.
            failed = {
                row.candidate_id
                for row in acquisitions
                if self._status_view(session, row)["state"] == "FAILED"
            }
            excluded_ids = failed | excluded
            result["candidates"] = [
                item for item in result["candidates"] if item["candidate_id"] not in excluded_ids
            ]
            matches = any(
                card.corroborates(
                    title=item["title"],
                    artist=item["artist"],
                    measured_duration_ms=item["duration_ms"],
                )
                for item in result["candidates"]
            )
            if matches or (not excluded_ids and previous.created_at >= now - timedelta(minutes=10)):
                return result
            return None

    def select_followed(self, principal: Principal, track: ApprovedReleaseTrack) -> dict[str, Any]:
        """Only for a server-side provider with explicit per-recording authority."""
        return self.select(
            principal,
            track.search,
            track.candidate,
            recording_mbid=track.recording,
            bulk=True,
            approved_release=track,
        )

    def select(
        self,
        principal: Principal,
        search_id: UUID,
        candidate_id: str,
        *,
        recording_mbid: UUID | None = None,
        bulk: bool = False,
        catalog_operation: UUID | None = None,
        approved_release: ApprovedReleaseTrack | None = None,
    ) -> dict[str, Any]:
        with self.sessions.begin() as session:
            lock_resource_admission(session)
            now = session.scalar(select(func.clock_timestamp()))
            if not isinstance(now, datetime):
                raise MusicError(
                    "music_acquisition_unavailable", "The download is unavailable.", 503
                )
            try:
                authority = ResourceAuthorityGate(
                    session, automatic_acquisition_enabled=False
                ).authenticate(principal, now, lock_rows=False)
            except ResourceAdmissionError as error:
                raise MusicError("auth_invalid", "Authentication is unavailable.", 401) from error
            _acquire_sync_owner_publish_lock(session, principal.user_id)
            search = session.get(InternetSearchRow, search_id)
            if search is None or search.user_id != principal.user_id:
                raise MusicError("music_search_not_found", "The search is unavailable.", 404)
            consumer: UUID | str | None = catalog_operation
            approved_until = approved_release.expires_at if approved_release else None
            if approved_release is not None:
                if (
                    catalog_operation is not None
                    or not bulk
                    or approved_release.candidate != candidate_id
                    or approved_release.recording != recording_mbid
                ):
                    raise MusicError("release_not_authorized", "Release unavailable.", 403)
                consumer = approved_release.validate(session, principal, search, now)
            existing = session.scalar(
                select(InternetAcquisitionRow).where(
                    InternetAcquisitionRow.user_id == principal.user_id,
                    InternetAcquisitionRow.search_id == search_id,
                    InternetAcquisitionRow.candidate_id == candidate_id,
                )
            )
            if existing is not None:
                if existing.selected_snapshot.get("policy") not in ACQUISITION_POLICIES:
                    raise MusicError(
                        "music_search_expired", "Search again for a studio track.", 409
                    )
                if existing.state != "READY" and has_non_track_label(
                    existing.selected_snapshot.get("title")
                ):
                    raise MusicError("music_search_expired", "Search again for a music track.", 409)
                register_consumer(
                    session, existing, consumer, manual=not bulk, approved_until=approved_until
                )
                if approved_release is None:
                    self._restore_ready(session, principal, existing)
                return self._status_view(session, existing)
            if search.expires_at <= datetime.now(UTC):
                raise MusicError(
                    "music_search_expired", "Search again to refresh the results.", 409
                )
            candidate = next(
                (item for item in search.candidates if item["candidate_id"] == candidate_id), None
            )
            if candidate is None:
                raise MusicError(
                    "music_candidate_not_found", "Select a result from this search.", 404
                )
            agent_selection = candidate.get("provider") == AGENT_PROVIDER
            if agent_selection and "_search_source" in candidate:
                # A discovery label is not a storage provider or part of the selection identity.
                candidate = _selection(candidate)
            if agent_selection and (
                self.agent is None
                or principal.user_id != self.agent.owner
                or principal.role is not AccountRole.OWNER
                or bulk
                or recording_mbid is not None
                or not self.agent.available(principal)
                or AgentRecording.from_candidate(candidate) is None
            ):
                raise MusicError("music_search_expired", "Search again for this recording.", 409)
            if candidate.get("policy") not in ACQUISITION_POLICIES or has_non_track_label(
                candidate.get("title")
            ):
                raise MusicError("music_search_expired", "Search again for a music track.", 409)
            # After handoff the provider job can be complete while Vault still owns the bytes.
            pending_ingest = exists(
                select(UploadSessionRow.upload_session_id)
                .join(JobRow, JobRow.job_id == UploadSessionRow.job_id)
                .where(
                    UploadSessionRow.source_internet_acquisition_id
                    == InternetAcquisitionRow.acquisition_id,
                    UploadSessionRow.upload_session_id == InternetAcquisitionRow.upload_id,
                    UploadSessionRow.state.in_(("SEALED", "PROCESSING", "COMMIT_PREPARED")),
                    JobRow.state.in_(_PENDING_JOBS),
                )
                .correlate(InternetAcquisitionRow)
            )
            exact_source = (InternetAcquisitionRow.candidate_id == candidate_id) & (
                InternetAcquisitionRow.selected_snapshot["provider"].astext == candidate["provider"]
            )
            previous_selections = session.scalars(
                select(InternetAcquisitionRow)
                .join(JobRow, JobRow.job_id == InternetAcquisitionRow.job_id)
                .where(
                    InternetAcquisitionRow.user_id == principal.user_id,
                    ((InternetAcquisitionRow.state == "READY") & exact_source)
                    | (
                        (
                            InternetAcquisitionRow.selected_snapshot["policy"].astext
                            == candidate["policy"]
                        )
                        & InternetAcquisitionRow.state.not_in(("READY", "FAILED"))
                        & (
                            JobRow.state.in_(_PENDING_JOBS)
                            | ((JobRow.state == "COMPLETED") & pending_ingest)
                        )
                    ),
                )
                .order_by(exact_source.desc(), InternetAcquisitionRow.created_at.desc())
            )
            for previous in previous_selections:
                if (
                    agent_selection or previous.selected_snapshot.get("provider") == AGENT_PROVIDER
                ) and (
                    previous.candidate_id != candidate_id or previous.selected_snapshot != candidate
                ):
                    continue
                if previous.state != "READY" and has_non_track_label(
                    previous.selected_snapshot.get("title")
                ):
                    continue
                if recording_mbid is not None:
                    original = PostgresCatalogueContextRepository(session).for_acquisition(
                        principal.user_id, previous.acquisition_id
                    )
                    if original is None or original.card.recording_mbid != recording_mbid:
                        continue
                    if (
                        previous.candidate_id != candidate_id
                        or previous.selected_snapshot.get("provider") != candidate["provider"]
                    ):
                        if approved_release is not None:
                            # An updated grant may name a different source for the same recording.
                            # Never duplicate the transfer or assign rights to the old source.
                            raise MusicError(
                                "release_already_pending", "The recording is pending.", 409
                            )
                        continue
                if (previous.candidate_id, previous.selected_snapshot.get("provider")) != (
                    candidate_id,
                    candidate["provider"],
                ) and not same_track(previous.selected_snapshot, candidate):
                    continue
                # Older completed selections can be identified by a fresh studio result
                # once the original audio is still playable and its duration agrees.
                if previous.selected_snapshot.get("policy") != candidate[
                    "policy"
                ] and not self._playable_source(
                    session,
                    principal.user_id,
                    previous.user_track_ref_id,
                    previous.audio_variant_id,
                    candidate["duration_ms"],
                ):
                    continue
                status = self._status_view(session, previous)
                if status["state"] != "FAILED":
                    register_consumer(
                        session, previous, consumer, manual=not bulk, approved_until=approved_until
                    )
                    if approved_release is None:
                        self._restore_ready(session, principal, previous)
                    return status
            saved = None
            if recording_mbid is None and not agent_selection:
                saved = self._imported_source(session, principal.user_id, candidate)
                if saved is None:
                    saved = owned_match(session, principal.user_id, candidate)
            if saved is None and recording_mbid is None and not agent_selection:
                saved = attach_published_match(
                    session, VaultPrincipal(principal.user_id, principal.device_id), candidate
                )
                if saved is not None:
                    self._ensure_vault_entry(session, principal, saved[0], create=True)
            count = session.scalar(
                select(func.count())
                .select_from(InternetAcquisitionRow)
                .join(JobRow, JobRow.job_id == InternetAcquisitionRow.job_id)
                .where(
                    InternetAcquisitionRow.user_id == principal.user_id,
                    JobRow.state.in_(("QUEUED", "RUNNING", "RETRY_WAIT")),
                )
            )
            if saved is None and count is not None and count >= 20:
                raise MusicError(
                    "music_queue_full", "Wait for current downloads to finish.", 429, retryable=True
                )
            identity = uuid4()
            job = PostgresJobRepository(session).enqueue(
                EnqueueJob(
                    key=INTERNET_ACQUIRE_JOB,
                    user_id=principal.user_id,
                    payload={"acquisition_id": str(identity), "agent": True}
                    if agent_selection
                    else {"acquisition_id": str(identity)},
                    priority=4 if approved_release is not None else (3 if bulk else 2),
                    idempotency_scope=f"music-acquire:{principal.user_id}",
                    idempotency_key=f"{search_id}:{candidate_id}",
                )
            )
            if saved is not None:
                # Persist a pollable receipt. The job is already complete at commit, so
                # no worker can claim it or contact the provider.
                completed = session.get_one(JobRow, job.job_id)
                completed.state, completed.completed_at = "COMPLETED", now
            row = InternetAcquisitionRow(
                acquisition_id=identity,
                user_id=principal.user_id,
                device_id=principal.device_id,
                authority_generation=authority.authority_generation,
                source_session_family_id=authority.session_family_id,
                source_session_mode=authority.session_mode,
                search_id=search_id,
                candidate_id=candidate_id,
                selected_snapshot=candidate,
                job_id=job.job_id,
                state="READY" if saved else "QUEUED",
                user_track_ref_id=saved[0] if saved else None,
                audio_variant_id=saved[1] if saved else None,
            )
            session.add(row)
            session.flush()
            register_consumer(session, row, consumer, new=True, approved_until=approved_until)
            return self._status_view(session, row)

    @staticmethod
    def _imported_source(
        session: Session, owner_id: UUID, candidate: dict[str, Any]
    ) -> tuple[UUID, UUID] | None:
        source_id, provider = candidate["candidate_id"], candidate["provider"]
        evidence = TrackMetadataRow.document["acquisition_evidence"]
        imported = (
            select(UserTrackRefRow.user_track_ref_id, AudioVariantRow.audio_variant_id)
            .join(
                TrackMetadataRow,
                TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
            )
            .join(AudioVariantRow, AudioVariantRow.recording_id == UserTrackRefRow.recording_id)
            .where(
                UserTrackRefRow.user_id == owner_id,
                UserTrackRefRow.deleted_at.is_(None),
                evidence["provider"].astext == provider.upper(),
                evidence["source_id"].astext == source_id,
                TrackMetadataRow.document["audio_variant_id"].astext
                == AudioVariantRow.audio_variant_id.cast(String),
            )
        )
        for ref_id, variant_id in session.execute(imported):
            if InternetMusicService._playable_source(
                session, owner_id, ref_id, variant_id, candidate["duration_ms"]
            ):
                return ref_id, variant_id
        return None

    @staticmethod
    def _playable_source(
        session: Session,
        owner_id: UUID,
        ref_id: UUID | None,
        variant_id: UUID | None,
        expected_ms: int,
    ) -> bool:
        if ref_id is None or variant_id is None:
            return False
        try:
            playable = PostgresVaultRuntime(session).resolve_owner_playback_variant(
                owner_id, ref_id
            )
        except VaultNotFoundError:
            return False
        if playable != variant_id:
            return False
        duration = session.get_one(AudioVariantRow, variant_id).duration_ms
        return (
            duration is not None
            and 0 < duration <= MAX_TRACK_SECONDS * 1000
            and abs(duration - expected_ms) <= max(3000, expected_ms * 0.02)
        )

    def status(
        self, principal: Principal, identity: UUID, *, catalog_operation: UUID | None = None
    ) -> dict[str, Any]:
        with self.sessions.begin() as session:
            if catalog_operation is not None:
                lock_resource_admission(session)
            row = session.get(InternetAcquisitionRow, identity)
            if row is None or row.user_id != principal.user_id:
                raise MusicError("music_acquisition_not_found", "The download is unavailable.", 404)
            result = self._status_view(session, row, progress=True)
            if catalog_operation is not None and result["state"] != "FAILED":
                register_consumer(session, row, catalog_operation)
            return result

    @staticmethod
    def _restore_ready(session: Session, principal: Principal, row: InternetAcquisitionRow) -> None:
        if row.state != "READY":
            return
        InternetMusicService._ensure_vault_entry(session, principal, row.user_track_ref_id)

    @staticmethod
    def _ensure_vault_entry(
        session: Session, principal: Principal, ref_id: UUID | None, *, create: bool = False
    ) -> None:
        ref = session.get(UserTrackRefRow, ref_id) if ref_id else None
        if ref is None or ref.deleted_at is not None:
            raise MusicError("music_track_removed", "The track needs library review.", 409)
        entry = session.scalar(
            select(LibraryEntryRow)
            .where(
                LibraryEntryRow.user_id == principal.user_id,
                LibraryEntryRow.user_track_ref_id == ref.user_track_ref_id,
            )
            .order_by(LibraryEntryRow.removed_at.asc().nullsfirst())
            .limit(1)
            .with_for_update()
        )
        if entry is None and not create:
            raise MusicError("music_track_removed", "The track needs library review.", 409)
        if entry is None:
            identity = LibraryRepository(session).add_library_entry(
                principal,
                library_entry_id=uuid4(),
                user_track_ref_id=ref.user_track_ref_id,
                source="SEARCH",
                availability_status="VAULT",
                now=datetime.now(UTC),
            )
            entry = session.get_one(LibraryEntryRow, identity)
        elif entry.removed_at is not None:
            LibraryRepository(session).restore_library_entry(
                principal,
                entry.library_entry_id,
                base_version=entry.row_version,
                now=datetime.now(UTC),
            )
        else:
            return
        session.execute(
            insert(SyncEventRow)
            .values(
                event_id=uuid5(
                    NAMESPACE_URL, f"music-restore:{entry.library_entry_id}:{entry.row_version}"
                ),
                user_id=principal.user_id,
                origin_device_id=None,
                event_type="LIBRARY_ENTRY_UPSERTED",
                schema_version=1,
                aggregate_type="LIBRARY_ENTRY",
                aggregate_id=entry.library_entry_id,
                payload={
                    "server_user_track_ref_id": str(ref.user_track_ref_id),
                    "source": entry.source,
                    "availability_status": entry.availability_status,
                    "removed_at_ms": None,
                },
                operation="UPSERT",
                server_row_version=entry.row_version,
            )
            .on_conflict_do_nothing(index_elements=[SyncEventRow.event_id])
        )

    def _status_view(
        self, session: Session, row: InternetAcquisitionRow, *, progress: bool = False
    ) -> dict[str, Any]:
        result = self._view(row)
        if row.state == "READY":
            if row.user_track_ref_id is not None:
                try:
                    playable = PostgresVaultRuntime(session).resolve_playback_variant(
                        VaultPrincipal(row.user_id, row.device_id), row.user_track_ref_id
                    )
                except VaultNotFoundError:
                    playable = None
                if playable is None or playable != row.audio_variant_id:
                    result.update(
                        state="FAILED", error_code="music_track_removed", audio_variant_id=None
                    )
            return result
        reconcile(session, row, result)
        if not progress:
            result.pop("progress", None)
        return result

    def search_cover(self, actor: Principal, search_id: UUID, candidate_id: str) -> bytes | None:
        agent = self.agent
        if agent is None or not agent.available(actor):
            return None
        with self.sessions() as session:
            row = session.get(InternetSearchRow, search_id)
            if row is None or row.user_id != actor.user_id or row.expires_at <= datetime.now(UTC):
                return None
            query = getattr(row, "query", None)
            item = next(
                (
                    dict(c)
                    for c in row.candidates
                    if c.get("candidate_id") == candidate_id
                    and c.get("provider") == AGENT_PROVIDER
                    and c.get("policy") == SEARCH_POLICY
                ),
                None,
            )
        if item is None:
            return None
        state = agent.control.catalogue_status(agent.root)
        if not state.search_bar or not state.shared_ready:
            return None

        def find_artwork(site: str, term: str) -> list[dict[str, Any]]:
            return agent.control.search_sources(actor, term, (site,), artwork_only=True).get(
                site, []
            )

        return self.search_artwork.get(
            actor.user_id,
            _display(item),
            state.authorized_sources,
            partial(agent.control.search_cover, actor),
            self.provider,
            query=query,
            mix_search=partial(find_artwork, "soundcloud"),
            version_search=partial(find_artwork, "lightaudio"),
        )

    @staticmethod
    def _search_view(row: InternetSearchRow) -> dict[str, Any]:
        items = [
            _display(item)
            for item in row.candidates
            if item.get("policy") in ACQUISITION_POLICIES
            and not has_non_track_label(item.get("title"))
        ]
        links = original_cover_links(items)
        return {
            "contract_version": "internet-music-v1",
            "search_id": str(row.search_id),
            "candidates": [
                {
                    key: LABELS.get(item.get("_search_source", ""), value)
                    if key == "provider" and value == AGENT_PROVIDER
                    else value
                    for key, value in item.items()
                    if key not in _DISCOVERY_FIELDS
                    and key not in {"policy", "_recording_mbid", "_album", "cover_ref"}
                }
                | ({"has_cover": True} if "_search_art" in item else {})
                | (
                    {"original_cover_candidate_id": links[item["candidate_id"]]}
                    if item["candidate_id"] in links
                    else {}
                )
                for item in items
            ],
        }

    @staticmethod
    def _view(row: InternetAcquisitionRow) -> dict[str, Any]:
        return {
            "contract_version": "internet-music-v1",
            "acquisition_id": str(row.acquisition_id),
            "state": row.state,
            "user_track_ref_id": str(row.user_track_ref_id) if row.user_track_ref_id else None,
            "audio_variant_id": str(row.audio_variant_id) if row.audio_variant_id else None,
            "error_code": row.error_code,
        }


class InternetMusicHandler:
    def __init__(self, service: InternetMusicService) -> None:
        self.service = service

    def __call__(self, context: JobExecutionContext, lease: JobLease) -> None:
        identity = UUID(str(lease.payload["acquisition_id"]))
        with self.service.sessions.begin() as session:
            row = self._locked(session, identity, context)
            if row.state == "READY":
                return
            if row.selected_snapshot.get("policy") not in ACQUISITION_POLICIES or (
                has_non_track_label(row.selected_snapshot.get("title"))
            ):
                row.state, row.error_code = "FAILED", "provider_track_policy_rejected"
                session.commit()
                raise TerminalJobError("provider_track_policy_rejected")
            principal = Principal(row.user_id, row.device_id, UUID(int=0), AccountRole.USER)
            # Worker authority is rechecked against live account/device state on every attempt.
            active = session.scalar(
                text("""SELECT 1 FROM account.user_account u
                JOIN account.device d ON d.user_id=u.user_id
                WHERE u.user_id=:owner AND d.device_id=:device AND u.status='ACTIVE'
                AND u.deleted_at IS NULL AND d.revoked_at IS NULL"""),
                {"owner": row.user_id, "device": row.device_id},
            )
            if active != 1:
                raise MusicError("music_owner_unavailable", "The owner is unavailable.", 403)
            if row.user_track_ref_id is None:
                ref = UserTrackRefRow(
                    user_id=row.user_id,
                    raw_title=row.selected_snapshot["title"],
                    raw_artist=row.selected_snapshot["artist"],
                    raw_duration_ms=row.selected_snapshot["duration_ms"],
                    resolution_status="UNRESOLVED",
                )
                session.add(ref)
                session.flush()
                session.add(
                    LibraryEntryRow(
                        user_id=row.user_id,
                        user_track_ref_id=ref.user_track_ref_id,
                        source="SEARCH",
                        availability_status="PENDING",
                    )
                )
                row.user_track_ref_id = ref.user_track_ref_id
            ref_id, candidate_id, upload_id = row.user_track_ref_id, row.candidate_id, row.upload_id
            released_performance = (
                row.selected_snapshot.get("policy") == RELEASED_PERFORMANCE_POLICY
            )
            row.state = "DOWNLOADING" if upload_id is None else "PROCESSING"
            row.error_code = None
        progress = AcquisitionProgress(context, lease)
        if upload_id is None:
            progress.save("DOWNLOADING")
        recording_id = self._guarded(
            identity, context, lambda: self.service.library.prepare(principal, ref_id)
        )
        try:
            remote = self.service.vault.status(principal, upload_id) if upload_id else None
            if remote is None or remote.state == "OPEN":
                with tempfile.TemporaryDirectory(prefix="autplay-music-") as scratch:
                    download = (
                        self.service.provider.download_released_performance
                        if released_performance
                        else self.service.provider.download
                    )
                    path = download(candidate_id, Path(scratch))
                    context.raise_if_cancelled()
                    with path.open("rb") as audio:
                        digest = hashlib.file_digest(audio, "sha256").hexdigest()
                    if remote is None:
                        remote, _ = self._guarded(
                            identity,
                            context,
                            lambda: self.service.vault.create(
                                principal,
                                recording_id=recording_id,
                                expected_size=path.stat().st_size,
                                declared_sha256=digest,
                                idempotency_key=f"internet-music:{identity}:{digest}",
                            ),
                        )
                        upload_id = remote.upload_id
                        with self.service.sessions.begin() as session:
                            row = self._locked(session, identity, context)
                            row.upload_id, row.state = upload_id, "UPLOADING"
                    progress.save("UPLOADING")
                    if remote.expected_size != path.stat().st_size:
                        raise ValueError("music_source_changed")
                    with path.open("rb") as audio:
                        offset = remote.offset
                        audio.seek(offset)
                        while chunk := audio.read(1024 * 1024):
                            context.raise_if_cancelled()
                            next_offset = self._guarded(
                                identity,
                                context,
                                partial(
                                    self.service.vault.append,
                                    principal,
                                    upload_id,
                                    offset=offset,
                                    chunk_index=offset // (1024 * 1024),
                                    payload=chunk,
                                    payload_sha256=hashlib.sha256(chunk).hexdigest(),
                                ),
                            )
                            offset = next_offset
                            progress.save("UPLOADING", offset=offset, total=remote.expected_size)
                        self._guarded(
                            identity,
                            context,
                            lambda: self.service.vault.complete(principal, upload_id),
                        )
            with self.service.sessions.begin() as session:
                self._locked(session, identity, context).state = "PROCESSING"
            if upload_id is None:
                raise ValueError("music_upload_missing")
            progress.save("PROCESSING")
            context.raise_if_cancelled()
            remote = self.service.vault.status(principal, upload_id)
            if remote.state in {"COMMITTED", "REUSED"}:
                self._publish(identity, context, ref_id, upload_id)
                return
            if remote.state not in {"SEALED", "PROCESSING", "COMMIT_PREPARED"}:
                raise ValueError("music_upload_failed")
            with self.service.sessions.begin() as session:
                transition = PostgresJobRepository(session).defer_for_ingest(
                    context.fence, upload_id
                )
            if transition is ResourceWaitTransition.LOST_LEASE:
                raise JobLeaseLost
            raise JobResourceWait(cancelled=transition is ResourceWaitTransition.CANCELLED)
        except TerminalJobError as error:
            self._record_failure(identity, context, error.error.code, terminal=True)
            raise
        except JobLeaseLost, JobCancellationRequested, JobResourceWait:
            raise
        except InternetMusicProviderError as error:
            self._record_failure(identity, context, error.code, terminal=not error.retryable)
            if error.retryable:
                raise RetryableJobError(error.code) from error
            raise TerminalJobError(error.code) from error
        except MusicError as error:
            terminal = error.status_code in {403, 404}
            self._record_failure(identity, context, error.code, terminal=terminal)
            if terminal:
                raise TerminalJobError(error.code) from error
            raise RetryableJobError(error.code) from error
        except RetryableJobError as error:
            self._record_failure(identity, context, error.error.code, terminal=False)
            raise
        except Exception as error:
            self._record_failure(identity, context, "music_acquisition_unavailable", terminal=False)
            raise RetryableJobError("music_acquisition_unavailable") from error

    def _record_failure(
        self,
        identity: UUID,
        context: JobExecutionContext,
        code: str,
        *,
        terminal: bool,
    ) -> None:
        with self.service.sessions.begin() as session:
            row = self._locked(session, identity, context)
            row.error_code = code[:100]
            if terminal:
                row.state = "FAILED"

    def _guarded[R](
        self,
        identity: UUID,
        context: JobExecutionContext,
        operation: Callable[[], R],
    ) -> R:
        with self._authorized(identity, context):
            return operation()

    def _publish(
        self, identity: UUID, context: JobExecutionContext, ref_id: UUID, upload_id: UUID
    ) -> None:
        with self._authorized(identity, context) as (session, row):
            if row.upload_id != upload_id or row.user_track_ref_id != ref_id:
                raise JobLeaseLost
            if row.state == "READY":
                return
            vault = PostgresVaultRuntime(session)
            variant = MusicLibraryService.publish_in_transaction(
                session,
                row.user_id,
                ref_id,
                upload_id,
                device_id=row.device_id,
                resolve_variant=vault.resolve_owner_playback_variant,
            )
            self._locked(session, identity, context)
            row.state, row.audio_variant_id, row.error_code = "READY", variant, None

    @contextmanager
    def _authorized(
        self, identity: UUID, context: JobExecutionContext
    ) -> Iterator[tuple[Session, InternetAcquisitionRow]]:
        # Keep the lease row and live authority locked across the short Vault commit.
        # Cancellation, lease recovery and device revocation serialize after this boundary.
        with self.service.sessions.begin() as session:
            row = self._locked(session, identity, context)
            active = session.scalar(
                text("""SELECT 1 FROM account.user_account u
                JOIN account.device d ON d.user_id=u.user_id
                WHERE u.user_id=:owner AND d.device_id=:device AND u.status='ACTIVE'
                AND u.deleted_at IS NULL AND d.revoked_at IS NULL FOR SHARE OF u,d"""),
                {"owner": row.user_id, "device": row.device_id},
            )
            if active != 1:
                raise MusicError("music_owner_unavailable", "The owner is unavailable.", 403)
            yield session, row

    @staticmethod
    def _locked(
        session: Session, identity: UUID, context: JobExecutionContext
    ) -> InternetAcquisitionRow:
        fence = context.fence
        job = session.scalar(
            select(JobRow)
            .where(
                JobRow.job_id == fence.job_id,
                JobRow.state == "RUNNING",
                JobRow.lease_owner == fence.worker_id,
                JobRow.attempt_count == fence.attempt_no,
                JobRow.lease_deadline > func.clock_timestamp(),
                JobRow.cancel_requested_at.is_(None),
            )
            .with_for_update()
        )
        if job is None:
            raise JobLeaseLost
        if not permits_consumer(job, None):
            raise TerminalJobError("source_authorization_unavailable")
        row = session.scalar(
            select(InternetAcquisitionRow)
            .where(
                InternetAcquisitionRow.acquisition_id == identity,
                InternetAcquisitionRow.job_id == fence.job_id,
                InternetAcquisitionRow.user_id == job.user_id,
            )
            .with_for_update()
        )
        if row is None:
            raise JobLeaseLost
        row.updated_at = datetime.now(UTC)
        return row

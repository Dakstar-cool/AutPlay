"""Exact requests for source-authorized acquisition shared by phone, playlists and release scans."""

import json
import re
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from uuid import NAMESPACE_URL, UUID, uuid5

from pydantic import BaseModel, ConfigDict, Field
from sqlalchemy import select
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    LibraryEntryRow,
    UserTrackRefRow,
    VaultObjectRow,
)
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.acquisition_control import (
    AcquisitionControlService,
    CatalogueAcquisitionTrack,
)
from autplay.application.job_worker import JobExecutionContext
from autplay.application.vault_uploads import VaultNotFoundError
from autplay.domain.acquisition_policy import has_non_track_label, track_review_reasons
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.jobs import JobCancellationRequested, RetryableJobError, TerminalJobError
from autplay.domain.music_search import MAX_INTERNET_TRACKS, SEARCH_POLICY
from autplay.domain.web_admin import WebAdminError

AGENT_PROVIDER = "AutPlay"
_WAIT = timedelta(minutes=30)


def _identity(value: str) -> str:
    return " ".join(value.casefold().split())


class AgentRecording(BaseModel):
    """Validated server metadata. The request ID need not be a MusicBrainz ID."""

    model_config = ConfigDict(frozen=True, extra="forbid")
    recording_mbid: UUID | None = None
    artist: str = Field(min_length=1, max_length=500)
    title: str = Field(min_length=1, max_length=500)
    album: str | None = Field(default=None, min_length=1, max_length=500)
    duration_ms: int = Field(strict=True, gt=0, le=7_200_000)

    @property
    def request_id(self) -> UUID:
        if self.recording_mbid is not None:
            return self.recording_mbid
        identity = [
            _identity(self.artist),
            _identity(self.title),
            _identity(self.album or ""),
            self.duration_ms,
        ]
        return uuid5(NAMESPACE_URL, "autplay:source-pass:v1:" + json.dumps(identity))

    @classmethod
    def from_metadata(
        cls,
        artist: object,
        title: object,
        duration_ms: object,
        *,
        mbid: str | None = None,
        album: object = None,
    ) -> AgentRecording | None:
        try:
            item = cls.model_validate(
                dict(
                    artist=artist,
                    title=title,
                    duration_ms=duration_ms,
                    album=album,
                    recording_mbid=mbid,
                )
            )
            item.track().line()
            if has_non_track_label(item.title) or track_review_reasons(
                item.duration_ms / 1000, item.title, item.album
            ):
                return None
            return item
        except ValueError:
            return None

    @classmethod
    def from_candidate(cls, row: dict[str, Any]) -> AgentRecording | None:
        item = cls.from_metadata(
            row.get("artist"),
            row.get("title"),
            row.get("duration_ms"),
            mbid=row.get("_recording_mbid"),
            album=row.get("_album"),
        )
        return item if item and item.candidate() == row else None

    def track(self) -> CatalogueAcquisitionTrack:
        return CatalogueAcquisitionTrack(
            self.request_id, self.artist, self.title, self.album, self.duration_ms
        )

    def candidate(self) -> dict[str, Any]:
        return {
            "candidate_id": "agent-" + self.request_id.hex,
            "provider": AGENT_PROVIDER,
            "artist": self.artist,
            "title": self.title,
            "duration_ms": self.duration_ms,
            "policy": SEARCH_POLICY,
            **({"_recording_mbid": str(self.recording_mbid)} if self.recording_mbid else {}),
            **({"_album": self.album} if self.album else {}),
        }

    def matches(self, artist: object, title: object, duration: object) -> bool:
        return (
            isinstance(artist, str)
            and isinstance(title, str)
            and _identity(artist) == _identity(self.artist)
            and _identity(title) == _identity(self.title)
            and type(duration) is int
            and abs(duration - self.duration_ms) <= 2000
        )


@dataclass(frozen=True, slots=True)
class PublishedRecording:
    recording: UUID
    ref: UUID
    variant: UUID
    provider: str


class SharedAcquisition:
    """The host agent authorizes and orders providers. Only the configured owner may submit."""

    def __init__(
        self,
        root: Path,
        owner: UUID,
        sessions: sessionmaker[Session],
        control: AcquisitionControlService | None = None,
    ):
        self.root, self.owner, self.sessions = root, owner, sessions
        self.control = control or AcquisitionControlService(root, catalogue_owner=owner)

    def available(self, actor: Principal) -> bool:
        return (
            actor.user_id == self.owner
            and actor.role is AccountRole.OWNER
            and self.control.catalogue_status(self.root).shared_ready
        )

    def candidates(self, actor: Principal, rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
        if not self.available(actor):
            return []
        results: dict[UUID, dict[str, Any]] = {}
        for row in rows:
            item = AgentRecording.from_metadata(
                row.get("artist"),
                row.get("title"),
                row.get("duration_ms"),
                mbid=row.get("_recording_mbid"),
                album=row.get("_album"),
            )
            if item is not None:
                results.setdefault(item.request_id, item.candidate())
        return list(results.values())[:MAX_INTERNET_TRACKS]

    def submitted(self, actor: Principal, job_id: UUID, recording: UUID) -> bool:
        """A resumed pass must verify its receipt even if the Vault is populated already."""
        if actor.user_id != self.owner or actor.role is not AccountRole.OWNER:
            return False
        queue = uuid5(job_id, f"source-pass-v1:{recording}")
        return any(
            (self.root / folder / f"{queue}.json").is_file()
            for folder in ("status", "catalogue-results")
        )

    def cancel(self, actor: Principal, job_id: UUID, recording: UUID) -> None:
        """Stop only a previously submitted pass for this owner and job."""
        queue = uuid5(job_id, f"source-pass-v1:{recording}")
        if actor.user_id != self.owner or actor.role is not AccountRole.OWNER:
            return
        if not (self.root / "status" / f"{queue}.json").is_file():
            return
        if (self.root / "catalogue-results" / f"{queue}.json").exists():
            return
        self.control.control_catalogue(actor, uuid5(queue, "cancel"), queue, "cancel")

    def acquire(
        self,
        actor: Principal,
        context: JobExecutionContext,
        item: AgentRecording,
        *,
        waits: int,
    ) -> PublishedRecording:
        if actor.user_id != self.owner or actor.role is not AccountRole.OWNER:
            raise TerminalJobError("agent_recording_not_authorized")
        queue = uuid5(context.fence.job_id, f"source-pass-v1:{item.request_id}")
        try:
            status = self.control.catalogue_status(self.root)
            if not status.ready or not status.shared_supported:
                raise RetryableJobError("agent_unavailable")
            submitted = self.root / "status" / f"{queue}.json"
            if not status.authorized_sources or (
                submitted.is_file()
                and set(status.authorized_sources).isdisjoint(
                    self.control.submitted_sources(actor, queue)
                )
            ):
                self.cancel(actor, context.fence.job_id, item.request_id)
                raise TerminalJobError("agent_source_not_authorized")
            context.raise_if_cancelled()
            result = self.control.catalogue_receipts(actor, queue)
            if result is None:
                if waits >= 180:
                    self.cancel(actor, context.fence.job_id, item.request_id)
                    raise TerminalJobError("agent_pass_timeout")
                if submitted.is_file() and self.control.catalogue_cancelled(actor, queue):
                    raise TerminalJobError("agent_pass_cancelled")
                if not self.control.submit_catalogue(
                    actor, queue, [item.track()], shared=True, recording_mbid=item.recording_mbid
                ):
                    raise RetryableJobError("agent_unavailable")
                context.defer_for_agent()
            finished, receipts = result
            receipt = receipts.get(str(item.request_id))
            if receipt is None:
                raise TerminalJobError("agent_no_match")
            if not isinstance(receipt, dict) or not item.matches(
                receipt.get("artist"), receipt.get("title"), receipt.get("duration_ms")
            ):
                raise TerminalJobError("agent_recording_mismatch")
            digest, provider = receipt.get("sha256"), receipt.get("provider")
            if (
                not isinstance(digest, str)
                or not re.fullmatch("[a-f0-9]{64}", digest)
                or not isinstance(provider, str)
            ):
                raise TerminalJobError("agent_receipt_invalid")
            status = self.control.catalogue_status(self.root)
            if not status.ready:
                raise RetryableJobError("agent_unavailable")
            if (
                provider not in status.authorized_sources
                or provider not in self.control.submitted_sources(actor, queue)
            ):
                raise TerminalJobError("agent_source_not_authorized")
            context.raise_if_cancelled()
            published = self._published(item, bytes.fromhex(digest), provider)
            if published is not None:
                return published
            if not 0 <= datetime.now(UTC).timestamp() - finished < _WAIT.total_seconds():
                raise TerminalJobError("agent_publication_missing")
            context.defer_for_agent()
        except JobCancellationRequested:
            self.cancel(actor, context.fence.job_id, item.request_id)
            raise
        except (OSError, ValueError, WebAdminError) as error:
            raise RetryableJobError("agent_receipt_unavailable") from error

    def _published(
        self, item: AgentRecording, digest: bytes, provider: str
    ) -> PublishedRecording | None:
        # A queue receipt alone never gives the caller access to a private Vault object.
        with self.sessions() as session:
            rows = session.execute(
                select(UserTrackRefRow, AudioVariantRow)
                .join(
                    LibraryEntryRow,
                    LibraryEntryRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
                )
                .join(AudioVariantRow, AudioVariantRow.recording_id == UserTrackRefRow.recording_id)
                .join(
                    VaultObjectRow,
                    VaultObjectRow.vault_object_id == AudioVariantRow.vault_object_id,
                )
                .where(
                    UserTrackRefRow.user_id == self.owner,
                    UserTrackRefRow.deleted_at.is_(None),
                    UserTrackRefRow.resolution_status == "RESOLVED",
                    LibraryEntryRow.user_id == self.owner,
                    LibraryEntryRow.removed_at.is_(None),
                    LibraryEntryRow.availability_status == "VAULT",
                    VaultObjectRow.sha256 == digest,
                    VaultObjectRow.commit_status == "COMMITTED",
                    AudioVariantRow.validation_status == "VALID",
                    AudioVariantRow.deleted_at.is_(None),
                )
            )
            for ref, audio in rows:
                if not item.matches(ref.raw_artist, ref.raw_title, audio.duration_ms):
                    continue
                try:
                    current = PostgresVaultRuntime(session).resolve_owner_playback_variant(
                        self.owner, ref.user_track_ref_id
                    )
                except VaultNotFoundError:
                    continue
                if current == audio.audio_variant_id:
                    return PublishedRecording(
                        audio.recording_id, ref.user_track_ref_id, current, provider
                    )
        return None

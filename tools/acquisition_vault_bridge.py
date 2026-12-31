"""Publish verified acquisition receipts through AutPlay's existing import/Vault services.

Privileged local operator utility, with no listener or bearer credentials. PostgreSQL owns
imports, upload offsets, ingest jobs and library entries; the private JSON files only cache
their identifiers. Run one instance with a read-only music mount and the normal Vault mount.
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import math
import os
import signal
import sys
import tempfile
import threading
import time
from collections import Counter
from collections.abc import Callable
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from dataclasses import dataclass, replace
from datetime import UTC, datetime
from functools import cached_property, partial
from pathlib import Path
from typing import Any
from uuid import NAMESPACE_URL, UUID, uuid5

_COPY_PROVIDERS = frozenset({"yt_dlp", "soundcloud"})


class ReceiptError(ValueError):
    """A completed receipt cannot safely be published."""


@dataclass(frozen=True)
class Receipt:
    path: Path
    audio: Path
    identity: str
    sha256: str
    byte_size: int
    payload: bytes
    signature: tuple[int, int]
    completed_at_ns: int = 0
    source_metadata: dict[str, object] | None = None
    policy_reasons: tuple[str, ...] = ()
    provider: str = ""
    handoff_owner: str | None = None
    aliases: tuple[Receipt, ...] = ()

    @property
    def metadata_sha256(self) -> str:
        payload = json.dumps(
            self.source_metadata or {}, ensure_ascii=False, sort_keys=True, separators=(",", ":")
        ).encode("utf-8")
        return hashlib.sha256(payload).hexdigest()

    def eligible_copy(self, owner: UUID) -> bool:
        return (
            self.provider in _COPY_PROVIDERS
            and not self.policy_reasons
            and self.handoff_owner in (None, str(owner))
        )


def _receipt_object(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    # Never let a second source_id or provider silently replace the first.
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ReceiptError("receipt_duplicate_key")
    return result


def metadata_evidence(raw: object, provider: str) -> dict[str, object] | None:
    """Use the application contract; malformed optional metadata never rejects audio."""
    if raw is None:
        return None
    from autplay.domain.track_metadata import sanitize_source_metadata, source_metadata_document

    try:
        source = sanitize_source_metadata(raw)
        content_provider = {
            "jamendo": "JAMENDO",
            "yandex": "YANDEX",
            "bandcamp": "BANDCAMP",
            "soundcloud": "SOUNDCLOUD",
            "yt_dlp": "YOUTUBE",
            "hitmo": "HITMO",
        }.get(provider, provider.upper())
        if source.provider != content_provider:
            return None
        return source_metadata_document(source)
    except ValueError, TypeError, UnicodeError:
        return None


def read_receipt(path: Path, root: Path) -> Receipt:
    """Accept only complete, bounded receipts and regular files inside an explicit root."""
    if path.is_symlink() or path.stat().st_size > 32_768:
        raise ReceiptError("receipt_invalid")
    doc = json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=_receipt_object)
    if (
        not isinstance(doc, dict)
        or type(doc.get("schema_version")) is not int
        or doc.get("schema_version") != 1
        or doc.get("key") != path.parent.name
    ):
        raise ReceiptError("receipt_schema_invalid")
    for field in ("provider", "filename"):
        value = doc.get(field)
        if not isinstance(value, str) or not value or Path(value).name != value:
            raise ReceiptError("receipt_path_invalid")
        if value in {".", ".."} or "\\" in value or "/" in value:
            raise ReceiptError("receipt_path_invalid")
    audio = path.parent / doc["provider"] / doc["filename"]
    if any(p.is_symlink() for p in (path.parent, audio.parent, audio)):
        raise ReceiptError("receipt_symlink")
    if not audio.resolve(strict=True).is_relative_to(root.resolve(strict=True)):
        raise ReceiptError("receipt_path_invalid")
    stat = audio.stat()
    size, digest = doc.get("bytes"), doc.get("sha256")
    if type(size) is not int or not 0 < size <= 2 * 1024**3 or stat.st_size != size:
        raise ReceiptError("receipt_size_invalid")
    if not isinstance(digest, str) or len(digest) != 64:
        raise ReceiptError("receipt_hash_invalid")
    if any(c not in "0123456789abcdef" for c in digest):
        raise ReceiptError("receipt_hash_invalid")
    item = doc.get("item", {})
    if not isinstance(item, dict):
        raise ReceiptError("receipt_metadata_invalid")
    fields = {key: item.get(key) for key in ("title", "artist", "album")}
    for key, value in fields.items():
        if (value is None and key != "album") or (
            value is not None and (not isinstance(value, str) or len(value) > 1_000)
        ):
            raise ReceiptError("receipt_metadata_invalid")
    title, artist = fields["title"], fields["artist"]
    if (
        not isinstance(title, str)
        or not isinstance(artist, str)
        or not title.strip()
        or not artist.strip()
    ):
        raise ReceiptError("receipt_metadata_invalid")
    seconds = doc.get("duration_seconds")
    if not isinstance(seconds, (int, float)) or not math.isfinite(seconds) or seconds <= 0:
        raise ReceiptError("receipt_duration_invalid")
    identity = hashlib.sha256(
        json.dumps([digest, fields], sort_keys=True, ensure_ascii=False).encode()
    ).hexdigest()
    # Exact bytes and exact declared metadata are replay identity, never a fuzzy match.
    payload = json.dumps(
        [
            {
                **fields,
                "duration_ms": round(seconds * 1000),
                "external_id": "acquisition:" + identity,
                "provider": "verified-local-acquisition",
            }
        ],
        ensure_ascii=False,
        sort_keys=True,
    ).encode()
    from autplay.domain.acquisition_policy import track_review_reasons

    source = metadata_evidence(doc.get("source_metadata"), doc["provider"])
    native_fields = source.get("fields") if source else None
    labels = [title, fields["album"]]
    if isinstance(native_fields, dict):
        labels.extend([native_fields.get("title"), native_fields.get("album")])
    reasons = track_review_reasons(
        seconds, *labels, reference=item.get("expected_duration_seconds")
    )
    if doc["provider"] == "yt_dlp" and (
        not isinstance(native_fields, dict)
        or not all(native_fields.get(key) for key in ("title", "artist", "album"))
    ):
        reasons += ("unverified_youtube_recording",)
    return Receipt(
        path,
        audio,
        identity,
        digest,
        size,
        payload,
        (stat.st_size, stat.st_mtime_ns),
        path.stat().st_mtime_ns,
        source,
        reasons,
        provider=doc["provider"],
        handoff_owner=str(doc["vault_handoff_owner"]) if "vault_handoff_owner" in doc else None,
    )


def verify_audio(receipt: Receipt) -> None:
    with receipt.audio.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != receipt.sha256:
            raise ReceiptError("receipt_integrity_mismatch")
    stat = receipt.audio.stat()
    if (stat.st_size, stat.st_mtime_ns) != receipt.signature:
        raise ReceiptError("receipt_changed_during_validation")


def save(path: Path, value: dict[str, Any], *, durable: bool = True) -> None:
    temporary = path.with_suffix(".tmp")
    with temporary.open("w", encoding="utf-8") as handle:
        json.dump(value, handle, sort_keys=True)
        if durable:
            handle.flush()
            os.fsync(handle.fileno())
    temporary.replace(path)
    if not durable or sys.platform == "win32":
        return
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def remember_receipt(receipts: dict[str, Receipt], receipt: Receipt) -> None:
    """Keep one playable import, including all its independent publication receipts."""
    first = receipts.setdefault(receipt.identity, receipt)
    if first is not receipt and receipt.provider in _COPY_PROVIDERS:
        receipts[receipt.identity] = replace(first, aliases=(*first.aliases, receipt))


def _copy_key(owner: UUID, copies: tuple[Receipt, ...]) -> str:
    # Stable across scans and alias order. Checkpoints never store private source IDs.
    keys = sorted({(r.sha256, r.provider, r.metadata_sha256) for r in copies})
    return hashlib.sha256(json.dumps([str(owner), keys]).encode()).hexdigest()


def _copy_was_uploaded(checkpoint: dict[str, Any]) -> bool:
    # A rejected preview has no upload. A completed upload can also lose a
    # playback comparison, in which case its own verified bytes still exist.
    decision = checkpoint.get("quality_decision")
    if decision == "kept":
        return bool(checkpoint.get("upload_id"))
    return decision in {None, "identical", "upgraded", "replayed"}


def pending_copies(
    receipt: Receipt, checkpoint: dict[str, Any], owner: UUID | None
) -> tuple[Receipt, ...]:
    if (
        owner is None
        or not _copy_was_uploaded(checkpoint)
        or checkpoint.get("copy_retry_at", 0) > time.time()
    ):
        return ()
    copies = tuple(r for r in (receipt, *receipt.aliases) if r.eligible_copy(owner))
    if not copies or (
        "copy_error" not in checkpoint and checkpoint.get("copy_sha256") == _copy_key(owner, copies)
    ):
        return ()
    return copies


class Backend:
    """Reuse owner-scoped application commands, fenced ingest and sync publication."""

    preservation_root: Path | None = None

    def __init__(
        self, owner: UUID, *, provision: bool = False, preservation_root: Path | None = None
    ) -> None:
        from autplay.application.imports import ImportService
        from autplay.application.shared_acquisition import SharedAcquisition
        from autplay.domain.resource_admission import LocalBridgeClaim
        from autplay.entrypoints.composition import build_vault_http_service
        from autplay.entrypoints.resource_composition import ResourceIoRuntime
        from autplay.runtime.settings import load_api_settings
        from sqlalchemy import create_engine
        from sqlalchemy.orm import sessionmaker

        settings = load_api_settings()
        self.chunk_bytes = settings.vault_max_chunk_bytes
        self.vault_root = settings.vault_root
        self.minimum_free = settings.vault_low_disk_bytes
        self.max_object_bytes = settings.vault_max_object_bytes
        # All local transfers on this backend share a single admission actor.
        # Keep import, validation, ingest and publication concurrent. Competing
        # local writes otherwise queue repeatedly for the same commit guard.
        self._upload_lane = threading.Lock()
        self.playlist_downloads_enabled = settings.internet_music_enabled
        self.personal_releases_enabled = (
            settings.internet_music_enabled and settings.artist_subscriptions_enabled
        )
        self.release_yandex_enabled = settings.yandex_artist_lookup
        self.release_jamendo_id = (
            settings.jamendo_client_id.get_secret_value() if settings.jamendo_client_id else None
        )
        self.engine = create_engine(
            settings.database_url.get_secret_value(),
            pool_pre_ping=True,
            pool_size=8,
            max_overflow=0,
        )
        self.sessions = sessionmaker(self.engine, expire_on_commit=False)
        self.owner = owner
        self.preservation_root = preservation_root
        self.device = uuid5(owner, "autplay-acquisition-vault-bridge-v1")
        self.imports = ImportService(self.sessions)
        try:
            self.principal = self.authorize(provision=provision)
        except Exception:
            self.engine.dispose()
            raise
        # The direct upload service provisions directories. Metadata-only
        # startup must not construct it, even on an already provisioned Vault.
        self._vault_init = threading.Lock()
        self._build_vault: Callable[[], Any] | None = partial(
            build_vault_http_service, settings, self.engine
        )
        root = settings.catalogue_acquisition_control_root
        self.agent = (
            SharedAcquisition(root, owner, self.sessions)
            if root is not None and settings.catalogue_acquisition_owner_id == owner else None
        )
        self.bridge = LocalBridgeClaim(self.owner, self.device)
        self.resource = None
        if not settings.direct_vault_upload_enabled:
            self.resource = ResourceIoRuntime(settings, maximum=16)
            self.resource.start()

    @cached_property
    def vault(self) -> Any:
        # cached_property alone can call its getter on multiple receipt threads.
        with self._vault_init:
            if self._build_vault is not None:
                self._vault_service = self._build_vault()
                self._build_vault = None
            return self._vault_service

    def archive_enabled(self) -> bool:
        if self.preservation_root is None:
            return False
        from autplay.application.preservation_origin import archive_mode

        return archive_mode(self.preservation_root) == "enabled"

    def record_copies(
        self,
        session: Any,
        copies: tuple[Receipt, ...],
        state: dict[str, Any],
        *,
        variant: UUID | None = None,
    ) -> None:
        if (
            not _copy_was_uploaded(state)
            or not copies
            or not all(r.eligible_copy(self.owner) for r in copies)
            or not self.archive_enabled()
        ):
            return
        from autplay.application.preservation_copies import record_receipt

        for receipt in copies:
            result = record_receipt(
                session,
                self.owner,
                receipt.provider,
                receipt.source_metadata,
                receipt.sha256,
                receipt.byte_size,
                variant=variant,
                audio=receipt.audio,
                permitted=self.archive_enabled,
            )
            if result not in {"ready", "missing_id", "missing_print", "unchanged"}:
                state.update(copy_error=result, copy_retry_at=time.time() + 300)
                return
        state["copy_sha256"] = _copy_key(self.owner, copies)
        state.pop("copy_error", None)
        state.pop("copy_retry_at", None)

    def schedule_metadata(self, receipt: Receipt, checkpoint: dict[str, Any]) -> None:
        """A separate transaction schedules existing deferred work without provider I/O."""
        from autplay.application.track_metadata import TrackMetadataService

        operation_id = uuid5(
            NAMESPACE_URL,
            f"acquisition-metadata-v1:{self.owner}:{receipt.identity}:{receipt.metadata_sha256}",
        )
        TrackMetadataService(self.sessions).accept_acquisition(
            self.principal,
            UUID(checkpoint["ref_id"]),
            operation_id=operation_id,
            evidence=receipt.source_metadata or {},
        )

    def close(self) -> None:
        if self.resource is not None and asyncio.run(self.resource.shutdown()):
            raise ReceiptError("resource_execution_unconfirmed")
        self.engine.dispose()

    def authorize(self, *, provision: bool = False) -> Any:
        from autplay.adapters.postgresql.models import AuditEventRow, DeviceRow, UserAccountRow
        from autplay.domain.auth import AccountRole, Principal

        with self.sessions() as session:
            user = session.get(UserAccountRow, self.owner)
            if user is None or user.deleted_at or user.status != "ACTIVE" or user.role != "OWNER":
                raise ReceiptError("owner_not_active")
            device = session.get(DeviceRow, self.device)
            if device is None and provision:
                device = DeviceRow(
                    device_id=self.device,
                    user_id=self.owner,
                    device_name="Automatic Vault Importer",
                    platform="OTHER",
                    app_version="acquisition-bridge-1",
                )
                session.add(device)
                session.flush()
                session.add(
                    AuditEventRow(
                        actor_type="ADMIN",
                        actor_user_id=self.owner,
                        action="acquisition_bridge.enabled",
                        target_type="device",
                        target_id=self.device,
                        reason_code="OWNER_AUTHORIZED_COMPLETED_DOWNLOAD_IMPORT",
                        metadata_sanitized={"schema_version": 1},
                    )
                )
                session.commit()
            if device is None or device.user_id != self.owner or device.revoked_at:
                raise ReceiptError("bridge_device_not_active")
        # Local operator authority, never a fabricated network token or login session.
        return Principal(self.owner, self.device, UUID(int=0), AccountRole.OWNER)

    def resume_receipt(self, receipt: Receipt, checkpoint: dict[str, Any]) -> dict[str, Any]:
        """One private Vault step for a saved import. Never search, import or retire audio.

        Persist the returned checkpoint before the next step. An unchanged INGESTING
        checkpoint waits for the ordinary Vault worker. An old checkpoint can be
        replayed even if the renewal committed before the caller saved its result.
        """
        self._check_receipt_upload(receipt, checkpoint)
        if checkpoint["state"] == "PUBLISHED":
            return checkpoint
        return self.advance(receipt, checkpoint)

    def _check_receipt_upload(
        self, receipt: Receipt, state: dict[str, Any], *, expired: bool = False
    ) -> None:
        """Bind the untrusted file checkpoint to the original owner, import and bytes."""
        from autplay.application.playlist_vault import in_vault
        from sqlalchemy import text

        if receipt.policy_reasons:
            raise ReceiptError(receipt.policy_reasons[0])
        if (
            state.get("state") not in ("UPLOADING", "INGESTING", "PUBLISHED")
            or "previous_variant_id" in state
            or state.get("sha256", receipt.sha256) != receipt.sha256
            or state.get("signature", list(receipt.signature)) != list(receipt.signature)
        ):
            raise ReceiptError("receipt_checkpoint_invalid")
        try:
            fields = ("import_id", "recording_id", "ref_id", "library_id", "upload_id")
            params = {name: UUID(state[name]) for name in fields}
            original_key = "acquisition:" + receipt.identity
            key = original_key
            if "renewed_from" in state:
                key += ":renew:" + UUID(state["renewed_from"]).hex
        except (KeyError, TypeError, ValueError, AttributeError) as error:
            raise ReceiptError("receipt_checkpoint_invalid") from error
        self.authorize()
        with self.sessions() as session:
            row = session.execute(text("""
                SELECT s.state, s.received_size, s.chunk_count, s.job_id, s.sealed_at,
                       s.audio_variant_id, s.computed_sha256, l.availability_status,
                       s.expires_at <= now() AS due,
                       EXISTS(SELECT FROM vault.upload_chunk ch
                              WHERE ch.upload_session_id=s.upload_session_id) AS has_chunks
                FROM vault.upload_session s
                JOIN catalog.recording r ON r.recording_id=s.target_recording_id
                JOIN library.user_track_ref u ON u.recording_id=r.recording_id
                JOIN library.library_entry l ON l.user_track_ref_id=u.user_track_ref_id
                JOIN importing.import_entry e ON e.user_track_ref_id=u.user_track_ref_id
                     AND e.selected_recording_id=r.recording_id
                JOIN importing.import_job i USING (import_job_id)
                WHERE s.upload_session_id=:upload_id AND s.target_recording_id=:recording_id
                  AND s.user_id=:owner AND s.device_id=:device AND s.actor_kind='DEVICE'
                  AND s.idempotency_key=:key AND s.declared_sha256=:digest AND s.expected_size=:size
                  AND u.user_track_ref_id=:ref_id AND u.user_id=:owner AND u.deleted_at IS NULL
                  AND l.library_entry_id=:library_id AND l.user_id=:owner AND l.removed_at IS NULL
                  AND i.import_job_id=:import_id AND i.user_id=:owner AND i.mode='LIBRARY_ONLY'
                  AND i.input_sha256=:input AND e.raw_external_id=:external
                  AND r.deleted_at IS NULL AND NOT EXISTS (
                      SELECT FROM identity.recording_redirect
                      WHERE source_recording_id=r.recording_id)
            """), dict(
                params, owner=self.owner, device=self.device, key=key, external=original_key,
                digest=bytes.fromhex(receipt.sha256), size=receipt.byte_size,
                input=hashlib.sha256(receipt.payload).digest(),
            )).one_or_none()
            if row is None:
                raise ReceiptError("receipt_upload_mismatch")
            if state["state"] == "PUBLISHED":
                if (
                    row.state not in ("COMMITTED", "REUSED")
                    or row.availability_status != "VAULT"
                    or row.computed_sha256 != bytes.fromhex(receipt.sha256)
                    or str(row.audio_variant_id) != state.get("variant_id")
                    or self.vault.resolve_playback_variant(self.principal, params["ref_id"])
                    != row.audio_variant_id
                ):
                    raise ReceiptError("committed_upload_mismatch")
                return
            if expired and (
                row.state != "EXPIRED" or not row.due or row.received_size or row.chunk_count
                or row.has_chunks or row.job_id or row.sealed_at or state["state"] != "UPLOADING"
            ):
                raise ReceiptError("upload_not_empty_or_expired")
            if row.state not in ("EXPIRED", "OPEN"):
                return
            if row.state == "EXPIRED" and not expired:
                return  # Recheck after status() has confirmed terminal expiry.
            if expired and session.scalar(text("""
                SELECT EXISTS(SELECT FROM vault.upload_session
                  WHERE user_id=:owner AND idempotency_key=:key)
            """), {"owner": self.owner, "key": original_key + ":renew:" + params["upload_id"].hex}):
                # The exact request will be replayed via create(), including its hash/device guard.
                return
            item = json.loads(receipt.payload)[0]
            if (
                row.availability_status != "PENDING"
                or in_vault(session, item["artist"], item["title"])
                or session.scalar(text("""
                    SELECT EXISTS(SELECT FROM vault.vault_object WHERE sha256=:digest)
                        OR EXISTS(SELECT FROM vault.audio_variant
                            WHERE recording_id=:recording_id AND deleted_at IS NULL)
                        OR EXISTS(SELECT FROM vault.upload_session
                            WHERE upload_session_id<>:upload_id
                              AND (target_recording_id=:recording_id OR declared_sha256=:digest)
                              AND state NOT IN ('CANCELLED', 'EXPIRED'))
                """), dict(params, digest=bytes.fromhex(receipt.sha256)))
            ):
                raise ReceiptError("receipt_recording_conflict")

    def advance(
        self, receipt: Receipt, checkpoint: dict[str, Any], *,
        preservation: Callable[[], None] | None = None,
    ) -> dict[str, Any]:
        from autplay.adapters.postgresql.library_runtime import LibraryRepository
        from autplay.adapters.postgresql.models import (
            ImportEntryRow,
            LibraryEntryRow,
            UserTrackRefRow,
        )
        from autplay.adapters.postgresql.recording_upgrade import UpgradeReview, route
        from autplay.application.sync import _acquire_sync_owner_publish_lock
        from autplay.application.vault_names import project_owner_names
        from autplay.domain.resource_admission import ResourceAdmissionError
        from autplay.domain.vault import UploadOffsetError
        from autplay.domain.vault_rules import BRIDGE_BATCH_CHUNKS
        from autplay.entrypoints.composition import _DirectVaultHttpService
        from sqlalchemy import select

        state = dict(checkpoint)
        directory = os.environ.get("AUTPLAY_ACOUSTIC_STATE")
        acoustic = Path(directory) if directory and not preservation else None
        if "import_id" not in state and "recording_id" not in state:
            verify_audio(receipt)
            if not preservation and not receipt.policy_reasons:
                # The verifier finishes asynchronously. Never create an import
                # or a library entry while evidence for this file is pending.
                if acoustic and review_pending(acoustic, receipt.sha256):
                    return {**state, "state": "VERIFYING"}
                try:
                    with self.sessions() as session:
                        target = route(
                            session, self.owner, self.device, json.loads(receipt.payload)[0],
                            receipt.sha256, receipt.byte_size, acoustic,
                        )
                        if target and target.get("quality_decision") == "identical":
                            self.record_copies(
                                session, (receipt,), target, variant=UUID(target["variant_id"])
                            )
                            session.commit()
                except UpgradeReview as error:
                    raise ReceiptError(str(error)) from error
                if target:
                    if target["state"] == "PUBLISHED":
                        target["published_at"] = time.time()
                    return {**state, **target}
            result = self.imports.start(
                self.principal,
                payload=receipt.payload,
                format_name="JSON",
                schema_version="1",
                mode="LIBRARY_ONLY",
            )
            return {**state, "import_id": str(result.import_job_id), "state": "IMPORTING"}
        if "recording_id" not in state:
            import_id = UUID(state["import_id"])
            report = self.imports.report(self.principal, import_id)
            if report.state in {"FAILED", "CANCELLED", "DEAD_LETTER"}:
                raise ReceiptError("import_failed")
            if not report.entries or not report.entries[0].decision_id:
                return state
            entry = report.entries[0]
            predecessor = entry.decision_id
            if predecessor is None:
                return state
            with self.sessions() as session:
                stored = session.get(ImportEntryRow, entry.import_entry_id)
                if stored is None:
                    raise ReceiptError("import_entry_missing")
                recording = stored.selected_recording_id
            if recording is None:
                reviewed = self.imports.review(
                    self.principal,
                    import_id,
                    entry.import_entry_id,
                    predecessor_decision_id=predecessor,
                    action="CREATE_RECORDING",
                    selected_rank=None,
                    idempotency_key="acquisition:" + receipt.identity,
                )
                recording = reviewed.recording_id
            if recording is None:
                raise ReceiptError("import_recording_missing")
            with self.sessions() as session:
                stored = session.get(ImportEntryRow, entry.import_entry_id)
                if stored is None or stored.user_track_ref_id is None:
                    raise ReceiptError("import_ref_missing")
                ref_id = stored.user_track_ref_id
                _acquire_sync_owner_publish_lock(session, self.owner)
                ref = session.get(UserTrackRefRow, ref_id, with_for_update=True)
                if ref is None or ref.user_id != self.owner or ref.recording_id != recording:
                    raise ReceiptError("import_ref_missing")
                project_owner_names(session, ref, recording)
                library_id = LibraryRepository(session).add_library_entry(
                    self.principal,
                    library_entry_id=uuid5(self.owner, receipt.identity),
                    user_track_ref_id=ref_id,
                    source="IMPORT",
                    availability_status="PENDING",
                    now=datetime.now(UTC),
                )
                session.commit()
            return {
                **state,
                "recording_id": str(recording),
                "ref_id": str(ref_id),
                "library_id": str(library_id),
                "state": "UPLOADING",
            }
        if "upload_id" not in state:
            upload, _ = self.vault.create(
                self.principal,
                recording_id=UUID(state["recording_id"]),
                expected_size=receipt.byte_size,
                declared_sha256=receipt.sha256,
                idempotency_key="acquisition:" + receipt.identity,
            )
            return {**state, "upload_id": str(upload.upload_id)}
        upload_id = UUID(state["upload_id"])
        upload = self.vault.status(self.principal, upload_id)
        if upload.state == "EXPIRED" and not preservation:
            self._check_receipt_upload(receipt, state, expired=True)
            verify_audio(receipt)
            replacement, _ = self.vault.create(
                self.principal, recording_id=UUID(state["recording_id"]),
                expected_size=receipt.byte_size, declared_sha256=receipt.sha256,
                idempotency_key="acquisition:" + receipt.identity + ":renew:" + upload_id.hex,
            )
            state.pop("retry_offset", None)
            state.pop("chunk_attempt", None)
            state.update(renewed_from=str(upload_id), upload_id=str(replacement.upload_id))
            return state
        if upload.state == "OPEN":
            verify_audio(receipt)
            offset = upload.offset
            # A rolled back commit may have written bytes, but only PostgreSQL
            # determines where to resume. Never seek past an uncommitted chunk.
            if state.get("retry_offset") != offset:
                state.pop("retry_offset", None)
                state.pop("chunk_attempt", None)
            with receipt.audio.open("rb") as handle:
                handle.seek(offset)
                # Bounded work keeps newly completed tracks responsive during backfill.
                chunk_bytes = self.chunk_bytes
                direct = isinstance(self.vault, _DirectVaultHttpService)
                batch = 1 if direct else BRIDGE_BATCH_CHUNKS
                for _ in range(0, 32, batch):
                    attempt = state.get("chunk_attempt", 0)
                    try:
                        with self._upload_lane:
                            payload = handle.read(chunk_bytes * batch)
                            if not payload:
                                break
                            if direct:
                                # Only the configured Direct adapter can use this path. Its
                                # transaction rechecks the server's writer policy for every chunk.
                                next_offset = self.vault.append(
                                    self.principal, upload_id, offset=offset,
                                    chunk_index=offset // chunk_bytes, payload=payload,
                                    payload_sha256=hashlib.sha256(payload).hexdigest(),
                                )
                            else:
                                next_offset = asyncio.run(
                                    self._append_chunk(
                                        upload_id, offset=offset, chunk_index=offset // chunk_bytes,
                                        payload=payload, attempt=attempt,
                                    )
                                )
                            if next_offset != offset + len(payload):
                                raise UploadOffsetError()
                            offset = next_offset
                            del payload
                    except ResourceAdmissionError as error:
                        if error.code == "bridge_chunk_waiting":
                            # Keep the existing admission ID and position in the queue.
                            return state
                        if error.code not in {"resource_commit_busy", "bridge_chunk_released"}:
                            raise
                        # The previous fence has been released. Persist a fresh admission
                        # attempt for this offset only. The next advance re-reads status.
                        time.sleep(min(0.5, 0.05 * 2 ** min(attempt, 4)))
                        return {**state, "retry_offset": offset, "chunk_attempt": attempt + 1}
                    state.pop("retry_offset", None)
                    state.pop("chunk_attempt", None)
                    if offset == receipt.byte_size:
                        break
            if offset == receipt.byte_size:
                if preservation:
                    preservation()
                self.vault.complete(self.principal, upload_id)
                state["state"] = "INGESTING"
            return state
        if upload.state in {"SEALED", "PROCESSING", "COMMIT_PREPARED"}:
            return {**state, "state": "INGESTING"}
        if upload.state not in {"COMMITTED", "REUSED"}:
            raise ReceiptError("upload_" + upload.state.lower())
        from autplay.adapters.postgresql.models import (
            RecordingCanonicalVariantRow,
            SyncEventRow,
            UploadSessionRow,
        )
        from autplay.application.sync import CatalogArtistSyncPublisher
        from sqlalchemy.dialects.postgresql import insert

        with self.sessions() as session:
            committed = session.get(UploadSessionRow, upload_id)
            if (
                committed is None
                or committed.user_id != self.owner
                or committed.device_id != self.device
                or committed.target_recording_id != UUID(state["recording_id"])
                or committed.state not in {"COMMITTED", "REUSED"}
                or committed.computed_sha256 is None
                or committed.computed_sha256.hex() != receipt.sha256
                or committed.audio_variant_id is None
            ):
                raise ReceiptError("committed_upload_mismatch")
            if acoustic:
                from autplay.adapters.postgresql.recording_reference import promote

                item = json.loads(receipt.payload)[0]
                if review_pending(acoustic, receipt.sha256):
                    return {**state, "state": "INGESTING"}
                if not receipt.policy_reasons:
                    promote(session, committed.audio_variant_id, acoustic, receipt.sha256,
                            item["artist"], item["title"])
            if preservation:
                preservation()
            if "previous_variant_id" in state and not preservation:
                from autplay.adapters.postgresql.recording_upgrade import upgrade

                try:
                    state["quality_decision"] = upgrade(
                        session, owner=self.owner, device=self.device,
                        recording=committed.target_recording_id, ref=UUID(state["ref_id"]),
                        library=UUID(state["library_id"]), variant=committed.audio_variant_id,
                        upload=upload_id, digest=receipt.sha256, size=receipt.byte_size,
                        fields=json.loads(receipt.payload)[0], acoustic=acoustic,
                    )
                except UpgradeReview as error:
                    raise ReceiptError(str(error)) from error
            else:
                session.execute(
                    insert(RecordingCanonicalVariantRow)
                    .values(
                        recording_id=committed.target_recording_id,
                        audio_variant_id=committed.audio_variant_id,
                        policy_version="preservation-verified-upload-v1" if preservation else "acquisition-verified-upload-v1",
                        reason={"upload_session_id": str(upload_id)},
                    )
                    .on_conflict_do_nothing(index_elements=[RecordingCanonicalVariantRow.recording_id])
                )
            if "renewed_from" in state and session.scalar(
                select(RecordingCanonicalVariantRow.audio_variant_id).where(
                    RecordingCanonicalVariantRow.recording_id == committed.target_recording_id
                )
            ) != committed.audio_variant_id:
                raise ReceiptError("receipt_recording_conflict")
            # Playback may resolve to a different encoding. Bind the actual committed bytes.
            self.record_copies(session, (receipt,), state, variant=committed.audio_variant_id)
            session.commit()
        variant = self.vault.resolve_playback_variant(self.principal, UUID(state["ref_id"]))
        with self.sessions() as session:
            if preservation:
                preservation()
            # Match SyncService's lock order: owner publication fence before library row.
            CatalogArtistSyncPublisher().publish(
                session, self.owner, ref_ids=(UUID(state["ref_id"]),)
            )
            row = session.scalar(
                select(LibraryEntryRow)
                .where(
                    LibraryEntryRow.library_entry_id == UUID(state["library_id"]),
                    LibraryEntryRow.user_id == self.owner,
                )
                .with_for_update()
            )
            if row is None or row.removed_at or row.user_track_ref_id != UUID(state["ref_id"]):
                raise ReceiptError("library_entry_removed")
            ref = session.get(UserTrackRefRow, row.user_track_ref_id, with_for_update=True)
            if ref is None or ref.user_id != self.owner or ref.recording_id != UUID(state["recording_id"]):
                raise ReceiptError("import_ref_missing")
            project_owner_names(session, ref, ref.recording_id)
            event_id = uuid5(NAMESPACE_URL, f"acquisition-library:{self.owner}:{receipt.identity}")
            changed = (
                state.get("quality_decision") in {"upgraded", "replayed"}
                and session.scalar(
                    select(SyncEventRow.event_id).where(SyncEventRow.event_id == event_id)
                ) is None
            )
            if row.availability_status != "VAULT" or changed:
                row.availability_status = "VAULT"
                row.row_version += 1
                row.updated_at = datetime.now(UTC)
            session.execute(
                insert(SyncEventRow)
                .values(
                    event_id=event_id,
                    user_id=self.owner,
                    origin_device_id=None,
                    event_type="LIBRARY_ENTRY_UPSERTED",
                    schema_version=1,
                    aggregate_type="LIBRARY_ENTRY",
                    aggregate_id=row.library_entry_id,
                    payload={
                        "server_user_track_ref_id": str(row.user_track_ref_id),
                        "source": row.source,
                        "availability_status": "VAULT",
                    },
                    operation="UPSERT",
                    server_row_version=row.row_version,
                )
                .on_conflict_do_nothing(index_elements=[SyncEventRow.event_id])
            )
            session.commit()
        return {
            **state,
            "state": "PUBLISHED",
            "variant_id": str(variant),
            "published_at": time.time(),
        }

    async def _append_chunk(
        self,
        upload_id: UUID,
        *,
        offset: int,
        chunk_index: int,
        payload: bytes,
        attempt: int = 0,
    ) -> int:
        from autplay.domain.resource_admission import (
            AdmissionState,
            ResourceAdmissionError,
            ResourceKind,
            ResourceRequest,
        )
        from autplay.entrypoints.vault_http import AdmittedChunk

        vault = self.vault
        if self.resource is None:
            raise ResourceAdmissionError("capability_missing")

        operation_id = uuid5(
            NAMESPACE_URL,
            f"autplay:acquisition-bridge-upload:v1:{upload_id}:{chunk_index}",
        )
        if attempt:
            operation_id = uuid5(operation_id, f"retry:{attempt}")
        request = ResourceRequest(
            operation_id,
            ResourceKind.TRANSFER,
            "UPLOAD_INTENT",
            upload_id,
            upload_id,
        )
        status = self.resource.service.acquire_bridge(self.bridge, request)
        if status.operation.state == AdmissionState.RELEASED:
            # Includes a restart after release but before saving the next attempt.
            raise ResourceAdmissionError("bridge_chunk_released")
        if status.operation.state == AdmissionState.WAITING:
            raise ResourceAdmissionError("bridge_chunk_waiting")
        if status.operation.state != AdmissionState.ACTIVE or status.operation.fence is None:
            raise ResourceAdmissionError("resource_execution_busy")
        fence = status.operation.fence
        io = None
        try:
            io = await self.resource.coordinator.open_bridge(
                self.bridge,
                fence,
                target_id=upload_id,
            )
            digest = hashlib.sha256(payload).hexdigest()
            command = AdmittedChunk(
                self.principal,
                upload_id,
                offset,
                chunk_index,
                payload,
                digest,
            )
            return await io.perform(lambda: vault.append_admitted(command, io))
        finally:
            try:
                if io is not None:
                    await io.close()
            finally:
                self.resource.service.release(self.bridge, fence)


def select_work(
    receipts: dict[str, Receipt],
    checkpoints: dict[str, Any],
    limit: int,
    *,
    archive_owner: UUID | None = None,
) -> list[str]:
    """New completions preempt backfill without cancelling its durable operations."""
    pending = (
        r
        for key, r in receipts.items()
        if checkpoints.get(key, {}).get("state") != "NEEDS_REVIEW"
        and (
            checkpoints.get(key, {}).get("state") != "PUBLISHED"
            or pending_copies(r, checkpoints[key], archive_owner)
            or (
                metadata_pending(r, checkpoints[key])
                and (
                    checkpoints[key].get("metadata_sha256") != r.metadata_sha256
                    or checkpoints[key].get("metadata_retry_at", 0) <= time.time()
                )
            )
        )
    )
    from autplay.domain.import_identity import normalize_text

    # The first import must have a playable canonical variant before a second
    # encode can attempt reuse. Keep unrelated tracks running concurrently.
    ordered = sorted(
        pending,
        key=lambda r: (
            checkpoints.get(r.identity, {}).get("state") == "PUBLISHED",
            -(r.completed_at_ns or r.path.stat().st_mtime_ns),
        ),
    )
    slots: dict[tuple[str, ...], Receipt] = {}
    for receipt in ordered:
        if not receipt.payload:
            identity: tuple[str, ...] = (receipt.identity,)
        else:
            labels = json.loads(receipt.payload)[0]
            identity = (normalize_text(labels["artist"]), normalize_text(labels["title"]))
        current = slots.get(identity)
        if current is None or (
            current.identity not in checkpoints and receipt.identity in checkpoints
            and checkpoints[receipt.identity].get("state") != "PUBLISHED"
        ):
            slots[identity] = receipt
    return [r.identity for r in list(slots.values())[:limit]]


def review_pending(acoustic: Path, digest: str) -> bool:
    if (acoustic / "reviews" / (digest + ".json")).is_file():
        return False
    for pending in (acoustic / "pending").glob("candidate-*/job.json"):
        try:
            if json.loads(pending.read_bytes())["sha256"] == digest:
                return True
        except FileNotFoundError:
            continue
    return False


def metadata_pending(receipt: Receipt, checkpoint: dict[str, Any]) -> bool:
    if checkpoint.get("quality_decision") in {"identical", "kept"}:
        return False
    if checkpoint.get("metadata_sha256") != receipt.metadata_sha256:
        return True
    return checkpoint.get("metadata_state") not in {"SCHEDULED", "FAILED"}


def advance_metadata_checkpoint(
    backend: Backend, receipt: Receipt, previous: dict[str, Any]
) -> dict[str, Any]:
    """Only metadata retries change here; published audio is a permanent success."""
    digest = receipt.metadata_sha256
    if not metadata_pending(receipt, previous):
        return previous
    changed = previous.get("metadata_sha256") != digest
    state = {**previous, "metadata_sha256": digest, "metadata_state": "PENDING"}
    if changed:
        for key in ("metadata_retry_at", "metadata_failures", "metadata_error"):
            state.pop(key, None)
    if state.get("metadata_retry_at", 0) > time.time():
        return state
    try:
        if state["signature"] != list(receipt.signature):
            raise ReceiptError("source_changed")
        backend.schedule_metadata(receipt, state)
    except Exception as error:
        attempts = state.get("metadata_failures", 0) + 1
        return {
            **state,
            "metadata_state": "FAILED" if attempts >= 5 else "PENDING",
            "metadata_failures": attempts,
            "metadata_error": str(error)
            if isinstance(error, ReceiptError)
            else type(error).__name__,
            "metadata_retry_at": time.time() + min(300, 10 * 2 ** min(attempts, 5)),
        }
    for key in ("metadata_retry_at", "metadata_failures", "metadata_error"):
        state.pop(key, None)
    return {**state, "metadata_state": "SCHEDULED", "metadata_scheduled_at": time.time()}


def advance_published_checkpoint(
    backend: Backend, receipt: Receipt, previous: dict[str, Any]
) -> dict[str, Any]:
    published = advance_metadata_checkpoint(backend, receipt, previous)
    if receipt.provider not in _COPY_PROVIDERS and not receipt.aliases:
        return published
    copies = pending_copies(receipt, published, backend.owner)
    if not copies or not backend.archive_enabled():
        return published
    # A late receipt or alias did not take part in the original upload. Check
    # each file again before matching the owner's upload by digest and size.
    refreshed = dict(published)
    verified = []
    failure = None
    for copy in copies:
        try:
            verify_audio(copy)
        except (OSError, ReceiptError) as error:
            # A corrupt alias must not suppress the other verified publications.
            failure = type(error).__name__
        else:
            verified.append(copy)
    try:
        if verified:
            with backend.sessions.begin() as session:
                backend.record_copies(session, tuple(verified), refreshed)
    except Exception as error:
        refreshed = dict(published)
        failure = type(error).__name__
    if failure:
        refreshed.update(copy_error=failure, copy_retry_at=time.time() + 300)
    return refreshed


def advance_checkpoint(
    backend: Backend, receipt: Receipt, previous: dict[str, Any]
) -> dict[str, Any]:
    """Advance an isolated identity; retry state never mutates another receipt."""
    if previous.get("state") == "PUBLISHED":
        return advance_published_checkpoint(backend, receipt, previous)
    if receipt.policy_reasons:
        return {**previous, "state": "NEEDS_REVIEW", "error": receipt.policy_reasons[0]}
    if previous.get("retry_at", 0) > time.time():
        return previous
    updated = previous.copy()
    try:
        if previous["signature"] != list(receipt.signature):
            raise ReceiptError("source_changed")
        for _ in range(6):
            next_state = backend.advance(receipt, updated)
            if next_state == updated or next_state["state"] == "PUBLISHED":
                updated = next_state
                break
            updated = next_state
        updated.pop("error", None)
        updated.pop("retry_at", None)
        updated.pop("lock_retries", None)
        updated.pop("failures", None)
        if updated["state"] == "PUBLISHED":
            return advance_published_checkpoint(backend, receipt, updated)
        return updated
    except ReceiptError as error:
        return {**previous, "state": "NEEDS_REVIEW", "error": str(error)}
    except Exception as error:
        # PostgreSQL lock_timeout outside the final commit guard. Preserve durable
        # progress instead of restarting the whole import or counting a bad file.
        if getattr(getattr(error, "orig", None), "sqlstate", None) == "55P03":
            retries = min(5, previous.get("lock_retries", 0) + 1)
            return {
                **updated,
                "lock_retries": retries,
                "error": "resource_commit_busy",
                "retry_at": time.time() + 0.125 * (2**retries),
            }
        attempts = previous.get("failures", 0) + 1
        return {
            **previous,
            "state": "NEEDS_REVIEW" if attempts >= 5 else previous["state"],
            "failures": attempts,
            "error": type(error).__name__,
            "retry_at": time.time() + min(300, 10 * 2 ** min(attempts, 5)),
        }


def completed_work(in_flight: dict[str, Future[dict[str, Any]]]) -> dict[str, dict[str, Any]]:
    """Drain ready identities without waiting for an unrelated slow upload."""
    ready = {key: future.result() for key, future in in_flight.items() if future.done()}
    for key in ready:
        del in_flight[key]
    return ready


class PlaylistCatalogPublisher:
    """Use one background lane and the operator's ordinary verified import path."""

    def __init__(self, backend: Backend, root: Path, stop: threading.Event):
        from autplay.adapters.internet_music import InternetMusicProvider

        self.backend, self.root, self.stop = backend, root, stop
        self.provider = InternetMusicProvider()

    def search(self, query):
        self.backend.authorize()
        return self.provider.search(query)

    def search_favorites(self, query):
        self.backend.authorize()
        return self.provider.search_favorites(query)

    def acquire(
        self, candidate, context, *, supplemental, original_guard=None,
        release_recording_mbid: str | None = None, exclude_covers: bool = False,
    ):
        from autplay.adapters.internet_music import InternetMusicProviderError
        from autplay.application.playlist_vault import catalog_match, in_vault
        from autplay.adapters.postgresql.shared_catalog import publish_bridge_catalog, PUBLISHED_AUDIO
        from autplay.domain.import_identity import normalize_text
        from autplay.domain.jobs import RetryableJobError, TerminalJobError
        from autplay.domain.music_variations import cover_evidence
        from autplay.domain.resource_admission import ResourceAdmissionError
        from autplay.domain.vault import VaultError
        from sqlalchemy import text
        from sqlalchemy.exc import OperationalError

        artist, title = candidate["artist"], candidate["title"]
        if exclude_covers and cover_evidence(candidate):
            return None
        identity = json.dumps([normalize_text(artist), normalize_text(title)], ensure_ascii=False)
        lock_key = int.from_bytes(hashlib.sha256(identity.encode()).digest()[:8], signed=True)
        # A session lock also serializes publishers using different staging directories.
        with self.backend.engine.connect().execution_options(isolation_level="AUTOCOMMIT") as lock:
            if not lock.scalar(text("SELECT pg_try_advisory_lock(:key)"), {"key": lock_key}):
                raise RetryableJobError("playlist_vault_busy")
            try:
                if original_guard:
                    original_guard()
                elif release_recording_mbid:
                    from autplay.adapters.postgresql.popular_releases import published_release_recording

                    with self.backend.sessions() as session:
                        if found := published_release_recording(session, release_recording_mbid):
                            return found
                else:
                    with self.backend.sessions() as session:
                        found = catalog_match(session, artist, title, candidate["duration_ms"])
                        if found or supplemental and in_vault(session, artist, title):
                            return found
                self.backend.authorize()
                cache_identity = candidate["candidate_id"]
                if original_guard:
                    cache_identity += ":" + candidate["sha256"] + ":" + candidate["version"]
                key = hashlib.sha256(cache_identity.encode()).hexdigest()
                self.root.mkdir(parents=True, exist_ok=True)
                work = self.root / key
                if not work.exists():
                    # Commit complete source + receipt together. A crash can only leave scratch data.
                    with tempfile.TemporaryDirectory(dir=self.root) as scratch:
                        staged = Path(scratch) / key
                        try:
                            self._download(
                                staged, candidate, original=bool(original_guard),
                                exclude_covers=exclude_covers,
                            )
                        except InternetMusicProviderError as error:
                            if error.retryable:
                                raise RetryableJobError(error.code) from error
                            if supplemental:
                                return None
                            raise TerminalJobError(error.code) from error
                        os.replace(staged, work)
                checkpoint = work / "publication.json"
                state = json.loads(checkpoint.read_text()) if checkpoint.exists() else {}
                receipt = None
                progress_at = time.monotonic()
                while state.get("state") != "PUBLISHED":
                    context.raise_if_cancelled()
                    if self.stop.is_set():
                        raise RetryableJobError("playlist_publisher_stopping")
                    if receipt is None:
                        receipt = read_receipt(work / "receipt.json", self.root)
                        if exclude_covers:
                            fields = (receipt.source_metadata or {}).get("fields") or {}
                            if cover_evidence(fields):
                                return None
                        if receipt.policy_reasons:
                            if supplemental:
                                return None
                            raise TerminalJobError(receipt.policy_reasons[0])
                    if original_guard:
                        original_guard()
                        if receipt.sha256 != candidate["sha256"]:
                            raise TerminalJobError("preservation.original_mismatch")
                        if state.get("recording_id") and not state.get("upload_id"):
                            with self.backend.sessions() as session:
                                conflict = session.scalar(text("""SELECT EXISTS(SELECT FROM vault.audio_variant v
                                    JOIN vault.vault_object o USING(vault_object_id)
                                    WHERE v.recording_id=:recording AND v.deleted_at IS NULL
                                    AND o.sha256<>decode(:sha,'hex') AND o.commit_status='COMMITTED')"""),
                                    {"recording": UUID(state["recording_id"]), "sha": candidate["sha256"]})
                            if conflict:
                                raise TerminalJobError("preservation.edition_conflict")
                    updated = (self.backend.advance(receipt, state, preservation=original_guard) if original_guard
                               else self.backend.advance(receipt, state))
                    if updated != state:
                        save(checkpoint, updated)
                        state = updated
                        progress_at = time.monotonic()
                    elif time.monotonic() - progress_at > 120:
                        raise RetryableJobError("playlist_publication_pending")
                    else:
                        self.stop.wait(2)
                recording = UUID(state["recording_id"])
                if original_guard:
                    original_guard()
                    with self.backend.sessions() as session:
                        published = session.scalar(text("""SELECT v.recording_id FROM vault.audio_variant v
                            JOIN vault.vault_object o USING(vault_object_id) WHERE v.audio_variant_id=:variant
                            AND v.recording_id=:recording AND v.validation_status='VALID' AND v.deleted_at IS NULL
                            AND o.commit_status='COMMITTED' AND o.sha256=decode(:digest,'hex')"""),
                            {"variant": UUID(state["variant_id"]), "recording": recording, "digest": candidate["sha256"]})
                        if not published:
                            raise RetryableJobError("preservation.vault_pending")
                else:
                    with self.backend.sessions.begin() as session:
                        publish_bridge_catalog(session, recording)
                        published = session.scalar(text(f"SELECT recording_id FROM ({PUBLISHED_AUDIO}) p "
                            "WHERE recording_id=:recording AND audio_variant_id=:variant"),
                            {"recording": recording, "variant": UUID(state["variant_id"])})
                        if not published:
                            raise RetryableJobError("playlist_catalog_unavailable")
                if receipt and receipt.source_metadata:
                    self.backend.schedule_metadata(receipt, state)
                # A verified Vault replica now owns the bytes. Keep the small replay receipt.
                (work / "yt_dlp" / "audio.media").unlink(missing_ok=True)
                return published
            except ReceiptError as error:
                raise TerminalJobError("playlist_receipt_invalid") from error
            except (OSError, OperationalError, ResourceAdmissionError, VaultError) as error:
                raise RetryableJobError("playlist_publication_unavailable") from error
            finally:
                lock.execute(text("SELECT pg_advisory_unlock(:key)"), {"key": lock_key})

    def _download(self, work, candidate, *, original=False, exclude_covers=False):
        from autplay.adapters.filesystem.provider_child import read_source_metadata
        from autplay.adapters.media.tools import FfprobeInspector

        directory = work / "yt_dlp"
        download = self.provider.download_favorite if exclude_covers else self.provider.download
        path = download(candidate["candidate_id"], directory)
        with path.open("rb") as audio:
            digest = hashlib.file_digest(audio, "sha256").hexdigest()
        detail = FfprobeInspector("ffprobe").inspect(path, single_audio=True)
        evidence = read_source_metadata(directory, candidate["candidate_id"])
        title = candidate["title"]
        if original:
            from autplay.domain.import_identity import normalize_text
            from autplay.domain.jobs import TerminalJobError

            fields = (evidence or {}).get("fields") or {}
            if (digest != candidate["sha256"] or abs(detail.duration_ms - candidate["duration_ms"]) > 2000
                    or any(normalize_text(fields.get(name) or "") != normalize_text(candidate[name])
                           for name in ("title", "artist"))):
                raise TerminalJobError("preservation.original_mismatch")
            title = f"{title} [{candidate['version']}]"
        save(work / "receipt.json", {
            "schema_version": 1, "key": work.name, "provider": "yt_dlp", "filename": path.name,
            "bytes": path.stat().st_size, "sha256": digest, "duration_seconds": detail.duration_ms / 1000,
            "item": {"artist": candidate["artist"], "title": title,
                     "album": ((evidence or {}).get("fields") or {}).get("album")},
            "source_metadata": evidence,
        })


def playlist_worker(backend, root, stop, watcher, release_config=None, personal=None):
    from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
    from autplay.adapters.system import Uuid7Generator
    from autplay.application.playlist_vault import (
        COLLECTION_TRACK, FAVORITES_ARTIST, FAVORITES_PLAN, PLAYLIST_ARTIST, PLAYLIST_PLAN,
        PLAYLIST_TRACK, PlaylistVaultHandler,
    )
    from autplay.entrypoints.worker_cpu import build_cpu_worker
    from sqlalchemy import text
    from sqlalchemy.exc import OperationalError

    publisher = PlaylistCatalogPublisher(backend, root, stop)
    handler = PlaylistVaultHandler(
        backend.sessions, publisher.search, publisher.acquire,
        agent=getattr(backend, "agent", None), authorize=backend.authorize,
    )
    handlers = {
        key: handler for key in (
            COLLECTION_TRACK, FAVORITES_PLAN, PLAYLIST_TRACK, PLAYLIST_ARTIST,
            PLAYLIST_PLAN,
        )
    }
    handlers[FAVORITES_ARTIST] = PlaylistVaultHandler(
        backend.sessions, publisher.search_favorites, partial(publisher.acquire, exclude_covers=True),
        agent=getattr(backend, "agent", None), authorize=backend.authorize,
    )
    release_worker = None
    personal_worker = None
    if personal is not None and personal.agent is not None:
        from autplay.application.personal_releases import PERSONAL_RELEASE_JOB

        personal_worker = build_cpu_worker(
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(backend.sessions, claim_owner=backend.owner),
            ids=Uuid7Generator(), handlers={PERSONAL_RELEASE_JOB: personal.acquire},
        )
    if release_config is not None:
        from autplay.adapters.postgresql.popular_releases import PostgresPopularReleaseQueue
        from autplay.application.popular_releases import (
            POPULAR_RELEASE_JOB, PopularReleaseHandler, read_release_settings,
        )

        def release_enabled():
            try:
                return read_release_settings(release_config).auto_download
            except (OSError, ValueError, TypeError, KeyError):
                return False

        release_queue = PostgresPopularReleaseQueue(backend.sessions, backend.owner)

        def acquire_release(candidate, context, *, track):
            return publisher.acquire(
                candidate, context, supplemental=True, release_recording_mbid=track.recording_mbid,
            )

        release_handler = PopularReleaseHandler(
            owner=backend.owner, search=publisher.provider.search_for_popular_release,
            acquire=acquire_release,
            present=release_queue.present, authorize=backend.authorize,
            enabled=release_enabled,
            policy=lambda: read_release_settings(release_config).policy,
            agent=getattr(backend, "agent", None),
        )
        release_worker = build_cpu_worker(
            uow_factory=SqlAlchemyJobUnitOfWorkFactory(backend.sessions, claim_owner=backend.owner),
            ids=Uuid7Generator(), handlers={POPULAR_RELEASE_JOB: release_handler},
        )
    worker = build_cpu_worker(uow_factory=SqlAlchemyJobUnitOfWorkFactory(backend.sessions),
                              ids=Uuid7Generator(), handlers=handlers)
    while not stop.is_set():
        enabled = False
        try:
            with backend.sessions() as session:
                enabled = session.scalar(text("""SELECT EXISTS(SELECT FROM identity.source_provider
                    WHERE provider_key='autplay.server-catalog' AND enabled AND deleted_at IS NULL AND 'STREAM'=ANY(capabilities))"""))
            if enabled and personal_worker is not None:
                personal_worker.run_once()
            if enabled:
                if worker.run_once().outcome.value == "IDLE":
                    if release_worker is not None and release_enabled():
                        release_worker.run_once()
        except OperationalError:
            enabled = False
            print("playlist catalog database unavailable", file=sys.stderr, flush=True)
        stop.wait(2 if enabled else 30)


def preservation_watcher(backend: Backend, root: Path) -> Any:
    from autplay.adapters.filesystem.vault import FilesystemVaultStorage
    from autplay.application.music_preservation import PreservationWatcher
    from autplay.application.preservation_vault import OriginalStore
    from autplay.domain.vault import VaultLimits

    # Validate the existing layout without creating it. Both threads share
    # one store across mode changes. The worker checks the mode on each claim.
    storage = FilesystemVaultStorage.open_existing(
        backend.vault_root,
        limits=VaultLimits(
            max_object_bytes=backend.max_object_bytes, max_chunk_bytes=backend.chunk_bytes
        ),
    )
    return PreservationWatcher(
        backend.sessions, backend.owner, root,
        store=OriginalStore(storage, backend.minimum_free, chunk_bytes=backend.chunk_bytes),
        provider_enabled=backend.playlist_downloads_enabled,
    )


def preservation_worker(backend, root, stop, watcher):
    from autplay.adapters.postgresql.jobs_uow import SqlAlchemyJobUnitOfWorkFactory
    from autplay.adapters.system import Uuid7Generator
    from autplay.application.music_preservation import PRESERVE
    from autplay.entrypoints.worker_cpu import build_cpu_worker
    from sqlalchemy.exc import OperationalError

    # Private files do not require enabling provider downloads.
    publisher = PlaylistCatalogPublisher(backend, root, stop) if backend.playlist_downloads_enabled else None
    worker = build_cpu_worker(
        uow_factory=SqlAlchemyJobUnitOfWorkFactory(backend.sessions, claim_owner=backend.owner),
        ids=Uuid7Generator(), handlers={PRESERVE: lambda ctx, lease: watcher.acquire(ctx, lease, publisher)},
    )
    while not stop.is_set():
        try:
            if watcher.heartbeat() and worker.run_once().outcome.value != "IDLE":
                continue
        except OperationalError:
            print("preservation worker database unavailable", file=sys.stderr, flush=True)
        stop.wait(10)


def preservation_scans(watcher, stop):
    from sqlalchemy.exc import SQLAlchemyError
    while not stop.is_set():
        try:
            watcher.tick()
        except SQLAlchemyError:
            print("preservation database unavailable", file=sys.stderr, flush=True)
        stop.wait(60)


def popular_release_scans(backend, config, report, stop):
    from autplay.adapters.postgresql.popular_releases import PostgresPopularReleaseQueue
    from autplay.application.popular_releases import PopularReleaseWatcher, scan_releases
    from sqlalchemy.exc import SQLAlchemyError

    watcher = PopularReleaseWatcher(
        config, report, PostgresPopularReleaseQueue(backend.sessions, backend.owner),
        backend.authorize,
        scan=lambda settings, today: scan_releases(settings, today, stop=stop.is_set),
        downloads_enabled=lambda: backend.playlist_downloads_enabled,
        agent=getattr(backend, "agent", None),
    )
    while not stop.is_set():
        code = None
        try:
            result = watcher.tick()
            if result is not None:
                useful = any(
                    source.get("state") in {"ok", "partial", "empty"}
                    for source in result["sources"].values()
                )
                code = "scan_complete" if useful else "sources_unavailable"
        except (OSError, ValueError, TypeError, KeyError, SQLAlchemyError) as error:
            code = "database_unavailable" if isinstance(error, SQLAlchemyError) else "scan_failed"
        if code is not None:
            success = watcher.last_success_at
            age = max(0, int((datetime.now(UTC) - success).total_seconds())) if success else None
            event = {
                "event": "popular_release_scan",
                "stage": "sources" if code == "sources_unavailable" else watcher.stage,
                "code": code,
                "last_success_age_seconds": age,
            }
            print(json.dumps(event), file=sys.stderr, flush=True)
        stop.wait(60)


def personal_release_watcher(backend, state: Path, mode: str):
    """Only the continuous owner bridge may opt into delivery."""
    if mode == "off":
        return None
    from autplay.adapters.postgresql.personal_release_queue import PersonalReleaseQueue
    from autplay.application.personal_release_watcher import PersonalReleaseWatcher

    if mode not in {"metadata", "vault"} or not backend.personal_releases_enabled or (
        mode == "vault" and backend.agent is None
    ):
        raise ReceiptError("personal_release_settings_incomplete")
    return PersonalReleaseWatcher(
        PersonalReleaseQueue(backend.sessions, backend.owner),
        state / "personal-releases" / "report.json", backend.authorize,
        agent=backend.agent if mode == "vault" else None,
        jamendo_client_id=backend.release_jamendo_id,
        yandex_enabled=backend.release_yandex_enabled,
    )


def main() -> int:
    if sys.platform == "win32":
        raise ReceiptError("bridge_platform_unsupported")
    import fcntl

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", action="append", type=Path, required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--owner", type=UUID, required=True)
    parser.add_argument("--provision-device", action="store_true")
    parser.add_argument("--once", action="store_true")
    parser.add_argument("--max-active", type=int, default=16, choices=range(1, 65))
    parser.add_argument("--popular-releases-config", type=Path)
    parser.add_argument("--personal-releases", choices=("off", "metadata", "vault"), default="off")
    args = parser.parse_args()
    if args.popular_releases_config is not None:
        from autplay.application.popular_releases import read_release_settings
        read_release_settings(args.popular_releases_config)
    os.umask(0o077)
    args.state.mkdir(parents=True, exist_ok=True)
    lock = (args.state / "bridge.lock").open("a")
    fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    backend = Backend(
        args.owner, provision=args.provision_device, preservation_root=args.state / "preservation"
    )
    try:
        personal = personal_release_watcher(
            backend, args.state, "off" if args.once else args.personal_releases,
        )
        watcher = None if args.once else preservation_watcher(backend, args.state / "preservation")
    except Exception:
        backend.close()
        raise
    # Each command owns its SQLAlchemy session; at most eight independent identities
    # use I/O concurrently. PostgreSQL still owns leases, replay and publish ordering.
    executor = ThreadPoolExecutor(max_workers=8)
    playlist_stop = threading.Event()
    playlist_executor = ThreadPoolExecutor(max_workers=5)
    originals = None if args.once else playlist_executor.submit(
        preservation_worker, backend, args.state / "playlist-audio", playlist_stop, watcher
    )
    personal_monitor = (
        playlist_executor.submit(personal.run, playlist_stop) if personal is not None else None
    )
    monitor = None if args.once else playlist_executor.submit(preservation_scans, watcher, playlist_stop)
    release_monitor = None
    if args.popular_releases_config is not None and not args.once:
        release_monitor = playlist_executor.submit(
            popular_release_scans, backend, args.popular_releases_config,
            args.state / "popular-releases" / "report.json", playlist_stop,
        )
    playlist_task = None
    if backend.playlist_downloads_enabled and not args.once:
        playlist_task = playlist_executor.submit(
            playlist_worker, backend, args.state / "playlist-audio", playlist_stop, watcher,
            args.popular_releases_config, personal,
        )
    stopping = False

    def stop(_signal: int, _frame: Any) -> None:
        nonlocal stopping
        stopping = True
        playlist_stop.set()

    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGINT, stop)
    checkpoints = {
        p.stem: json.loads(p.read_text()) for p in args.state.glob("*.json") if p.stem != "status"
    }
    receipt_cache: dict[Path, tuple[tuple[int, int], Receipt]] = {}
    receipts: dict[str, Receipt] = {}
    in_flight: dict[str, Future[dict[str, Any]]] = {}
    ready_at: dict[str, float] = {}
    once_submitted: set[str] = set()
    once_keys: list[str] | None = None
    selected: list[str] = []
    refresh_selection = True
    logged_status: dict[str, Any] | None = None
    next_scan = next_summary = next_status_log = scan_seconds = 0.0
    invalid = 0
    while not stopping or in_flight:
        if originals is not None and originals.done():
            originals.result()
        if monitor is not None and monitor.done():
            monitor.result()
        if release_monitor is not None and release_monitor.done():
            release_monitor.result()
        if personal_monitor is not None and personal_monitor.done():
            personal_monitor.result()
        if playlist_task is not None and playlist_task.done():
            playlist_task.result()
        now = time.monotonic()
        completed = completed_work(in_flight)
        if completed:
            refresh_selection = True
        for key, updated in completed.items():
            # Persist each result immediately. A slow sibling cannot delay playback
            # publication, checkpoint durability, or an already finished import.
            unchanged = checkpoints[key] == updated
            checkpoints[key] = updated
            save(args.state / (key + ".json"), updated)
            ready_at[key] = now + (1.0 if unchanged else 0.0)
        if not stopping and now >= next_scan:
            scan_started = time.monotonic()
            backend.authorize()
            receipts = {}
            invalid = 0
            for root in args.root:
                for path in root.glob("tracks/*/receipt.json"):
                    try:
                        stat = path.stat()
                        signature = (stat.st_size, stat.st_mtime_ns)
                        cached = receipt_cache.get(path)
                        if cached is not None and cached[0] == signature:
                            receipt = cached[1]
                        else:
                            receipt = read_receipt(path, root)
                            receipt_cache[path] = (signature, receipt)
                        remember_receipt(receipts, receipt)
                    except OSError, ValueError, KeyError, TypeError:
                        invalid += 1
            scan_seconds = time.monotonic() - scan_started
            next_scan = time.monotonic() + 2.0
            # The next scan also picks up metadata retries whose delay expired.
            refresh_selection = True
        if refresh_selection:
            selected = select_work(
                receipts,
                checkpoints,
                args.max_active,
                archive_owner=backend.owner if backend.archive_enabled() else None,
            )
            refresh_selection = False
        active = selected
        if args.once:
            if once_keys is None:
                once_keys = active
            active = [key for key in once_keys if key not in once_submitted]
        for key in active:
            if stopping or len(in_flight) >= 8:
                break
            if key in in_flight or ready_at.get(key, 0) > now:
                continue
            receipt = receipts[key]
            if key not in checkpoints:
                checkpoints[key] = {
                    "state": "DISCOVERED",
                    "sha256": receipt.sha256,
                    "signature": list(receipt.signature),
                    "discovered_at": time.time(),
                }
            if checkpoints[key].get("retry_at", 0) > time.time():
                if args.once:
                    once_submitted.add(key)
                continue
            in_flight[key] = executor.submit(advance_checkpoint, backend, receipt, checkpoints[key])
            if args.once:
                once_submitted.add(key)
        if args.once and once_keys is not None and set(once_keys) <= once_submitted:
            stopping = True
        if now >= next_summary or stopping:
            status = {
                "receipts": len(receipts),
                "invalid_receipts": invalid,
                "waiting": sum(key not in checkpoints for key in receipts),
                "states": dict(Counter(v["state"] for v in checkpoints.values())),
                "metadata_states": dict(
                    Counter(
                        v.get("metadata_state", "PENDING")
                        for v in checkpoints.values()
                        if v["state"] == "PUBLISHED"
                    )
                ),
                "in_flight": len(in_flight),
            }
            summary = {"observed_at": time.time(), "scan_seconds": round(scan_seconds, 3), **status}
            # This snapshot is regenerated from the durable checkpoints on startup.
            save(args.state / "status.json", summary, durable=False)
            if stopping or status != logged_status or now >= next_status_log:
                print(json.dumps(summary), flush=True)
                logged_status = status
                next_status_log = now + 30.0
            next_summary = now + 2.0
        if in_flight:
            wait(tuple(in_flight.values()), timeout=0.25, return_when=FIRST_COMPLETED)
        elif not stopping:
            time.sleep(0.25)
    executor.shutdown(wait=True)
    playlist_stop.set()
    playlist_executor.shutdown(wait=True)
    backend.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

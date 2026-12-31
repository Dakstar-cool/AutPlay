"""Versioned plans for checking, restoring and reindexing committed local Vault objects."""

from __future__ import annotations

import hashlib
from collections.abc import Callable, Iterable, Iterator
from dataclasses import dataclass, replace
from datetime import datetime
from functools import partial
from itertools import groupby
from pathlib import Path
from typing import Literal, Protocol
from uuid import UUID

from sqlalchemy import func, select
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.filesystem.vault_integrity import FilesystemVaultIntegrity
from autplay.adapters.filesystem.vault_integrity import VaultOutcome as VaultOutcome
from autplay.adapters.postgresql.models.vault import VaultObjectRow, VaultReplicaRow
from autplay.adapters.postgresql.orphan_object_retirement import (
    lock_cas_digest,
    require_cas_unclaimed,
)
from autplay.adapters.postgresql.resource_limits import (
    lock_resource_admission,
    require_unmeasured_vault,
)
from autplay.domain.jobs import TerminalJobError
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.vault import Sha256Digest, StorageOperationError, VaultLimits

type VaultAction = Literal["VERIFY", "RESTORE", "REINDEX"]


class VaultIntegrityPort(Protocol):
    def verify(self, sha256: bytes, byte_size: int) -> VaultOutcome: ...

    def restore(self, sha256: bytes, byte_size: int, operation_id: UUID) -> VaultOutcome: ...


@dataclass(frozen=True, slots=True)
class VaultPlan:
    total: int
    bytes_required: int
    revision: str
    reason: str | None = None


@dataclass(frozen=True, slots=True)
class VaultProgress:
    total: int = 0
    checked: int = 0
    healthy: int = 0
    missing: int = 0
    corrupt: int = 0
    quarantined: int = 0
    unavailable: int = 0
    restored: int = 0
    reindexed: int = 0
    skipped: int = 0
    needs_reindex: int = 0


_LOCAL = "LOCAL_FILESYSTEM"
_MISSING = "vault.missing"
_CORRUPT = "vault.corrupt"
_REINDEX = "vault.reindex_required"


@dataclass(frozen=True, slots=True)
class _Target:
    object_id: UUID
    version: int
    sha256: bytes
    size: int
    replica_id: UUID | None
    replica_version: int | None
    state: str
    error: str | None
    verified: datetime | None

    @property
    def needs_reindex(self) -> bool:
        # A previous failure invalidates the old read proof even if the same
        # bytes reappear and the replica row still says AVAILABLE.
        return self.state != "AVAILABLE" or self.verified is None or self.error is not None

    def eligible(self, action: VaultAction) -> bool:
        if action == "VERIFY":
            return True
        if self.state in {"QUARANTINED", "SKIP"}:
            return False
        if action == "RESTORE":
            return self.error == _MISSING or (self.state == "MISSING" and self.error is None)
        # Do not recommend indexing known absent or damaged bytes. A new
        # successful VERIFY or RESTORE replaces that finding with _REINDEX.
        if self.state in {"MISSING", "CORRUPT"}:
            return self.error == _REINDEX
        return self.needs_reindex and self.error not in {_MISSING, _CORRUPT}


def _target(obj: VaultObjectRow, replicas: list[VaultReplicaRow]) -> _Target:
    local = [r for r in replicas if r.storage_backend == _LOCAL]
    replica = local[0] if len(local) == 1 else None
    state = replica.replica_status if replica else "UNINDEXED"
    if obj.commit_status == "QUARANTINED" or any(
        row.replica_status == "QUARANTINED" for row in local
    ):
        state = "QUARANTINED"
    elif (
        obj.commit_status != "COMMITTED"
        or (bool(replicas) and replica is None)
        or (replica and replica.storage_key != obj.sha256.hex())
        or state == "COPYING"
        or obj.verification_error not in {None, _MISSING, _CORRUPT, _REINDEX}
    ):
        state = "SKIP"
    return _Target(
        obj.vault_object_id,
        obj.row_version,
        obj.sha256,
        obj.byte_size,
        replica.vault_replica_id if replica else None,
        replica.row_version if replica else None,
        state,
        obj.verification_error,
        replica.verified_at if replica else None,
    )


def _targets(session: Session, action: VaultAction) -> Iterator[_Target]:
    if action not in {"VERIFY", "RESTORE", "REINDEX"}:
        raise TerminalJobError("vault.action_invalid")
    rows = session.execute(
        select(VaultObjectRow, VaultReplicaRow)
        .outerjoin(
            VaultReplicaRow, VaultReplicaRow.vault_object_id == VaultObjectRow.vault_object_id
        )
        .where(VaultObjectRow.commit_status.in_(("COMMITTED", "QUARANTINED")))
        .order_by(VaultObjectRow.vault_object_id)
        .execution_options(yield_per=256)
    )
    for _, group in groupby(rows, lambda row: row[0].vault_object_id):
        entries = list(group)
        target = _target(entries[0][0], [row[1] for row in entries if row[1] is not None])
        if target.eligible(action):
            yield target


def _unmeasured(session: Session) -> None:
    try:
        require_unmeasured_vault(session)
    except ResourceAdmissionError as error:
        raise TerminalJobError("vault.measured_io_required") from error


class VaultIntegrityService:
    """Keep SQL locks short. No transaction spans file reads, copies or child waits."""

    def __init__(
        self,
        sessions: sessionmaker[Session],
        root: Path,
        *,
        replica_root: Path | None = None,
        reserve_bytes: int = 0,
        limits: VaultLimits | None = None,
        replica_configured: bool | None = None,
        controlled: bool = False,
    ) -> None:
        self._sessions, self._root = sessions, root
        self._replica = replica_root
        self._configured = (
            replica_root is not None if replica_configured is None else replica_configured
        )
        self._reserve, self._limits, self._controlled = reserve_bytes, limits, controlled

    def _plan(self, action: VaultAction, targets: Iterable[_Target]) -> VaultPlan:
        revision = hashlib.sha256(action.encode())
        total = required = 0
        for item in targets:
            revision.update(item.object_id.bytes)
            revision.update(item.version.to_bytes(8))
            revision.update(item.sha256)
            revision.update(item.size.to_bytes(8))
            revision.update(item.replica_id.bytes if item.replica_id else bytes(16))
            revision.update((item.replica_version or 0).to_bytes(8))
            for value in (
                item.state,
                item.error,
                item.verified.isoformat() if item.verified else None,
            ):
                revision.update((value or "").encode())
                revision.update(b"\x00")
            total += 1
            if action == "RESTORE":
                required += item.size
        reason = None
        if action == "RESTORE" and not self._configured:
            reason = "vault.replica_unconfigured"
        elif not total:
            reason = "vault.no_candidates"
        return VaultPlan(total, required, revision.hexdigest(), reason)

    def preview(self, action: VaultAction) -> VaultPlan:
        with self._sessions() as session:
            plan = self._plan(action, _targets(session, action))
            if not self._controlled:
                try:
                    _unmeasured(session)
                except TerminalJobError as error:
                    return replace(plan, reason=error.error.code)
            return plan

    def run(
        self,
        action: VaultAction,
        *,
        revision: str,
        operation_id: UUID,
        checkpoint: Callable[[VaultProgress], None],
        guard: Callable[[Session], None],
        io: VaultIntegrityPort | None = None,
        authorize: Callable[[Callable[[Session], None]], None] | None = None,
    ) -> VaultProgress:
        if self._controlled and io is None:
            raise TerminalJobError("vault.measured_io_required")
        with self._sessions() as session:
            if not self._controlled:
                _unmeasured(session)
            targets = tuple(_targets(session, action))
        plan = self._plan(action, targets)
        if plan.revision != revision:
            raise TerminalJobError("vault.plan_changed")
        if plan.reason:
            raise TerminalJobError(plan.reason)

        progress = VaultProgress(total=plan.total)
        checkpoint(progress)

        def before_publish() -> None:
            self._guard_target(target, guard)

        storage = (
            io
            if io is not None
            else FilesystemVaultIntegrity(
                self._root,
                replica_root=self._replica,
                reserve_bytes=self._reserve,
                limits=self._limits,
                before_publish=before_publish,
            )
        )
        for target in targets:
            if target.state == "QUARANTINED":
                progress = replace(progress, quarantined=progress.quarantined + 1)
            elif target.state == "SKIP":
                progress = replace(progress, skipped=progress.skipped + 1)
            else:
                self._guard_target(target, guard)
                if authorize is not None:
                    authorize(partial(self._authorize_target, target, guard))
                outcome = storage.verify(target.sha256, target.size)
                if action == "RESTORE" and outcome == "MISSING":
                    target = self._fence_restore(target, guard)
                    if authorize is not None:
                        authorize(partial(self._authorize_target, target, guard))
                    outcome = storage.restore(target.sha256, target.size, operation_id)
                    if outcome == "REPLICA_UNAVAILABLE":
                        # A partial copy can still supply later objects. Recheck
                        # this lease and target before accepting a per-file miss.
                        self._guard_target(target, guard)
                        progress = replace(
                            progress,
                            unavailable=progress.unavailable + 1,
                            checked=progress.checked + 1,
                        )
                        checkpoint(progress)
                        continue
                    if outcome in {"MISSING", "CORRUPT", "HEALTHY"}:
                        outcome = "CHANGED"
                    if (
                        outcome == "RESTORED"
                        and storage.verify(target.sha256, target.size) != "HEALTHY"
                    ):
                        outcome = "UNAVAILABLE"
                elif action == "RESTORE" and outcome in {"HEALTHY", "CORRUPT"}:
                    outcome = "CHANGED"
                if outcome not in {"HEALTHY", "MISSING", "CORRUPT", "RESTORED"}:
                    checkpoint(
                        replace(
                            progress,
                            unavailable=progress.unavailable + 1,
                            checked=progress.checked + 1,
                        )
                    )
                    raise TerminalJobError(
                        {
                            "CHANGED": "vault.plan_changed",
                            "CAPACITY_LOW": "vault.capacity_low",
                            "REPLICA_ROOT_UNAVAILABLE": "vault.replica_root_unavailable",
                        }.get(outcome, "vault.storage_unavailable")
                    )
                progress = self._record(action, target, progress, outcome, guard)
            progress = replace(progress, checked=progress.checked + 1)
            checkpoint(progress)
        if action == "RESTORE" and progress.unavailable:
            raise TerminalJobError("vault.replica_unavailable")
        return progress

    def _guard_target(self, target: _Target, guard: Callable[[Session], None]) -> None:
        with self._sessions.begin() as session:
            self._lock(session, target, guard)

    def _authorize_target(
        self, target: _Target, guard: Callable[[Session], None], session: Session
    ) -> None:
        self._lock(session, target, guard)

    def _fence_restore(self, target: _Target, guard: Callable[[Session], None]) -> _Target:
        # A previous AVAILABLE row must not expose newly linked bytes before REINDEX.
        # On interruption, MISSING remains an explicit retryable state.
        with self._sessions.begin() as session:
            obj, replica = self._lock(session, target, guard)
            if replica is None:
                return target
            replica.replica_status, replica.verified_at = "MISSING", None
            session.flush()
            session.refresh(replica)
            return _target(obj, [replica])

    def _lock(
        self, session: Session, target: _Target, guard: Callable[[Session], None]
    ) -> tuple[VaultObjectRow, VaultReplicaRow | None]:
        lock_resource_admission(session)
        guard(session)
        if not self._controlled:
            _unmeasured(session)
        digest = Sha256Digest(target.sha256)
        lock_cas_digest(session, digest)
        try:
            require_cas_unclaimed(session, digest)
        except StorageOperationError as error:
            raise TerminalJobError("vault.plan_changed") from error
        obj = session.get(
            VaultObjectRow, target.object_id, with_for_update=True, populate_existing=True
        )
        replicas = list(
            session.scalars(
                select(VaultReplicaRow)
                .where(VaultReplicaRow.vault_object_id == target.object_id)
                .order_by(VaultReplicaRow.vault_replica_id)
                .with_for_update()
                .execution_options(populate_existing=True)
            )
        )
        if obj is None or _target(obj, replicas) != target:
            raise TerminalJobError("vault.plan_changed")
        replica = next((r for r in replicas if r.vault_replica_id == target.replica_id), None)
        return obj, replica

    def _record(
        self,
        action: VaultAction,
        target: _Target,
        progress: VaultProgress,
        outcome: VaultOutcome,
        guard: Callable[[Session], None],
    ) -> VaultProgress:
        with self._sessions.begin() as session:
            obj, replica = self._lock(session, target, guard)
            now: datetime | None = session.scalar(select(func.clock_timestamp()))
            if now is None:
                raise TerminalJobError("vault.verify_failed")
            if outcome == "MISSING":
                # Loss of a mount must never demote all local replicas.
                if action in ("VERIFY", "REINDEX"):
                    obj.verification_error = _MISSING
                return replace(progress, missing=progress.missing + 1)
            if outcome == "CORRUPT":
                if action in ("VERIFY", "REINDEX"):
                    obj.verification_error = _CORRUPT
                    if replica is not None and replica.replica_status == "AVAILABLE":
                        replica.replica_status, replica.verified_at = "CORRUPT", None
                return replace(progress, corrupt=progress.corrupt + 1)
            if action == "RESTORE" and outcome == "RESTORED":
                # Publication alone never grants streaming access.
                obj.verification_error = _REINDEX
                return replace(progress, restored=progress.restored + 1)
            if outcome != "HEALTHY" or action == "RESTORE":
                raise TerminalJobError("vault.verify_failed")
            obj.last_verified_at = now
            if action == "REINDEX":
                if replica is None:
                    replica = VaultReplicaRow(
                        vault_object_id=target.object_id,
                        storage_backend=_LOCAL,
                        storage_key=target.sha256.hex(),
                    )
                    session.add(replica)
                replica.replica_status, replica.verified_at = "AVAILABLE", now
                obj.verification_error = None
                return replace(progress, reindexed=progress.reindexed + 1)
            if target.needs_reindex:
                obj.verification_error = _REINDEX
                return replace(progress, needs_reindex=progress.needs_reindex + 1)
            return replace(progress, healthy=progress.healthy + 1)

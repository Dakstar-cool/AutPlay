"""Use the retained maintenance slot for a single fenced Vault job."""

from collections.abc import Callable
from pathlib import Path
from typing import cast
from uuid import UUID

from autplay.adapters.child_process import vault_integrity_child_launch
from autplay.adapters.filesystem.maintenance_protocol import result_identity
from autplay.adapters.filesystem.vault_child import decode_document
from autplay.adapters.filesystem.vault_integrity import VaultOutcome
from autplay.adapters.filesystem.vault_process import ChildLaunch, RetainedVaultProcess
from autplay.domain.provider_maintenance import MaintenanceAction, MaintenanceTicket
from autplay.domain.resource_admission import ResourceAdmissionError
from autplay.domain.vault import VaultLimits
from autplay.runtime.provider_maintenance import MaintenanceRepository
from autplay.runtime.vault_inventory import RetainedMaintenanceCursor


class ProcessVaultIntegrity(RetainedMaintenanceCursor[dict[str, object], str]):
    def __init__(
        self,
        repository: MaintenanceRepository,
        root: Path,
        *,
        job_id: UUID,
        replica_root: Path | None,
        reserve_bytes: int,
        limits: VaultLimits,
        authorize: Callable[[bytes | None, int], None],
        launch: ChildLaunch = vault_integrity_child_launch,
    ) -> None:
        super().__init__(repository, root, launch=launch)
        self._job_id, self._replica = job_id, replica_root
        self._reserve, self._limits, self._authorize = reserve_bytes, limits, authorize

    def _ticket(self, execution_id: UUID) -> MaintenanceTicket:
        return MaintenanceTicket(
            execution_id, self._owner, None, self._job_id, MaintenanceAction.INTEGRITY
        )

    def _initial(self, ticket: MaintenanceTicket) -> dict[str, object]:
        self._authorize(None, 0)
        return {
            **super()._initial(ticket),
            "replica": str(self._replica) if self._replica is not None else None,
            "reserve": self._reserve,
            "max_bytes": self._limits.max_object_bytes,
            "block": self._limits.io_block_bytes,
            "chunk": self._limits.max_chunk_bytes,
        }

    def _response_timeout(self, command: dict[str, object]) -> float:
        if command["operation"] == "FINISH":
            return 5
        # The I/O permit still expires in five seconds without a successful renewal.
        return min(600, 30 + cast(int, command["size"]) / (1024 * 1024))

    def _check_authority(self) -> None:
        self._authorize(None, 0)

    def _end(self) -> str:
        raise ResourceAdmissionError("maintenance_closed")

    def _exchange(
        self,
        child: RetainedVaultProcess[MaintenanceTicket],
        sequence: int,
        command: dict[str, object],
    ) -> tuple[str, bool]:
        identity = {**result_identity(child.ticket), "sequence": sequence}
        restore = command["operation"] == "RESTORE"
        finish = command["operation"] == "FINISH"
        if not finish:
            self._authorize(
                bytes.fromhex(str(command["sha256"])) if restore else None,
                cast(int, command["size"]),
            )
        tag, payload = child.integrity_exchange({**command, "sequence": sequence})
        if tag == b"P" and restore:
            if decode_document(payload) != identity:
                raise ResourceAdmissionError("maintenance_storage_failed")
            try:
                self._authorize(bytes.fromhex(str(command["sha256"])), cast(int, command["size"]))
            except BaseException:
                child.integrity_exchange({**identity, "publish": False})
                raise
            tag, payload = child.integrity_exchange({**identity, "publish": True})
        if tag != b"R":
            raise ResourceAdmissionError("maintenance_storage_failed")
        result = decode_document(payload)
        outcome = result.pop("outcome", None)
        if (
            type(result.get("sequence")) is not int
            or result != identity
            or not isinstance(outcome, str)
            or (finish and outcome != "FINISHED")
            or (
                not finish
                and outcome
                not in (
                    "HEALTHY",
                    "MISSING",
                    "CORRUPT",
                    "UNAVAILABLE",
                    "RESTORED",
                    "CAPACITY_LOW",
                    "REPLICA_UNAVAILABLE",
                    "REPLICA_ROOT_UNAVAILABLE",
                    "CHANGED",
                )
            )
            or (not restore and outcome == "RESTORED")
        ):
            raise ResourceAdmissionError("maintenance_storage_failed")
        return outcome, finish

    def verify(self, sha256: bytes, byte_size: int) -> VaultOutcome:
        return cast(
            VaultOutcome,
            self._submit({"operation": "VERIFY", "sha256": sha256.hex(), "size": byte_size}),
        )

    def restore(self, sha256: bytes, byte_size: int, operation_id: UUID) -> VaultOutcome:
        if self._replica is None or operation_id != self._job_id:
            raise ResourceAdmissionError("maintenance_claim_stale")
        return cast(
            VaultOutcome,
            self._submit({"operation": "RESTORE", "sha256": sha256.hex(), "size": byte_size}),
        )

    def finish(self) -> None:
        if self.pending():
            self._submit({"operation": "FINISH"})

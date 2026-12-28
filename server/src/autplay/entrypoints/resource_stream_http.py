"""Demand-pulled stream bytes from a supervised, durably admitted Vault child."""

from __future__ import annotations

from collections.abc import AsyncIterator, Callable
from pathlib import Path
from time import monotonic, sleep
from uuid import UUID

from autplay.adapters.filesystem.vault_child import ChildProtocolError
from autplay.application.vault_streaming import AuthorizedStream
from autplay.domain.auth import Principal
from autplay.domain.resource_execution import ExitKind
from autplay.domain.vault import ByteRange, StorageOperationError, VaultLimits
from autplay.entrypoints.resource_io_http import ResourceIoHeaders
from autplay.runtime.vault_io import VaultIoCoordinator, VaultIoSession


class ProcessStreamBody(AsyncIterator[bytes]):
    def __init__(
        self,
        io: VaultIoSession,
        authorized: AuthorizedStream,
        selected: ByteRange,
        *,
        root: Path,
        limits: VaultLimits,
    ) -> None:
        self.io = io
        self._authorized, self._selected = authorized, selected
        self._root, self._limits = root, limits
        self._received = 0
        self._finished = False

    def open_in_worker(self) -> None:
        self.io.child.go(
            {
                "version": 1,
                "kind": "STREAM",
                "root": str(self._root),
                "key": self._authorized.storage_key.value,
                "max_object_bytes": self._limits.max_object_bytes,
                "max_chunk_bytes": self._limits.max_chunk_bytes,
                "max_chunks": self._limits.max_chunks,
                "io_block_bytes": self._limits.io_block_bytes,
                "start": self._selected.start,
                "end": self._selected.end,
                "expected_size": self._authorized.byte_size,
                "verified_at": self._authorized.verified_at.isoformat(),
            }
        )
        tag, payload = self.io.child.read_result()
        if tag == b"E":
            raise StorageOperationError()
        if tag != b"O" or payload:
            raise ChildProtocolError()

    def _next_in_worker(self) -> bytes:
        tag, payload = self.io.child.next_block()
        if tag == b"E":
            raise StorageOperationError()
        if (
            tag != b"D"
            or not payload
            or len(payload) > self._limits.io_block_bytes
            or self._received + len(payload) > self._selected.length
        ):
            raise ChildProtocolError()
        self._received += len(payload)
        if self._received == self._selected.length:
            # A Content-Length client can close immediately after these bytes reach it.
            # Finish the child protocol before that disconnect can terminate a successful read.
            if self.io.child.next_block() != (b"R", b""):
                raise ChildProtocolError()
            # Use the current permit grant for reaping. Renewals for the HTTP
            # request must not keep an already-finished protocol alive forever.
            until = monotonic() + self.io.deadline.remaining()
            registered = self.io.registered.child
            if registered is None:
                raise ChildProtocolError()
            while True:
                self.io.deadline.check()
                proof = self.io.child.exit_evidence(registered)
                if proof is not None:
                    if proof.kind != ExitKind.PROCESS_EXIT or proof.exit_code != 0:
                        raise StorageOperationError()
                    break
                if monotonic() >= until:
                    raise StorageOperationError()
                sleep(0.01)
            self._finished = True
        return payload

    async def __anext__(self) -> bytes:
        if self._finished:
            raise StopAsyncIteration
        return await self.io.perform(self._next_in_worker)


class ProcessStreamGateway:
    def __init__(
        self,
        coordinator: VaultIoCoordinator,
        *,
        root: Path,
        limits: VaultLimits | None = None,
    ) -> None:
        self.coordinator = coordinator
        self._root, self._limits = root, limits or VaultLimits()

    async def open(
        self,
        actor: Principal,
        headers: ResourceIoHeaders,
        audio_variant_id: UUID,
        authorized: AuthorizedStream,
        selected: ByteRange,
        *,
        on_bind: Callable[[VaultIoSession], None],
    ) -> ProcessStreamBody:
        io = await self.coordinator.open(
            actor,
            headers.fence,
            resource_type=headers.resource_type,
            target_id=audio_variant_id,
            on_bind=on_bind,
        )
        body = ProcessStreamBody(io, authorized, selected, root=self._root, limits=self._limits)
        try:
            await io.perform(body.open_in_worker)
            return body
        except ChildProtocolError, OSError:
            io.finish()
            raise StorageOperationError() from None
        except BaseException:
            io.finish()
            raise

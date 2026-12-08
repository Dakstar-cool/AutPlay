"""One contained provider download/hash/copy/verification, only after durable GO.

The parent owns the entire OS process tree, authorization renewal and exact exit
acknowledgement. Errors never delete partial provider files or claim tree exit.
"""

from __future__ import annotations

import json
import os
import re
import stat
import subprocess
import sys
import threading
from collections.abc import Callable
from contextlib import suppress
from dataclasses import dataclass
from pathlib import Path
from time import monotonic
from typing import BinaryIO, Literal, cast
from uuid import UUID, uuid4

from autplay.adapters.child_process import provider_child_launch
from autplay.adapters.media.edge_silence import trim_download_edges
from autplay.adapters.media.tools import FfprobeInspector
from autplay.domain.acquisition_policy import MAX_TRACK_SECONDS
from autplay.domain.track_metadata import (
    MAX_SOURCE_METADATA_BYTES,
    sanitize_source_metadata,
    source_metadata_document,
)
from autplay.domain.vault import VaultError, VaultLimits, VerifiedStagedFile

from .provider_media import MEDIA_ERROR_EXIT_CODES, PROVIDER_RESULT_BYTES, SOURCE_METADATA_FILE
from .provider_staging import FilesystemProviderStorage
from .vault_child import (
    MAX_COMMAND_BYTES,
    ChildProtocolError,
    decode_document,
    encode_document,
    read_frame,
    write_frame,
)

PROVIDER_READ_BYTES = 32 * 1024
PROVIDER_COMMAND_SECONDS = 240
type ProviderDownload = Callable[[str, Path, int], Path]


def read_source_metadata(workspace: Path, candidate_id: str) -> dict[str, object] | None:
    """Bound optional extractor evidence before IPC; never follow a link."""
    try:
        path = workspace / SOURCE_METADATA_FILE
        status = path.lstat()
        if (
            not stat.S_ISREG(status.st_mode)
            or path.is_symlink()
            or status.st_nlink != 1
            or not 1 <= status.st_size <= MAX_SOURCE_METADATA_BYTES
        ):
            return None
        descriptor = os.open(
            path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_BINARY", 0)
        )
        with os.fdopen(descriptor, "rb") as source:
            opened = os.fstat(source.fileno())
            if (
                not stat.S_ISREG(opened.st_mode)
                or opened.st_nlink != 1
                or (opened.st_dev, opened.st_ino) != (status.st_dev, status.st_ino)
            ):
                return None
            payload = source.read(MAX_SOURCE_METADATA_BYTES + 1)
        if len(payload) > MAX_SOURCE_METADATA_BYTES:
            return None
        evidence = sanitize_source_metadata(json.loads(payload))
        if evidence.provider != "YOUTUBE" or evidence.source_id != candidate_id:
            return None
        return source_metadata_document(evidence)
    except ValueError, TypeError, OverflowError, RecursionError, OSError:
        return None


@dataclass(frozen=True, slots=True)
class ProviderCommandResult:
    verified: VerifiedStagedFile
    source_metadata: dict[str, object] | None


class ProviderChildError(ValueError):
    def __init__(self, code: str = "provider_download_failed") -> None:
        self.code = code
        super().__init__(code)


@dataclass(frozen=True, slots=True)
class ProviderCommand:
    execution_id: UUID
    root: Path
    candidate_id: str
    limits: VaultLimits
    released_performance: bool = False

    @classmethod
    def parse(
        cls, document: dict[str, object], *, provider: Literal["YOUTUBE", "JAMENDO"] = "YOUTUBE"
    ) -> ProviderCommand:
        released_performance = document.get("released_performance", False)
        if "released_performance" in document and (
            provider != "YOUTUBE" or released_performance is not True
        ):
            raise ChildProtocolError()
        if set(document) - {"released_performance"} != {
            "version",
            "provider",
            "execution_id",
            "root",
            "candidate_id",
            "max_object_bytes",
            "max_chunk_bytes",
            "max_chunks",
            "io_block_bytes",
        }:
            raise ChildProtocolError()
        if type(document["version"]) is not int or document["version"] != 1:
            raise ChildProtocolError()
        if document["provider"] != provider:
            raise ChildProtocolError()
        identity, raw_root, candidate = (
            document["execution_id"],
            document["root"],
            document["candidate_id"],
        )
        if not all(isinstance(value, str) for value in (identity, raw_root, candidate)):
            raise ChildProtocolError()
        identity, raw_root, candidate = (
            cast(str, identity),
            cast(str, raw_root),
            cast(str, candidate),
        )
        execution_id, root = UUID(hex=identity), Path(raw_root)
        if (
            execution_id.hex != identity
            or not root.is_absolute()
            or ".." in root.parts
            or len(raw_root) > 4096
            or re.fullmatch(
                r"[0-9]{1,20}" if provider == "JAMENDO" else r"[A-Za-z0-9_-]{11}", candidate
            )
            is None
        ):
            raise ChildProtocolError()
        bounds: dict[str, int] = {}
        for name, maximum in (
            ("max_object_bytes", 2 * 1024**3),
            ("max_chunk_bytes", 1024**2),
            ("max_chunks", 2**53 - 1),
            ("io_block_bytes", 1024**2),
        ):
            value = document[name]
            if type(value) is not int or not 1 <= value <= maximum:
                raise ChildProtocolError()
            bounds[name] = value
        return cls(
            execution_id, root, candidate, VaultLimits(**bounds), released_performance is True
        )


def youtube_arguments(candidate: str) -> list[str]:
    """Only a validated exact YouTube identity, never a provider-returned URL or command."""
    if re.fullmatch(r"[A-Za-z0-9_-]{11}", candidate) is None:
        raise ChildProtocolError()
    launcher, _ = provider_child_launch()
    return [
        launcher[0],
        "-I",
        "-m",
        "autplay.adapters.filesystem.provider_media",
        candidate,
    ]


def download_youtube(
    candidate: str, workspace: Path, maximum: int, *, released_performance: bool = False
) -> Path:
    """Only this bounded writer creates media files; the helper streams to stdout."""
    arguments = youtube_arguments(candidate)
    if released_performance:
        arguments.append("--released-performance")
    deadline = monotonic() + PROVIDER_COMMAND_SECONDS
    primary = workspace / "audio.media"
    try:
        return _download_youtube_audio(
            [*arguments, "--default-clients"], primary, maximum, deadline
        )
    except ProviderChildError as error:
        if (
            error.code not in {"provider_challenge_unresolved", "provider_format_unsupported"}
            or primary.stat().st_size != 0
        ):
            raise
    # Only a refusal before the first byte can use the same reserved byte budget again.
    return _download_youtube_audio(arguments, workspace / "audio-fallback.media", maximum, deadline)


def _download_youtube_audio(
    arguments: list[str], source: Path, maximum: int, deadline: float
) -> Path:
    remaining = deadline - monotonic()
    if remaining <= 0:
        raise ProviderChildError()
    workspace = source.parent
    _, environment = provider_child_launch()
    proxy = environment.get("AUTPLAY_MUSIC_PROXY")
    if proxy:
        environment["ALL_PROXY"] = proxy
    for name in ("TMP", "TEMP", "TMPDIR"):
        environment[name] = str(workspace)
    process = subprocess.Popen(
        arguments,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        env=environment,
        cwd=workspace,
        close_fds=True,
        shell=False,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    assert process.stdout is not None
    watchdog = threading.Timer(remaining, process.kill)
    watchdog.daemon = True
    watchdog.start()
    try:
        with source.open("xb") as output:
            written = 0
            while block := process.stdout.read(min(PROVIDER_READ_BYTES, maximum + 1 - written)):
                if written + len(block) > maximum:
                    raise ProviderChildError("provider_download_too_large")
                output.write(block)
                written += len(block)
            output.flush()
            os.fsync(output.fileno())
        # The child's independent command watchdog also bounds a stuck wait/pipe.
        exit_code = process.wait()
        if exit_code != 0:
            code = next(
                (
                    name
                    for name, classified_exit in MEDIA_ERROR_EXIT_CODES.items()
                    if classified_exit == exit_code
                ),
                "provider_download_failed",
            )
            raise ProviderChildError(code)
        if written == 0:
            raise ProviderChildError()
        try:
            audio = FfprobeInspector("ffprobe").inspect(source, single_audio=True)
        except VaultError as error:
            raise ProviderChildError("provider_format_unsupported") from error
        if audio.duration_ms > MAX_TRACK_SECONDS * 1000:
            raise ProviderChildError("provider_track_policy_rejected")
        try:
            trim_download_edges(source, maximum)
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            raise ProviderChildError("provider_format_unsupported") from error
        return source
    finally:
        watchdog.cancel()
        process.stdout.close()
        if process.poll() is None:
            with suppress(OSError):
                process.kill()
        # No wait here: the parent retains the Job/cgroup and proves complete exit.


def execute_command(
    command: ProviderCommand, *, download: ProviderDownload | None = None
) -> ProviderCommandResult:
    storage = FilesystemProviderStorage(command.root)
    workspace = storage.create_workspace(command.execution_id)
    if download is None:
        source = download_youtube(
            command.candidate_id,
            workspace,
            command.limits.max_object_bytes,
            released_performance=command.released_performance,
        )
    else:
        source = download(command.candidate_id, workspace, command.limits.max_object_bytes)
    verified = storage.copy_verified_source(command.execution_id, source, limits=command.limits)
    return ProviderCommandResult(verified, read_source_metadata(workspace, command.candidate_id))


def main(*, download: ProviderDownload | None = None) -> int:
    source, destination = cast(BinaryIO, sys.stdin.buffer), cast(BinaryIO, sys.stdout.buffer)
    finished = threading.Event()

    def watchdog() -> None:
        if not finished.wait(PROVIDER_COMMAND_SECONDS):
            # Root death is not tree-exit proof. Parent must still stop all descendants.
            os._exit(124)

    try:
        write_frame(destination, b"H", encode_document({"pid": os.getpid(), "nonce": uuid4().hex}))
        tag, payload = read_frame(source, maximum=MAX_COMMAND_BYTES)
        if tag != b"G":
            raise ChildProtocolError()
        command = ProviderCommand.parse(decode_document(payload))
        threading.Thread(target=watchdog, name="provider-command-deadline", daemon=True).start()
        result = execute_command(command, download=download)
        document: dict[str, object] = {
            "byte_size": result.verified.byte_size,
            "sha256": result.verified.sha256.hex,
        }
        if result.source_metadata is not None:
            document["source_metadata"] = result.source_metadata
        write_frame(
            destination,
            b"R",
            encode_document(document, maximum=PROVIDER_RESULT_BYTES),
        )
        return 0
    except (VaultError, ValueError, TypeError, KeyError, OverflowError, OSError) as error:
        code = (
            error.code
            if isinstance(error, (VaultError, ProviderChildError))
            else "provider_command_failed"
        )
        with suppress(ValueError, OSError):
            write_frame(destination, b"E", encode_document({"code": code}))
        return 2
    finally:
        finished.set()


if __name__ == "__main__":
    raise SystemExit(main())

"""Explicit playback representation. Original ranges and download identities stay separate."""

from __future__ import annotations

from contextlib import AsyncExitStack
from threading import BoundedSemaphore

from starlette.requests import Request
from starlette.responses import Response, StreamingResponse
from starlette.types import Receive, Scope, Send

from autplay.adapters.filesystem.opus_stream import OpusUnavailableError, open_opus
from autplay.application.vault_streaming import AuthorizedStream
from autplay.domain.vault import VaultError
from autplay.ports.vault import VaultStorage
from autplay.runtime.http import ApiError


def opus_response(
    request: Request,
    source: AuthorizedStream,
    storage: VaultStorage | None,
    encoders: BoundedSemaphore,
) -> Response:
    headers = request.headers
    starts = headers.getlist("autplay-start-ms") or ["0"]
    if (
        request.method != "GET"
        or headers.getlist("autplay-audio") != ["opus-128"]
        or headers.getlist("autplay-resource-type") not in ([], ["PLAY_INSTANCE"])
        or "range" in headers
        or "if-range" in headers
        or len(starts) != 1
        or len(starts[0]) > 10
        or not starts[0].isascii()
        or not starts[0].isdigit()
    ):
        raise ApiError("invalid_playback_format", "Invalid playback request.", 400)
    if storage is None or not source.duration_ms or not 0 < source.duration_ms <= 2_147_483_647:
        raise ApiError("opus_unavailable", "This stream requires original quality.", 406)
    start_ms = int(starts[0])
    if start_ms >= source.duration_ms:
        raise ApiError("invalid_playback_position", "Invalid playback position.", 416)
    return _OpusResponse(storage, source, start_ms, encoders)


class _OpusResponse(Response):
    def __init__(
        self,
        storage: VaultStorage,
        source: AuthorizedStream,
        start_ms: int,
        encoders: BoundedSemaphore,
    ) -> None:
        super().__init__(
            media_type="audio/ogg",
            headers={
                "Cache-Control": "private, no-store",
                "Accept-Ranges": "none",
                "Vary": "AutPlay-Audio, AutPlay-Start-Ms",
                "AutPlay-Audio": "opus-128",
                "AutPlay-Duration-Ms": str(source.duration_ms),
            },
        )
        del self.headers["content-length"]
        self.stream = open_opus(storage, source, start_ms)
        self.encoders = encoders

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        # Own both the permit and the process across the entire ASGI send, including
        # cancellation before the first block or while the socket is backpressured.
        async with AsyncExitStack() as stack:
            if not self.encoders.acquire(blocking=False):
                raise ApiError("opus_busy", "Playback encoder busy.", 503, retryable=True)
            stack.callback(self.encoders.release)
            try:
                blocks = await stack.enter_async_context(self.stream)
            except VaultError as error:
                raise ApiError(
                    "vault_stream_unavailable", "Audio unavailable.", 503, retryable=True
                ) from error
            except (OSError, OpusUnavailableError) as error:
                raise ApiError(
                    "opus_unavailable", "This stream requires original quality.", 406
                ) from error
            await StreamingResponse(blocks, headers=self.headers)(scope, receive, send)

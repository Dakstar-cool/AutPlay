"""P06 direct-stream HTTP semantics with descriptor-free fake storage."""

from __future__ import annotations

import asyncio
import hashlib
import io
import shutil
import struct
import threading
import wave
from collections.abc import AsyncIterator, Iterator
from dataclasses import dataclass
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, cast
from unittest.mock import Mock
from uuid import UUID, uuid4

import pytest
from autplay.adapters.filesystem.vault import FilesystemVaultStorage
from autplay.domain.auth import (
    AccessAuthenticationUnavailableError,
    AccountRole,
    InvalidAccessTokenError,
    OwnedObjectNotFoundError,
    Principal,
)
from autplay.domain.vault import ByteRange, OpaqueStorageKey, Sha256Digest
from autplay.entrypoints.opus_http import opus_response
from autplay.entrypoints.resource_stream_http import ProcessStreamGateway
from autplay.entrypoints.stream import create_stream_app
from autplay.entrypoints.stream_http import AuthorizedStream, _DirectStreamResponse
from autplay.runtime.http import ApiError
from autplay.runtime.settings import StreamSettings
from pydantic import SecretStr
from sqlalchemy.exc import OperationalError
from starlette.requests import Request
from starlette.testclient import TestClient
from starlette.types import Message, Scope

DATABASE_URL = "postgresql+psycopg://runtime:runtime@127.0.0.1:1/autplay"
AUTH_SECRET = "runtime-test-signing-secret-at-least-32-bytes"
BYTES = b"abcdefghij"
OWNER = Principal(uuid4(), uuid4(), uuid4(), AccountRole.OWNER)


class Auth:
    def authenticate_access(self, token: str) -> Principal:
        if token != "good":
            raise InvalidAccessTokenError()
        return OWNER


@dataclass
class Lookup:
    denied: bool = False
    duration_ms: int | None = None

    def resolve(
        self, principal: Principal, audio_variant_id: UUID, *, direct_read: bool = False
    ) -> AuthorizedStream:
        del audio_variant_id
        if self.denied or principal != OWNER:
            raise OwnedObjectNotFoundError()
        return AuthorizedStream(
            OpaqueStorageKey("a" * 64),
            Sha256Digest(b"a" * 32),
            len(BYTES),
            "audio/mpeg",
            datetime.now(UTC),
            self.duration_ms,
        )


class Reader:
    def __init__(self, payload: bytes) -> None:
        self.payload = payload
        self.closed = False

    def __iter__(self) -> Iterator[bytes]:
        yield self.payload

    def close(self) -> None:
        self.closed = True


class Storage:
    def __init__(self) -> None:
        self.reader: Reader | None = None

    def open_range(self, key: OpaqueStorageKey, byte_range: ByteRange, **_: object) -> Reader:
        assert key.value == "a" * 64
        self.reader = Reader(BYTES[byte_range.start : byte_range.end + 1])
        return self.reader


def _client(
    lookup: Lookup,
    storage: Storage | FilesystemVaultStorage,
    gateway: ProcessStreamGateway | None = None,
) -> TestClient:
    settings = StreamSettings(
        database_url=SecretStr(DATABASE_URL),
        auth_signing_secret=SecretStr(AUTH_SECRET),
    )
    app = create_stream_app(
        settings,
        lookup=lookup,
        auth_service=Auth(),  # type: ignore[arg-type]
        storage=storage,  # type: ignore[arg-type]
        process_gateway=gateway,
    )
    return TestClient(app)


OPUS_HEADERS = {"Authorization": "Bearer good", "AutPlay-Audio": "opus-128"}


@pytest.mark.parametrize(
    ("chunks", "outcome"),
    [
        ((b"OggS",), "disconnect"),
        ((b"O", b"gg", b"S-data"), "disconnect"),
        ((b"Og",), "truncated"),
        ((b"Og", b"gX"), "invalid"),
        ((), "cancel"),
    ],
)
def test_opus_startup_and_disconnect_reap_encoder_and_release_capacity(
    monkeypatch: pytest.MonkeyPatch, chunks: tuple[bytes, ...], outcome: str
) -> None:
    class Output:
        def __init__(self) -> None:
            self.chunks = iter(chunks)

        async def read(self, size: int) -> bytes:
            if outcome == "cancel":
                raise asyncio.CancelledError
            return next(self.chunks, b"")

    class Process:
        returncode: int | None = None
        drained = False

        def __init__(self) -> None:
            self.stdout = Output()

        def kill(self) -> None:
            self.returncode = -9

        async def communicate(self) -> None:
            self.drained = True

    class FileStorage(Storage):
        def open_range(
            self, key: OpaqueStorageKey, byte_range: ByteRange, **kwargs: object
        ) -> Reader:
            reader = super().open_range(key, byte_range, **kwargs)
            monkeypatch.setattr(reader, "fileno", lambda: 123, raising=False)
            return reader

    async def simulate() -> None:
        storage = FileStorage()
        process = Process()
        permits = threading.BoundedSemaphore(1)
        scope = cast(
            Scope,
            {
                "type": "http",
                "method": "GET",
                "asgi": {"spec_version": "2.4"},
                "headers": [(b"autplay-audio", b"opus-128")],
            },
        )
        source = Lookup(duration_ms=1000).resolve(OWNER, uuid4())

        async def spawn(*args: object, **kwargs: object) -> Process:
            assert kwargs["stdin"] == 123
            return process

        async def receive() -> Message:
            return {"type": "http.disconnect"}

        async def send(message: Message) -> None:
            assert outcome == "disconnect"
            if message["type"] == "http.response.body":
                assert message["body"] == b"".join(chunks)
                with pytest.raises(ApiError, match="opus_busy"):
                    await opus_response(Request(scope), source, cast(Any, storage), permits)(
                        scope, receive, send
                    )
                raise asyncio.CancelledError

        monkeypatch.setattr(shutil, "which", lambda _: "ffmpeg")
        monkeypatch.setattr(asyncio, "create_subprocess_exec", spawn)
        response = opus_response(Request(scope), source, cast(Any, storage), permits)
        if outcome in {"invalid", "truncated"}:
            with pytest.raises(ApiError, match="opus_unavailable") as error:
                await response(scope, receive, send)
            assert error.value.status_code == 406
        else:
            with pytest.raises(asyncio.CancelledError):
                await response(scope, receive, send)
        assert storage.reader is not None and storage.reader.closed
        assert process.returncode == -9 and process.drained
        assert permits.acquire(blocking=False)

    asyncio.run(simulate())


def test_process_gateway_declines_opus_before_open_then_accepts_original_range() -> None:
    storage = Storage()
    gateway = Mock(spec=ProcessStreamGateway)
    variant = uuid4()
    url = f"/api/v1/stream/audio-variants/{variant}"
    headers = {
        "Authorization": "Bearer good",
        "AutPlay-Resource-Type": "PLAY_INSTANCE",
        "AutPlay-Operation-ID": str(uuid4()),
        "AutPlay-Activation-ID": str(uuid4()),
        "AutPlay-Generation": "7",
    }

    async def body() -> AsyncIterator[bytes]:
        yield BYTES[4:8]

    gateway.open.return_value = body()
    client = _client(Lookup(duration_ms=1000), storage, gateway)
    opus = client.get(url, headers=headers | OPUS_HEADERS | {"AutPlay-Start-Ms": "200"})
    assert opus.status_code == 406 and opus.json()["error"]["code"] == "opus_unavailable"
    gateway.open.assert_not_awaited()
    original = client.get(url, headers=headers | {"Range": "bytes=4-7"})
    assert original.status_code == 206 and original.content == BYTES[4:8]
    assert original.headers["content-range"] == "bytes 4-7/10"
    assert "autplay-audio" not in original.headers
    gateway.open.assert_awaited_once()
    owner, resource, target, _, selected = gateway.open.await_args.args
    assert owner == OWNER and target == variant and selected == ByteRange(4, 7)
    assert resource.resource_type == "PLAY_INSTANCE"
    assert str(resource.fence.operation_id) == headers["AutPlay-Operation-ID"]
    assert str(resource.fence.activation_id) == headers["AutPlay-Activation-ID"]
    assert resource.fence.generation == 7
    assert storage.reader is None


@pytest.mark.parametrize("stage", ["http.response.start", "http.response.body"])
def test_cancelled_original_send_closes_reader_immediately(stage: str) -> None:
    storage = Storage()
    app = _client(Lookup(), storage).app
    scope = cast(
        Scope,
        {
            "type": "http",
            "asgi": {"spec_version": "2.4"},
            "method": "GET",
            "path": f"/api/v1/stream/audio-variants/{uuid4()}",
            "query_string": b"",
            "headers": [(b"authorization", b"Bearer good"), (b"range", b"bytes=2-5")],
        },
    )

    async def receive() -> Message:
        return {"type": "http.request", "body": b""}

    async def send(message: Message) -> None:
        if message["type"] == "http.response.start":
            assert message["status"] == 206
        else:
            assert message["body"] == BYTES[2:6]
        if message["type"] == stage:
            raise asyncio.CancelledError

    async def simulate() -> None:
        with pytest.raises(asyncio.CancelledError):
            await app(scope, receive, send)
        assert storage.reader is not None and storage.reader.closed

    asyncio.run(simulate())


@pytest.mark.parametrize(
    "extra",
    [
        {"AutPlay-Start-Ms": "-1"},
        {"AutPlay-Start-Ms": "12.3"},
        {"AutPlay-Audio": "unknown"},
        {"Range": "bytes=0-4"},
        {"If-Range": "test"},
        {"AutPlay-Resource-Type": "DOWNLOAD_INTENT"},
    ],
)
def test_opus_authorize_before_negotiation(extra: dict[str, str]) -> None:
    storage = Storage()
    url = f"/api/v1/stream/audio-variants/{uuid4()}"
    with _client(Lookup(), storage) as client:
        assert client.get(url, headers=extra).status_code == 401
        assert client.get(url, headers=OPUS_HEADERS | extra).status_code == 400
        assert client.head(url, headers=OPUS_HEADERS).status_code == 400
        assert client.get(url, headers=OPUS_HEADERS).status_code == 406
        assert storage.reader is None


@pytest.mark.skipif(not shutil.which("ffmpeg"), reason="requires the runtime FFmpeg")
def test_opus_stream_and_time_seek_leave_original_unchanged(tmp_path: Path) -> None:
    audio = io.BytesIO()
    with wave.open(audio, "wb") as writer:
        writer.setparams((2, 2, 48000, 0, "NONE", ""))
        writer.writeframes(bytes(48000 * 4 * 3))
    payload = audio.getvalue()
    storage = FilesystemVaultStorage(tmp_path)
    key = OpaqueStorageKey("b" * 64)
    storage.create_staging(key)
    digest = Sha256Digest(hashlib.sha256(payload).digest())
    storage.write_chunk(key, offset=0, payload=payload, payload_sha256=digest)
    committed = storage.commit_staging(key, storage.verify_staging(key))
    proof = AuthorizedStream(
        committed.storage_key, digest, len(payload), "audio/wav", datetime.now(UTC), 3000
    )

    class AudioLookup(Lookup):
        def resolve(
            self, principal: Principal, audio_variant_id: UUID, *, direct_read: bool = False
        ) -> AuthorizedStream:
            assert principal == OWNER and direct_read
            return proof

    before = set(tmp_path.rglob("*"))
    url = f"/api/v1/stream/audio-variants/{uuid4()}"
    with _client(AudioLookup(), storage) as client:
        for start in [0, 1230]:
            response = client.get(url, headers=OPUS_HEADERS | {"AutPlay-Start-Ms": str(start)})
            assert response.status_code == 200
            assert response.headers["content-type"] == "audio/ogg"
            assert response.headers["autplay-audio"] == "opus-128"
            assert response.headers["autplay-duration-ms"] == "3000"
            assert response.headers["accept-ranges"] == "none"
            assert "etag" not in response.headers and "content-length" not in response.headers
            data = response.content
            assert data.startswith(b"OggS") and 0 < len(data) < len(payload) // 10
            pre_skip = struct.unpack_from("<H", data, data.index(b"OpusHead") + 10)[0]
            last_sample = struct.unpack_from("<Q", data, data.rindex(b"OggS") + 6)[0]
            assert last_sample - pre_skip == (3000 - start) * 48
        assert (
            client.get(url, headers=OPUS_HEADERS | {"AutPlay-Start-Ms": "3000"}).status_code == 416
        )
        assert client.get(url, headers={"Authorization": "Bearer good"}).content == payload
        assert set(tmp_path.rglob("*")) == before


def test_stream_full_partial_head_and_range_policy() -> None:
    storage = Storage()
    identifier = uuid4()
    etag = '"sha256-' + "61" * 32 + '"'
    with _client(Lookup(), storage) as client:
        full = client.get(
            f"/api/v1/stream/audio-variants/{identifier}", headers={"Authorization": "Bearer good"}
        )
        partial = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "bytes=2-5"},
        )
        open_ended = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "bytes=8-"},
        )
        suffix = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "bytes=-3"},
        )
        head = client.head(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "bytes=2-5"},
        )
        invalid = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "bytes=0-1,3-4"},
        )
    assert full.status_code == 200 and full.content == BYTES
    assert full.headers["etag"] == etag and full.headers["accept-ranges"] == "bytes"
    assert partial.status_code == 206 and partial.content == b"cdef"
    assert partial.headers["content-range"] == "bytes 2-5/10"
    assert open_ended.status_code == 206 and open_ended.content == b"ij"
    assert suffix.status_code == 206 and suffix.content == b"hij"
    assert head.status_code == 206 and head.content == b"" and head.headers["content-length"] == "4"
    assert invalid.status_code == 416 and invalid.headers["content-range"] == "bytes */10"
    assert storage.reader is not None and storage.reader.closed


def test_stream_if_range_and_owner_auth_are_fail_closed() -> None:
    identifier = uuid4()
    etag = '"sha256-' + "61" * 32 + '"'
    with _client(Lookup(), Storage()) as client:
        weak = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "bytes=0-1", "If-Range": "W/" + etag},
        )
        mismatch = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={
                "Authorization": "Bearer good",
                "Range": "bytes=0-1",
                "If-Range": "Wed, 21 Oct 2015 07:28:00 GMT",
            },
        )
        unauthenticated = client.get(f"/api/v1/stream/audio-variants/{identifier}")
    assert weak.status_code == mismatch.status_code == 200
    assert unauthenticated.status_code == 401
    with _client(Lookup(denied=True), Storage()) as client:
        missing = client.get(
            f"/api/v1/stream/audio-variants/{identifier}",
            headers={"Authorization": "Bearer good", "Range": "broken"},
        )
    assert missing.status_code == 404


@pytest.mark.parametrize("stage", ["auth", "lookup"])
def test_stream_storage_outage_is_retryable_before_opening_audio(
    stage: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    reads: list[bool] = []

    def unavailable(*_args: object, direct_read: bool = False) -> None:
        if stage == "auth":
            raise AccessAuthenticationUnavailableError()
        reads.append(direct_read)
        raise OperationalError("private query", None, OSError("private details"))

    storage = Storage()
    lookup = Lookup()
    if stage == "auth":
        monkeypatch.setattr(Auth, "authenticate_access", unavailable)
    else:
        monkeypatch.setattr(lookup, "resolve", unavailable)
    with _client(lookup, storage) as client:
        path = f"/api/v1/stream/audio-variants/{uuid4()}"
        for method in ("GET", "HEAD"):
            result = client.request(
                method, path, headers={"Authorization": "Bearer good", "Range": "bytes=1-2"}
            )
            assert result.status_code == 503
            assert result.headers["retry-after"] == "5"
            assert result.headers["cache-control"] == "no-store"
            assert "www-authenticate" not in result.headers
            assert "etag" not in result.headers and "content-range" not in result.headers
            assert storage.reader is None
            if method == "GET":
                error = result.json()["error"]
                assert error["code"] == "resource_service_unavailable" and error["retryable"]
                assert b"private" not in result.content
            else:
                assert not result.content
    assert reads == ([True, False] if stage == "lookup" else [])


def test_stream_disconnect_stops_iteration_and_closes_reader() -> None:
    reader = Reader(BYTES)

    async def receive() -> dict[str, Any]:
        return {"type": "http.disconnect"}

    scope = cast(
        Scope,
        {
            "type": "http",
            "asgi": {"version": "3.0", "spec_version": "2.4"},
            "http_version": "1.1",
            "method": "GET",
            "scheme": "http",
            "path": "/",
            "raw_path": b"/",
            "query_string": b"",
            "root_path": "",
            "headers": [],
            "client": None,
            "server": None,
        },
    )

    async def send(message: Message) -> None:
        assert not message.get("body")

    response = _DirectStreamResponse(
        reader, Request(scope, receive), status_code=200, headers={}, media_type="audio/mpeg"
    )
    asyncio.run(response(scope, receive, send))
    assert reader.closed


def test_stream_file_reads_and_close_do_not_block_the_event_loop() -> None:
    threads: list[int] = []

    class ThreadRecordingReader(Reader):
        def __iter__(self) -> Iterator[bytes]:
            threads.append(threading.get_ident())
            yield self.payload

        def close(self) -> None:
            threads.append(threading.get_ident())
            super().close()

    async def receive() -> Message:
        return {"type": "http.request", "body": b""}

    async def send(message: Message) -> None:
        if message["type"] == "http.response.body":
            assert message["body"] == BYTES
            raise asyncio.CancelledError

    async def consume() -> None:
        loop_thread = threading.get_ident()
        reader = ThreadRecordingReader(BYTES)
        scope = cast(Scope, {"type": "http", "asgi": {"spec_version": "2.4"}})
        response = _DirectStreamResponse(
            reader, Request(scope, receive), status_code=200, headers={}, media_type="audio/mpeg"
        )
        with pytest.raises(asyncio.CancelledError):
            await response(scope, receive, send)
        assert reader.closed
        assert len(threads) == 2
        assert all(worker != loop_thread for worker in threads)

    asyncio.run(consume())

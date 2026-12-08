"""Publish encrypted UnifiedPush wakeups to a configured first-party ntfy instance."""

from __future__ import annotations

import os
import re
import struct
from base64 import urlsafe_b64decode
from datetime import datetime
from http.client import HTTPConnection, HTTPException, HTTPSConnection
from urllib.parse import SplitResult, urlsplit
from uuid import UUID

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

# The ntfy Android distributor uses 12 random alphanumeric characters.
_TOPIC = re.compile(r"up[A-Za-z0-9_-]{12,62}")
_BASE64URL = re.compile(r"[A-Za-z0-9_-]+")
_INVITATION = "autplay.wave.invitation.v1"
_FRIEND_REQUEST = b"autplay.social.friend_request.v1"


class NtfyWavePush:
    def __init__(
        self,
        origin: str,
        *,
        publish_origin: str | None = None,
        publish_token: str | None = None,
    ) -> None:
        url = _server_url(origin, secure=True)
        publisher = _server_url(publish_origin, secure=False) if publish_origin else url
        self._origin = f"https://{url.netloc}"
        self._transport = HTTPSConnection if publisher.scheme == "https" else HTTPConnection
        self._host, self._port = str(publisher.hostname), publisher.port
        self._authorization = f"Bearer {publish_token}" if publish_token else None

    @property
    def origin(self) -> str:
        return self._origin

    def subscription(
        self, endpoint: str, public_key: str, auth_secret: str
    ) -> tuple[str, bytes, bytes]:
        url = urlsplit(endpoint)
        topic = url.path.removeprefix("/")
        if endpoint not in (f"{self._origin}/{topic}", f"{self._origin}/{topic}?up=1") or (
            not _TOPIC.fullmatch(topic)
        ):
            raise ValueError("Unexpected Wave push endpoint")
        if not _BASE64URL.fullmatch(public_key) or not _BASE64URL.fullmatch(auth_secret):
            raise ValueError("Invalid Wave push keys")
        point = urlsafe_b64decode(public_key + "=" * (-len(public_key) % 4))
        auth = urlsafe_b64decode(auth_secret + "=" * (-len(auth_secret) % 4))
        if len(point) != 65 or point[0] != 4 or len(auth) != 16:
            raise ValueError("Invalid Wave push keys")
        ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), point)
        return topic, point, auth

    def send(
        self,
        topic: str,
        public_key: bytes,
        auth_secret: bytes,
        ttl: int,
        invitation_id: UUID,
        expires_at: datetime,
    ) -> int:
        payload = f"{_INVITATION} {invitation_id} {int(expires_at.timestamp())}".encode("ascii")
        return self._publish(topic, public_key, auth_secret, ttl, payload)

    def wake_for_friend_request(
        self, topic: str, public_key: bytes, auth_secret: bytes, ttl: int
    ) -> int:
        return self._publish(topic, public_key, auth_secret, ttl, _FRIEND_REQUEST)

    def _publish(
        self, topic: str, public_key: bytes, auth_secret: bytes, ttl: int, payload: bytes
    ) -> int:
        if not _TOPIC.fullmatch(topic):
            return 410
        body = _encrypt(
            payload,
            public_key,
            auth_secret,
            ec.generate_private_key(ec.SECP256R1()),
            os.urandom(16),
        )
        connection = self._transport(self._host, self._port, timeout=3)
        headers = {
            "Content-Encoding": "aes128gcm",
            "Content-Type": "application/octet-stream",
            "X-UnifiedPush": "1",
            "TTL": str(ttl),
        }
        if self._authorization:
            headers["Authorization"] = self._authorization
        try:
            connection.request("POST", f"/{topic}", body=body, headers=headers)
            with connection.getresponse() as response:
                return response.status
        except OSError, HTTPException:
            # Preserve retry eligibility without leaking the capability URL.
            return 503
        finally:
            connection.close()


def _server_url(origin: str, *, secure: bool) -> SplitResult:
    url = urlsplit(origin)
    if (
        url.scheme not in (("https",) if secure else ("http", "https"))
        or not url.hostname
        or url.username is not None
        or url.path not in ("", "/")
        or url.query
        or url.fragment
    ):
        raise ValueError("Invalid Wave push service URL")
    return url


def _encrypt(
    content: bytes,
    recipient: bytes,
    auth: bytes,
    key: ec.EllipticCurvePrivateKey,
    salt: bytes,
) -> bytes:
    # RFC 8291, one RFC 8188 record with the final-record delimiter.
    sender = key.public_key().public_bytes(Encoding.X962, PublicFormat.UncompressedPoint)
    shared = key.exchange(
        ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), recipient)
    )

    def derive(secret: bytes, use_salt: bytes, info: bytes, size: int) -> bytes:
        return HKDF(algorithm=hashes.SHA256(), length=size, salt=use_salt, info=info).derive(secret)

    material = derive(shared, auth, b"WebPush: info\0" + recipient + sender, 32)
    cipher = AESGCM(derive(material, salt, b"Content-Encoding: aes128gcm\0", 16))
    nonce = derive(material, salt, b"Content-Encoding: nonce\0", 12)
    return (
        salt
        + struct.pack("!IB", 4096, len(sender))
        + sender
        + cipher.encrypt(nonce, content + b"\x02", None)
    )

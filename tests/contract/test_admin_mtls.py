"""Static boundary and an opt-in, offline TLS rehearsal using the official Caddy binary."""

import json
import os
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from http.client import HTTPResponse
from http.server import BaseHTTPRequestHandler, HTTPServer
from importlib import import_module
from pathlib import Path
from typing import Any

import pytest

_ROOT = Path(__file__).resolve().parents[2]
_CONFIG = (_ROOT / "deploy/operations/Caddyfile.admin-mtls").read_text(encoding="utf-8")
_HOST = "admin.example.test"
_LOOPBACK = "127.0.0.1"
_LEAVES = "verifier leaf file device-a.pem device-b.pem"
_FORWARDED = (
    "Forwarded",
    "X-Forwarded-Host",
    "X-Forwarded-For",
    "X-Forwarded-Proto",
    "X-Forwarded-Client-Cert",
    "X-Real-IP",
    "X-Original-URL",
    "X-Request-ID",
    "X-AutPlay-Client-IP",
    "X-Client-Cert",
    "X-SSL-Client-Cert",
    "Tailscale-User-Login",
    "Via",
)


def test_private_template_is_separate_from_the_public_mobile_edge() -> None:
    config = " ".join(_CONFIG.split())
    assert f"https://:18443 {{ bind {_LOOPBACK}" in config
    assert f"{{http.request.hostport}} != '{_HOST}:18443'" in config
    assert config.count("https://") == config.count("bind ") == 1
    assert "admin off auto_https off persist_config off" in config
    assert "protocols h1 h2 strict_sni_host on" in config
    assert "tls server.pem server.key" in config
    assert f"mode require_and_verify trust_pool file device-ca.pem {_LEAVES}" in config
    assert "@invalid expression `!{http.request.orig_uri}.matches(" in config
    assert "route { respond @authority_mismatch 421 respond @invalid 404 redir @short" in config
    assert "method GET HEAD path / /admin" in config
    assert "redir @short /admin/login 303" in config
    assert "method GET HEAD POST path /admin/*" in config
    assert config.count("reverse_proxy") == 1
    assert "reverse_proxy @panel 127.0.0.1:19081" in config
    assert "header_up Host {http.request.hostport}" in config
    assert "header_up -Forwarded" in config and "header_up -X-*" in config
    assert config.endswith("respond 404 } }")
    assert all(x not in config for x in ("0.0.0.0", "autplay.win", "18779", "import ", "h3"))
    edge = (_ROOT / "deploy/compose/Caddyfile.public-edge").read_text(encoding="utf-8")
    assert "/admin* /health* /metrics" in edge
    assert _HOST not in edge and "admin.autplay.win" not in edge


def _issue(folder: Path) -> None:
    # Only the optional live loopback rehearsal needs the server's locked cryptography package.
    x509 = import_module("cryptography.x509")
    ec = import_module("cryptography.hazmat.primitives.asymmetric.ec")
    hashes = import_module("cryptography.hazmat.primitives.hashes")
    serialization = import_module("cryptography.hazmat.primitives.serialization")
    pem = serialization.Encoding.PEM
    now = datetime.now(UTC)

    def certificate(name: str, issuer: tuple[Any, Any] | None = None) -> tuple[Any, Any]:
        key = ec.generate_private_key(ec.SECP256R1())
        subject = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME, name)])
        ca, signing = issuer if issuer else (subject, key)
        root = issuer is None
        builder = (
            x509.CertificateBuilder()
            .subject_name(subject)
            .issuer_name(ca)
            .public_key(key.public_key())
            .serial_number(x509.random_serial_number())
            .not_valid_before(now - timedelta(minutes=5))
            .not_valid_after(now + timedelta(hours=1))
            .add_extension(x509.BasicConstraints(ca=root, path_length=0 if root else None), True)
            .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), False)
            .add_extension(
                x509.AuthorityKeyIdentifier.from_issuer_public_key(signing.public_key()), False
            )
            .add_extension(
                x509.KeyUsage(True, False, False, False, False, root, root, None, None), True
            )
        )
        if not root:
            usage = x509.ExtendedKeyUsageOID
            purpose = usage.SERVER_AUTH if name == "server" else usage.CLIENT_AUTH
            builder = builder.add_extension(x509.ExtendedKeyUsage([purpose]), False)
            if name == "server":
                builder = builder.add_extension(
                    x509.SubjectAlternativeName([x509.DNSName(_HOST)]), False
                )
            (folder / f"{name}.key").write_bytes(
                key.private_bytes(
                    pem, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()
                )
            )
        (folder / f"{name}.pem").write_bytes(
            builder.sign(signing, hashes.SHA256()).public_bytes(pem)
        )
        return subject, key

    server_ca = certificate("server-ca")
    device_ca = certificate("device-ca")
    certificate("server", server_ca)
    certificate("foreign", server_ca)
    for leaf in ("device-a", "device-b", "unlisted"):
        certificate(leaf, device_ca)


@contextmanager
def _proxy(
    exe: Path, folder: Path, upstream: int, port: int, *, revoke: bool = False
) -> Iterator[None]:
    config = _CONFIG.replace(":18443", f":{port}").replace(":19081", f":{upstream}")
    if revoke:
        config = config.replace(_LEAVES, "verifier leaf file device-b.pem")
    (folder / "Caddyfile").write_text(config, encoding="utf-8")
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    env = {key: os.environ[key] for key in ("SystemRoot", "PATH") if key in os.environ}
    for key in (
        "HOME",
        "USERPROFILE",
        "APPDATA",
        "LOCALAPPDATA",
        "XDG_DATA_HOME",
        "XDG_CONFIG_HOME",
    ):
        env[key] = str(folder)
    args = ["--config", "Caddyfile", "--adapter", "caddyfile"]
    adapted = subprocess.run(
        [exe, "adapt", *args],
        cwd=folder,
        env=env,
        creationflags=flags,
        timeout=10,
        check=True,
        capture_output=True,
    )
    (listener,) = json.loads(adapted.stdout)["apps"]["http"]["servers"].values()
    assert listener["listen"] == [f"{_LOOPBACK}:{port}"]
    # No fallback TLS policy for requests with an unexpected or missing SNI.
    (policy,) = listener["tls_connection_policies"]
    assert "match" not in policy and policy["client_authentication"]["mode"] == "require_and_verify"
    subprocess.run(
        [exe, "validate", *args], cwd=folder, env=env, creationflags=flags, timeout=10, check=True
    )
    with subprocess.Popen(
        [exe, "run", *args], cwd=folder, env=env, creationflags=flags, stdin=subprocess.DEVNULL
    ) as proxy:
        try:
            deadline = time.monotonic() + 8
            while True:
                assert proxy.poll() is None
                try:
                    with socket.create_connection((_LOOPBACK, port), timeout=1):
                        break
                except ConnectionRefusedError, TimeoutError:
                    if time.monotonic() > deadline:
                        raise
                    time.sleep(0.05)
            yield
        finally:
            if proxy.poll() is None:
                proxy.terminate()
                assert proxy.wait(timeout=8) in ((1,) if os.name == "nt" else (0, -15))


def _request(
    folder: Path,
    port: int,
    device: str | None,
    path: str = "/admin/login",
    *,
    method: str = "GET",
    host: str = _HOST,
    host_port: int | None = None,
) -> tuple[int, str | None]:
    context = ssl.create_default_context(cafile=folder / "server-ca.pem")
    if device:
        context.load_cert_chain(folder / f"{device}.pem", folder / f"{device}.key")
    headers = [
        f"{method} {path} HTTP/1.1",
        f"Host: {host}:{host_port or port}",
        f"Origin: https://{_HOST}:{port}",
        "Connection: close",
        "Content-Length: 0",
        *(f"{name}: spoofed" for name in _FORWARDED),
    ]
    with (
        socket.create_connection((_LOOPBACK, port), timeout=3) as raw,
        context.wrap_socket(raw, server_hostname=_HOST) as client,
    ):
        client.sendall(("\r\n".join(headers) + "\r\n\r\n").encode("ascii"))
        with HTTPResponse(client) as response:
            response.begin()
            return response.status, response.getheader("Location")


def test_caddy_private_handshake_routing_and_individual_revocation() -> None:
    binary = os.environ.get("AUTPLAY_TEST_CADDY")
    if not binary:
        pytest.skip("Set AUTPLAY_TEST_CADDY to a verified Caddy 2.11.4 binary for loopback TLS")
    exe = Path(binary)
    assert exe.is_absolute() and exe.is_file()
    version = subprocess.run(
        [exe, "version"],
        capture_output=True,
        timeout=8,
        check=True,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    assert version.stdout.split()[0] == b"v2.11.4"
    seen: list[tuple[str, dict[str, str]]] = []

    class Backend(BaseHTTPRequestHandler):
        def do_GET(self) -> None:
            seen.append((self.path, {key.lower(): value for key, value in self.headers.items()}))
            self.send_response(204)
            self.end_headers()

        do_POST = do_GET

        def log_message(self, format: str, *args: object) -> None:
            pass

    with tempfile.TemporaryDirectory() as tmp, HTTPServer((_LOOPBACK, 0), Backend) as backend:
        folder = Path(tmp)
        _issue(folder)
        with socket.socket() as reserve:
            reserve.bind((_LOOPBACK, 0))
            port = reserve.getsockname()[1]
        worker = threading.Thread(target=backend.serve_forever, daemon=True)
        worker.start()
        try:
            with _proxy(exe, folder, backend.server_port, port):
                for device in (None, "foreign", "unlisted"):
                    with pytest.raises((ssl.SSLError, ConnectionError)):
                        _request(folder, port, device)
                for path in ("/", "/admin", "/?lang=ru&sentinel=drop", "/admin?sentinel=drop"):
                    assert _request(folder, port, "device-a", path) == (303, "/admin/login")
                for path in (
                    "/api/v1/",
                    "/health/ready",
                    "/metrics",
                    "/admin-other",
                    "/admin/../health",
                    "/admin/%2e%2e/metrics",
                    "/admin/a/../login",
                    "/admin%2Flogin",
                    "/admin/%2f..%2fapi/v1",
                    "/admin/%252e%252e%252fhealth",
                    "/admin/..%5cmetrics",
                    "/admin//login",
                    "/admin/./login",
                    "/../admin/login",
                    "/x/../admin",
                    "/admin/..",
                    "/admin/%2Flogin",
                    "/ADMIN/login",
                ):
                    assert _request(folder, port, "device-b", path)[0] == 404
                assert _request(folder, port, "device-a", "/", method="POST")[0] == 404
                assert _request(folder, port, "device-a", method="DELETE")[0] == 404
                assert _request(folder, port, "device-a", host_port=8443)[0] == 421
                assert _request(folder, port, "device-a", host="other.example.test")[0] in (
                    404,
                    421,
                )
                assert not seen
                assert _request(folder, port, "device-a", method="POST")[0] == 204
                assert _request(folder, port, "device-b", "/admin/?lang=ru")[0] == 204
                asset = "/admin/static/admin-v2.css?key=one%2Ftwo"
                assert _request(folder, port, "device-a", asset)[0] == 204
                assert [path for path, _ in seen] == ["/admin/login", "/admin/?lang=ru", asset]
                for _, headers in seen:
                    assert headers["host"] == f"{_HOST}:{port}"
                    assert headers["origin"] == f"https://{_HOST}:{port}"
                    assert not {key.lower() for key in _FORWARDED}.intersection(headers)
            with _proxy(exe, folder, backend.server_port, port, revoke=True):
                with pytest.raises((ssl.SSLError, ConnectionError)):
                    _request(folder, port, "device-a")
                assert len(seen) == 3
                assert _request(folder, port, "device-b")[0] == 204 and len(seen) == 4
        finally:
            backend.shutdown()
            worker.join(timeout=3)
            assert not worker.is_alive()

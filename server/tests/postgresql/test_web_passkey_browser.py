"""Two virtual authenticators over local HTTPS with real PostgreSQL and bundled UI."""

from __future__ import annotations

import asyncio
import os
import socket
import threading
from datetime import UTC, datetime, timedelta
from pathlib import Path
from urllib.parse import urlsplit
from uuid import uuid4

import uvicorn
from autplay.runtime.web_security import apply_admin_security_headers, require_exact_origin
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID
from fastapi import FastAPI, Request
from playwright.sync_api import BrowserContext, Locator, Page, expect, sync_playwright
from runtime.test_admin_maintenance_browser import _tab_to
from starlette.datastructures import UploadFile
from starlette.responses import HTMLResponse, Response

from .test_web_passkey_http import _client
from .test_web_passkeys import Harness, _assertion, _finish, web_harness
from .test_web_passkeys import _register as _register_previous
from .test_web_passkeys import harness as harness

EVIDENCE = Path(__file__).resolve().parents[3] / ".codex-state" / "admin-implementation-20260916"


def _tls_files(directory: Path) -> tuple[Path, Path]:
    key = ec.generate_private_key(ec.SECP256R1())
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "localhost")])
    now = datetime.now(UTC)
    cert = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - timedelta(minutes=1))
        .not_valid_after(now + timedelta(days=1))
        .add_extension(x509.SubjectAlternativeName([x509.DNSName("localhost")]), critical=False)
        .sign(key, hashes.SHA256())
    )
    key_path, cert_path = directory / "fixture-key.pem", directory / "fixture-cert.pem"
    key_path.write_bytes(
        key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    cert_path.write_bytes(cert.public_bytes(serialization.Encoding.PEM))
    return key_path, cert_path


def _virtual_page(context: BrowserContext) -> Page:
    page = context.new_page()
    cdp = context.new_cdp_session(page)
    cdp.send("WebAuthn.enable")
    cdp.send(
        "WebAuthn.addVirtualAuthenticator",
        {
            "options": {
                "protocol": "ctap2",
                "transport": "internal",
                "hasResidentKey": True,
                "hasUserVerification": True,
                "isUserVerified": True,
                "automaticPresenceSimulation": True,
            }
        },
    )
    return page


def _capture(page: Page, name: str) -> None:
    if directory := os.environ.get("AUTPLAY_PASSKEY_EVIDENCE_DIR"):
        root = Path(directory)
        root.mkdir(parents=True, exist_ok=True)
        page.screenshot(path=str(root / name), full_page=True)


def _width(page: Page) -> None:
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")


def _card(page: Page, name: str) -> Locator:
    return page.locator("article[data-key-state]").filter(has_text=name)


def _overview(page: Page, origin: str, locale: str, *, active: int, verified: int) -> None:
    page.goto(f"{origin}/admin/passkeys?lang={locale}")
    expect(page.locator("html")).to_have_attribute("lang", locale)
    overview = page.locator("[data-access-overview]")
    expect(overview).to_have_attribute("data-active-count", str(active))
    expect(overview).to_have_attribute("data-verified-count", str(verified))
    expect(overview.locator("[data-access-origin]")).to_contain_text(origin)
    # A successful login on the old RP must not count towards the new one.
    expect(page.locator("article[data-key-state=other]")).to_have_count(1)
    _width(page)


def _operator_login(page: Page, origin: str, locale: str, harness: Harness) -> None:
    page.goto(f"{origin}/admin/login?lang={locale}")
    recovery = page.locator("details[data-recovery]")
    _tab_to(page, recovery.locator("summary"))
    page.keyboard.press("Enter")
    field = recovery.locator("input[name=browser_invitation]")
    expect(field).to_be_visible()
    expect(field).to_have_attribute("type", "password")
    _width(page)
    _tab_to(page, field)
    invitation = harness.web.issue_invitation(harness.bootstrap.actor.user_id)
    page.keyboard.insert_text(invitation.bearer.decode())
    with page.expect_response(lambda r: r.request.method == "POST") as submitted:
        page.keyboard.press("Enter")
    assert submitted.value.status == 303
    expect(page).to_have_url(origin + "/admin/")


def _register(page: Page, label: str) -> None:
    form = page.locator("form[data-passkey=register]")
    _tab_to(page, form.locator("input[name=label]"))
    page.keyboard.insert_text(label)
    _tab_to(page, form.get_by_role("button"))
    page.keyboard.press("Enter")
    expect(_card(page, label)).to_have_attribute("data-key-state", "pending", timeout=15_000)


def _login(page: Page, origin: str, locale: str) -> None:
    page.goto(f"{origin}/admin/login?lang={locale}")
    _tab_to(page, page.locator("form[data-passkey=login] button"))
    page.keyboard.press("Enter")
    expect(page).to_have_url(f"{origin}/admin/?lang={locale}", timeout=15_000)
    expect(page.locator("html")).to_have_attribute("lang", locale)


def _logout(page: Page, origin: str) -> None:
    page.goto(origin + "/admin/?lang=en")
    page.get_by_role("link", name="Sign out", exact=True).click()
    with page.expect_request(lambda request: request.method == "POST") as logout:
        page.get_by_role("button", name="Sign out", exact=True).click()
    assert logout.value.header_value("origin") == origin
    expect(page.locator("form[data-passkey=login] button")).to_be_visible()


def test_two_passkeys_sign_in_independently_and_revocation_closes_sessions(
    harness: Harness,
    tmp_path: Path,
) -> None:
    # Start with a used credential on the harness's previous HTTPS hostname.
    _, previous, handle = _register_previous(harness)
    _finish(harness, *_assertion(harness, previous, handle))
    assert harness.web.secure_browser_access_local(harness.bootstrap.actor.user_id, uuid4()) == (
        2,
        0,
    )
    with socket.socket() as bound:
        bound.bind(("127.0.0.1", 0))
        port = bound.getsockname()[1]
    origin = f"https://localhost:{port}"
    harness = web_harness(harness.engine, harness.bootstrap.actor.user_id, origin)
    app = _client(harness, origin).app
    assert isinstance(app, FastAPI)
    uploads: list[bytes] = []

    def transport_page() -> Response:
        # A small fixture exercises the shared transport's non-redirect HTML and multipart path.
        return apply_admin_security_headers(
            HTMLResponse(
                '<!doctype html><html><head><script defer src="/admin/static/admin-forms-v1.js">'
                '</script></head><body data-action-error="Request failed">'
                '<main id="main" tabindex="-1">'
                f'<p>Uploads: {len(uploads)}</p><form method="post" enctype="multipart/form-data" '
                'action="/admin/transport-fixture/page"><input type="file" name="collection">'
                '<button type="submit">Upload fixture</button></form></main></body></html>'
            )
        )

    @app.get("/admin/transport-fixture/page")
    def transport_get() -> Response:
        return transport_page()

    @app.post("/admin/transport-fixture/page")
    async def transport_post(request: Request) -> Response:
        require_exact_origin(request.scope, origin)
        async with request.form(max_files=1, max_fields=0) as fields:
            upload = fields["collection"]
            assert isinstance(upload, UploadFile)
            uploads.append(await upload.read(100))
        return transport_page()

    key_path, cert_path = _tls_files(tmp_path)
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host="127.0.0.1",
            port=port,
            ssl_keyfile=str(key_path),
            ssl_certfile=str(cert_path),
            log_level="error",
            access_log=False,
        )
    )

    def run_server() -> None:
        with asyncio.Runner(loop_factory=asyncio.SelectorEventLoop) as runner:
            runner.run(server.serve())

    thread = threading.Thread(target=run_server, daemon=True)
    thread.start()
    try:
        for _ in range(100):
            if server.started:
                break
            threading.Event().wait(0.05)
        assert server.started
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            laptop = browser.new_context(
                ignore_https_errors=True, viewport={"width": 1440, "height": 1000}
            )
            phone = browser.new_context(
                ignore_https_errors=True,
                viewport={"width": 390, "height": 844},
                locale="ru-RU",
                reduced_motion="reduce",
            )
            first = _virtual_page(laptop)
            second = _virtual_page(phone)
            # Each independent context must earn its own session on the new host.
            _operator_login(first, origin, "en", harness)
            _overview(first, origin, "en", active=0, verified=0)
            _register(first, "Laptop fixture")
            _overview(first, origin, "en", active=1, verified=0)
            _logout(first, origin)
            _login(first, origin, "en")
            _capture(first, "desktop-dashboard.png")
            _overview(first, origin, "en", active=1, verified=1)
            expect(_card(first, "Laptop fixture")).to_have_attribute("data-current-key", "true")
            _operator_login(second, origin, "ru", harness)
            _overview(second, origin, "ru", active=1, verified=1)
            expect(second.locator("article[data-current-key=true]")).to_have_count(0)
            second.locator("[data-theme-toggle]").click()
            _register(second, "A55 fixture")
            _overview(second, origin, "ru", active=2, verified=1)
            _logout(second, origin)
            _login(second, origin, "ru")
            _overview(second, origin, "ru", active=2, verified=2)
            expect(second.locator("html")).to_have_attribute("data-admin-theme", "light")
            expect(_card(second, "A55 fixture")).to_have_attribute("data-current-key", "true")
            second.set_viewport_size({"width": 320, "height": 800})
            _width(second)
            second.set_viewport_size({"width": 390, "height": 844})
            _capture(second, "mobile-passkeys.png")
            _overview(first, origin, "en", active=2, verified=2)
            expect(first.locator("html")).to_have_attribute("data-admin-theme", "dark")
            expect(_card(first, "Laptop fixture")).to_have_attribute("data-current-key", "true")
            _capture(first, "desktop-passkeys.png")
            _overview(first, origin, "ru", active=2, verified=2)
            _capture(first, "desktop-passkeys-ru.png")

            card = _card(second, "Laptop fixture")
            expect(card).to_have_attribute("data-key-state", "verified")
            _tab_to(second, card.locator("summary"))
            second.keyboard.press("Enter")
            _tab_to(second, card.locator("form button"))
            with second.expect_request(
                lambda request: urlsplit(request.url).path.endswith("/revoke")
            ) as sent:
                second.keyboard.press("Enter")
            assert sent.value.header_value("origin") == origin
            expect(card).to_have_attribute("data-key-state", "revoked")
            _overview(second, origin, "ru", active=1, verified=1)
            expect(_card(second, "A55 fixture")).to_have_attribute("data-current-key", "true")
            _capture(second, "mobile-passkeys-after-revoke.png")
            first.goto(origin + "/admin/passkeys?lang=en")
            login = first.locator("form[data-passkey=login]")
            _tab_to(first, login.get_by_role("button"))
            with first.expect_response(lambda r: r.url.endswith("/login/passkey/verify")) as denied:
                first.keyboard.press("Enter")
            assert denied.value.status == 403
            expect(login.get_by_role("status")).not_to_be_empty()
            _operator_login(first, origin, "en", harness)
            _overview(first, origin, "en", active=1, verified=1)
            expect(first.locator("article[data-current-key=true]")).to_have_count(0)
            _logout(first, origin)
            _logout(second, origin)
            _login(second, origin, "ru")
            _overview(second, origin, "ru", active=1, verified=1)
            expect(_card(second, "A55 fixture")).to_have_attribute("data-current-key", "true")
            second.goto(origin + "/admin/transport-fixture/page")
            for count in (1, 2):
                second.locator('input[type="file"]').set_input_files(
                    {"name": "fixture.txt", "mimeType": "text/plain", "buffer": b"fixture data"}
                )
                second.get_by_role("button", name="Upload fixture").click()
                expect(second.get_by_text(f"Uploads: {count}", exact=True)).to_be_visible()
            assert uploads == [b"fixture data", b"fixture data"]
            _logout(second, origin)
            browser.close()
    finally:
        server.should_exit = True
        thread.join(timeout=5)
        assert not thread.is_alive()

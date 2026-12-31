"""Standalone Linux operator. Neither listener binds a TCP address on the server."""

from __future__ import annotations

import argparse
import hmac
import os
import secrets
import socket
import sqlite3
import stat
import sys
import threading
import time
from collections.abc import Awaitable, Callable
from pathlib import Path
from uuid import UUID

import uvicorn
from fastapi import FastAPI, Request
from starlette.concurrency import run_in_threadpool
from starlette.responses import HTMLResponse, RedirectResponse, Response

from autplay.adapters.postgresql.service_control import HostChecks
from autplay.application.service_control import (
    NORMAL,
    Command,
    Control,
    ControlError,
    Overview,
    Reply,
)
from autplay.domain.web_admin import WebAdminError
from autplay.entrypoints.service_control_http import (
    RESCUE_PANEL,
    Access,
    service_router,
    small_form,
)
from autplay.runtime.service_broker import read_targets
from autplay.runtime.service_docker import ServiceError
from autplay.runtime.service_operator import Operator
from autplay.runtime.web_security import AdminWebSecurityMiddleware, require_exact_origin
from autplay.web.renderer import AdminTemplateRenderer, read_static_asset, resolve_locale

_STATE = Path("/var/lib/autplay-control")
_RUN = Path("/run/autplay-control")
_HOST = "127.0.0.1:18786"
_ORIGIN = "http://" + _HOST
_COOKIE = "sona_rescue"
_LIFETIME = 600


def _app() -> FastAPI:
    return FastAPI(docs_url=None, redoc_url=None, openapi_url=None, redirect_slashes=False)


def create_socket_app(operator: Control, instance: UUID) -> FastAPI:
    app = _app()
    route = f"/v1/{instance}"

    @app.get(route, response_model=Overview)
    def overview(operation: UUID | None = None) -> Overview | Response:
        try:
            return operator.overview(operation)
        except OSError, sqlite3.Error, ControlError:
            return Response(status_code=503)

    @app.post(route)
    async def submit(request: Request) -> Reply:
        try:
            body = bytearray()
            async for chunk in request.stream():
                if len(body) + len(chunk) > 512:
                    return Reply(reason="forbidden")
                body.extend(chunk)
            command = Command.model_validate_json(body)
            if command.action not in NORMAL:
                return Reply(reason="forbidden")
            return Reply(result=await run_in_threadpool(operator.submit, command))
        except ControlError as e:
            return Reply(reason=e.code)
        except ValueError:
            return Reply(reason="forbidden")
        except OSError, sqlite3.Error:
            return Reply(reason="unavailable")

    return app


def rescue_app(operator: Control, code: str) -> FastAPI:
    """One local operator per run. No dependency on Sona login, API or PostgreSQL."""
    app = _app()
    app.add_middleware(AdminWebSecurityMiddleware)
    renderer = AdminTemplateRenderer()
    expires = time.monotonic() + _LIFETIME
    csrf = secrets.token_bytes(32)
    cookie = secrets.token_urlsafe(32)
    auth_lock = threading.Lock()
    used = closed = False
    attempts = 0

    @app.middleware("http")
    async def local_only(
        req: Request, call_next: Callable[[Request], Awaitable[Response]]
    ) -> Response:
        if req.headers.getlist("host") != [_HOST] or time.monotonic() >= expires:
            return Response(status_code=403, headers={"Cache-Control": "no-store"})
        return await call_next(req)

    def locale(req: Request) -> str:
        return resolve_locale(req.query_params.get("lang"), req.headers.get("accept-language"))

    def render(template: str, request: Request, **context: object) -> str:
        lang = locale(request)
        return renderer.render(
            template,
            locale=lang,
            context={
                "language_url": f"{RESCUE_PANEL}/login?lang={'en' if lang == 'ru' else 'ru'}",
                "authenticated": False,
                "development_mode": False,
                "flash": None,
                "navigation": (),
                "page_title_key": "svc_rescue",
                **context,
            },
        )

    def access(request: Request) -> Access:
        bearer = request.cookies.get(_COOKIE, "")
        if (
            not used
            or closed
            or time.monotonic() >= expires
            or not bearer.isascii()
            or not hmac.compare_digest(bearer, cookie)
        ):
            raise WebAdminError("authentication_required")

        def approve(value: bytes, command: Command) -> None:
            if time.monotonic() >= expires or closed or not hmac.compare_digest(value, csrf):
                raise ControlError("forbidden")

        return Access(csrf, "rescue", operator, approve)

    @app.get("/admin/")
    def home(request: Request) -> Response:
        return RedirectResponse(f"{RESCUE_PANEL}?lang={locale(request)}", status_code=303)

    @app.get("/admin/static/{name}")
    def asset(name: str) -> Response:
        if name not in (
            "admin-v2.css",
            "admin-forms-v1.js",
            "vault-disk-v1.css",
            "admin-local-time-v1.js",
        ):
            return Response(status_code=404)
        data, _ = read_static_asset(name)
        return Response(
            data, media_type="text/css" if name.endswith(".css") else "application/javascript"
        )

    @app.get(RESCUE_PANEL + "/login")
    def prompt(request: Request) -> Response:
        return HTMLResponse(
            render(
                "rescue_login.html", request, invalid=False, closed=closed or used or attempts >= 5
            )
        )

    @app.post(RESCUE_PANEL + "/login")
    async def login(request: Request) -> Response:
        nonlocal used, attempts
        try:
            require_exact_origin(request.scope, _ORIGIN)
            value = (await small_form(request, frozenset({"code"})))["code"]
        except ValueError:
            return Response(status_code=403)
        with auth_lock:
            attempts += 1
            if (
                used
                or closed
                or attempts > 5
                or time.monotonic() >= expires
                or not value.isascii()
                or not hmac.compare_digest(value, code)
            ):
                return HTMLResponse(
                    render(
                        "rescue_login.html",
                        request,
                        invalid=True,
                        closed=used or closed or attempts >= 5,
                    ),
                    status_code=403,
                )
            used = True
        result = RedirectResponse(f"{RESCUE_PANEL}?lang={locale(request)}", status_code=303)
        result.set_cookie(
            _COOKIE,
            cookie,
            max_age=max(1, int(expires - time.monotonic())),
            httponly=True,
            samesite="strict",
            path=RESCUE_PANEL,
        )
        return result

    @app.post(RESCUE_PANEL + "/close")
    async def logout(request: Request) -> Response:
        nonlocal closed
        from autplay.runtime.web_security import decode_request_integrity_token

        try:
            require_exact_origin(request.scope, _ORIGIN)
            access(request)
            token = (await small_form(request, frozenset({"csrf_token"})))["csrf_token"]
            if not hmac.compare_digest(decode_request_integrity_token(token), csrf):
                raise ValueError
        except WebAdminError, ValueError:
            return Response(status_code=403)
        closed = True
        result = RedirectResponse(f"{RESCUE_PANEL}/login?lang={locale(request)}", status_code=303)
        result.delete_cookie(_COOKIE, path=RESCUE_PANEL)
        return result

    app.include_router(
        service_router(
            origin=_ORIGIN,
            secret=secrets.token_bytes(32),
            access=access,
            render=render,
            rescue=True,
        )
    )
    return app


def _serve(app: FastAPI, path: Path, *, rescue: bool, agent: Operator | None = None) -> None:
    if sys.platform != "linux":
        raise RuntimeError("linux_required")
    import fcntl

    # Hold a single-writer lock for the lifetime of the socket. Never unlink
    # a running peer or a non-socket on a failed or duplicated invocation.
    with (path.parent / ".listener").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if path.is_socket() and not path.is_symlink() and path.lstat().st_uid == os.geteuid():
            path.unlink()
        with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
            listener.bind(str(path))
            try:
                os.chown(path, -1, path.parent.stat().st_gid)
                os.chmod(path, 0o660)
                listener.listen(16)
                server = uvicorn.Server(
                    uvicorn.Config(
                        app,
                        access_log=False,
                        proxy_headers=False,
                        log_level="warning",
                        limit_concurrency=16,
                        timeout_keep_alive=3,
                        ws="none",
                    )
                )
                if rescue:
                    timer = threading.Timer(_LIFETIME, lambda: setattr(server, "should_exit", True))
                    timer.daemon = True
                    timer.start()
                stop = threading.Event()
                observer = None
                if not rescue and agent is not None:
                    observer = threading.Thread(
                        target=agent.monitor, args=(stop,), daemon=True, name="sona-service-monitor"
                    )
                    observer.start()
                try:
                    server.run(sockets=[listener])
                finally:
                    stop.set()
                    if observer:
                        observer.join(timeout=15)
            finally:
                path.unlink(missing_ok=True)


def main() -> int:
    parser = argparse.ArgumentParser(description="Sona service controls on private Unix sockets")
    parser.add_argument(
        "--rescue", action="store_true", help="open a ten-minute local recovery session"
    )
    rescue = bool(parser.parse_args().rescue)
    if sys.platform != "linux" or os.geteuid() == 0 or (rescue and not sys.stdout.isatty()):
        return 2
    import grp

    os.umask(0o077)
    os.environ["PGSERVICEFILE"] = "/etc/autplay-control/pg_service.conf"
    directory = _RUN / ("rescue" if rescue else "web")
    group = grp.getgrnam("autplay-rescue" if rescue else "autplay-web-control").gr_gid
    parent = _RUN.lstat()
    if (parent.st_uid, parent.st_gid, parent.st_mode) != (0, 0, stat.S_IFDIR | 0o755):
        return 2
    if not group or directory.lstat().st_gid != group:
        return 2
    for path, mode in ((_STATE, 0o700), (directory, 0o750)):
        info = path.lstat()
        if (
            not stat.S_ISDIR(info.st_mode)
            or info.st_uid != os.geteuid()
            or stat.S_IMODE(info.st_mode) != mode
            or path.resolve(strict=True) != path
        ):
            return 2
    try:
        settings = read_targets()
    except OSError, ValueError, ServiceError:
        return 2
    operator = Operator(_STATE, settings, HostChecks(settings.instance), rescue=rescue)
    if rescue:
        code = secrets.token_urlsafe(24)
        print(f"AdminWeb · {_ORIGIN}{RESCUE_PANEL}/login · {code}", flush=True)
        app = rescue_app(operator, code)
    else:
        app = create_socket_app(operator, settings.instance)
    _serve(app, directory / "control.sock", rescue=rescue, agent=None if rescue else operator)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

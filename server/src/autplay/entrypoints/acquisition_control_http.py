"""Authenticated control page for the operator-owned acquisition spool."""

from __future__ import annotations

from datetime import UTC, datetime
from uuid import UUID, uuid4

from fastapi import APIRouter, Request
from sqlalchemy.exc import DBAPIError
from sqlalchemy.orm import Session, sessionmaker
from starlette.concurrency import run_in_threadpool
from starlette.datastructures import UploadFile
from starlette.responses import HTMLResponse, JSONResponse, RedirectResponse, Response

from autplay.adapters.postgresql.automatic_download_history import automatic_download_history
from autplay.application.acquisition_control import MAX_PLAYLIST_BYTES, AcquisitionControlService
from autplay.application.music_preservation import reports, request_run
from autplay.application.preservation_archive import archive_report, review_version
from autplay.application.preservation_monitor import request_source
from autplay.domain.auth import AccountRole
from autplay.domain.discovery import DiscoveryCandidate, DiscoveryError, ProviderArtistTracks
from autplay.domain.web_admin import AuthenticatedWebSession, WebAdminError
from autplay.entrypoints.admin_web_http import Renderer, WebAdminHttp
from autplay.entrypoints.discovery_admin_http import ManualDiscoveryHttp
from autplay.runtime.web_security import (
    MAX_FORM_BYTES,
    WebCookieProfile,
    WebRequestRejected,
    apply_admin_security_headers,
    decode_request_integrity_token,
    encode_request_integrity_token,
    parse_urlencoded_form,
    require_exact_origin,
)
from autplay.web.presentation import navigation
from autplay.web.preservation import archive_context, archive_text
from autplay.web.renderer import resolve_locale


def _game_error(code: str) -> Response:
    status = {
        "authentication_required": 401,
        "browser_session_rotation_required": 401,
        "csrf_invalid": 403,
        "origin_invalid": 403,
        "forbidden": 403,
        "game_mode_conflict": 409,
        "game_mode_unavailable": 503,
        "acquisition_control_unavailable": 503,
        "game_mode_invalid": 400,
    }
    if code not in status:
        code = "forbidden"
    return apply_admin_security_headers(JSONResponse({"error": code}, status_code=status[code]))


async def _bounded_body(request: Request) -> bytes:
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > MAX_FORM_BYTES:
            raise ValueError("form too large")
        body.extend(chunk)
    return bytes(body)


async def _game_form(request: Request) -> tuple[str, UUID, int]:
    body = await _bounded_body(request)
    fields = {"csrf_token", "operation_id", "action"}
    # The parser requires an exact set. Start has four pairs, stop has three.
    if body.count(b"&") == 3:
        fields.add("minutes")
    form = parse_urlencoded_form(
        request.headers.get("content-type"), body, allowed_fields=frozenset(fields)
    )
    operation = UUID(form["operation_id"])
    if str(operation) != form["operation_id"]:
        raise ValueError("invalid operation id")
    if form["action"] == "resume" and "minutes" not in form:
        return form["csrf_token"], operation, 0
    raw = form.get("minutes", "")
    if (
        form["action"] != "game"
        or not 1 <= len(raw) <= 4
        or not raw.isascii()
        or not raw.isdecimal()
        or not 1 <= int(raw) <= 1440
    ):
        raise ValueError("invalid duration")
    return form["csrf_token"], operation, int(raw)


def create_acquisition_control_router(
    *,
    web: WebAdminHttp,
    acquisition: AcquisitionControlService,
    renderer: Renderer,
    origin: str,
    preservation_sessions: sessionmaker[Session] | None = None,
    discovery_enabled: bool = False,
    discovery: ManualDiscoveryHttp | None = None,
) -> APIRouter:
    cookies = WebCookieProfile.for_origin(origin)
    router = APIRouter(prefix="/admin/acquisition")

    def locale(request: Request) -> str:
        return resolve_locale(
            request.query_params.get("lang"), request.headers.get("accept-language")
        )

    def queued(request: Request, *, action: bool = False) -> Response:
        notice = "action" if action else "submitted"
        target = f"/admin/acquisition?{notice}=1&lang={locale(request)}"
        return apply_admin_security_headers(RedirectResponse(target, status_code=303))

    def page_response(
        request: Request,
        authenticated: AuthenticatedWebSession,
        *,
        notice: str | None = None,
        search_results: tuple[DiscoveryCandidate, ...] = (),
        artist_results: tuple[ProviderArtistTracks, ...] = (),
        search_mode: str | None = None,
    ) -> Response:
        selected = locale(request)
        queues = acquisition.queues(authenticated.actor)
        preservation = None
        archive: dict[str, object] = {}
        history = None
        raw_page = request.query_params.get("history_page", "")
        history_page = (
            max(1, int(raw_page))
            if 0 < len(raw_page) <= 6 and raw_page.isascii() and raw_page.isdecimal()
            else 1
        )
        if preservation_sessions is not None:
            with preservation_sessions() as session:
                preservation = reports(session, authenticated.actor.user_id)
                archive = archive_context(archive_report(session, authenticated.actor.user_id))
                history = automatic_download_history(
                    session, authenticated.actor.user_id, now=datetime.now(UTC), page=history_page
                )
        content = renderer.render(
            "acquisition_control.html",
            locale=selected,
            context={
                "page_title": "Управление загрузкой" if selected == "ru" else "Acquisition",
                "authenticated": True,
                "navigation": navigation(
                    "acquisition", acquisition_enabled=True, discovery_enabled=discovery_enabled
                ),
                "flash": None,
                "development_mode": not cookies.secure,
                "language_url": f"/admin/acquisition?lang={'ru' if selected == 'en' else 'en'}",
                "csrf_token": encode_request_integrity_token(authenticated.csrf),
                "upload_operation_id": str(uuid4()),
                "track_operation_id": str(uuid4()),
                "track_artist": request.query_params.get("track_artist", "")[:200],
                "track_title": request.query_params.get("track_title", "")[:200],
                "group_operation_id": str(uuid4()),
                "search_operation_id": str(uuid4()),
                "artist_search_operation_id": str(uuid4()),
                "selection_operation_id": str(uuid4()),
                "search_results": search_results,
                "artist_results": artist_results,
                "search_mode": search_mode,
                "live": request.query_params.get("live") == "1",
                "discovery_enabled": discovery_enabled,
                "queues": queues,
                "preservation": preservation,
                **archive,
                "history": history,
                "history_page": history_page,
                "scan_operation_id": str(uuid4()),
                "agent_online": acquisition.agent_online(authenticated.actor),
                "agent_sources": acquisition.agent_sources(authenticated.actor),
                "game_mode": acquisition.game_mode(authenticated.actor),
                "action_operation_ids": {
                    str(item.queue_id): {
                        action: str(uuid4())
                        for action in (
                            "run",
                            "pause",
                            "resume",
                            "retry",
                            "retry_not_found",
                            "verify",
                        )
                    }
                    for item in queues
                },
                "configure_operation_ids": {str(item.queue_id): str(uuid4()) for item in queues},
                "notice": notice,
            },
        )
        response = apply_admin_security_headers(HTMLResponse(content))
        if authenticated.rotated_bearer is not None:
            cookies.set_session(response, authenticated.rotated_bearer.decode(), max_age=1800)
        return response

    def authorized(request: Request, csrf: str, operation_id: str) -> AuthenticatedWebSession:
        require_exact_origin(request.scope, origin)
        authenticated = web.authenticate(
            request.cookies.get(cookies.session_name, "").encode(), mutation=True
        )
        web.validate_csrf(
            authenticated.actor, decode_request_integrity_token(csrf), UUID(operation_id)
        )
        return authenticated

    def problem(request: Request, code: str, status: int = 400) -> Response:
        selected = locale(request)
        title = "Загрузка недоступна" if selected == "ru" else "Acquisition unavailable"
        message = (
            "Ошибка запроса. Проверьте очередь перед повтором."
            if selected == "ru"
            else "The request failed. Check the queue before trying again."
        )
        if code.startswith("preservation_"):
            title = "Музыкальный архив" if selected == "ru" else "Music archive"
            message = (
                "Ошибка действия. Обновите архив и проверьте состояние записи."
                if selected == "ru"
                else "This action failed. Refresh the archive and check the status."
            )
        return apply_admin_security_headers(
            HTMLResponse(
                renderer.render(
                    "error.html",
                    locale=selected,
                    context={
                        "page_title": title,
                        "authenticated": False,
                        "navigation": (),
                        "flash": None,
                        "development_mode": not cookies.secure,
                        "language_url": (
                            f"/admin/acquisition?lang={'ru' if selected == 'en' else 'en'}"
                        ),
                        "title": title,
                        "message": message,
                        "error_code": code,
                        "retry_url": "/admin/acquisition" if status != 403 else "/admin/",
                        "retry_label": "nav_acquisition" if status != 403 else "nav_dashboard",
                    },
                ),
                status_code=status,
            )
        )

    @router.get("")
    def page(request: Request) -> Response:
        try:
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode()
            )
            notice = (
                "acquisition_submitted"
                if request.query_params.get("submitted") == "1"
                else "acquisition_action_queued"
                if request.query_params.get("action") == "1"
                else None
            )
            return page_response(request, authenticated, notice=notice)
        except WebAdminError as error:
            if error.code == "authentication_required":
                return apply_admin_security_headers(
                    RedirectResponse(f"/admin/login?lang={locale(request)}", status_code=303)
                )
            return problem(request, error.code, 403)

    @router.get("/game-mode")
    def game_mode(request: Request) -> Response:
        try:
            # A background poll must not rotate the bearer or set a fresh cookie.
            authenticated = web.authenticate_safe_get(
                request.cookies.get(cookies.session_name, "").encode(), head=True
            )
            status = acquisition.game_mode(authenticated.actor)
            return apply_admin_security_headers(JSONResponse(status))
        except WebAdminError as error:
            return _game_error(error.code)
        except DBAPIError, OSError:
            return _game_error("game_mode_unavailable")

    def publish_game_mode(request: Request, csrf: str, operation: UUID, minutes: int) -> Response:
        authenticated = authorized(request, csrf, str(operation))
        status = acquisition.request_game_mode(authenticated.actor, operation, minutes=minutes)
        return apply_admin_security_headers(JSONResponse(status, status_code=202))

    @router.post("/game-mode")
    async def set_game_mode(request: Request) -> Response:
        try:
            require_exact_origin(request.scope, origin)
            csrf, operation, minutes = await _game_form(request)
            return await run_in_threadpool(publish_game_mode, request, csrf, operation, minutes)
        except WebRequestRejected as error:
            return _game_error(
                error.code
                if error.code in {"origin_invalid", "csrf_invalid"}
                else "game_mode_invalid"
            )
        except WebAdminError as error:
            return _game_error(error.code)
        except ValueError:
            return _game_error("game_mode_invalid")
        except DBAPIError, OSError:
            return _game_error("game_mode_unavailable")

    def archive_action(request: Request, action: str, form: dict[str, str]) -> Response:
        actor = authorized(request, form["csrf_token"], form["operation_id"]).actor
        if actor.role != AccountRole.OWNER:
            raise WebAdminError("forbidden")
        if preservation_sessions is None:
            return problem(request, "preservation_unavailable", 503)
        operation = UUID(form["operation_id"])
        with preservation_sessions.begin() as session:
            if action == "scan":
                request_run(session, actor.user_id, operation)
            elif action == "source":
                if not request_source(session, actor.user_id, operation, form["source"]):
                    raise ValueError("unavailable source")
            else:
                decision = form["decision"]
                basis = form["basis"].strip()
                if (
                    decision not in ("confirm", "reject", "remove")
                    or (decision == "remove") != (action == "remove")
                    or (action == "remove" and form["confirm"] != "yes")
                    or not 1 <= len(basis) <= 240
                    or archive_text(basis) != basis
                    or not review_version(
                        session, actor.user_id, form["event"], decision, basis, form["revision"]
                    )
                ):
                    raise ValueError("invalid review or stale revision")
        return apply_admin_security_headers(
            RedirectResponse(
                f"/admin/acquisition?lang={locale(request)}&archive_action={action}#preservation",
                status_code=303,
            )
        )

    @router.post("/preservation/{action}")
    async def preservation(request: Request, action: str) -> Response:
        fields = {
            "scan": set(),
            "source": {"source"},
            "review": {"event", "revision", "decision", "basis"},
            "remove": {"event", "revision", "decision", "basis", "confirm"},
        }
        if action not in fields:
            return problem(request, "preservation_invalid", 404)
        try:
            require_exact_origin(request.scope, origin)
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await _bounded_body(request),
                allowed_fields=frozenset({"csrf_token", "operation_id"} | fields[action]),
            )
            return await run_in_threadpool(archive_action, request, action, form)
        except WebAdminError, WebRequestRejected:
            return problem(request, "preservation_scan_rejected", 403)
        except ValueError, KeyError:
            return problem(request, "preservation_invalid", 409)
        except DBAPIError, OSError:
            return problem(request, "preservation_unavailable", 503)

    @router.post("/upload")
    async def upload(request: Request) -> Response:
        uploaded: UploadFile | None = None
        try:
            require_exact_origin(request.scope, origin)
            form = await request.form(max_files=1, max_fields=5, max_part_size=MAX_PLAYLIST_BYTES)
            if set(form) != {
                "csrf_token",
                "operation_id",
                "playlist",
                "workers",
                "yt_dlp_concurrency",
                "soundcloud_concurrency",
            }:
                raise ValueError("form invalid")
            uploaded = form["playlist"] if isinstance(form["playlist"], UploadFile) else None
            if uploaded is None or not (uploaded.filename or "").casefold().endswith(".txt"):
                raise ValueError("file invalid")
            csrf, operation_id = form["csrf_token"], form["operation_id"]
            raw_workers = form["workers"]
            raw_youtube = form["yt_dlp_concurrency"]
            raw_soundcloud = form["soundcloud_concurrency"]
            if not all(
                isinstance(value, str)
                for value in (csrf, operation_id, raw_workers, raw_youtube, raw_soundcloud)
            ):
                raise ValueError("form invalid")
            assert isinstance(csrf, str) and isinstance(operation_id, str)
            assert isinstance(raw_workers, str)
            assert isinstance(raw_youtube, str) and isinstance(raw_soundcloud, str)
            authenticated = authorized(request, csrf, operation_id)
            payload = await uploaded.read(MAX_PLAYLIST_BYTES + 1)
            acquisition.submit(
                authenticated.actor,
                UUID(operation_id),
                payload,
                workers=int(raw_workers),
                yt_dlp_concurrency=int(raw_youtube),
                soundcloud_concurrency=int(raw_soundcloud),
            )
            return queued(request)
        except ValueError, TypeError, KeyError, WebAdminError:
            return problem(request, "acquisition_input_invalid")
        finally:
            if uploaded is not None:
                await uploaded.close()

    @router.post("/track")
    async def track(request: Request) -> Response:
        try:
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(
                    {
                        "csrf_token",
                        "operation_id",
                        "artist",
                        "title",
                        "workers",
                        "yt_dlp_concurrency",
                        "soundcloud_concurrency",
                    }
                ),
            )
            authenticated = authorized(request, form["csrf_token"], form["operation_id"])
            acquisition.submit_track(
                authenticated.actor,
                UUID(form["operation_id"]),
                artist=form["artist"],
                title=form["title"],
                workers=int(form["workers"]),
                yt_dlp_concurrency=int(form["yt_dlp_concurrency"]),
                soundcloud_concurrency=int(form["soundcloud_concurrency"]),
            )
            return queued(request)
        except ValueError, TypeError, KeyError, WebAdminError:
            return problem(request, "acquisition_input_invalid")

    @router.post("/artist-group")
    async def artist_group(request: Request) -> Response:
        try:
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(
                    {
                        "csrf_token",
                        "operation_id",
                        "artist",
                        "titles",
                        "workers",
                        "yt_dlp_concurrency",
                        "soundcloud_concurrency",
                    }
                ),
            )
            authenticated = authorized(request, form["csrf_token"], form["operation_id"])
            acquisition.submit_artist_group(
                authenticated.actor,
                UUID(form["operation_id"]),
                artist=form["artist"],
                titles=form["titles"],
                workers=int(form["workers"]),
                yt_dlp_concurrency=int(form["yt_dlp_concurrency"]),
                soundcloud_concurrency=int(form["soundcloud_concurrency"]),
            )
            return queued(request)
        except ValueError, TypeError, KeyError, WebAdminError:
            return problem(request, "acquisition_input_invalid")

    @router.post("/search")
    async def search(request: Request) -> Response:
        try:
            if discovery is None:
                raise ValueError("discovery unavailable")
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id", "query"}),
            )
            authenticated = authorized(request, form["csrf_token"], form["operation_id"])
            query = " ".join(form["query"].split())
            if not 1 <= len(query) <= 200:
                raise ValueError("query invalid")
            results = await run_in_threadpool(
                discovery.search, authenticated.actor.user_id, query, limit=20
            )
            return page_response(
                request, authenticated, search_results=results, search_mode="track"
            )
        except ValueError, KeyError, WebAdminError, DiscoveryError:
            return problem(request, "acquisition_search_unavailable")

    @router.post("/artist-search")
    async def artist_search(request: Request) -> Response:
        try:
            if discovery is None:
                raise ValueError("discovery unavailable")
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id", "artist"}),
            )
            authenticated = authorized(request, form["csrf_token"], form["operation_id"])
            artist = " ".join(form["artist"].split())
            if not 1 <= len(artist) <= 200:
                raise ValueError("artist invalid")
            resolved = await run_in_threadpool(
                discovery.resolve_artists, authenticated.actor.user_id, ((artist, 1),)
            )
            exact = tuple(item.provider_artist for item in resolved if item.provider_artist)
            pages = (
                await run_in_threadpool(
                    discovery.preview_artist_tracks,
                    authenticated.actor.user_id,
                    exact,
                    max_tracks_per_artist=25,
                    max_tracks_total=25,
                )
                if exact
                else ()
            )
            return page_response(request, authenticated, artist_results=pages, search_mode="artist")
        except ValueError, KeyError, WebAdminError, DiscoveryError:
            return problem(request, "acquisition_search_unavailable")

    @router.post("/selection")
    async def selection(request: Request) -> Response:
        try:
            require_exact_origin(request.scope, origin)
            form = await request.form(max_files=0, max_fields=30)
            if set(form) != {
                "csrf_token",
                "operation_id",
                "selection",
                "workers",
                "yt_dlp_concurrency",
                "soundcloud_concurrency",
            }:
                raise ValueError("selection form invalid")
            csrf, operation_id = form["csrf_token"], form["operation_id"]
            if not isinstance(csrf, str) or not isinstance(operation_id, str):
                raise ValueError("selection form invalid")
            selected = form.getlist("selection")
            if not 1 <= len(selected) <= 25 or any(
                not isinstance(value, str) for value in selected
            ):
                raise ValueError("selection invalid")
            rows: list[str] = []
            for value in selected:
                assert isinstance(value, str)
                parts = value.split("\t")
                if len(parts) != 2 or any(
                    not 1 <= len(part) <= 200 or any(not char.isprintable() for char in part)
                    for part in parts
                ):
                    raise ValueError("selection invalid")
                rows.append(value)
            authenticated = authorized(request, csrf, operation_id)
            acquisition.submit(
                authenticated.actor,
                UUID(operation_id),
                ("\n".join(rows) + "\n").encode(),
                workers=int(str(form["workers"])),
                yt_dlp_concurrency=int(str(form["yt_dlp_concurrency"])),
                soundcloud_concurrency=int(str(form["soundcloud_concurrency"])),
            )
            return queued(request)
        except ValueError, KeyError, WebAdminError:
            return problem(request, "acquisition_input_invalid")

    @router.post("/{queue_id}/configure")
    async def configure(queue_id: UUID, request: Request) -> Response:
        try:
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset(
                    {
                        "csrf_token",
                        "operation_id",
                        "workers",
                        "yt_dlp_concurrency",
                        "soundcloud_concurrency",
                    }
                ),
            )
            authenticated = authorized(request, form["csrf_token"], form["operation_id"])
            acquisition.configure(
                authenticated.actor,
                UUID(form["operation_id"]),
                queue_id,
                workers=int(form["workers"]),
                yt_dlp_concurrency=int(form["yt_dlp_concurrency"]),
                soundcloud_concurrency=int(form["soundcloud_concurrency"]),
            )
            return queued(request, action=True)
        except ValueError, TypeError, KeyError, WebAdminError:
            return problem(request, "acquisition_action_invalid")

    @router.post("/{queue_id}/{action}")
    async def action(queue_id: UUID, action: str, request: Request) -> Response:
        try:
            form = parse_urlencoded_form(
                request.headers.get("content-type"),
                await request.body(),
                allowed_fields=frozenset({"csrf_token", "operation_id"}),
            )
            authenticated = authorized(request, form["csrf_token"], form["operation_id"])
            acquisition.action(authenticated.actor, UUID(form["operation_id"]), queue_id, action)
            return queued(request, action=True)
        except ValueError, TypeError, KeyError, WebAdminError:
            return problem(request, "acquisition_action_invalid")

    return router

"""Read-only public metadata links for release pages."""

from collections.abc import Callable
from html import escape
from typing import Any
from urllib.parse import urlencode
from uuid import UUID

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import HTMLResponse, JSONResponse

from autplay.application.playlist_shares import (
    MUSIC_SHARE_FORMAT,
    MusicShareBody,
    PlaylistShares,
    SnapshotTooLarge,
)


def create_music_share_router(
    service: PlaylistShares, authenticated: Callable[[Request], None]
) -> APIRouter:
    router = APIRouter(prefix="/music-shares")
    headers = {
        "Referrer-Policy": "no-referrer",
        "X-Robots-Tag": "noindex, nofollow",
        "X-Content-Type-Options": "nosniff",
        "Content-Security-Policy": (
            "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'; base-uri 'none'"
        ),
    }

    @router.post("", dependencies=[Depends(authenticated)])
    def publish(body: MusicShareBody, request: Request) -> dict[str, UUID]:
        try:
            return {"token": service.publish_music(request.state.principal.user_id, body)}
        except SnapshotTooLarge:
            raise HTTPException(413, "Music share is too large") from None

    def snapshot(token: UUID) -> dict[str, Any]:
        document = service.snapshot(token, MUSIC_SHARE_FORMAT)
        if document is None:
            raise HTTPException(404, "Music link not found")
        return document

    @router.get("/{token}/metadata")
    def metadata(token: UUID) -> JSONResponse:
        return JSONResponse({**snapshot(token), "token": str(token)}, headers=headers)

    @router.get("/{token}", response_class=HTMLResponse)
    def preview(token: UUID, request: Request) -> HTMLResponse:
        document = snapshot(token)
        title = escape(document["name"])
        artist = escape(document["artist"] or "")
        web_url = str(request.url.replace(scheme="https", query=""))
        app_url = "autplay://music-share?" + urlencode({"url": web_url})
        multiple_discs = len({track["disc"] or 1 for track in document["tracks"]}) > 1
        rows = []
        for index, track in enumerate(document["tracks"], 1):
            number = track["position"] or str(index)
            if multiple_discs:
                number = f"{track['disc'] or 1}.{number}"
            track_artist = escape(track["artist"] or "")
            rows.append(
                f"<li><span>{escape(number)}</span><div>{escape(track['title'])}"
                + (f"<small>{track_artist}</small>" if track_artist else "")
                + "</div></li>"
            )
        return HTMLResponse(
            '<!doctype html><html lang="ru"><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f"<title>{title} · AutPlay</title>"
            f'<meta property="og:title" content="{title}">'
            f'<meta property="og:description" content="{artist}">'
            "<style>body{margin:0;background:#171820;color:#f6f1e8;font:1rem/1.5 system-ui}"
            "main{max-width:40rem;margin:auto;padding:3rem 1.25rem;overflow-wrap:anywhere}"
            "h1{font-size:clamp(2rem,7vw,3rem);margin:0}p,small,li>span{color:#c9c4cf}"
            "a{display:inline-block;padding:.65rem 1.15rem;border-radius:2rem;color:#171820;"
            "background:#ffd293;font-weight:650;text-decoration:none}"
            "ol{list-style:none;padding:0;margin-top:2rem}li{display:flex;gap:1rem;"
            "padding:.8rem 0;border-top:1px solid #444551}small{display:block}</style>"
            f"<main><h1>{title}</h1><p>{artist}</p>"
            f'<a href="{escape(app_url, quote=True)}">Открыть в AutPlay</a>'
            f"<ol>{''.join(rows)}</ol></main></html>",
            headers=headers,
        )

    return router

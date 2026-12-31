"""YouTube metadata only. Never resolve a video entry, manifest or media URL."""

import json
import os
import re
import time
import unicodedata
from typing import Any
from urllib.parse import urlencode

import requests
from yt_dlp import YoutubeDL
from yt_dlp.globals import plugin_dirs

from .preservation_catalogues import catalogue_date
from .providers._yt_dlp_worker import _options

type Row = dict[str, Any]
_ID = re.compile(r"[A-Za-z0-9_-]{11}")
_INITIAL = re.compile(r"\bytInitialPlayerResponse\s*=\s*")
_CARD_LIMIT = 10
_HTML_LIMIT = 3 * 1024 * 1024


def _metadata(html: str, video: str) -> Row:
    marker = _INITIAL.search(html)
    if not marker:
        return {}
    player, _ = json.JSONDecoder().raw_decode(html, marker.end())
    details = player.get("videoDetails") or {}
    if (
        details.get("videoId") != video
        or details.get("isLiveContent")
        or details.get("isPrivate")
        or player.get("playabilityStatus", {}).get("status") != "OK"
    ):
        return {}
    row: Row = {"object_id": video, "title": details["title"], "channel": details["author"]}
    seconds = str(details.get("lengthSeconds", ""))
    if re.fullmatch(r"[1-9]\d{0,4}", seconds):
        row["duration_ms"] = int(seconds) * 1000
    data = player.get("microformat", {}).get("playerMicroformatRenderer") or {}
    # Do not use relative search dates, generic upload_date or publishDate as an upload.
    for field, key in (("uploadDate", "uploaded_at"), ("publishDate", "published_at")):
        if stamp := catalogue_date(data.get(field)):
            row[key] = stamp
    if "uploaded_at" in row:
        row["upload_basis"] = "playerMicroformatRenderer.uploadDate"
    return row


def _card(session: requests.Session, video: str) -> Row:
    if not _ID.fullmatch(video):
        raise ValueError("invalid_id")
    with session.get(
        "https://www.youtube.com/watch",
        params={"v": video},
        stream=True,
        allow_redirects=False,
        timeout=(4, 7),
    ) as response:
        response.raise_for_status()
        mime = response.headers.get("Content-Type", "").partition(";")[0].strip().lower()
        if response.status_code != 200 or mime != "text/html":
            return {}
        html = response.raw.read(_HTML_LIMIT, decode_content=True)
        return _metadata(html.decode("utf-8", "replace"), video)


def _normal(label: str) -> str:
    return " ".join(unicodedata.normalize("NFKC", label).casefold().split())


def _relevant(label: str, artist: str, title: str) -> bool:
    # Only a prefilter to bound HTML requests. Watcher checks the original credits,
    # edition, identifiers and duration independently.
    name = _normal(label)
    name = re.sub(r"\s*[\[(]official (?:audio|video|music video)[\])]$", "", name)
    return name == _normal(title) or any(
        name == _normal(artist + separator + title) for separator in (" - ", " \u2013 ", " \u2014 ")
    )


def _flat(ydl: Any, query: str) -> list[Row]:
    entries = ydl.extract_info(query, download=False)["entries"]
    return [
        row
        for row in entries[:10]
        if isinstance(row, dict)
        and isinstance(row.get("title"), str)
        and isinstance(row.get("id"), str)
        and _ID.fullmatch(row["id"])
        and row.get("live_status") in (None, "not_live")
    ]


def search(artist: str, title: str) -> list[Row]:
    proxy = None
    if "yt_dlp" in os.environ.get("ACQUISITION_PROXY_PROVIDERS", "").split(","):
        proxy = os.environ.get("ACQUISITION_XRAY_PROXY_URL", "socks5h://127.0.0.1:10808")
    plugin_dirs.value = []
    options = _options(proxy) | dict(
        js_runtimes={},
        extract_flat=True,
        skip_download=True,
        playlistend=10,
        socket_timeout=7,
        retries=0,
        extractor_retries=0,
        enable_file_urls=False,
    )
    query = f"{artist} - {title}"
    with YoutubeDL(options) as ydl:
        user_agent = str(ydl.params["http_headers"]["User-Agent"])
        general = _flat(ydl, f"ytsearch10:{query}")
        # A flat Music entry often has only an ID and a title. Do not copy the
        # requested artist onto it. Read the actual channel from the card.
        time.sleep(1)
        music = _flat(ydl, "https://music.youtube.com/search?" + urlencode({"q": query}) + "#songs")
    results: dict[str, Row] = {}
    for item in general:
        video = item["id"]
        channel = item.get("channel") or item.get("uploader")
        if not channel:
            continue
        row: Row = {"object_id": video, "title": item["title"], "channel": channel}
        seconds = item.get("duration")
        if isinstance(seconds, int | float) and 0 < seconds <= 86400:
            row["duration_ms"] = round(seconds * 1000)
        results.setdefault(video, row)
    cards = dict.fromkeys(
        item["id"] for item in music + general if _relevant(item["title"], artist, title)
    )
    with requests.Session() as session:
        session.trust_env = False
        session.headers.update(
            {
                "Accept": "text/html",
                "Accept-Language": "en-US,en",
                "User-Agent": user_agent,
            }
        )
        if proxy:
            session.proxies["https"] = proxy
        for video in list(cards)[:_CARD_LIMIT]:
            time.sleep(1)
            if info := _card(session, video):
                results[video] = info
    return list(results.values())

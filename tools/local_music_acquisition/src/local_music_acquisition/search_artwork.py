"""Short-lived image handles for interactive results. Locators never leave this process."""

from __future__ import annotations

import hashlib
import ipaddress
import re
import socket
import threading
import time
from collections import OrderedDict
from collections.abc import Mapping
from urllib.parse import parse_qs, urlsplit

import requests

# Only public image endpoints. In particular, do not accept a generic track URL,
# the performer's portrait, an untrusted redirect or an arbitrary signed host.
_PATHS = {
    "hitmo": ("static.hitmos.fm", r"/(?:[A-Za-z0-9_-]+/){1,6}[A-Za-z0-9_-]+\.(?:jpg|jpeg|png)"),
    "zvukofon": ("muz.zvukofon.com", r"/covers?/(?:[A-Za-z0-9_-]+/){1,5}[0-9_]+\.jpg"),
    "morsmusic": ("avatars.musmore.com", r"/get-music-content/[0-9]+/[\w.-]+/[0-9]+x[0-9]+"),
    "lightaudio": ("cover.lightaudio.ru", r"/[0-9a-f]{48,512}(?:\.jpg)?"),
    "soundcloud": ("i1.sndcdn.com", r"/artworks-[A-Za-z0-9_-]+\.jpg"),
    "bandcamp": ("f4.bcbits.com", r"/img/a?[0-9]{1,16}_(?:3|5|7)\.jpg"),
    "jamendo": ("usercontent.jamendo.com", r"/?"),
}
_lock = threading.Lock()
_registry: OrderedDict[tuple[str, str], tuple[float, str]] = OrderedDict()


def _allowed(source: str, url: str) -> bool:
    if source not in _PATHS or not url.isascii() or not url.isprintable() or len(url) > 1600:
        return False
    host, pattern = _PATHS[source]
    try:
        parts = urlsplit(url)
        if (
            parts.scheme != "https"
            or parts.netloc != host
            # Hitmo collection artwork represents the artist, even for a single result.
            or (source == "hitmo" and parts.path.casefold().startswith("/collection/"))
            or parts.fragment
            or not re.fullmatch(pattern, parts.path)
        ):
            return False
        if source not in ("lightaudio", "jamendo"):
            return not parts.query
        values = parse_qs(
            parts.query, strict_parsing=True, keep_blank_values=True, max_num_fields=8
        )
        if source == "jamendo":
            return (
                values.get("type") in (["album"], ["track"])
                and values.keys() <= {"type", "id", "trackid", "width"}
                and ("id" in values or "trackid" in values)
                and all(len(v) == 1 and v[0].isdigit() for k, v in values.items() if k != "type")
            )
        return values.keys() <= {"size", "quality", "sign", "c_uniq_tag", "type", "p"} and all(
            len(v) == 1 and re.fullmatch(r"[a-zA-Z0-9_.,=+:/-]{1,350}", v[0])
            for v in values.values()
        )
    except ValueError:
        return False


def register(source: str, value: object) -> str | None:
    if not isinstance(value, str) or not _allowed(source, value):
        return None
    ref = hashlib.sha256(f"{source}\0{value}".encode()).hexdigest()
    now = time.monotonic()
    with _lock:
        _registry[source, ref] = now + 1800, value
        _registry.move_to_end((source, ref))
        while len(_registry) > 4096 or next(iter(_registry.values()))[0] <= now:
            _registry.popitem(last=False)
    return ref


def fetch_cover(source: str, ref: str, env: Mapping[str, str]) -> bytes | None:
    with _lock:
        entry = _registry.get((source, ref))
    if not entry or entry[0] <= time.monotonic():
        return None
    url = entry[1]
    deadline = time.monotonic() + 4
    with requests.Session() as client:
        client.trust_env = False
        if source in env.get("ACQUISITION_PROXY_PROVIDERS", "").split(","):
            from .xray import proxy_address

            proxy = env.get("ACQUISITION_XRAY_PROXY_URL", "socks5h://127.0.0.1:10808")
            proxy_address(proxy)
            client.proxies["https"] = proxy
        else:
            ips = socket.getaddrinfo(_PATHS[source][0], 443, type=socket.SOCK_STREAM)
            if not ips or any(not ipaddress.ip_address(i[4][0]).is_global for i in ips):
                return None
        with client.get(
            url,
            stream=True,
            allow_redirects=False,
            timeout=(2, 3),
            headers={"Accept": "image/jpeg,image/png", "Accept-Encoding": "identity"},
        ) as response:
            if response.status_code != 200 or response.headers.get("Content-Type", "").split(";")[
                0
            ].lower() not in ("image/jpeg", "image/png"):
                return None
            if response.headers.get("Content-Encoding", "identity") != "identity":
                return None
            body = bytearray()
            for chunk in response.iter_content(32768):
                if time.monotonic() > deadline or len(body) + len(chunk) > 524288:
                    return None
                body.extend(chunk)
            if body.startswith((b"\xff\xd8\xff", b"\x89PNG\r\n\x1a\n")):
                return bytes(body)
    return None

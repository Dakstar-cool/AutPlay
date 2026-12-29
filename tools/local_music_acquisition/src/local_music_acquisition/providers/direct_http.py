"""Opt-in direct HTTP providers for material the operator is authorized to acquire."""

from __future__ import annotations

import hashlib
import tempfile
import time
from pathlib import Path
from urllib.parse import urlencode

import requests

from ..acquisition_policy import track_review_reasons
from ..audio_validation import audio_duration
from ..http_identity import USER_AGENT
from ..models import AcquiredArtifact, PlaylistItem, ProviderFailure, ProviderMiss
from ..recording import RecordingMismatch, check_recording, check_tags
from ..source_metadata import native_metadata
from ._direct_search import ORIGINS, DetailPage, Result, SearchPage, safe_url
from ._transfer_deadline import TransferDeadline
from .base import HTTP_SOURCES
from .hitmo import _looks_like_audio, _publish_exclusive

_PAGE_LIMIT = 2 * 1024 * 1024
_REDIRECTS = {301, 302, 303, 307, 308}


class DirectHttpProvider:
    requires_rights_confirmation = True
    requires_proxy = False
    max_parallelism = 1

    def __init__(
        self,
        name: str,
        *,
        rights_confirmed: bool = False,
        max_bytes: int = 200 * 1024 * 1024,
        timeout_seconds: float = 45,
    ):
        if (
            name not in HTTP_SOURCES
            or not 1 <= max_bytes <= 1024**3
            or not 1 <= timeout_seconds <= 180
        ):
            raise ValueError("invalid_http_source")
        self.name = name
        self._confirmed = rights_confirmed is True
        self.max_bytes = max_bytes
        self.timeout = timeout_seconds
        self.origin = ORIGINS[name]

    def _request(
        self,
        client: requests.Session,
        url: str,
        deadline: float,
        *,
        form: dict[str, str] | None = None,
        audio: bool = False,
    ) -> requests.Response:
        if not self._confirmed:
            raise ProviderFailure(self.name, "rights_confirmation_required")
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ProviderFailure(self.name, "timeout")
        response = client.request(
            "POST" if form is not None else "GET",
            url,
            data=form,
            headers={
                "Accept": (
                    "audio/mpeg,audio/mp4,application/octet-stream"
                    if audio and self.name == "zvyki"
                    else "audio/mpeg,application/octet-stream"
                    if audio
                    else "text/html"
                )
            },
            timeout=(min(9.1, remaining), min(15, remaining)),
            stream=True,
            allow_redirects=False,
        )
        if response.status_code in {200, *_REDIRECTS}:
            return response
        response.close()
        if response.status_code in {401, 403, 451}:
            raise ProviderFailure(self.name, "access_denied")
        if response.status_code == 429:
            raise ProviderFailure(self.name, "rate_limited")
        if response.status_code in {404, 410} and audio:
            raise ProviderMiss(self.name, "source_unavailable")
        raise ProviderFailure(self.name, "endpoint_unavailable")

    def _page(
        self,
        client: requests.Session,
        url: str,
        deadline: float,
        *,
        form: dict[str, str] | None = None,
        kind: str = "search",
    ) -> str:
        for _ in range(3):
            with self._request(client, url, deadline, form=form) as response:
                if response.status_code in _REDIRECTS:
                    redirect = safe_url(self.name, response.headers.get("Location", ""), kind=kind)
                    if not redirect:
                        raise ProviderFailure(self.name, "redirect_rejected")
                    if response.status_code not in {307, 308}:
                        form = None
                    url = redirect
                    continue
                mime = response.headers.get("Content-Type", "").split(";")[0].strip().lower()
                if mime not in {"text/html", "application/xhtml+xml"}:
                    raise ProviderFailure(self.name, "invalid_search_content")
                data = bytearray()
                for chunk in response.iter_content(64 * 1024):
                    if time.monotonic() > deadline:
                        raise ProviderFailure(self.name, "timeout")
                    data.extend(chunk)
                    if len(data) > _PAGE_LIMIT:
                        raise ProviderFailure(self.name, "response_too_large")
                return data.decode("utf-8", "replace")
        raise ProviderFailure(self.name, "redirect_limit")

    def _search(self, client: requests.Session, item: PlaylistItem, deadline: float) -> Result:
        query = " ".join(f"{item.artist} {item.title}".split())
        if not item.artist.strip() or not item.title.strip() or len(query) > 1000:
            raise ProviderMiss(self.name, "exact_match_not_found")
        return self.search_page(client, query, deadline).select(item)

    def search_page(self, client: requests.Session, query: str, deadline: float) -> SearchPage:
        """Return the public results page without following any recording links."""
        if self.name == "zvyki":
            html = self._page(
                client, self.origin + "/api/search?" + urlencode({"q": query}), deadline
            )
        elif self.name == "lightaudio":
            html = self._page(client, self.origin + "/?" + urlencode({"mp3": query}), deadline)
        elif self.name == "morsmusic":
            html = self._page(client, self.origin + "/search", deadline, form={"q": query})
        else:
            # Read the public form, not the home page's chart, before posting the search.
            home = SearchPage(self.name)
            home.feed(self._page(client, self.origin + "/", deadline))
            home.close()
            if not home.query_field:
                raise ProviderFailure(self.name, "search_form_missing")
            html = self._page(
                client, self.origin + "/music", deadline, form={home.query_field: query}
            )
        page = SearchPage(self.name)
        page.feed(html)
        page.close()
        if not page.rows and not page.empty:
            raise ProviderFailure(self.name, "search_layout_unknown")
        return page

    def _attachment(self, client: requests.Session, selected: Result, deadline: float) -> str:
        href = selected.href
        if self.name == "zvyki":
            detail = safe_url(self.name, href, kind="detail")
            if not detail:
                raise ProviderFailure(self.name, "detail_url_rejected")
            page = DetailPage(selected)
            page.feed(self._page(client, detail, deadline, kind="detail"))
            page.close()
            if len(page.links) != 1:
                raise ProviderMiss(self.name, "original_download_unavailable")
            href = page.links[0]
        attachment = safe_url(self.name, href, kind="audio")
        if not attachment:
            raise ProviderFailure(self.name, "attachment_url_rejected")
        return attachment

    def _transfer(
        self, client: requests.Session, url: str, target: Path, deadline: float
    ) -> tuple[str, str]:
        delegated = False
        for _ in range(3):
            with self._request(client, url, deadline, audio=True) as response:
                if response.status_code in _REDIRECTS:
                    if delegated:
                        raise ProviderFailure(self.name, "redirect_rejected")
                    location = response.headers.get("Location", "")
                    redirect = safe_url(self.name, location, kind="audio")
                    if not redirect:
                        redirect = safe_url(self.name, location, kind="attachment_redirect")
                        delegated = True
                    if not redirect:
                        raise ProviderFailure(self.name, "redirect_rejected")
                    url = redirect
                    continue
                mime = response.headers.get("Content-Type", "").split(";")[0].strip().lower()
                m4a = self.name == "zvyki" and mime in {"audio/mp4", "audio/x-m4a"}
                if not m4a and mime not in {"audio/mpeg", "audio/mp3", "application/octet-stream"}:
                    raise ProviderMiss(self.name, "source_format_unsupported")
                size = response.headers.get("Content-Length")
                if size is not None and (
                    not size.isdecimal() or len(size) > 12 or not 0 < int(size) <= self.max_bytes
                ):
                    raise ProviderFailure(self.name, "attachment_size_invalid")
                digest = hashlib.sha256()
                count = 0
                transfer = TransferDeadline(deadline)
                with target.open("xb") as writer:
                    for part in response.iter_content(64 * 1024):
                        transfer.charge(len(part))
                        count += len(part)
                        if count > self.max_bytes:
                            raise ProviderFailure(self.name, "attachment_size_invalid")
                        if time.monotonic() > transfer.deadline:
                            raise ProviderFailure(self.name, "timeout")
                        writer.write(part)
                        digest.update(part)
                if not count or (size is not None and count != int(size)):
                    raise ProviderFailure(self.name, "incomplete_attachment")
                with target.open("rb") as media:
                    prefix = media.read(12)
                mp4 = prefix[4:8] == b"ftyp" and prefix[8:12] in {
                    b"M4A ",
                    b"isom",
                    b"mp42",
                    b"mp41",
                }
                if m4a or mp4:
                    if not mp4 or not (
                        m4a or (self.name == "zvyki" and mime == "application/octet-stream")
                    ):
                        raise ProviderMiss(self.name, "source_format_unsupported")
                    return digest.hexdigest(), ".m4a"
                if not (
                    prefix.startswith(b"ID3")
                    or (len(prefix) >= 2 and prefix[0] == 255 and prefix[1] & 224 == 224)
                ):
                    raise ProviderMiss(self.name, "source_format_unsupported")
                return digest.hexdigest(), ".mp3"
        raise ProviderFailure(self.name, "redirect_limit")

    def acquire(self, item: PlaylistItem, output_directory: Path) -> AcquiredArtifact:
        if not self._confirmed:
            raise ProviderFailure(self.name, "rights_confirmation_required")
        deadline = time.monotonic() + self.timeout
        try:
            with requests.Session() as client:
                client.trust_env = False
                client.headers.update({"User-Agent": USER_AGENT, "Accept-Encoding": "identity"})
                selected = self._search(client, item, deadline)
                if track_review_reasons(
                    selected.seconds,
                    item.title,
                    item.album,
                    reference=item.expected_duration_seconds,
                ):
                    raise ProviderMiss(self.name, "exact_match_not_found")
                url = self._attachment(client, selected, deadline)
                with tempfile.TemporaryDirectory(
                    dir=output_directory, prefix=".http-"
                ) as directory:
                    path = Path(directory) / "track.mp3"
                    digest, extension = self._transfer(client, url, path, deadline)
                    if extension == ".m4a":
                        path = path.rename(path.with_suffix(extension))
                    elif not _looks_like_audio(path):
                        raise ProviderMiss(self.name, "source_format_unsupported")
                    duration = audio_duration(path, expected_seconds=selected.seconds)
                    if abs(duration - selected.seconds) > 2:
                        raise ProviderMiss(self.name, "reference_duration_mismatch")
                    check_tags(path, item.artist, item.title)
                    check_recording(
                        path, duration, item.expected_duration_seconds, full_decode=True
                    )
                    _publish_exclusive(path, output_directory, digest + extension)
        except (ProviderMiss, ProviderFailure):
            raise
        except RecordingMismatch as error:
            raise ProviderMiss(self.name, str(error)) from None
        except requests.Timeout:
            raise ProviderFailure(self.name, "timeout") from None
        except requests.RequestException:
            raise ProviderFailure(self.name, "network_unavailable") from None
        except (ValueError, OSError, RuntimeError, AssertionError):
            raise ProviderFailure(self.name, "invalid_provider_result") from None
        return AcquiredArtifact(
            self.name,
            "sha256:" + digest[:12],
            identity_version="direct-http-v1",
            expected_duration_seconds=selected.seconds,
            source_metadata=native_metadata(
                self.name, "sha256:" + digest, {"artist": selected.artist, "title": selected.title}
            ),
        )

"""Independent metadata adapters. Feed position is a rank only for actual charts."""

from __future__ import annotations

import base64
import json
import os
import re
from collections.abc import Iterator, Mapping
from dataclasses import dataclass, field, replace
from datetime import date, timedelta
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlencode, urlsplit
from uuid import UUID

from autplay.adapters.public_charts import chart_tracks
from autplay.adapters.release_source_http import ReleaseHttp, ReleaseSourceError
from autplay.domain.music_discovery import source_title
from autplay.domain.popular_releases import (
    PUBLIC_CHARTS,
    RELEASE_SOURCES,
    ReleasePolicy,
    ReleaseSignal,
    ReleaseTrack,
    merge_tracks,
    precise_date,
    same_recording,
)


def items(document: dict[str, Any], key: str) -> list[dict[str, Any]]:
    value = document.get(key)
    if not isinstance(value, list) or any(not isinstance(row, dict) for row in value):
        raise ReleaseSourceError("schema_invalid")
    return value


def number(value: object, multiplier: int = 1) -> int | None:
    if isinstance(value, bool):
        return None
    try:
        result = int(str(value)) * multiplier
        return result if 0 < result <= 3_600_000 else None
    except ValueError, OverflowError:
        return None


def mbid(value: object) -> str | None:
    try:
        return str(UUID(str(value)))
    except ValueError:
        return None


def isrcs(value: object) -> tuple[str, ...]:
    rows = value if isinstance(value, list) else [value]
    return tuple(
        sorted(
            {
                row.upper()
                for row in rows
                if isinstance(row, str) and re.fullmatch(r"[A-Za-z]{2}[A-Za-z0-9]{3}\d{7}", row)
            }
        )
    )


def credit(rows: object) -> str:
    if not isinstance(rows, list):
        return ""
    return "".join(
        str(row.get("name") or row.get("artist", {}).get("name") or "")
        + str(row.get("joinphrase") or "")
        for row in rows
        if isinstance(row, dict)
    ).strip()


@dataclass(frozen=True, repr=False)
class ReleaseCredentials:
    lastfm_key: str = ""
    spotify_client_id: str = ""
    spotify_client_secret: str = ""
    chartmetric_refresh_token: str = ""
    errors: Mapping[str, str] = field(default_factory=dict)

    @classmethod
    def from_environment(
        cls,
        environment: Mapping[str, str] | None = None,
        *,
        strict: bool = True,
    ) -> ReleaseCredentials:
        env = os.environ if environment is None else environment
        errors: dict[str, str] = {}

        def read(name: str) -> str:
            key = "AUTPLAY_RELEASE_" + name
            path, value = env.get(key + "_FILE"), env.get(key, "")
            if path and value:
                raise ValueError("release_secret_ambiguous")
            if path:
                with Path(path).open("rb") as stream:
                    raw = stream.read(8193)
                if len(raw) > 8192:
                    raise ValueError("release_secret_invalid")
                value = raw.decode().strip()
            if len(value) > 8192 or any(not char.isprintable() for char in value):
                raise ValueError("release_secret_invalid")
            return value

        def source_secret(source: str, name: str) -> str:
            try:
                return read(name)
            except OSError, ValueError, UnicodeError:
                if strict:
                    raise
                errors[source] = "credential_configuration_invalid"
                return ""

        return cls(
            source_secret("lastfm", "LASTFM_API_KEY"),
            source_secret("spotify", "SPOTIFY_CLIENT_ID"),
            source_secret("spotify", "SPOTIFY_CLIENT_SECRET"),
            source_secret("chartmetric", "CHARTMETRIC_REFRESH_TOKEN"),
            errors,
        )


@dataclass
class ReleaseScan:
    tracks: list[ReleaseTrack] = field(default_factory=list)
    sources: dict[str, dict[str, Any]] = field(default_factory=dict)


def youtube_recording_links(document: dict[str, Any]) -> tuple[str, ...]:
    """Accept active Recording-to-URL links for independently admitted YouTube audio."""
    ids: set[str] = set()
    for relation in items(document, "relations"):
        if (
            relation.get("type-id") != "7e41ef12-a124-4324-afdb-fdbae687a89c"
            or relation.get("target-type") != "url"
            or relation.get("ended")
        ):
            continue
        target = relation.get("url")
        resource = target.get("resource") if isinstance(target, dict) else None
        if not isinstance(resource, str):
            continue
        try:
            url = urlsplit(resource)
            if (
                url.scheme not in {"https", "http"}
                or url.username is not None
                or url.password is not None
                or url.port is not None
                or url.fragment
            ):
                continue
        except ValueError:
            continue
        try:
            if url.hostname == "youtu.be":
                candidates = [url.path.removeprefix("/")]
            elif (
                url.hostname in {"www.youtube.com", "youtube.com", "music.youtube.com"}
                and url.path == "/watch"
            ):
                candidates = parse_qs(url.query, max_num_fields=20).get("v", [])
            else:
                continue
        except ValueError:
            continue
        if len(candidates) == 1 and re.fullmatch(r"[A-Za-z0-9_-]{11}", candidates[0]):
            ids.add(candidates[0])
    return tuple(sorted(ids))[:25]


class _ExpansionCooldown(ReleaseSourceError):
    """MusicBrainz requested a delay while expanding a ListenBrainz release."""


class PopularReleaseSources:
    def __init__(
        self,
        http: ReleaseHttp,
        policy: ReleasePolicy,
        credentials: ReleaseCredentials | None = None,
    ) -> None:
        self.http, self.policy = http, policy
        self.credentials = credentials or ReleaseCredentials()

    def get(self, base: str, **params: object) -> dict[str, Any]:
        return self.http.json(base + ("?" + urlencode(params) if params else ""))

    def scan(self, today: date) -> ReleaseScan:
        result = ReleaseScan()
        musicbrainz_cooldown: str | None = None
        for source in RELEASE_SOURCES:
            if source not in self.policy.sources:
                result.sources[source] = {"state": "disabled", "observed": 0}
                continue
            if source == "musicbrainz" and musicbrainz_cooldown is not None:
                # The weekly feed already observed Retry-After on the same host.
                continue
            before = len(result.tracks)
            try:
                if source in self.credentials.errors:
                    raise ReleaseSourceError(self.credentials.errors[source])
                if source in PUBLIC_CHARTS:
                    chart = getattr(self.http, "chart", None)
                    if chart is None:
                        raise ReleaseSourceError("endpoint_unavailable")
                    result.tracks.extend(
                        chart_tracks(source, chart(source), self.policy.source_limit)
                    )
                else:
                    reader = getattr(self, source)
                    for track in reader(today):
                        result.tracks.append(track)
                count = len(result.tracks) - before
                result.sources[source] = {"state": "ok" if count else "empty", "observed": count}
            except ReleaseSourceError as error:
                count = len(result.tracks) - before
                failed = source
                if isinstance(error, _ExpansionCooldown):
                    result.sources[source] = {"state": "partial", "observed": count}
                    failed, count = "musicbrainz", 0
                if failed == "musicbrainz" and error.code in {
                    "rate_limited",
                    "temporarily_unavailable",
                }:
                    musicbrainz_cooldown = error.code
                result.sources[failed] = {
                    "state": "partial" if count else error.code,
                    "observed": count,
                    "error": error.code,
                    "retry_after": error.retry_after,
                }
            except ValueError, KeyError, TypeError, AttributeError:
                result.sources[source] = {
                    "state": "partial" if len(result.tracks) > before else "schema_invalid",
                    "error": "schema_invalid",
                    "observed": len(result.tracks) - before,
                }
        result.tracks = merge_tracks(result.tracks)
        enriched, attempted = [], 0
        enrichment_error = musicbrainz_cooldown
        for track in result.tracks:
            # Never look up obvious old/future chart entries or unranked catalogue bulk.
            released = track.first_released_on or track.released_on
            recent = released is None or (
                today - timedelta(days=self.policy.days - 1) <= released <= today
            )
            if (
                track.score > 0
                and recent
                and not track.ambiguous
                and not track.verified_youtube_ids
                and attempted < self.policy.enrichment_limit
                and "musicbrainz" in self.policy.sources
                and enrichment_error is None
            ):
                attempted += 1
                try:
                    if (
                        track.recording_mbid is None
                        or track.first_released_on is None
                        or track.duration_ms is None
                    ):
                        verified = self.verify_recording(track)
                        if verified:
                            [track] = merge_tracks([track, verified])
                    if track.recording_mbid and self.policy.reason(track, today) == "eligible":
                        track = self.verify_source_recording(track)
                except ReleaseSourceError as error:
                    enrichment_error = error.code
                    if error.code in {"rate_limited", "temporarily_unavailable"}:
                        source_status = result.sources["musicbrainz"]
                        source_status.update(
                            error=error.code,
                            retry_after=error.retry_after,
                            state="partial" if source_status["observed"] else error.code,
                        )
                except ValueError, KeyError, TypeError, AttributeError:
                    enrichment_error = "schema_invalid"
            enriched.append(track)
        result.sources["date_enrichment"] = {
            "state": enrichment_error or "ok",
            "attempted": attempted,
        }
        result.tracks = merge_tracks(enriched)
        return result

    def apple(self, today: date) -> Iterator[ReleaseTrack]:
        del today
        feed_limit = next(value for value in (10, 25, 50, 100) if value >= self.policy.source_limit)
        for country in self.policy.countries:
            doc = self.get(
                f"https://rss.marketingtools.apple.com/api/v2/{country}/music/"
                f"most-played/{feed_limit}/songs.json"
            )
            for rank, row in enumerate(
                items(doc["feed"], "results")[: self.policy.source_limit], 1
            ):
                yield ReleaseTrack(
                    row["artistName"],
                    row["name"],
                    "apple:" + str(row["id"]),
                    (ReleaseSignal("apple", "apple", country, rank),),
                    released_on=precise_date(row.get("releaseDate")),
                )

    def deezer(self, today: date) -> Iterator[ReleaseTrack]:
        del today
        doc = self.get("https://api.deezer.com/chart/0/tracks", limit=self.policy.source_limit)
        for rank, row in enumerate(items(doc, "data"), 1):
            identity = str(row["id"])
            if not identity.isascii() or not identity.isdigit():
                raise ReleaseSourceError("schema_invalid")
            detail = self.get("https://api.deezer.com/track/" + identity)
            if "error" in detail:
                raise ReleaseSourceError("endpoint_unavailable")
            yield ReleaseTrack(
                detail["artist"]["name"],
                detail["title"],
                "deezer:" + identity,
                (ReleaseSignal("deezer", "deezer", rank=rank),),
                released_on=precise_date(detail.get("release_date")),
                duration_ms=number(detail.get("duration"), 1000),
                isrcs=isrcs(detail.get("isrc")),
                explicit=detail.get("explicit_lyrics")
                if isinstance(detail.get("explicit_lyrics"), bool)
                else None,
            )

    def _mb_recording(self, row: dict[str, Any]) -> ReleaseTrack:
        identity = mbid(row["id"])
        if identity is None:
            raise ReleaseSourceError("schema_invalid")
        title = source_title(row["title"], None, row.get("disambiguation"))
        if not title:
            raise ReleaseSourceError("recording_edition_ambiguous")
        return ReleaseTrack(
            credit(row.get("artist-credit")),
            title,
            "musicbrainz:" + identity,
            (ReleaseSignal("musicbrainz", "musicbrainz"),),
            first_released_on=precise_date(row.get("first-release-date")),
            duration_ms=number(row.get("length")),
            recording_mbid=identity,
            isrcs=isrcs(row.get("isrcs")),
        )

    def musicbrainz(self, today: date) -> Iterator[ReleaseTrack]:
        start = today - timedelta(days=self.policy.days - 1)
        doc = self.get(
            "https://musicbrainz.org/ws/2/recording/",
            fmt="json",
            query=f"firstreleasedate:[{start} TO {today}]",
            limit=self.policy.source_limit,
            offset=0,
        )
        for row in items(doc, "recordings"):
            yield self._mb_recording(row)

    def verify_recording(self, track: ReleaseTrack) -> ReleaseTrack | None:
        def escaped(value: str) -> str:
            return value.replace("\\", "\\\\").replace('"', '\\"')

        if track.recording_mbid:
            query = "rid:" + track.recording_mbid
        elif track.isrcs:
            query = " OR ".join("isrc:" + code for code in track.isrcs)
        else:
            query = f'recording:"{escaped(track.title)}" AND artist:"{escaped(track.artist)}"'
        doc = self.get("https://musicbrainz.org/ws/2/recording/", fmt="json", query=query, limit=25)
        # A truncated answer cannot establish a unique recording.
        if int(doc.get("count", 0)) > 25:
            return None
        matches = [
            candidate
            for row in items(doc, "recordings")
            if same_recording(track, candidate := self._mb_recording(row))
        ]
        return matches[0] if len(matches) == 1 else None

    def verify_source_recording(self, track: ReleaseTrack) -> ReleaseTrack:
        document = self.get(
            f"https://musicbrainz.org/ws/2/recording/{track.recording_mbid}",
            inc="url-rels+artist-credits+isrcs",
            fmt="json",
        )
        if mbid(document.get("id")) != track.recording_mbid or not same_recording(
            track, self._mb_recording(document)
        ):
            return track
        return replace(track, verified_youtube_ids=youtube_recording_links(document))

    def listenbrainz(self, today: date) -> Iterator[ReleaseTrack]:
        chart = self.get(
            "https://api.listenbrainz.org/1/stats/sitewide/recordings",
            range="week",
            count=self.policy.source_limit,
        )
        for rank, row in enumerate(
            items(chart["payload"], "recordings")[: self.policy.source_limit], 1
        ):
            identity = mbid(row.get("recording_mbid"))
            yield ReleaseTrack(
                row["artist_name"],
                row["track_name"],
                "listenbrainz:" + (identity or str(rank)),
                (ReleaseSignal("listenbrainz", "listenbrainz", rank=rank),),
                recording_mbid=identity,
            )
        remaining = self.policy.source_limit
        inspected: set[str] = set()
        if "musicbrainz" not in self.policy.sources:
            return
        # The month-wide feed can exceed 4 MiB. Walk bounded weekly windows, newest first.
        for offset in range(0, self.policy.days, 7):
            if remaining <= 0 or len(inspected) >= 10:
                return
            doc = self.get(
                "https://api.listenbrainz.org/1/explore/fresh-releases/",
                release_date=str(today - timedelta(days=offset)),
                days=min(7, self.policy.days - offset),
                past="true",
                future="false",
            )
            releases = sorted(
                items(doc["payload"], "releases"),
                key=lambda row: str(row.get("release_date", "")),
                reverse=True,
            )
            for release in releases:
                if remaining <= 0 or len(inspected) >= 10:
                    return
                identity = mbid(release.get("release_mbid"))
                if not identity or identity in inspected:
                    continue
                inspected.add(identity)
                try:
                    detail = self.get(
                        "https://musicbrainz.org/ws/2/release/" + identity,
                        inc="recordings+artist-credits",
                        fmt="json",
                    )
                except ReleaseSourceError as error:
                    if error.code not in {"rate_limited", "temporarily_unavailable"}:
                        raise
                    raise _ExpansionCooldown(error.code, retry_after=error.retry_after) from error
                for medium in items(detail, "media"):
                    for row in items(medium, "tracks"):
                        if remaining <= 0:
                            return
                        recording = self._mb_recording(
                            {
                                **row["recording"],
                                "artist-credit": row.get("artist-credit")
                                or row["recording"].get("artist-credit")
                                or detail.get("artist-credit"),
                            }
                        )
                        yield replace(
                            recording,
                            artist=credit(row.get("artist-credit")) or recording.artist,
                            released_on=precise_date(release.get("release_date")),
                            signals=(ReleaseSignal("listenbrainz", "listenbrainz"),),
                        )
                        remaining -= 1

    def lastfm(self, today: date) -> Iterator[ReleaseTrack]:
        del today
        if not self.credentials.lastfm_key:
            raise ReleaseSourceError("missing_credentials")
        doc = self.get(
            "https://ws.audioscrobbler.com/2.0/",
            method="chart.getTopTracks",
            api_key=self.credentials.lastfm_key,
            format="json",
            limit=self.policy.source_limit,
        )
        if "error" in doc:
            raise ReleaseSourceError("rate_limited" if doc["error"] == 29 else "access_denied")
        for rank, row in enumerate(items(doc["tracks"], "track"), 1):
            yield ReleaseTrack(
                row["artist"]["name"],
                row["name"],
                "lastfm:" + str(rank),
                (ReleaseSignal("lastfm", "lastfm", rank=rank),),
                duration_ms=number(row.get("duration"), 1000),
                recording_mbid=mbid(row.get("mbid")),
            )

    def spotify(self, today: date) -> Iterator[ReleaseTrack]:
        credentials = self.credentials
        if not credentials.spotify_client_id or not credentials.spotify_client_secret:
            raise ReleaseSourceError("missing_credentials")
        encoded = base64.b64encode(
            f"{credentials.spotify_client_id}:{credentials.spotify_client_secret}".encode()
        ).decode()
        token = self.http.json(
            "https://accounts.spotify.com/api/token",
            headers={"Authorization": "Basic " + encoded},
            body=b"grant_type=client_credentials",
            content_type="application/x-www-form-urlencoded",
        )["access_token"]
        headers = {"Authorization": "Bearer " + token}

        def get(path: str, **params: object) -> dict[str, Any]:
            return self.http.json(
                "https://api.spotify.com/v1/" + path + "?" + urlencode(params), headers=headers
            )

        albums = []
        if self.policy.spotify_artist_ids:
            for artist in self.policy.spotify_artist_ids:
                albums.extend(
                    items(
                        get(
                            f"artists/{artist}/albums",
                            include_groups="album,single",
                            market=self.policy.countries[0].upper(),
                            limit=min(50, self.policy.source_limit),
                        ),
                        "items",
                    )
                )
        else:
            doc = get("browse/new-releases", limit=min(50, self.policy.source_limit))
            albums = items(doc["albums"], "items")
        remaining, seen = self.policy.source_limit, set()
        for album in albums:
            identity, released = str(album["id"]), precise_date(album.get("release_date"))
            if (
                identity in seen
                or not released
                or remaining <= 0
                or not today - timedelta(days=self.policy.days - 1) <= released <= today
            ):
                continue
            if not re.fullmatch(r"[A-Za-z0-9]{22}", identity):
                raise ReleaseSourceError("schema_invalid")
            seen.add(identity)
            detail = get("albums/" + identity, market=self.policy.countries[0].upper())
            for row in items(detail["tracks"], "items")[:remaining]:
                yield ReleaseTrack(
                    ", ".join(artist["name"] for artist in items(row, "artists")),
                    row["name"],
                    "spotify:" + str(row["id"]),
                    (ReleaseSignal("spotify", "spotify"),),
                    released_on=released,
                    duration_ms=number(row.get("duration_ms")),
                    isrcs=isrcs(row.get("external_ids", {}).get("isrc")),
                    explicit=row.get("explicit") if isinstance(row.get("explicit"), bool) else None,
                )
                remaining -= 1

    def chartmetric(self, today: date) -> Iterator[ReleaseTrack]:
        del today
        if not self.credentials.chartmetric_refresh_token:
            raise ReleaseSourceError("missing_credentials")
        token = self.http.json(
            "https://api.chartmetric.com/api/token",
            body=json.dumps({"refreshtoken": self.credentials.chartmetric_refresh_token}).encode(),
        )["token"]
        for country in self.policy.countries:
            doc = self.http.json(
                "https://api.chartmetric.com/api/charts/applemusic/tracks?"
                + urlencode(
                    {"type": "top", "country_code": country.upper(), "latest": "true", "offset": 0}
                ),
                headers={"Authorization": "Bearer " + token},
            )
            for row in items(doc["obj"], "data")[: self.policy.source_limit]:
                artists = row["artist_names"]
                if not isinstance(artists, list) or any(not isinstance(a, str) for a in artists):
                    raise ReleaseSourceError("schema_invalid")
                yield ReleaseTrack(
                    ", ".join(artists),
                    row["name"],
                    "chartmetric:" + str(row["id"]),
                    (ReleaseSignal("chartmetric", "apple", country, number(row.get("rank"))),),
                    # added_at and peak_date describe the chart, not the recording's release.
                    isrcs=isrcs(row.get("isrc")),
                )

"""Verify additional edition positions for existing recordings from one public document."""

import json
from collections import Counter
from datetime import date
from typing import Any
from uuid import UUID

from autplay.adapters.postgresql.confirmed_edition import _consistent_artist_names
from autplay.adapters.public_track_metadata import MusicBrainzMetadataProvider, PublicMetadataHttp
from autplay.application.release_track_credits import canonical_mbid
from autplay.domain.artist_release_rules import reissue_label
from autplay.domain.popular_releases import precise_date
from autplay.domain.track_metadata import MetadataCandidate
from autplay.ports.track_metadata import MetadataProviderError

# The provider checks the whole tracklist for each position. Bound that work
# before hydration and never truncate a list that could contain a duplicate.
_MAX_TRACKS = 100
_MAX_BYTES = 2 * 1024 * 1024


class _Edition(PublicMetadataHttp):
    def __init__(self, doc: dict[str, Any]) -> None:
        self.doc = doc

    def json(self, url: str, *, post: bytes | None = None) -> dict[str, Any]:
        return self.doc


def _positions(doc: dict[str, Any]) -> list[tuple[int, dict[str, Any]]]:
    media = doc.get("media")
    if not isinstance(media, list) or not 1 <= len(media) <= _MAX_TRACKS:
        return []
    count = doc.get("medium-count", len(media))
    if type(count) is not int or count != len(media):
        return []
    discs: set[int] = set()
    rows: list[tuple[int, dict[str, Any]]] = []
    for medium in media:
        if not isinstance(medium, dict):
            return []
        disc, tracks = medium.get("position"), medium.get("tracks")
        if type(disc) is not int or not 1 <= disc <= 1000 or disc in discs:
            return []
        discs.add(disc)
        if not isinstance(tracks, list) or not 1 <= len(tracks) <= _MAX_TRACKS - len(rows):
            return []
        count = medium.get("track-count", len(tracks))
        offset = medium.get("track-offset", 0)
        if type(count) is not int or count != len(tracks) or type(offset) is not int or offset:
            return []
        for track in tracks:
            if not isinstance(track, dict) or not isinstance(track.get("recording"), dict):
                return []
            rows.append((disc, track))
    return rows


def _credited(members: tuple[dict[str, str], ...], artist: UUID) -> bool:
    ids = {canonical_mbid(member["mbid"]) for member in members}
    return (
        None not in ids
        and len(ids) == len(members)
        and all(value.isprintable() for member in members for value in member.values())
        and any(member["mbid"] == str(artist) and member["role"] == "PRIMARY" for member in members)
    )


def edition_snapshots(
    doc: dict[str, Any], artist: UUID, release: UUID, day: date
) -> dict[UUID, dict[str, Any]]:
    """Return project_edition snapshots by recording MBID. Invalid evidence yields no match.

    The caller checks the release window and Vault ownership. Reusing an older
    recording on a new album is legitimate and grants no acquisition authority.
    """
    if not isinstance(doc, dict):
        return {}
    group = doc.get("release-group")
    if (
        not isinstance(group, dict)
        or not release.int
        or doc.get("id") != str(release)
        or doc.get("status") != "Official"
        or precise_date(doc.get("date")) != day
        or not canonical_mbid(group.get("id"))
        or group.get("primary-type") not in ("Album", "EP", "Single")
        or group.get("secondary-types") != []
        or group.get("secondary-type-ids", []) != []
        or reissue_label(
            doc.get("title"),
            doc.get("disambiguation"),
            group.get("title"),
            group.get("disambiguation"),
        )
    ):
        return {}
    first = precise_date(group.get("first-release-date"))
    if first is None or not 0 <= (day - first).days <= 6:
        return {}
    rows = _positions(doc)
    if not rows:
        return {}
    try:
        if len(json.dumps(doc, ensure_ascii=False, allow_nan=False).encode()) > _MAX_BYTES:
            return {}
    except ValueError, TypeError, RecursionError:
        return {}

    # Count before filtering by credit or duration. An invalid sibling must
    # never turn a repeated recording, track ID or disc position into a match.
    tracks = Counter(canonical_mbid(t.get("id")) for _, t in rows)
    recordings = Counter(canonical_mbid(t["recording"].get("id")) for _, t in rows)
    slots = Counter((disc, t["position"]) for disc, t in rows if type(t.get("position")) is int)
    provider = MusicBrainzMetadataProvider(_Edition(doc))
    result: dict[UUID, dict[str, Any]] = {}
    for disc, track in rows:
        recording = track["recording"]
        mbid = canonical_mbid(recording.get("id"))
        track_id = canonical_mbid(track.get("id"))
        position = track.get("position")
        if (
            mbid is None
            or recordings[mbid] != 1
            or track_id is None
            or tracks[track_id] != 1
            or type(position) is not int
            or slots[disc, position] != 1
            or recording.get("video", False) is not False
            or reissue_label(
                track.get("title"),
                track.get("disambiguation"),
                recording.get("title"),
                recording.get("disambiguation"),
            )
        ):
            continue
        seed = MetadataCandidate(
            f"{mbid}:{release}",
            {"mb_recording_id": str(mbid), "mb_release_id": str(release)},
            None,
            100,
            f"musicbrainz:release:{release}",
        )
        try:
            item = provider.release(seed, release_track_mbid=str(track_id))
        except MetadataProviderError:
            continue
        fields = item.fields
        if (
            not item.release_hydrated
            or item.release_position_ambiguous
            or item.mb_release_track_id != str(track_id)
            or not item.duration_ms
            or not fields.get("album")
            or not fields.get("album_artist")
            or not fields.get("title")
            or not fields.get("artist")
            or fields.get("release_date") != day.isoformat()
            or fields.get("mb_release_group_id") != group["id"]
            or fields.get("disc_number") != disc
            or fields.get("track_number") != position
            or not all(
                _credited(m, artist)
                for m in (
                    item.release_members,
                    item.track_members,
                    item.recording_members,
                )
            )
        ):
            continue
        snapshot = {
            "fields": fields,
            "release_track": item.mb_release_track_id,
            "type": item.release_primary_type,
            "status": item.release_status,
            "recording_members": list(item.recording_members),
            "track_members": list(item.track_members),
            "release_members": list(item.release_members),
            "duration_ms": item.duration_ms,
        }
        if _consistent_artist_names(snapshot):
            result[mbid] = snapshot
    return result

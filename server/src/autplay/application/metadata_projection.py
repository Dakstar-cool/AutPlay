"""The additive v1 sync payload shared by bootstrap and incremental publication."""

from typing import Any

from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.domain.qa167 import projected_qa167
from autplay.domain.track_metadata import (
    AUDIO_MOOD_VERSION,
    album_group_document,
    normalized,
    parse_album_group,
)


def coherent_album_group(document: dict[str, Any]) -> dict[str, object] | None:
    """Publish membership only when effective description still names that edition."""
    raw = document.get("album_group_v1")
    if raw is None:
        return None
    try:
        group = parse_album_group(raw)
    except ValueError, TypeError:
        return None
    fields, provenance = document.get("fields", {}), document.get("provenance", {})
    for field, expected in (("album", group.title), ("album_artist", group.album_artist)):
        if expected is None:
            continue
        if (
            field == "album_artist"
            and (provenance.get(field) or {}).get("source") == "USER"
            and fields.get(field) is None
        ):
            continue
        actual = fields.get(field)
        if not isinstance(actual, str) or normalized(actual) != normalized(expected):
            return None
    if group.provider == "MUSICBRAINZ":
        if fields.get("mb_release_id") != group.release_id:
            return None
    elif fields.get("mb_release_id"):
        # Native membership cannot contradict embedded or selected MB edition evidence.
        return None
    result = album_group_document(group)
    if (provenance.get("album_artist") or {}).get("source") == "USER":
        result["album_artist"] = fields.get("album_artist")
    for field in ("release_date", "track_number", "disc_number"):
        if (provenance.get(field) or {}).get("source") == "USER":
            result[field] = fields.get(field)
        elif (
            field == "release_date"
            and isinstance(fields.get(field), str)
            and isinstance(result[field], str)
        ):
            actual_date, edition_date = str(fields[field]), str(result[field])
            if not (actual_date.startswith(edition_date) or edition_date.startswith(actual_date)):
                return None
            result[field] = actual_date
        elif fields.get(field) is not None and fields[field] != result[field]:
            return None
    return result


def coherent_performance(document: dict[str, Any]) -> dict[str, object] | None:
    link = document.get("musicbrainz_performance_v1")
    if (
        isinstance(link, dict)
        and isinstance(recording_id := link.get("recording_id"), str)
        and recording_id
        and recording_id == document.get("fields", {}).get("mb_recording_id")
    ):
        return link
    return None


def moods_locked(document: dict[str, Any]) -> bool:
    """A user edit, including an explicit clear, overrides all automatic mood sources."""
    proof = document.get("provenance", {}).get("moods", {})
    return bool(proof.get("locked") or proof.get("source") == "USER")


def metadata_view(row: TrackMetadataRow) -> dict[str, Any]:
    qa167 = projected_qa167(row.document)
    performance = coherent_performance(row.document)
    fields = row.document.get("fields", {})
    inferred = None
    if (
        not fields.get("moods")
        and AUDIO_MOOD_VERSION not in (row.document.get("withdrawn_mood_versions") or ())
        and not moods_locked(row.document)
    ):
        labels = (
            list(row.document.get("audio_moods_v1") or [])
            if row.document.get("audio_mood_version") == AUDIO_MOOD_VERSION
            else []
        )
        native = row.document.get("acquisition_evidence") or {}
        identities = {
            "acousticbrainz": fields.get("mb_recording_id"),
            "mtg_jamendo": native.get("source_id")
            if str(native.get("provider", "")).casefold() == "jamendo"
            else None,
        }
        for source, identity in identities.items():
            entry = (row.document.get("catalogue_moods_v1") or {}).get(source)
            if (
                identity
                and entry
                and entry.get("id") == identity
                and entry.get("version") == AUDIO_MOOD_VERSION
            ):
                labels.extend(entry["labels"])
        discovery = (row.document.get("catalogue_moods_v1") or {}).get("mtg_jamendo_audio")
        if (
            discovery
            and discovery.get("version") == AUDIO_MOOD_VERSION
            and discovery["id"].partition(":")[0] == row.document.get("audio_variant_id")
        ):
            labels.extend(discovery["labels"])
        inferred = sorted(set(labels))
    if inferred:
        fields = {**fields, "moods": inferred}
    return {
        "revision": row.revision,
        "state": row.state,
        "error_code": row.error_code,
        "fields": fields,
        **({"qa167_v1": qa167} if qa167 is not None else {}),
        **(
            {"audio_moods_v1": inferred, "audio_mood_version": AUDIO_MOOD_VERSION}
            if inferred
            else {}
        ),
        "provenance": row.document.get("provenance", {}),
        "artwork_sha256": row.artwork_sha256,
        **({"loudness_v1": row.document["loudness_v1"]} if row.document.get("loudness_v1") else {}),
        **(
            {"playback_window_v1": row.document["playback_window_v1"]}
            if row.document.get("playback_window_v1")
            else {}
        ),
        "artwork_source": row.document.get("artwork_source"),
        **(
            {"catalog_artist_image_v1": row.document["catalog_artist_image_v1"]}
            if row.document.get("catalog_artist_image_v1")
            else {}
        ),
        "candidates": row.candidates,
        "updated_at": row.updated_at.isoformat(),
        "album_group_v1": coherent_album_group(row.document),
        **({"musicbrainz_performance_v1": performance} if performance else {}),
    }

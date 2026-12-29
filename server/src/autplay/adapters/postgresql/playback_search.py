"""Search the owner's library and the operator-published streaming catalog."""

from __future__ import annotations

import base64
import binascii
import json
from collections.abc import Sequence
from uuid import UUID, uuid5

from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.shared_catalog import (
    OWNER_AUDIO,
    PUBLIC_ARTIST,
    PUBLIC_LABEL_JOIN,
    PUBLIC_TITLE,
    PUBLISHED_AUDIO,
    ensure_catalog_refs,
)
from autplay.adapters.postgresql.stage_credits import CATALOG_MEMBERS
from autplay.domain.artist_credits import recording_credit, single_stage_credit
from autplay.domain.auth import Principal
from autplay.domain.library import LibraryCommandError
from autplay.domain.music_search import MusicSearchKind, validate_music_search
from autplay.domain.track_names import search_label, strip_title_notices, track_names

_PUBLISHED_DETAILS = f"""
    SELECT p.*, r.title, r.version_text, a.display_name AS artist, v.duration_ms,
    {CATALOG_MEMBERS} AS members
    FROM ({PUBLISHED_AUDIO}) p
    JOIN catalog.recording r USING (recording_id)
    JOIN catalog.artist_credit a USING (artist_credit_id)
    JOIN vault.audio_variant v USING (audio_variant_id)
"""


def _literal(label: str) -> str:
    return label.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


def _searchable(expression: str, parameter: str = "needle", *, pair: bool = False) -> str:
    punctuation = "\u2019\u2018\u2010\u2011\u2013\u2014"
    folded = f"translate(normalize({expression}, NFKC), '{punctuation}', chr(39)||chr(39)||'----')"
    spaced = rf"regexp_replace({folded}, '\s+', ' ', 'g')"
    if pair:
        spaced = f"replace(replace({spaced}, ' - ', ' '), ' + ', ' ')"
    return (
        f"regexp_replace({spaced}, "
        r"'\m25\s*([/-]|\s)\s*17\M', '25/17', 'g') ILIKE :" + parameter
    )


_RELEASES = """
        FROM catalog.release_track rt
        JOIN catalog.medium m USING (medium_id)
        JOIN catalog.release rel USING (release_id)
        WHERE rt.recording_id=p.recording_id AND rt.deleted_at IS NULL
          AND m.deleted_at IS NULL AND rel.deleted_at IS NULL
"""


def _pair(artist: str, name: str, parameter: str = "pair_needle") -> str:
    # Keep punctuation within words. Only a space-delimited dash or plus separates fields.
    def joined(left: str, right: str) -> str:
        return _searchable(f"({left} || ' ' || {right})", parameter, pair=True)

    return f"({joined(artist, name)} OR {joined(name, artist)})"


def _release_join(pairs: bool) -> str:
    # Look up only releases of this published recording. A recording on several
    # releases must still occupy a single place in the keyset.
    match = _searchable("rel.title")
    exact = _searchable("rel.title", "exact")
    if pairs:
        match += " OR " + _pair(PUBLIC_ARTIST, "rel.title")
        exact += " OR " + _pair(PUBLIC_ARTIST, "rel.title", "pair_exact")
    return f"""
        LEFT JOIN LATERAL (
            SELECT rel.title {_RELEASES} AND ({match})
            ORDER BY ({exact}) DESC NULLS LAST, rel.release_id LIMIT 1
        ) matched_release ON true
    """


def _all_rank(pairs: bool) -> str:
    # Keep the existing 0..4 cursor domain. Reserve space on the first page
    # for exact titles even when a popular artist matches hundreds of tracks.
    title = "concat_ws(' ',title,nullif(version_text,''))"
    song = _searchable(title, "exact")
    album = _searchable("album", "exact")
    if pairs:
        song += " OR " + _pair("artist", title, "pair_exact")
        album += " OR " + _pair("artist", "album", "pair_exact")
    return f"""CASE WHEN {song} THEN 0 WHEN {album} THEN 1
                    WHEN {_searchable("artist", "exact")} THEN 2
                    WHEN source_rank=0 THEN 3 ELSE 4 END"""


def _read_cursor(cursor: str | None) -> tuple[int, int, str, UUID]:
    if cursor is None:
        return -1, 0, "", UUID(int=0)
    try:
        parts = json.loads(base64.urlsafe_b64decode(cursor + "=" * (-len(cursor) % 4)))
        rank, age, title, identity = parts
        if not (
            isinstance(parts, list)
            and type(rank) is int
            and 0 <= rank <= 4
            and type(age) is int
            and -(2**63) <= age < 2**63
            and isinstance(title, str)
            and len(title) <= 96
            and "\x00" not in title
            and isinstance(identity, str)
        ):
            raise ValueError
        return rank, age, title, UUID(identity)
    except ValueError, TypeError, binascii.Error:
        raise LibraryCommandError("cursor_invalid") from None


def search_playback_page(
    session: Session,
    principal: Principal,
    query: str,
    limit: int,
    kind: MusicSearchKind,
    cursor: str | None = None,
) -> tuple[list[dict[str, object]], str | None]:
    query, kind = validate_music_search(query, limit, kind)
    rank, age, label, after_id = _read_cursor(cursor)
    fields = {
        MusicSearchKind.TRACK: ("title",),
        MusicSearchKind.ARTIST: ("artist",),
        MusicSearchKind.ALBUM: ("album",),
        MusicSearchKind.ALL: ("title", "artist", "album"),
    }[kind]
    own_match = " OR ".join(_searchable(field) for field in fields)
    if "title" in fields:
        original = _searchable("original_label")
        spaced = _searchable("replace(original_label, '_', ' ')")
        own_match += (
            f" OR (title IS NOT NULL AND original_label IS NOT NULL AND ({original} OR {spaced}))"
        )
    full_title = f"concat_ws(' ',{PUBLIC_TITLE},nullif(r.version_text,''))"
    display_title = _searchable(full_title)
    title = f"({display_title} OR {_searchable('r.title')})"
    artist = _searchable(PUBLIC_ARTIST)
    alias = single_stage_credit(query) if "artist" in fields else None
    if "artist" in fields:
        if alias and search_label(alias.stage) != search_label(query):
            own_match += " OR " + _searchable("artist", "stage_needle")
            artist = f"({artist} OR {_searchable(PUBLIC_ARTIST, 'stage_needle')})"
        members = f"""EXISTS (SELECT FROM catalog.artist_credit_name n
            JOIN catalog.artist ar USING(artist_id)
            WHERE ar.deleted_at IS NULL AND n.artist_credit_id=r.artist_credit_id
              AND ({_searchable("ar.name")} OR {_searchable("n.credited_name")}
                OR (ar.identity_status='ACTIVE' AND EXISTS (
                  SELECT FROM catalog.artist_credit_name other WHERE other.artist_id=n.artist_id
                    AND {_searchable("other.credited_name")}))))"""
        artist = f"({artist} OR {members})"
        own_match += (
            f" OR EXISTS (SELECT FROM catalog.recording r "
            f"WHERE r.recording_id=owner_tracks.direct_id AND {members})"
        )
    normalized = search_label(query)
    exact = _literal(normalized)
    pair_exact = _literal(normalized.replace(" - ", " ").replace(" + ", " "))
    release_join = ""
    catalog_album = "NULL::text"
    sort_rank = "source_rank"
    if kind == MusicSearchKind.ALL:
        pairs = " " in pair_exact
        release_join = _release_join(pairs)
        catalog_album = "matched_release.title"
        catalog_match = f"{title} OR {artist} OR {catalog_album} IS NOT NULL"
        if pairs:
            own_match += " OR " + _pair("artist", "title") + " OR " + _pair("artist", "album")
            catalog_match += " OR " + _pair(PUBLIC_ARTIST, full_title)
        sort_rank = _all_rank(pairs)
    else:
        catalog_match = {
            MusicSearchKind.TRACK: title,
            MusicSearchKind.ARTIST: artist,
            MusicSearchKind.ALBUM: f"EXISTS (SELECT {_RELEASES} AND {_searchable('rel.title')})",
        }[kind]
    rows = (
        session.execute(
            text(f"""
        WITH owner_tracks AS (
            SELECT l.library_entry_id AS id, u.user_track_ref_id AS ref,
                   u.recording_id AS direct_id,
                   l.source, l.availability_status, l.row_version, l.added_at,
                   coalesce((m.document->'fields') ? 'title',false) AS has_title,
                   coalesce((m.document->'fields') ? 'artist',false) AS has_artist,
                   (NOT coalesce((m.document->'fields') ? 'title',false) OR
                    (m.document->'provenance'->'title'->>'source'
                        IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND m.document->'provenance'->'title'->>'locked' IS DISTINCT FROM 'true')
                   ) AS clean_display_title,
                   CASE WHEN u.raw_title ~*
                   '[.](mp3|flac|m4a|aac|ogg|oga|opus|wav|aif|aiff|alac|wma|aifc)$'
                          OR m.document->'provenance'->'title'->>'normalization_version'
                          LIKE 'display-%'
                          OR (NOT coalesce((m.document->'fields') ? 'title',false)
                              AND (strpos(u.raw_title,'_')>0
                              OR strpos(u.raw_title,'|')>0 OR strpos(u.raw_title,'(')>0
                                   OR strpos(u.raw_title,'[')>0 OR u.raw_title ~ ' [-\u2013—] '))
                        THEN u.raw_title END AS original_label,
                   CASE WHEN (m.document->'fields') ? 'title' THEN m.document->'fields'->>'title'
                        ELSE u.raw_title END AS title,
                   CASE WHEN (m.document->'fields') ? 'artist' THEN m.document->'fields'->>'artist'
                        ELSE u.raw_artist END AS artist,
                   CASE WHEN (m.document->'fields') ? 'album' THEN m.document->'fields'->>'album'
                        ELSE u.raw_album END AS album, u.raw_duration_ms
            FROM library.library_entry l JOIN library.user_track_ref u USING(user_track_ref_id)
            LEFT JOIN library.track_metadata m USING(user_track_ref_id)
            WHERE l.user_id=:owner AND u.user_id=:owner AND l.removed_at IS NULL
              AND u.deleted_at IS NULL
        ), matching AS MATERIALIZED (SELECT * FROM owner_tracks WHERE {own_match}),
        resolved AS (
            SELECT m.*,coalesce(m.direct_id,a.recording_id) AS recording_id
            FROM matching m
            LEFT JOIN playlist.imported_track_reference i
                ON i.user_track_ref_id=m.ref AND m.direct_id IS NULL
            LEFT JOIN LATERAL (
                SELECT recording_id FROM ({OWNER_AUDIO}) playable
                WHERE playable.user_id=:owner AND playable.recording_id=i.source_recording_id
                LIMIT 1
            ) a ON i.source_recording_id IS NOT NULL
        ), owned AS MATERIALIZED (
            -- Match all labels first. Collapse confirmed aliases before pagination and keep
            -- distinct unresolved refs, including different editions with identical labels.
            SELECT DISTINCT ON (recording_id, CASE WHEN recording_id IS NULL THEN id END) *
            FROM resolved
            ORDER BY recording_id, CASE WHEN recording_id IS NULL THEN id END,
                     (availability_status='VAULT') DESC,direct_id NULLS LAST,added_at DESC,id
        ),
        candidates AS (
            SELECT o.id,o.ref,o.recording_id,o.source,o.availability_status,o.row_version,
                   o.title,o.artist,o.album,
                   coalesce(v.duration_ms,o.raw_duration_ms) AS duration_ms,
                   CASE o.availability_status WHEN 'VAULT' THEN 0 WHEN 'LOCAL' THEN 1 ELSE 2 END
                       AS source_rank,
                   -(extract(epoch FROM o.added_at)*1000000)::bigint AS sort_age,
                   ''::text AS sort_title, o.has_title, o.has_artist, o.original_label,
                   NULL::text AS version_text, o.clean_display_title
            FROM owned o LEFT JOIN vault.recording_canonical_variant cv USING(recording_id)
            LEFT JOIN vault.audio_variant v USING(audio_variant_id)
            UNION ALL
            SELECT p.external_reference_id,NULL::uuid,p.recording_id,'SERVER_CATALOG','VAULT',1,
                   {PUBLIC_TITLE},{PUBLIC_ARTIST},{catalog_album},v.duration_ms,
                   CASE WHEN lower(r.title)=lower(:query) THEN 3 ELSE 4 END, 0, left(r.title,96),
                   label.page_key IS NOT NULL OR r.identity_status<>'PROVISIONAL',
                   label.page_key IS NOT NULL OR r.identity_status<>'PROVISIONAL',
                   r.title, r.version_text, r.identity_status='PROVISIONAL'
            FROM ({PUBLISHED_AUDIO}) p JOIN catalog.recording r USING(recording_id)
            JOIN catalog.artist_credit a USING(artist_credit_id)
            {PUBLIC_LABEL_JOIN}
            {release_join}
            JOIN vault.audio_variant v USING(audio_variant_id)
            WHERE ({catalog_match})
              AND NOT EXISTS (SELECT FROM owned o WHERE o.availability_status='VAULT'
                              AND o.recording_id=p.recording_id)
              AND NOT EXISTS (SELECT FROM owned o
                  JOIN library.user_track_ref_external_reference link
                    ON link.user_track_ref_id=o.ref
                  WHERE link.external_reference_id=p.external_reference_id
                    AND link.relation_role='PRIMARY_SOURCE')
        ), hits AS (SELECT *, {sort_rank} AS sort_rank FROM candidates)
        SELECT page.*, CASE WHEN page.ref IS NULL THEN {CATALOG_MEMBERS} END AS members
        FROM (SELECT * FROM hits
            WHERE (sort_rank,sort_age,sort_title COLLATE "C",id) > (:rank,:age,:label,:after_id)
            ORDER BY sort_rank,sort_age,sort_title COLLATE "C",id LIMIT :limit) page
        LEFT JOIN catalog.recording r ON r.recording_id=page.recording_id AND page.ref IS NULL
        ORDER BY page.sort_rank,page.sort_age,page.sort_title COLLATE "C",page.id
    """),
            {
                "owner": principal.user_id,
                "needle": f"%{exact}%",
                "exact": exact,
                "pair_needle": f"%{pair_exact}%",
                "pair_exact": pair_exact,
                "stage_needle": f"%{_literal(search_label(alias.stage))}%" if alias else None,
                "query": query,
                "limit": limit + 1,
                "rank": rank,
                "age": age,
                "label": label,
                "after_id": after_id,
            },
        )
        .mappings()
        .all()
    )
    results = []
    for row in rows[:limit]:
        identity = row["id"]
        ref = row["ref"] or uuid5(principal.user_id, f"autplay-server-catalog:{identity}")
        result = {
            k: row[k]
            for k in (
                "source",
                "availability_status",
                "row_version",
                "title",
                "artist",
                "duration_ms",
            )
        }
        public = row["ref"] is None
        if kind == MusicSearchKind.ALL and row["album"]:
            result["album"] = row["album"]
        fallback_title, fallback_artist = track_names(
            row["title"] if public and row["has_title"] else row["original_label"] or row["title"],
            row["artist"],
            filename=not (public and row["has_title"]),
            catalog=recording_credit(row["members"]),
            move_featured=public or not (row["has_title"] or row["has_artist"]),
        )
        if public or not row["has_title"]:
            result["title"] = fallback_title
        if public or not row["has_artist"]:
            result["artist"] = fallback_artist
        if row["version_text"]:
            result["title"] = f"{result['title']} {row['version_text']}"
        if row["clean_display_title"] and isinstance(result["title"], str):
            result["title"] = strip_title_notices(result["title"], display_only=True)
        result["library_entry_id" if row["ref"] else "catalog_id"] = str(identity)
        result["user_track_ref_id"] = str(ref)
        result["recording_id"] = str(row["recording_id"]) if row["recording_id"] else None
        results.append(result)
    next_cursor = None
    if len(rows) > limit:
        last = rows[limit - 1]
        key = [last["sort_rank"], last["sort_age"], last["sort_title"], str(last["id"])]
        next_cursor = (
            base64.urlsafe_b64encode(json.dumps(key, ensure_ascii=False).encode())
            .decode()
            .rstrip("=")
        )
    return results, next_cursor


def search_playback(
    session: Session, principal: Principal, query: str, limit: int, kind: MusicSearchKind
) -> list[dict[str, object]]:
    return search_playback_page(session, principal, query, limit, kind)[0]


def prepare_room_playback(
    session: Session, principal: Principal, recording_id: UUID
) -> dict[str, object] | None:
    from autplay.application.sync import _acquire_sync_owner_publish_lock

    _acquire_sync_owner_publish_lock(session, principal.user_id)
    pick = (
        session.execute(
            text(f"""
            {_PUBLISHED_DETAILS} WHERE p.recording_id=:recording
            ORDER BY p.external_reference_id LIMIT 1
        """),
            {"recording": recording_id},
        )
        .mappings()
        .first()
    )
    if pick is None:
        return None
    ref = ensure_catalog_refs(session, principal.user_id, [pick])[0]
    available = session.scalar(
        text("""
            SELECT EXISTS (SELECT FROM library.user_track_ref
                 WHERE user_track_ref_id=:ref AND user_id=:owner AND deleted_at IS NULL)
        """),
        {"ref": ref, "owner": principal.user_id},
    )
    if not available:
        return None
    return {
        "user_track_ref_id": str(ref),
        "recording_id": str(recording_id),
        "title": pick["title"],
        "artist": pick["artist"],
        "duration_ms": pick["duration_ms"],
    }


def prepare_playback(session: Session, owner: UUID, publications: Sequence[UUID]) -> list[str]:
    from autplay.application.sync import _acquire_sync_owner_publish_lock

    _acquire_sync_owner_publish_lock(session, owner)
    picks = (
        session.execute(
            text(f"""
        {_PUBLISHED_DETAILS} WHERE p.external_reference_id=ANY(:ids)
    """),
            {"ids": list(publications)},
        )
        .mappings()
        .all()
    )
    refs = ensure_catalog_refs(session, owner, picks) if picks else []
    return (
        list(
            session.scalars(
                text("""
        SELECT user_track_ref_id::text FROM library.user_track_ref
        WHERE user_id=:owner AND deleted_at IS NULL AND user_track_ref_id=ANY(:ids)
    """),
                {"owner": owner, "ids": refs},
            )
        )
        if refs
        else []
    )

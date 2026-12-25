"""Durable playlist requests consumed by the operator's verified catalog publisher."""

import hashlib
import json
import re
import subprocess
from collections.abc import Callable, Collection, Iterable
from typing import Any, Protocol
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import UserTrackRefRow
from autplay.adapters.postgresql.shared_catalog import OWNER_AUDIO, PUBLISHED_AUDIO
from autplay.adapters.postgresql.stage_credits import CATALOG_MEMBERS
from autplay.application.job_worker import JobExecutionContext
from autplay.application.shared_acquisition import AgentRecording, SharedAcquisition
from autplay.domain.auth import Principal
from autplay.domain.featured_artists import primary_credit
from autplay.domain.import_identity import normalize_text
from autplay.domain.jobs import JobKey, JobLease, JsonValue, RetryableJobError, TerminalJobError
from autplay.domain.music_variations import cover_evidence
from autplay.ports.jobs import EnqueueJob

PLAYLIST_TRACK = JobKey("music.playlist.track", 1)
PLAYLIST_ARTIST = JobKey("music.playlist.artist", 1)
PLAYLIST_PLAN = JobKey("music.playlist.plan", 1)
COLLECTION_TRACK = JobKey("music.collection.track", 1)
FAVORITES_PLAN = JobKey("music.favorites.plan", 1)
FAVORITES_ARTIST = JobKey("music.favorites.artist", 1)
ARTIST_LIMIT = 5


def enqueue_playlist_track(
    session: Session, owner: UUID, playlist: UUID, ref_id: UUID, *, complete: bool
) -> None:
    ref = session.get(UserTrackRefRow, ref_id)
    if ref is None or ref.user_id != owner:
        return
    scope = f"playlist-vault:{playlist}"
    repo = PostgresJobRepository(session)
    repo.enqueue(
        EnqueueJob(
            key=PLAYLIST_TRACK,
            user_id=owner,
            priority=3,
            payload={"playlist": str(playlist), "ref": str(ref_id)},
            idempotency_scope=scope,
            idempotency_key=f"track:{ref_id}",
        )
    )
    if complete:
        repo.enqueue(
            EnqueueJob(
                key=PLAYLIST_PLAN,
                user_id=owner,
                priority=4,
                payload={"playlist": str(playlist)},
                idempotency_scope=scope,
                idempotency_key="plan",
            )
        )


def enqueue_collection_tracks(
    session: Session, owner: UUID, import_job: UUID, *, artist_playlist: bool = False
) -> None:
    """Queue distinct named tracks eligible for the title-based fallback."""
    session.execute(
        text("""
            INSERT INTO jobs.job (job_type,schema_version,user_id,priority,
                                  idempotency_scope,idempotency_key,payload)
            SELECT DISTINCT :kind,:version,u.user_id,2,
                   'collection-vault:'||u.user_id::text,u.user_track_ref_id::text,
                   jsonb_build_object('ref',u.user_track_ref_id)
            FROM importing.import_entry e
            JOIN importing.import_job j USING(import_job_id)
            JOIN library.user_track_ref u USING(user_track_ref_id)
            WHERE e.import_job_id=:import_job AND j.user_id=:owner AND u.user_id=:owner
              AND u.deleted_at IS NULL AND nullif(btrim(u.raw_title),'') IS NOT NULL
              AND nullif(btrim(u.raw_artist),'') IS NOT NULL
              AND (NOT :artist_playlist OR nullif(e.raw_payload->'fields'->>'version','') IS NULL)
            ON CONFLICT (idempotency_scope,idempotency_key)
                WHERE idempotency_key IS NOT NULL DO NOTHING
        """),
        {
            "kind": COLLECTION_TRACK.job_type,
            "version": COLLECTION_TRACK.schema_version,
            "artist_playlist": artist_playlist,
            "owner": owner,
            "import_job": import_job,
        },
    )


def enqueue_favorites_plan(session: Session, owner: UUID, import_job: UUID) -> None:
    PostgresJobRepository(session).enqueue(
        EnqueueJob(
            key=FAVORITES_PLAN,
            user_id=owner,
            priority=4,
            payload={"import_job": str(import_job)},
            idempotency_scope=f"favorites-vault:{import_job}",
            idempotency_key="plan",
        )
    )


def catalog_match(
    session: Session,
    artist: str,
    title: str,
    duration: int | None = None,
    *,
    owner: UUID | None = None,
) -> UUID | None:
    """Match a single authorized edition. A private library match stays with its owner."""
    audio = PUBLISHED_AUDIO
    if owner is not None:
        audio = f"""SELECT recording_id,audio_variant_id FROM ({PUBLISHED_AUDIO}) pub
            UNION SELECT recording_id,audio_variant_id
            FROM ({OWNER_AUDIO}) own WHERE own.user_id=:owner"""
    rows = (
        session.execute(
            text(f"""
        SELECT DISTINCT p.recording_id FROM ({audio}) p
        JOIN catalog.recording r USING (recording_id)
        JOIN catalog.artist_credit a USING (artist_credit_id)
        JOIN vault.audio_variant v USING (audio_variant_id)
        WHERE a.normalized_name=:artist AND r.normalized_title=:title
          AND coalesce(r.version_text,'')=''
          AND r.recording_kind IN ('STUDIO','UNKNOWN')
          AND (CAST(:duration AS bigint) IS NULL OR abs(v.duration_ms-:duration)<=2000)
        LIMIT 2
    """),
            {
                "artist": normalize_text(artist),
                "title": normalize_text(title),
                "duration": duration,
                "owner": owner,
            },
        )
        .scalars()
        .all()
    )
    return rows[0] if len(rows) == 1 else None


def in_vault(session: Session, artist: str, title: str) -> bool:
    return bool(
        session.scalar(
            text("""
        SELECT EXISTS(SELECT FROM catalog.recording r
          JOIN catalog.artist_credit a USING (artist_credit_id)
          JOIN vault.recording_canonical_variant c USING (recording_id)
          JOIN vault.audio_variant v USING (recording_id,audio_variant_id)
          JOIN vault.vault_object o USING (vault_object_id)
          WHERE a.normalized_name=:artist AND r.normalized_title=:title
            AND r.deleted_at IS NULL AND v.deleted_at IS NULL AND v.validation_status='VALID'
            AND o.commit_status='COMMITTED')
    """),
            {"artist": normalize_text(artist), "title": normalize_text(title)},
        )
    )


def choose_candidates(
    rows: Iterable[dict[str, Any]],
    artist: str,
    *,
    title: str | None = None,
    duration: int | None = None,
    excluded: Collection[str] = (),
    present: Callable[[str, str], bool],
    limit: int = ARTIST_LIMIT,
    favorites: bool = False,
) -> list[dict[str, Any]]:
    chosen = []
    seen = set(excluded)
    for row in rows:
        if favorites and cover_evidence(row):
            continue
        key = normalize_text(row["title"])
        credited = normalize_text(row["artist"]) == normalize_text(artist)
        if favorites and not credited:
            # Keep the complete credit in the candidate and in the receipt.
            lead = row.get("_primary_artist") or primary_credit(row["artist"])
            credited = isinstance(lead, str) and normalize_text(lead) == normalize_text(artist)
        if not credited or not key or key in seen:
            continue
        if title is not None:
            if key != normalize_text(title) or (
                duration and abs(row["duration_ms"] - duration) > 2000
            ):
                continue
            chosen.append(row)
            # Multiple provider recordings of the same name are ambiguous without more evidence.
            continue
        if not present(row["artist"], row["title"]):
            chosen.append(row)
        seen.add(key)
        if title is None and len(chosen) == limit:
            break
    return chosen if title is None or len(chosen) == 1 else []


_MEMBERS = """
    SELECT u.user_track_ref_id AS ref,u.raw_artist AS artist,u.raw_title AS title,
           u.raw_duration_ms AS duration,coalesce(u.recording_id,i.source_recording_id) AS recording
    FROM playlist.playlist p JOIN playlist.playlist_entry e USING (playlist_id)
    JOIN account.user_account owner ON owner.user_id=p.owner_user_id
    AND owner.status='ACTIVE' AND owner.deleted_at IS NULL
    JOIN library.user_track_ref u USING (user_track_ref_id)
    LEFT JOIN playlist.imported_track_reference i USING (user_track_ref_id)
    WHERE p.playlist_id=:playlist AND p.owner_user_id=:owner AND u.user_id=:owner
      AND p.deleted_at IS NULL AND e.removed_at IS NULL AND u.deleted_at IS NULL
"""

# A ref can have an earlier job from another playlist. All active memberships must allow
# the title-only fallback. Exact recordings are linked separately during collection projection.
_COLLECTION_MEMBER = """
    SELECT u.user_track_ref_id AS ref,u.raw_artist AS artist,u.raw_title AS title,
           u.raw_duration_ms AS duration,coalesce(u.recording_id,i.source_recording_id) AS recording
    FROM library.user_track_ref u JOIN account.user_account a USING(user_id)
    LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
    WHERE u.user_id=:owner AND u.deleted_at IS NULL AND a.status='ACTIVE' AND a.deleted_at IS NULL
      AND (
        SELECT bool_and(c.kind <> 'ARTIST'
            OR nullif(e.raw_payload->'fields'->>'version','') IS NULL)
        FROM importing.import_entry e JOIN importing.collection_import c USING(import_job_id)
        WHERE e.user_track_ref_id=u.user_track_ref_id AND c.owner=u.user_id AND c.state='SAVED'
          AND ((c.action='FAVORITES' AND EXISTS (
              SELECT FROM library.user_track_preference pref JOIN library.library_entry l
                USING(user_track_ref_id)
              WHERE pref.user_track_ref_id=u.user_track_ref_id AND pref.preference='LIKED'
                AND l.user_id=u.user_id AND l.removed_at IS NULL
          )) OR (c.action='PLAYLIST' AND EXISTS (
              SELECT FROM playlist.playlist p JOIN playlist.playlist_entry pe USING(playlist_id)
              WHERE p.playlist_id=c.collection_id AND p.owner_user_id=u.user_id
                AND p.deleted_at IS NULL AND pe.removed_at IS NULL
                AND pe.user_track_ref_id=u.user_track_ref_id
          )))
    )
"""


_FAVORITE_MEMBERS = """
    SELECT DISTINCT u.user_track_ref_id AS ref,u.raw_artist AS artist,u.raw_title AS title,
           coalesce(u.recording_id,i.source_recording_id) AS recording,
           EXISTS (
             SELECT FROM library.user_track_preference p JOIN library.library_entry l
               USING(user_track_ref_id)
             WHERE p.user_track_ref_id=u.user_track_ref_id AND p.preference='LIKED'
               AND l.user_id=u.user_id AND l.removed_at IS NULL
           ) AS liked
    FROM importing.import_entry e JOIN library.user_track_ref u USING(user_track_ref_id)
    JOIN account.user_account a USING(user_id)
    LEFT JOIN playlist.imported_track_reference i USING(user_track_ref_id)
    WHERE e.import_job_id=:import_job AND u.user_id=:owner AND u.deleted_at IS NULL
      AND a.status='ACTIVE' AND a.deleted_at IS NULL
      AND EXISTS (
        SELECT FROM importing.collection_import c
        WHERE c.import_job_id=e.import_job_id AND c.owner=u.user_id
          AND c.action='FAVORITES' AND c.state='SAVED'
      )
"""


def _favorites_members(session: Session, owner: UUID, import_job: UUID) -> list[Any]:
    return list(
        session.execute(
            text(f"""
                SELECT m.*,ac.artist_id AS artist_id,ac.name AS primary_artist
                FROM ({_FAVORITE_MEMBERS}) m
                LEFT JOIN catalog.recording r ON r.recording_id=m.recording AND r.deleted_at IS NULL
                LEFT JOIN LATERAL (
                    SELECT a.artist_id,a.name
                    FROM catalog.artist_credit_name n JOIN catalog.artist a USING(artist_id)
                    WHERE n.artist_credit_id=r.artist_credit_id AND n.role='PRIMARY'
                      AND a.identity_status='ACTIVE' AND a.deleted_at IS NULL
                    ORDER BY n.position LIMIT 1
                ) ac ON true
                ORDER BY m.ref
            """),
            {"owner": owner, "import_job": import_job},
        ).mappings()
    )


def _favorite_artist(member: Any) -> tuple[str, str] | None:
    if member["artist_id"]:
        return f"id:{member['artist_id']}", str(member["primary_artist"])
    artist = (member["artist"] or "").strip()
    key = normalize_text(artist)
    return ("name:" + key, artist) if key else None


def favorites_limit(count: int) -> int:
    return max(25, 60 - max(0, count - 50) // 10)


def plan_favorites(session: Session, owner: UUID, import_job: UUID) -> None:
    scope = f"favorites-vault:{import_job}"
    if session.scalar(
        text("""SELECT EXISTS(SELECT FROM jobs.job WHERE user_id=:owner
             AND idempotency_scope=:scope AND job_type=:kind)"""),
        {"owner": owner, "scope": scope, "kind": FAVORITES_ARTIST.job_type},
    ):
        return
    members = _favorites_members(session, owner, import_job)
    budget = favorites_limit(len({m["recording"] or m["ref"] for m in members}))
    artists: dict[str, tuple[str, set[UUID], set[str]]] = {}
    for member in members:
        if not member["liked"]:
            continue
        credited = _favorite_artist(member)
        title = normalize_text(member["title"] or "")
        if credited and title:
            key, label = credited
            _, recordings, titles = artists.setdefault(key, (label, set(), set()))
            recordings.add(member["recording"] or member["ref"])
            titles.add(title)
    ranked = sorted(artists.items(), key=lambda item: (-len(item[1][1]), item[0]))
    unique_leader = len(ranked) == 1 or (
        len(ranked) > 1 and len(ranked[0][1][1]) > len(ranked[1][1][1])
    )
    repo = PostgresJobRepository(session)
    for index, (key, (artist, recordings, titles)) in enumerate(ranked):
        count = len(recordings)
        if count < 2 or not budget:
            break
        quota = 3 if count <= 4 else 5 if count <= 10 else 8
        if index == 0 and unique_leader and count >= 11:
            quota = 10
        limit = min(quota, budget)
        budget -= limit
        excluded = sorted(titles)
        payload: dict[str, JsonValue] = {
            "import_job": str(import_job),
            "artist_key": key,
            "artist": artist,
            "limit": limit,
            "excluded": [*excluded] if len(json.dumps(excluded).encode()) <= 180_000 else None,
        }
        repo.enqueue(
            EnqueueJob(
                key=FAVORITES_ARTIST,
                user_id=owner,
                priority=4,
                payload=payload,
                idempotency_scope=scope,
                idempotency_key="artist:" + hashlib.sha256(key.encode()).hexdigest(),
            )
        )


def plan_artists(session: Session, owner: UUID, playlist: UUID) -> None:
    scope = f"playlist-vault:{playlist}"
    if session.scalar(
        text("""SELECT EXISTS(SELECT FROM jobs.job WHERE user_id=:owner
            AND idempotency_scope=:scope AND job_type='music.playlist.artist')"""),
        {"owner": owner, "scope": scope},
    ):
        # All artist jobs commit together. A recovered lease keeps the original selection.
        return
    members = session.execute(
        text(f"""
        SELECT DISTINCT u.raw_artist,u.raw_title,{CATALOG_MEMBERS} AS credits
        FROM ({_MEMBERS}) m JOIN library.user_track_ref u ON u.user_track_ref_id=m.ref
        LEFT JOIN catalog.recording r ON r.recording_id=m.recording
        JOIN jobs.job j ON j.user_id=:owner AND j.idempotency_scope=:scope
          AND j.idempotency_key='track:' || m.ref::text
    """),
        {"owner": owner, "playlist": playlist, "scope": scope},
    ).mappings()
    artists: dict[str, tuple[str, set[str]]] = {}
    for member in members:
        names = [credit["name"] for credit in member["credits"] or ()]
        if not names:
            # A punctuation mark can be part of a band name. Explicit guest credits separate people.
            names = re.split(
                r"\s+(?:feat\.?|ft\.?|featuring)\s+", member["raw_artist"] or "", flags=re.I
            )
        for name in names:
            key = normalize_text(name)
            if key and member["raw_title"]:
                _, titles = artists.setdefault(key, (name, set()))
                titles.add(normalize_text(member["raw_title"]))
    repo = PostgresJobRepository(session)
    for key, (artist, titles) in sorted(artists.items()):
        # Fall back to reading membership for a large discography rather than overflowing a job.
        excluded = sorted(titles)
        payload: dict[str, JsonValue] = {
            "playlist": str(playlist),
            "artist": artist,
            "excluded": [*excluded],
        }
        if len(json.dumps(excluded).encode()) > 180_000:
            payload["excluded"] = None
        repo.enqueue(
            EnqueueJob(
                key=PLAYLIST_ARTIST,
                user_id=owner,
                priority=4,
                payload=payload,
                idempotency_scope=scope,
                idempotency_key="artist:" + hashlib.sha256(key.encode()).hexdigest(),
            )
        )


class AcquireCandidate(Protocol):
    def __call__(
        self, candidate: dict[str, Any], context: JobExecutionContext, *, supplemental: bool
    ) -> UUID | None: ...


class PlaylistVaultHandler:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        search: Callable[[str], Iterable[dict[str, Any]]],
        acquire: AcquireCandidate,
        *,
        agent: SharedAcquisition | None = None,
        authorize: Callable[[], Principal] | None = None,
    ) -> None:
        self.sessions, self.search, self.acquire = sessions, search, acquire
        self.agent, self.authorize = agent, authorize

    def __call__(self, context: JobExecutionContext, lease: JobLease) -> None:
        owner = lease.user_id
        if owner is None:
            raise TerminalJobError("playlist_catalog_invalid_job")
        params = {"owner": owner}
        membership = _COLLECTION_MEMBER if lease.key == COLLECTION_TRACK else _MEMBERS
        limit = ARTIST_LIMIT
        import_job = None
        if lease.key in {FAVORITES_PLAN, FAVORITES_ARTIST}:
            import_id = lease.payload.get("import_job")
            if not isinstance(import_id, str):
                raise TerminalJobError("playlist_catalog_invalid_job")
            import_job = UUID(import_id)
            if lease.key == FAVORITES_PLAN:
                with self.sessions.begin() as session:
                    plan_favorites(session, owner, import_job)
                return
            quota = lease.payload.get("limit")
            if type(quota) is not int or not 1 <= quota <= 10:
                raise TerminalJobError("playlist_catalog_invalid_job")
            limit = quota
        elif lease.key != COLLECTION_TRACK:
            playlist_id = lease.payload.get("playlist")
            if not isinstance(playlist_id, str):
                raise TerminalJobError("playlist_catalog_invalid_job")
            params["playlist"] = UUID(playlist_id)
        if lease.key == PLAYLIST_PLAN:
            with self.sessions.begin() as session:
                plan_artists(session, owner, params["playlist"])
            return
        ref = None
        if lease.key in {PLAYLIST_TRACK, COLLECTION_TRACK}:
            ref_id = lease.payload.get("ref")
            if not isinstance(ref_id, str):
                raise TerminalJobError("playlist_catalog_missing_ref")
            ref = UUID(ref_id)
        with self.sessions() as session:
            if ref:
                member = (
                    session.execute(
                        text(membership + " AND u.user_track_ref_id=:ref"), dict(params, ref=ref)
                    )
                    .mappings()
                    .first()
                )
                if not member or not member["artist"] or not member["title"]:
                    return
                if member["recording"]:
                    from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
                    from autplay.application.vault_uploads import VaultNotFoundError

                    try:
                        PostgresVaultRuntime(session).resolve_owner_playback_variant(
                            owner, ref, include_catalog=True
                        )
                        return
                    except VaultNotFoundError:
                        pass
                artist, title, duration = member["artist"], member["title"], member["duration"]
                recording = catalog_match(session, artist, title, duration, owner=owner)
                excluded: Collection[str] = ()
            else:
                favorite_titles: set[str] = set()
                if import_job is not None:
                    key = lease.payload.get("artist_key")
                    for member in _favorites_members(session, owner, import_job):
                        credited = _favorite_artist(member)
                        if member["liked"] and credited and credited[0] == key:
                            favorite_titles.add(normalize_text(member["title"] or ""))
                    if not favorite_titles:
                        return
                elif not session.execute(text(_MEMBERS + " LIMIT 1"), params).first():
                    return
                artist = lease.payload.get("artist")
                if not isinstance(artist, str):
                    raise TerminalJobError("playlist_catalog_missing_artist")
                title, duration, recording = None, None, None
                saved_titles = lease.payload.get("excluded")
                if isinstance(saved_titles, list) and all(isinstance(t, str) for t in saved_titles):
                    excluded = [t for t in saved_titles if isinstance(t, str)]
                elif saved_titles is not None:
                    raise TerminalJobError("playlist_catalog_invalid_exclusions")
                elif import_job is not None:
                    excluded = favorite_titles
                else:
                    excluded = {
                        normalize_text(m.title or "")
                        for m in session.execute(text(_MEMBERS), params)
                    }
        # Known durations let us submit the playlist member without a separate search.
        # With incomplete metadata, keep the same unambiguous selection rules below.
        saved = (lease.checkpoint or {}).get("agent_recording")
        if saved is not None and (
            self.agent is None
            or owner != self.agent.owner
            or self.authorize is None
            or not ref
            or not title
            or "candidates" in (lease.checkpoint or {})
        ):
            raise TerminalJobError("agent_recording_not_authorized")
        if (
            (not recording or saved is not None)
            and ref
            and title
            and self.agent is not None
            and owner == self.agent.owner
            and self.authorize is not None
            and "candidates" not in (lease.checkpoint or {})
        ):
            item = AgentRecording.from_metadata(artist, title, duration)
            if saved is not None and (item is None or str(item.request_id) != saved):
                self.agent.cancel(self.authorize(), lease.fence.job_id, UUID(str(saved)))
                raise TerminalJobError("agent_recording_not_authorized")
            if item is not None:
                context.raise_if_cancelled()
                actor = self.authorize()
                if saved is None:
                    context.checkpoint({"agent_recording": str(item.request_id)})
                published = self.agent.acquire(
                    actor, context, item, waits=lease.resource_wait_count
                )
                context.raise_if_cancelled()
                recording = published.recording
        if not recording:
            shared_plan = (lease.checkpoint or {}).get("agent_plan") is True
            saved_plan = (lease.checkpoint or {}).get("candidates")
            plan: list[dict[str, Any]]
            if isinstance(saved_plan, list) and all(isinstance(c, dict) for c in saved_plan):
                plan = [c for c in saved_plan if isinstance(c, dict)]
            elif saved_plan is not None:
                raise TerminalJobError("playlist_catalog_invalid_checkpoint")
            else:
                context.raise_if_cancelled()
                try:
                    rows = self.search(" ".join(s for s in (artist, title) if s))
                except (OSError, subprocess.SubprocessError, RuntimeError) as error:
                    raise RetryableJobError("playlist_catalog_search_unavailable") from error
                with self.sessions() as session:
                    plan = choose_candidates(
                        rows,
                        artist,
                        title=title,
                        duration=duration,
                        excluded=excluded,
                        present=lambda a, t: in_vault(session, a, t),
                        limit=limit,
                        favorites=lease.key == FAVORITES_ARTIST,
                    )
                if not plan:
                    context.checkpoint(
                        {
                            "candidates": [],
                            "result": "NO_CONFIDENT_MATCH" if ref else "NO_NEW_TRACKS",
                        }
                    )
                    return
                shared_plan = self.agent is not None and owner == self.agent.owner
                context.checkpoint(
                    {"candidates": [*plan], **({"agent_plan": True} if shared_plan else {})}
                )
            for candidate in plan:
                context.raise_if_cancelled()
                # Resume may encounter plans written before the cover filter.
                if lease.key == FAVORITES_ARTIST and cover_evidence(candidate):
                    continue
                if shared_plan:
                    if self.agent is None or self.authorize is None or self.agent.owner != owner:
                        raise TerminalJobError("agent_recording_not_authorized")
                    item = AgentRecording.from_metadata(
                        candidate.get("artist"),
                        candidate.get("title"),
                        candidate.get("duration_ms"),
                    )
                    if item is None:
                        continue
                    if ref and (
                        normalize_text(item.artist) != normalize_text(artist)
                        or normalize_text(item.title) != normalize_text(title or "")
                        or (duration and abs(duration - item.duration_ms) > 2000)
                    ):
                        raise TerminalJobError("agent_recording_mismatch")
                    published = self.agent.acquire(
                        self.authorize(), context, item, waits=lease.resource_wait_count
                    )
                    context.raise_if_cancelled()
                    recording = published.recording
                else:
                    recording = self.acquire(candidate, context, supplemental=ref is None)
        if ref and recording:
            from autplay.application.sync import _acquire_sync_owner_publish_lock

            with self.sessions.begin() as session:
                _acquire_sync_owner_publish_lock(session, owner)
                # Guard deletion/account changes during the download and keep verified share
                # evidence.
                current_member = session.execute(
                    text(membership + " AND u.user_track_ref_id=:ref"), dict(params, ref=ref)
                ).first()
                if current_member and current_member.recording is None:
                    session.execute(
                        text("""
                        INSERT INTO playlist.imported_track_reference(
                        user_track_ref_id,source_recording_id)
                        VALUES (:ref,:recording) ON CONFLICT (user_track_ref_id) DO UPDATE
                        SET source_recording_id=EXCLUDED.source_recording_id
                        WHERE playlist.imported_track_reference.source_recording_id IS NULL
                    """),
                        {"ref": ref, "recording": recording},
                    )
                elif current_member:
                    # Keep the original share evidence. An independently acquired public edition
                    # can back an unresolved portable handle without granting access to
                    # private audio.
                    session.execute(
                        text(f"""
                        INSERT INTO library.user_track_ref_external_reference
                            (user_track_ref_id,external_reference_id,relation_role)
                        SELECT u.user_track_ref_id,p.external_reference_id,'PRIMARY_SOURCE'
                        FROM library.user_track_ref u CROSS JOIN ({PUBLISHED_AUDIO}) p
                        WHERE u.user_track_ref_id=:ref AND u.user_id=:owner AND u.deleted_at IS NULL
                          AND (u.recording_id IS NULL OR u.recording_id=p.recording_id)
                          AND p.recording_id=:recording
                        ON CONFLICT DO NOTHING
                    """),
                        {"ref": ref, "owner": owner, "recording": recording},
                    )

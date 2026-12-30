"""Link a new edition to verified files already held by the current owner.

The local pass uses one public week and the saved artist pages. A missing file
is not a request for audio. No external audio agent or provider grants here.
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Callable, Sequence
from datetime import UTC, date, datetime, timedelta
from threading import Event
from typing import Any
from uuid import UUID

from sqlalchemy import select, text
from sqlalchemy.exc import SQLAlchemyError
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.confirmed_edition import _key, project_edition
from autplay.adapters.postgresql.models import CatalogBrowsePageRow, UserTrackRefRow
from autplay.adapters.postgresql.personal_release_queue import PersonalReleaseQueue
from autplay.adapters.postgresql.shared_catalog import OWNER_AUDIO
from autplay.adapters.release_source_http import PublicReleaseHttp, ReleaseSourceError
from autplay.application.local_vault_catalog import edition_snapshots
from autplay.application.personal_release_audience import (
    ReleaseAudienceMember,
    release_audience_member,
)
from autplay.application.personal_releases import eligible_day, source_error_code
from autplay.application.sync import CatalogArtistSyncPublisher
from autplay.application.weekly_release_metadata import cache_weekly_releases
from autplay.domain.import_identity import normalize_text
from autplay.ports.track_metadata import MetadataProviderError

_OVERVIEW = "musicbrainz:artist-overview-v1:"
_EDITION = "https://musicbrainz.org/ws/2/release/"
_PUBLIC_PAGE = "musicbrainz:verified-release-v1:"
_INC = "?inc=artist-credits+labels+release-groups+recordings+genres&fmt=json"


def _candidates(
    queue: PersonalReleaseQueue,
    members: Sequence[ReleaseAudienceMember],
    observed: dict[UUID, dict[str, str]],
    now: datetime,
) -> dict[tuple[UUID, UUID], date]:
    # Bulk reads, never one trip to PostgreSQL per artist. A feed hit is
    # discovery only. The edition, tracks and live membership are checked below.
    indexed = {_OVERVIEW + str(m.artist_mbid): m for m in members}
    candidates: dict[tuple[UUID, UUID], date] = {}

    def add(member: ReleaseAudienceMember, value: object, stamp: object) -> None:
        day = eligible_day(stamp, member, now.date(), local_library=True)
        if not day or not isinstance(value, str):
            return
        try:
            edition = UUID(value)
        except ValueError:
            return
        if edition.int and str(edition) == value:
            candidates[member.artist_mbid, edition] = day

    with queue.sessions() as session:
        for page in session.scalars(
            select(CatalogBrowsePageRow).where(
                CatalogBrowsePageRow.page_key.in_(indexed.keys()),
                CatalogBrowsePageRow.observed_at >= now - timedelta(days=7),
            )
        ):
            member = indexed[page.page_key]
            recent = page.document.get("recent_editions")
            if isinstance(recent, dict):
                for key, stamp in recent.items():
                    add(member, key, stamp)
            rows = page.document.get("latest")
            if isinstance(rows, list):
                for row in rows:
                    if isinstance(row, dict):
                        add(member, row.get("release_id"), row.get("release_date"))
    for member in members:
        for key, stamp in observed.get(member.artist_mbid, {}).items():
            add(member, key, stamp)
    return candidates


_OWNED = text(f"""
    SELECT DISTINCT x.external_id, u.user_track_ref_id, u.recording_id,
           r.title, c.display_name, v.duration_ms
    FROM identity.external_reference x
    JOIN identity.source_provider b ON b.provider_id=x.provider_id
    JOIN ({OWNER_AUDIO}) held ON held.recording_id=x.recording_id AND held.user_id=:owner
    JOIN vault.audio_variant v ON v.audio_variant_id=held.audio_variant_id
    JOIN catalog.recording r ON r.recording_id=held.recording_id
    JOIN catalog.artist_credit c ON c.artist_credit_id=r.artist_credit_id
    JOIN library.user_track_ref u ON u.recording_id=r.recording_id AND u.user_id=held.user_id
    JOIN library.library_entry l ON l.user_track_ref_id=u.user_track_ref_id AND l.user_id=u.user_id
    WHERE b.provider_key='musicbrainz' AND b.deleted_at IS NULL AND x.deleted_at IS NULL
      AND x.external_entity_type='RECORDING' AND x.market_scope='GLOBAL' AND x.external_id=ANY(:ids)
      AND u.deleted_at IS NULL AND u.resolution_status='RESOLVED'
      AND l.removed_at IS NULL AND l.availability_status='VAULT' AND c.deleted_at IS NULL
      AND NOT EXISTS (
          SELECT FROM identity.external_reference other WHERE other.recording_id=r.recording_id
          AND other.provider_id=b.provider_id AND other.external_entity_type='RECORDING'
          AND other.deleted_at IS NULL AND other.external_id<>x.external_id
      )
    ORDER BY x.external_id,u.user_track_ref_id
""")

_POSITION = text("""
    SELECT r.release_id FROM catalog.release_track t
    JOIN catalog.medium m ON m.medium_id=t.medium_id
    JOIN catalog.release r ON r.release_id=m.release_id
    JOIN identity.external_reference x ON x.release_id=r.release_id
    JOIN identity.source_provider p ON p.provider_id=x.provider_id
    WHERE t.release_track_id=:slot AND t.recording_id=:rid AND t.deleted_at IS NULL
      AND m.position=:disc AND t.sequence_no=:position AND m.deleted_at IS NULL
      AND r.deleted_at IS NULL AND r.release_date=:day AND r.date_precision='DAY'
      AND x.external_entity_type='RELEASE' AND x.external_id=:edition
      AND x.market_scope='GLOBAL' AND x.deleted_at IS NULL
      AND p.provider_key='musicbrainz' AND p.deleted_at IS NULL
""")


def link_owned_positions(
    session: Session,
    owner: UUID,
    member: ReleaseAudienceMember,
    release: UUID,
    day: date,
    snapshots: dict[UUID, dict[str, Any]],
    now: datetime,
) -> tuple[int, int]:
    """Return (verified positions, newly linked positions) within the caller's transaction."""
    current = release_audience_member(session, owner, member.artist_mbid, now)
    if (
        not current
        or current.subscription_id != member.subscription_id
        or not eligible_day(
            day.isoformat(), current, now.astimezone(UTC).date(), local_library=True
        )
    ):
        return 0, 0
    rows = session.execute(_OWNED, {"owner": owner, "ids": list(map(str, snapshots))}).all()
    matched: set[UUID] = set()
    changed: set[UUID] = set()
    added = 0
    for row in rows:
        mbid = UUID(row.external_id)
        if mbid in matched:
            continue
        shot = snapshots[mbid]
        fields = shot["fields"]
        if (
            fields["mb_release_id"] != str(release)
            or fields["mb_recording_id"] != str(mbid)
            or fields["release_date"] != day.isoformat()
            or not row.duration_ms
            or not shot.get("duration_ms")
            or abs(row.duration_ms - shot["duration_ms"]) > 2000
            or normalize_text(row.title) != normalize_text(fields["title"])
            or normalize_text(row.display_name) != normalize_text(fields["artist"])
        ):
            continue
        values = dict(
            slot=_key("track", shot["release_track"]),
            rid=row.recording_id,
            disc=int(fields["disc_number"]),
            position=int(fields["track_number"]),
            edition=str(release),
            day=day,
        )
        if session.scalar(_POSITION, values) is not None:
            matched.add(mbid)
            continue
        ref = session.get(UserTrackRefRow, row.user_track_ref_id, with_for_update=True)
        if not ref or ref.recording_id != row.recording_id or ref.deleted_at:
            continue
        # A conflicting identity or position must roll back even provisional
        # provider rows. Never rewrite a saved release or its user metadata.
        with session.begin_nested() as trial:
            if not project_edition(session, ref, shot):
                trial.rollback()
                continue
            session.flush()
            linked = session.scalar(_POSITION, values)
            if linked is None:
                trial.rollback()
                continue
            matched.add(mbid)
            changed.add(linked)
            added += 1
    for release_id in changed:
        CatalogArtistSyncPublisher().publish_edition(session, owner, release_id)
    return len(matched), added


def _document(http: PublicReleaseHttp, release: UUID, stop: Event) -> dict[str, Any]:
    # A busy metadata endpoint can request a short pause. A long pause
    # belongs to the scheduler. Never bypass the client's host cooldown.
    for attempt in range(3):
        try:
            return http.json(_EDITION + str(release) + _INC)
        except ReleaseSourceError as exc:
            if (
                attempt == 2
                or exc.code != "temporarily_unavailable"
                or exc.retry_after > 20
                or stop.wait(max(exc.retry_after, 3 * (attempt + 1)))
            ):
                raise
    raise AssertionError


def check_library(
    queue: PersonalReleaseQueue,
    members: Sequence[ReleaseAudienceMember],
    http: PublicReleaseHttp,
    stop: Event,
    authorize: Callable[[], object],
    clock: Callable[[], datetime],
) -> dict[str, Any]:
    """A bounded metadata-only network pass, followed by local Vault reconciliation."""
    now = clock().astimezone(UTC)
    observed: dict[UUID, dict[str, str]] = {}
    errors: Counter[str] = Counter()
    weekly_cards = 0
    try:
        weekly_cards = cache_weekly_releases(queue.cache, http, members, now, observed=observed)
    except ReleaseSourceError as exc:
        errors["weekly_" + source_error_code(exc)] += 1
    except MetadataProviderError, SQLAlchemyError, ValueError, OSError:
        errors["weekly_unavailable"] += 1
    candidates = _candidates(queue, members, observed, now)
    by_id = {m.artist_mbid: m for m in members}
    confirmed = tracks = matched = added = 0
    before_favorite = 0
    seen: set[UUID] = set()
    for (artist, edition), day in sorted(
        candidates.items(), key=lambda item: item[1], reverse=True
    ):
        if stop.is_set() or edition in seen:
            continue
        try:
            page_key = _PUBLIC_PAGE + str(edition)
            cached = queue.cache.saved(page_key)
            fresh = cached and timedelta() <= now - cached[1] < timedelta(hours=6)
            doc = cached[0] if cached and fresh else _document(http, edition, stop)
            shots = edition_snapshots(doc, artist, edition, day)
            if not shots or stop.is_set():
                continue
            authorize()
            if not fresh:
                # Only a validated public document can be reused during a
                # transient outage. Never extend the age of an old observation.
                def remember(
                    _: dict[str, object] | None, item: dict[str, Any] = doc
                ) -> dict[str, object]:
                    return item

                queue.cache.update(page_key, remember, ttl=timedelta(hours=6))
            with queue.sessions.begin() as session:
                session.execute(text("SET LOCAL lock_timeout='2s'"))
                count, new = link_owned_positions(
                    session, queue.owner, by_id[artist], edition, day, shots, clock()
                )
            seen.add(edition)
            confirmed += 1
            before_favorite += int(
                by_id[artist].favorite and day < by_id[artist].subscribed_at.astimezone(UTC).date()
            )
            tracks += len(shots)
            matched += count
            added += new
        except ReleaseSourceError as exc:
            errors[source_error_code(exc)] += 1
        except SQLAlchemyError:
            errors["database_error"] += 1
        except MetadataProviderError, ValueError, TypeError, KeyError:
            errors["invalid_edition"] += 1
        finally:
            http.cache.clear()
    return dict(
        checked=len(members),
        weekly_cards=weekly_cards,
        candidates=len({edition for _, edition in candidates}),
        confirmed=confirmed,
        before_favorite=before_favorite,
        tracks=tracks,
        available=matched,
        linked=added,
        missing=tracks - matched,
        error_codes=dict(errors),
        errors=errors.total(),
    )

"""Owner-scoped read model of verified automatic downloads."""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import UTC, date, datetime, timedelta
from urllib.parse import urlsplit
from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session

from autplay.application.music_preservation import PRESERVE
from autplay.application.popular_releases import POPULAR_RELEASE_JOB
from autplay.domain.external_collections import YANDEX_HOSTS

PAGE_SIZE = 100
HISTORY_WINDOW = timedelta(days=30)

_YANDEX_MUSIC = re.compile(r"\b(?:yandex[.\s]+music|яндекс[.\s]+музык[аеиуы]?)\b", re.IGNORECASE)

_HISTORY = text("""
    WITH downloaded AS (
        SELECT j.job_id AS id, j.completed_at, 'release_watcher' AS source,
               j.payload->'track'->>'title' AS title, j.payload->'track'->>'artist' AS artist,
               NULL AS scope, NULL AS evidence_url
        FROM jobs.job j
        WHERE j.user_id = :owner AND j.job_type IN (:release_job, 'music.personal-release.track')
          AND j.schema_version = :release_version
          AND j.state = 'COMPLETED' AND j.checkpoint->>'result' = 'PUBLISHED'
          AND j.completed_at BETWEEN :cutoff AND :now

        UNION ALL

        SELECT j.job_id, j.completed_at, 'preservation',
               c.document->>'title', c.document->>'artist',
               c.document->>'scope', c.document->>'url'
        FROM jobs.job j
        JOIN discovery.preservation_check c ON c.job_id = j.job_id AND c.owner = j.user_id
        WHERE j.user_id = :owner AND j.job_type = :preserve_job
          AND j.schema_version = :preserve_version AND c.outcome = 'queued'
          AND j.state = 'COMPLETED' AND j.checkpoint->'downloaded' = 'true'::jsonb
          AND j.completed_at BETWEEN :cutoff AND :now

        UNION ALL

        SELECT a.acquisition_attempt_id, a.completed_at, 'artist_discovery',
               c.title, c.artist, NULL, NULL
        FROM discovery.acquisition_attempt a
        JOIN discovery.candidate c ON c.candidate_id = a.candidate_id
        WHERE c.user_id = :owner AND a.origin = 'AUTOMATIC' AND a.state = 'COMPLETED'
          AND a.completed_at BETWEEN :cutoff AND :now
    )
    SELECT completed_at, title, artist, source, scope, evidence_url
    FROM downloaded
    WHERE nullif(btrim(title), '') IS NOT NULL AND nullif(btrim(artist), '') IS NOT NULL
    ORDER BY completed_at DESC, id DESC
    LIMIT :limit OFFSET :offset
""")


@dataclass(frozen=True, slots=True)
class AutomaticDownload:
    completed_at: datetime
    title: str
    artist: str
    source: str

    @property
    def day(self) -> date:
        return self.completed_at.date()


@dataclass(frozen=True, slots=True)
class AutomaticDownloadHistory:
    entries: tuple[AutomaticDownload, ...]
    has_older: bool


def _is_yandex_music(scope: str, evidence_url: str) -> bool:
    if _YANDEX_MUSIC.search(scope):
        return True
    try:
        url = urlsplit(evidence_url)
    except ValueError:
        return False
    return url.scheme == "https" and url.hostname in YANDEX_HOSTS


def automatic_download_history(
    session: Session, owner: UUID, *, now: datetime, page: int
) -> AutomaticDownloadHistory:
    """Read the trailing window directly from durable results without copying job metadata."""
    rows = (
        session.execute(
            _HISTORY,
            {
                "owner": owner,
                "now": now,
                "cutoff": now - HISTORY_WINDOW,
                "release_job": POPULAR_RELEASE_JOB.job_type,
                "release_version": POPULAR_RELEASE_JOB.schema_version,
                "preserve_job": PRESERVE.job_type,
                "preserve_version": PRESERVE.schema_version,
                "limit": PAGE_SIZE + 1,
                "offset": (page - 1) * PAGE_SIZE,
            },
        )
        .mappings()
        .all()
    )
    entries = []
    for row in rows[:PAGE_SIZE]:
        source = row["source"]
        if source == "preservation" and _is_yandex_music(
            row["scope"] or "", row["evidence_url"] or ""
        ):
            source = "yandex_music"
        entries.append(
            AutomaticDownload(
                row["completed_at"].astimezone(UTC), row["title"], row["artist"], source
            )
        )
    return AutomaticDownloadHistory(tuple(entries), has_older=len(rows) > PAGE_SIZE)

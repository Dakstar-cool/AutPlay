"""Withdraw a verified placeholder image from active track metadata by its exact digest."""

import argparse
import hashlib
import os
import re
from pathlib import Path
from uuid import UUID

from autplay.adapters.postgresql.catalog_images import (
    edition_artwork_key,
    store_image,
    stored_image,
)
from autplay.adapters.postgresql.models import UserTrackRefRow
from autplay.adapters.postgresql.models.track_metadata import TrackMetadataRow
from autplay.application.catalog_artwork import legacy_cover_status
from autplay.application.metadata_publication import publish_metadata_revision
from autplay.application.sync import _acquire_sync_owner_publish_lock
from sqlalchemy import create_engine, select
from sqlalchemy.orm import Session


def replacement_from_cache(
    session: Session, row: TrackMetadataRow, rejected_sha: str
) -> tuple[str | None, dict[str, str | bool] | None]:
    evidence = (row.document.get("provenance") or {}).get("mb_release_id") or {}
    release = (row.document.get("fields") or {}).get("mb_release_id")
    if (
        not isinstance(release, str)
        or evidence.get("source_id") != f"musicbrainz:release:{release}"
        or evidence.get("source") != "MUSICBRAINZ"
    ):
        return None, None
    try:
        release_id = UUID(release)
    except ValueError:
        return None, None
    image = stored_image(session, edition_artwork_key(release_id))
    if image is None or hashlib.sha256(image).hexdigest() == rejected_sha:
        return None, None
    return store_image(session, image), {
        "source": "PUBLIC_CATALOG",
        "source_id": f"COVER_ART_ARCHIVE:release:{release_id}",
        "match_basis": "selected_release",
        "replaces_legacy_cover": rejected_sha,
        "locked": False,
    }


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--database-url-file", type=Path, default=os.getenv("AUTPLAY_DATABASE_URL_FILE")
    )
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    if args.database_url_file is None or not re.fullmatch(r"[a-f0-9]{64}", args.sha256):
        parser.error("a database URL file and a lowercase SHA-256 digest are required")

    engine = create_engine(args.database_url_file.read_text().strip())
    candidates = (
        select(UserTrackRefRow.user_id, UserTrackRefRow.user_track_ref_id)
        .join(
            TrackMetadataRow,
            TrackMetadataRow.user_track_ref_id == UserTrackRefRow.user_track_ref_id,
        )
        .where(
            UserTrackRefRow.deleted_at.is_(None),
            TrackMetadataRow.artwork_sha256 == args.sha256,
            TrackMetadataRow.document["artwork_source"]["source"].astext == "EMBEDDED",
        )
        .order_by(UserTrackRefRow.user_id, UserTrackRefRow.user_track_ref_id)
    )
    targets_by_owner = {}
    with Session(engine) as session:
        for owner, ref_id in session.execute(candidates):
            targets_by_owner.setdefault(owner, []).append(ref_id)
    print("Matching embedded covers:", sum(map(len, targets_by_owner.values())), flush=True)
    print("Accounts with matching covers:", len(targets_by_owner), flush=True)
    if not args.apply:
        return

    updated = restored = 0
    for owner, ref_ids in targets_by_owner.items():
        with Session(engine) as session, session.begin():
            _acquire_sync_owner_publish_lock(session, owner)
            for ref_id in ref_ids:
                ref = session.get(UserTrackRefRow, ref_id, with_for_update=True)
                row = session.get(TrackMetadataRow, ref_id, with_for_update=True)
                if (
                    not ref or ref.deleted_at is not None or ref.user_id != owner or not row
                    or row.artwork_sha256 != args.sha256
                    or (row.document.get("artwork_source") or {}).get("source") != "EMBEDDED"
                    or legacy_cover_status(row.artwork_sha256, row.document) != "eligible"
                ):
                    continue
                row.artwork_sha256, artwork_source = replacement_from_cache(
                    session, row, args.sha256
                )
                row.document = {
                    **row.document,
                    "artwork_source": artwork_source,
                    "rejected_artwork_sha256": args.sha256,
                }
                publish_metadata_revision(session, ref, row)
                updated += 1
                restored += int(row.artwork_sha256 is not None)
    print("Published metadata revisions without the rejected image:", updated, flush=True)
    print("Covers restored from verified editions in the cache:", restored, flush=True)


if __name__ == "__main__":
    main()

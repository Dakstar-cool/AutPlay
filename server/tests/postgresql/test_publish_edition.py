"""Incremental publication of one edition of recordings already linked to an owner."""

from typing import Any
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.models import (
    ArtistCreditNameRow,
    ArtistRow,
    MediumRow,
    ReleaseRow,
    ReleaseTrackRow,
    SyncEventRow,
    UserTrackRefRow,
)
from autplay.application.sync import CatalogArtistSyncPublisher
from psycopg import Connection
from sqlalchemy import create_engine, func, select
from sqlalchemy.orm import Session

from .test_artist_sync_contract import _catalog_world
from .test_recommendation_credits import _credit, _recording


def test_publish_edition_keeps_repeated_positions_and_complete_owner_proof(
    database_url: str, database_connection: Connection[Any], monkeypatch: pytest.MonkeyPatch
) -> None:
    actor, credit, lead, guest, old_release, unrelated_credit = _catalog_world(database_connection)
    owner = actor.user_id
    # Exercise multiple proof pages with a small, realistic repeat appearance.
    monkeypatch.setattr("autplay.application.sync._OWNER_RECORDING_PAGE_SIZE", 1)
    engine = create_engine(database_url)
    try:
        with Session(engine) as db:
            ids = select(UserTrackRefRow.recording_id).where(
                UserTrackRefRow.user_id == owner, UserTrackRefRow.recording_id.is_not(None)
            )
            first, second = sorted(set(db.scalars(ids)), key=str)
            curator, unrelated = uuid4(), uuid4()
            for artist in (curator, unrelated):
                db.add(
                    ArtistRow(
                        artist_id=artist, name="Same", sort_name="Same", normalized_name="same"
                    )
                )
            db.flush()
            # A sibling release shares a recording but has its own credit and member.
            db.add(
                ArtistCreditNameRow(
                    artist_credit_id=unrelated_credit,
                    artist_id=unrelated,
                    position=0,
                    credited_name="Same",
                    role="PRIMARY",
                )
            )
            album_credit = _credit(db, (curator, "PRIMARY"))
            unowned = _recording(db, unrelated_credit)
            previous = db.get(ReleaseRow, old_release)
            assert previous is not None
            album = ReleaseRow(
                release_group_id=previous.release_group_id,
                artist_credit_id=album_credit,
                title="New edition",
            )
            db.add(album)
            db.flush()
            disc = MediumRow(release_id=album.release_id, position=1)
            db.add(disc)
            db.flush()
            positions = [
                ReleaseTrackRow(
                    medium_id=disc.medium_id,
                    recording_id=recording,
                    artist_credit_id=credit,
                    sequence_no=i,
                    title=f"Track {i}",
                )
                for i, recording in enumerate((first, second, first, unowned), 1)
            ]
            db.add_all(positions)
            db.flush()
            after = db.scalar(select(func.max(SyncEventRow.server_sequence))) or 0
            events = select(SyncEventRow).where(SyncEventRow.server_sequence > after)
            publisher = CatalogArtistSyncPublisher()
            assert publisher.publish_edition(db, uuid4(), album.release_id) == 0
            assert publisher.publish_edition(db, owner, uuid4()) == 0
            assert publisher.publish_edition(db, owner, album.release_id) == 12
            published = list(db.scalars(events))
            assert len(published) == 12 and {row.user_id for row in published} == {owner}
            expected = {
                ("ARTIST", lead),
                ("ARTIST", guest),
                ("ARTIST", curator),
                ("ARTIST_CREDIT", credit),
                ("ARTIST_CREDIT", album_credit),
                ("RECORDING_ARTIST_CREDIT", first),
                ("RECORDING_ARTIST_CREDIT", second),
                ("RELEASE_ARTIST_CREDIT", album.release_id),
                *(("EDITION_TRACK", track.release_track_id) for track in positions[:3]),
            }
            assert {(row.aggregate_type, row.aggregate_id) for row in published} == expected
            proof = []
            for row in published:
                if row.aggregate_type == "RELEASE_ARTIST_CREDIT":
                    assert isinstance(row.payload, dict)
                    assert row.payload["owner_recording_page_count"] == 2
                    proof.append(
                        (row.payload["owner_recording_page"], row.payload["owner_recording_ids"])
                    )
            assert sorted(proof) == [(0, [str(first)]), (1, [str(second)])]
            assert publisher.publish_edition(db, owner, album.release_id) == len(published)
            assert len(list(db.scalars(events))) == len(published)
            # A normal full publication must use exactly the same event identities.
            publisher.publish(db, owner)
            scoped = [
                row.event_id
                for row in db.scalars(events)
                if (row.aggregate_type, row.aggregate_id) in expected
            ]
            assert sorted(scoped) == sorted(row.event_id for row in published)
    finally:
        engine.dispose()

"""Reconcile a second edition with an owner's verified recording, without new audio."""

from datetime import date, timedelta
from typing import Any
from uuid import UUID, uuid4

from autplay.adapters.postgresql.confirmed_edition import confirmed_credit, project_edition
from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    RecordingCanonicalVariantRow,
    SyncEventRow,
    UserTrackRefRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.application.local_vault_releases import link_owned_positions
from autplay.application.personal_release_audience import release_audience_member
from autplay.application.sync import _edition_tracks
from sqlalchemy import select
from sqlalchemy.orm import Session

from .test_favorite_release_audience import (
    ARTIST,
    LIKED,
    LIKED_MS,
    NOW,
    OTHER,
    OWNER,
    _favorite,
    _implicit,
    _save,
)
from .test_favorite_release_audience import db as db


def _snapshot(recording: UUID, release: UUID, day: date) -> dict[str, Any]:
    members = [
        dict(mbid=str(ARTIST), name="Same", credited_name="Same", join_phrase="", role="PRIMARY")
    ]
    return {
        "fields": {
            "mb_recording_id": str(recording),
            "mb_release_id": str(release),
            "mb_release_group_id": str(uuid4()),
            "release_date": day.isoformat(),
            "disc_number": 1,
            "track_number": 2,
            "title": "Song",
            "artist": "Same",
            "album": f"Edition {day}",
        },
        "release_track": str(uuid4()),
        "recording_members": members,
        "track_members": members,
        "release_members": members,
        "duration_ms": 180_000,
        "status": "Official",
        "type": "Album",
    }


def _verified_variant(db: Session, recording: UUID) -> UUID:
    obj = _save(
        db,
        VaultObjectRow(
            sha256=b"x" * 32,
            byte_size=1000,
            detected_mime_type="audio/flac",
            commit_status="COMMITTED",
            committed_at=LIKED,
        ),
    )
    _save(
        db,
        VaultReplicaRow(
            vault_object_id=obj.vault_object_id,
            storage_backend="LOCAL_FILESYSTEM",
            storage_key=obj.sha256.hex(),
            replica_status="AVAILABLE",
            verified_at=LIKED,
        ),
    )
    variant = _save(
        db,
        AudioVariantRow(
            recording_id=recording,
            vault_object_id=obj.vault_object_id,
            codec="flac",
            container="flac",
            sample_rate_hz=44100,
            channels=2,
            duration_ms=180_000,
            validation_status="VALID",
        ),
    )
    _save(
        db,
        RecordingCanonicalVariantRow(
            recording_id=recording, audio_variant_id=variant.audio_variant_id, policy_version="test"
        ),
    )
    return variant.audio_variant_id


def test_link_owned_positions_keeps_prior_edition_and_rechecks_late_favorite(db: Session) -> None:
    mbid, previous, release = uuid4(), uuid4(), uuid4()
    day = LIKED.date() - timedelta(days=1)
    old = _snapshot(mbid, previous, day - timedelta(days=90))
    snapshots = {mbid: _snapshot(mbid, release, day)}
    credit = confirmed_credit(db, old)
    recording, entry, preference = _favorite(db, credit)
    entry.availability_status = "VAULT"
    variant = _verified_variant(db, recording.recording_id)
    ref = db.get_one(UserTrackRefRow, entry.user_track_ref_id)
    assert project_edition(db, ref, old)
    # Another fan of the same artist has no Vault copy of this recording.
    _favorite(db, credit, owner=OTHER)
    other = release_audience_member(db, OTHER, ARTIST, NOW)
    assert other and other.favorite
    assert link_owned_positions(db, OTHER, other, release, day, snapshots, NOW) == (0, 0)
    member = _implicit()
    assert release_audience_member(db, OWNER, ARTIST, NOW) == member
    preference.excluded_from_taste = True
    db.flush()
    assert link_owned_positions(db, OWNER, member, release, day, snapshots, NOW) == (0, 0)
    assert len(_edition_tracks(db, OWNER)) == 1
    preference.excluded_from_taste = False
    db.flush()
    assert link_owned_positions(db, OWNER, member, release, day, snapshots, NOW) == (1, 1)
    positions = _edition_tracks(db, OWNER)
    assert len(positions) == 2
    assert {row.payload["release_mbid"] for row in positions} == {str(previous), str(release)}
    assert {row.payload["recording_id"] for row in positions} == {str(recording.recording_id)}
    event = db.scalars(select(SyncEventRow).filter_by(aggregate_type="EDITION_TRACK")).one()
    assert event.user_id == OWNER
    assert isinstance(event.payload, dict) and event.payload["release_mbid"] == str(release)
    events = set(db.scalars(select(SyncEventRow.event_id)))
    assert link_owned_positions(db, OWNER, member, release, day, snapshots, NOW) == (1, 0)
    assert set(db.scalars(select(SyncEventRow.event_id))) == events
    assert db.scalars(select(AudioVariantRow.audio_variant_id)).one() == variant
    db.refresh(preference)
    assert preference.liked_at_ms == LIKED_MS

"""Verify release eligibility against migrated library and catalogue rows."""

from collections.abc import Iterator
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.models import (
    ArtistRow,
    ArtistSubscriptionRow,
    DeviceRow,
    ExternalReferenceRow,
    LibraryEntryRow,
    ListeningEventRow,
    MediumRow,
    PortableTasteSignalRow,
    RecordingRow,
    ReleaseGroupRow,
    ReleaseRow,
    ReleaseTrackRow,
    SourceProviderRow,
    UserAccountRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.application.music_library import MusicLibraryService
from autplay.application.personal_release_audience import (
    ReleaseAudienceMember,
    listening_audience_id,
    personal_release_audience,
    release_audience_member,
)
from sqlalchemy import create_engine, select
from sqlalchemy.orm import Session

from .test_recommendation_credits import _credit

OWNER, OTHER, PROVIDER, ARTIST, NAMESAKE = (UUID(int=i) for i in range(1, 6))
NOW = datetime(2030, 1, 12, 12, tzinfo=UTC)
LIKED = NOW - timedelta(days=2, milliseconds=123)
LIKED_MS = int(LIKED.timestamp() * 1000)


def _save[T](db: Session, row: T) -> T:
    db.add(row)
    db.flush()
    return row


@pytest.fixture
def db(database_url: str) -> Iterator[Session]:
    engine = create_engine(database_url)
    try:
        with Session(engine) as session:
            session.add_all(
                [
                    UserAccountRow(user_id=OWNER, display_name="First", role="USER"),
                    UserAccountRow(user_id=OTHER, display_name="Second", role="USER"),
                    SourceProviderRow(
                        provider_id=PROVIDER,
                        provider_key="musicbrainz",
                        display_name="MusicBrainz",
                        adapter_id="musicbrainz",
                        adapter_version="test",
                    ),
                ]
            )
            session.flush()
            yield session
    finally:
        engine.dispose()


def _link(db: Session, kind: str, local: UUID, mbid: UUID) -> ExternalReferenceRow:
    return _save(
        db,
        ExternalReferenceRow(
            provider_id=PROVIDER,
            external_entity_type=kind,
            external_id=str(mbid),
            market_scope="GLOBAL",
            **{f"{kind.lower()}_id": local},
        ),
    )


def _artist(db: Session, mbid: UUID) -> UUID:
    artist = _save(
        db,
        ArtistRow(name="Same", sort_name="Same", normalized_name="same", identity_status="ACTIVE"),
    )
    _link(db, "ARTIST", artist.artist_id, mbid)
    return artist.artist_id


def _favorite(
    db: Session, credit: UUID | None, *, owner: UUID = OWNER, legacy: bool = False
) -> tuple[RecordingRow, LibraryEntryRow, UserTrackPreferenceRow]:
    ref = _save(db, UserTrackRefRow(user_id=owner, raw_title="Song", raw_artist="Same"))
    entry = _save(
        db,
        LibraryEntryRow(
            user_id=owner,
            user_track_ref_id=ref.user_track_ref_id,
            source="SEARCH",
            availability_status="LOCAL",
            added_at=LIKED - timedelta(days=1),
        ),
    )
    identifier = MusicLibraryService.prepare_in_transaction(db, owner, ref.user_track_ref_id)
    recording = db.get(RecordingRow, identifier)
    assert recording is not None
    recording.identity_status = "ACTIVE"
    if credit is not None:
        recording.artist_credit_id = credit
    preference = _save(
        db,
        UserTrackPreferenceRow(
            user_track_ref_id=ref.user_track_ref_id,
            preference="LIKED",
            liked_at_ms=None if legacy else LIKED_MS,
            updated_at=LIKED + timedelta(days=1),
        ),
    )
    return recording, entry, preference


def _implicit(
    artist: UUID = ARTIST, since: datetime = LIKED, *, favorite: bool = True
) -> ReleaseAudienceMember:
    return ReleaseAudienceMember(
        artist, listening_audience_id(OWNER, artist), since, False, favorite=favorite
    )


def _check(db: Session, *expected: ReleaseAudienceMember) -> None:
    """The periodic scan and the per-artist delivery check must agree after each edit."""
    db.flush()
    assert personal_release_audience(db, OWNER, NOW) == expected
    by_artist = {m.artist_mbid: m for m in expected}
    for mbid in (ARTIST, NAMESAKE):
        assert release_audience_member(db, OWNER, mbid, NOW) == by_artist.get(mbid)


def test_one_favorite_uses_its_own_credit_and_never_creates_a_subscription(db: Session) -> None:
    _favorite(db, _credit(db, (_artist(db, ARTIST), "PRIMARY")))
    _favorite(db, _credit(db, (_artist(db, NAMESAKE), "PRIMARY")), owner=OTHER)
    _check(db, _implicit())
    assert release_audience_member(db, OTHER, ARTIST, NOW) is None
    assert [m.artist_mbid for m in personal_release_audience(db, OTHER, NOW)] == [NAMESAKE]
    assert db.scalar(select(ArtistSubscriptionRow)) is None


def test_explicit_follow_wins_then_unlike_removes_the_implicit_audience(db: Session) -> None:
    _, _, pref = _favorite(db, _credit(db, (_artist(db, ARTIST), "PRIMARY")), legacy=True)
    _check(db, _implicit(since=LIKED + timedelta(days=1)))
    follow = _save(db, ArtistSubscriptionRow(user_id=OWNER, artist_mbid=ARTIST, subscribed_at=NOW))
    _check(db, ReleaseAudienceMember(ARTIST, follow.subscription_id, NOW, True, favorite=True))
    db.delete(follow)
    _check(db, _implicit(since=LIKED + timedelta(days=1)))
    pref.preference = "NEUTRAL"
    _check(db)


def test_joint_credit_and_live_preference_are_rechecked_after_each_change(db: Session) -> None:
    credit = _credit(db, (_artist(db, ARTIST), "PRIMARY"), (_artist(db, NAMESAKE), "FEATURED"))
    _, entry, pref = _favorite(db, credit)
    _check(db, _implicit(), _implicit(NAMESAKE))
    pref.excluded_from_taste = True
    _check(db)
    pref.excluded_from_taste = False
    pref.preference, pref.liked_at_ms = "DISLIKED", None
    _check(db)
    pref.preference, pref.liked_at_ms = "LIKED", LIKED_MS
    _check(db, _implicit(), _implicit(NAMESAKE))
    entry.removed_at = NOW
    _check(db)


@pytest.mark.parametrize(("interaction", "weight"), [("EXCLUDE", 0), ("DISLIKE", -1000)])
def test_portable_veto_suppresses_an_existing_favorite(
    db: Session, interaction: str, weight: int
) -> None:
    _, entry, _ = _favorite(db, _credit(db, (_artist(db, ARTIST), "PRIMARY")))
    _check(db, _implicit())
    db.add(
        PortableTasteSignalRow(
            user_id=OWNER,
            record_id=uuid4(),
            user_track_ref_id=entry.user_track_ref_id,
            interaction=interaction,
            weight=weight,
            occurred_at_ms=LIKED_MS + 1,
            updated_at=NOW,
        )
    )
    _check(db)


def test_hour_survives_removal_of_the_earlier_favorite_from_the_library(db: Session) -> None:
    recording, entry, _ = _favorite(db, _credit(db, (_artist(db, ARTIST), "PRIMARY")))
    device = _save(
        db, DeviceRow(user_id=OWNER, device_name="Phone", platform="ANDROID", app_version="1")
    )
    db.add(
        ListeningEventRow(
            user_id=OWNER,
            device_id=device.device_id,
            user_track_ref_id=entry.user_track_ref_id,
            recording_id=recording.recording_id,
            started_at=NOW - timedelta(hours=2),
            played_ms=3_600_000,
        )
    )
    _check(db, _implicit())
    entry.removed_at = NOW
    _check(db, _implicit(since=NOW - timedelta(hours=1), favorite=False))


def test_multiple_artist_ids_for_one_credit_cannot_be_resolved_by_the_target(db: Session) -> None:
    artist = _artist(db, ARTIST)
    _favorite(db, _credit(db, (artist, "PRIMARY")))
    _check(db, _implicit())
    _link(db, "ARTIST", artist, NAMESAKE)
    _check(db)


def test_exact_edition_uses_track_credit_and_rejects_conflicting_billing(db: Session) -> None:
    recording, _, _ = _favorite(db, None)
    artist = _credit(db, (_artist(db, ARTIST), "PRIMARY"))
    album_artist = _credit(db, (_artist(db, NAMESAKE), "PRIMARY"))
    group = _save(
        db,
        ReleaseGroupRow(
            artist_credit_id=album_artist,
            title="Album",
            normalized_title="album",
            primary_type="ALBUM",
        ),
    )
    release = _save(
        db,
        ReleaseRow(
            release_group_id=group.release_group_id, artist_credit_id=album_artist, title="Album"
        ),
    )
    medium = _save(db, MediumRow(release_id=release.release_id, position=1))
    track = _save(
        db,
        ReleaseTrackRow(
            medium_id=medium.medium_id,
            recording_id=recording.recording_id,
            artist_credit_id=artist,
            sequence_no=1,
            title="Song",
        ),
    )
    _check(db)
    _link(db, "RECORDING", recording.recording_id, uuid4())
    _check(db)
    _link(db, "RELEASE", release.release_id, uuid4())
    _check(db, _implicit())
    conflict = _save(
        db,
        ReleaseTrackRow(
            medium_id=medium.medium_id,
            recording_id=recording.recording_id,
            artist_credit_id=album_artist,
            sequence_no=2,
            title="Song",
        ),
    )
    _check(db)
    conflict.deleted_at = NOW
    _check(db, _implicit())
    track.deleted_at = NOW
    _check(db)

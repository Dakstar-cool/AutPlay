from datetime import UTC, datetime, timedelta
from hashlib import sha256
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.library_runtime import LibraryRepository
from autplay.adapters.postgresql.playlist_themes import analyze_due, playlist_snapshot
from autplay.adapters.postgresql.readiness import PostgreSQLReadinessProbe
from autplay.domain.library import CreateUnresolvedTrack
from autplay.domain.playlist_themes import EXAMPLES
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker

from .conftest import DatabaseHarness
from .test_library_search import _track
from .test_music_library import owner

SYNTH_TITLE = "Синты 🎛️"
SYNTH_LIST = UUID("44444444-4444-4444-8444-444444444444")
SYNTH_REFS = (
    UUID("88888888-8888-4888-8888-888888888888"),
    UUID("77777777-7777-4777-8777-777777777777"),
)


def _seed_synths(sessions: sessionmaker[Session]) -> UUID:
    """Same synthetic playlist as the Android loopback test, before the cache exists."""
    principal = owner(sessions)
    with sessions.begin() as s:
        s.execute(
            text("""INSERT INTO playlist.playlist(playlist_id,owner_user_id,name)
                    VALUES (:id,:owner,:name)"""),
            {"id": SYNTH_LIST, "owner": principal.user_id, "name": SYNTH_TITLE},
        )
        for i, ref in enumerate(SYNTH_REFS):
            LibraryRepository(s).create_unresolved(
                principal,
                CreateUnresolvedTrack(ref, f"Track {i}", "Artist", "Album"),
                now=datetime.now(UTC),
            )
            s.execute(
                text("""INSERT INTO playlist.playlist_entry(
                        playlist_id,user_track_ref_id,position_key,added_by_user_id)
                        VALUES (:id,:ref,:pos,:owner)"""),
                {"id": SYNTH_LIST, "ref": ref, "pos": str(i), "owner": principal.user_id},
            )
            s.execute(
                text("""INSERT INTO library.track_metadata(user_track_ref_id,state,document)
                        VALUES (:ref,'READY','{"fields":{"moods":["electronic"]}}')"""),
                {"ref": ref},
            )
    return principal.user_id


def _set_synth_genre(sessions: sessionmaker[Session], enabled: bool) -> None:
    with sessions.begin() as s:
        s.execute(text("SET LOCAL lock_timeout = '2s'"))
        s.execute(
            text("""UPDATE library.track_metadata SET document=jsonb_set(
                    document,'{fields,genres}',CAST(:labels AS jsonb))
                    WHERE user_track_ref_id=ANY(:refs)"""),
            {"labels": '["Electronic","EDM"]' if enabled else "[]", "refs": list(SYNTH_REFS)},
        )


def _synth_scores(titles: list[str]) -> list[list[float]]:
    assert titles == [SYNTH_TITLE]
    return [[0.87 if key == "electronic" else 0.85 for key, _ in EXAMPLES]]


def test_prediction_discards_votes_changed_during_scoring_and_retries(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    night = datetime(2026, 12, 21, tzinfo=UTC)
    proof = {SYNTH_LIST: sha256(SYNTH_TITLE.encode()).hexdigest()}
    try:
        who = _seed_synths(sessions)
        _set_synth_genre(sessions, True)
        assert playlist_snapshot(sessions, who, proof) == {}

        def change_metadata(titles: list[str]) -> list[list[float]]:
            _set_synth_genre(sessions, False)
            return _synth_scores(titles)

        analyze_due(sessions, night, predict=change_metadata)
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night, predict=_synth_scores) == 1
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night, predict=_synth_scores) == 0
    finally:
        engine.dispose()


def test_prediction_rechecks_cached_sibling_after_taste_exclusion(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    night = datetime(2026, 12, 21, tzinfo=UTC)
    proof = {SYNTH_LIST: sha256(SYNTH_TITLE.encode()).hexdigest()}
    try:
        who = _seed_synths(sessions)
        _set_synth_genre(sessions, True)
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night, predict=_synth_scores) == 1
        assert str(SYNTH_LIST) in playlist_snapshot(sessions, who, proof)
        other = uuid4()
        with sessions.begin() as s:
            s.execute(
                text("""INSERT INTO playlist.playlist(playlist_id,owner_user_id,name)
                        VALUES (:id,:owner,'Orbit')"""),
                {"id": other, "owner": who},
            )
            s.execute(
                text("""INSERT INTO playlist.playlist_entry(
                        playlist_id,user_track_ref_id,position_key,added_by_user_id)
                        VALUES (:id,:ref,'0',:owner)"""),
                {"id": other, "owner": who, "ref": SYNTH_REFS[0]},
            )
        proof[other] = sha256(b"Orbit").hexdigest()
        assert set(playlist_snapshot(sessions, who, proof)) == {str(SYNTH_LIST)}

        def exclude_track(titles: list[str]) -> list[list[float]]:
            assert titles == ["Orbit"]  # The first playlist is a cache hit.
            with sessions.begin() as s:
                s.execute(text("SET LOCAL lock_timeout = '2s'"))
                s.execute(
                    text("""INSERT INTO library.user_track_preference
                            (user_track_ref_id, excluded_from_taste) VALUES (:ref, true)"""),
                    {"ref": SYNTH_REFS[1]},
                )
            return [[0.98 if key == "electronic" else 0.50 for key, _ in EXAMPLES]]

        today = night + timedelta(days=1)
        analyze_due(sessions, today, predict=exclude_track)
        stored = playlist_snapshot(sessions, who, proof)
        assert set(stored) == {str(other)}
        assert analyze_due(sessions, today, predict=_synth_scores) == 1
        assert playlist_snapshot(sessions, who, proof) == stored
        assert analyze_due(sessions, today, predict=_synth_scores) == 0
    finally:
        engine.dispose()


def test_prediction_preserves_a_newer_projection_after_inputs_revert(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    night = datetime(2026, 12, 21, tzinfo=UTC)
    proof = {SYNTH_LIST: sha256(SYNTH_TITLE.encode()).hexdigest()}
    try:
        who = _seed_synths(sessions)
        _set_synth_genre(sessions, True)
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night, predict=_synth_scores) == 1
        _set_synth_genre(sessions, False)
        today = night + timedelta(days=1)

        def restore_and_confirm(titles: list[str]) -> list[list[float]]:
            # A second transaction confirms the original result for the new night.
            _set_synth_genre(sessions, True)
            with sessions.begin() as s:
                s.execute(text("SET LOCAL lock_timeout = '2s'"))
                s.execute(
                    text("""UPDATE playlist.wave_analysis SET checked_night=:night
                            WHERE playlist_id=:id"""),
                    {"night": today.date(), "id": SYNTH_LIST},
                )
            return _synth_scores(titles)

        analyze_due(sessions, today, predict=restore_and_confirm)
        stored = playlist_snapshot(sessions, who, proof).get(str(SYNTH_LIST))
        assert isinstance(stored, dict) and stored["topics"] == {"electronic": 0.8}
        assert analyze_due(sessions, today, predict=_synth_scores) == 0
    finally:
        engine.dispose()


def test_populated_upgrade_genre_evidence_and_cache_rollback(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    db = empty_database_name
    database_harness.upgrade(db, "0090_track_liked_at")
    engine = create_engine(database_harness.database_url(db))
    sessions = sessionmaker(engine)
    previous = PostgreSQLReadinessProbe(engine, "0095_artist_subscription")
    current = PostgreSQLReadinessProbe(engine)
    night = datetime(2026, 12, 21, tzinfo=UTC)
    proof = {SYNTH_LIST: sha256(SYNTH_TITLE.encode()).hexdigest()}
    try:
        who = _seed_synths(sessions)
        database_harness.upgrade(db, previous.expected_head)
        assert previous.check().ready and not current.check().ready
        database_harness.upgrade(db)
        assert current.check().ready and not previous.check().ready
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night, predict=_synth_scores) == 1
        assert playlist_snapshot(sessions, who, proof) == {}
        _set_synth_genre(sessions, True)
        assert analyze_due(sessions, night + timedelta(days=1), predict=_synth_scores) == 1
        snapshot = playlist_snapshot(sessions, who, proof)
        result = snapshot[str(SYNTH_LIST)]
        assert isinstance(result, dict) and result["topics"] == {"electronic": 0.8}

        database_harness.downgrade(db, previous.expected_head)
        assert previous.check().ready and not current.check().ready
        with sessions.begin() as s:
            assert s.scalar(text("SELECT to_regclass('playlist.wave_analysis')")) is None
            assert list(
                s.scalars(
                    text("""SELECT user_track_ref_id FROM playlist.playlist_entry
                        WHERE playlist_id=:id ORDER BY position_key"""),
                    {"id": SYNTH_LIST},
                )
            ) == list(SYNTH_REFS)
        database_harness.upgrade(db)
        assert current.check().ready and not previous.check().ready
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night + timedelta(days=1), predict=_synth_scores) == 1
        assert playlist_snapshot(sessions, who, proof) == snapshot
        _set_synth_genre(sessions, False)
        assert analyze_due(sessions, night + timedelta(days=2), predict=_synth_scores) == 1
        assert playlist_snapshot(sessions, who, proof) == {}
    finally:
        engine.dispose()


def test_private_nightly_snapshot_cache_content_and_restart(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    principal = owner(sessions)
    who = principal.user_id
    other = owner(sessions).user_id
    key = uuid4()
    info = {"id": key, "owner": who, "name": "Убиться"}
    proof = {key: sha256("Убиться".encode()).hexdigest()}
    night = datetime(2026, 12, 20, 0, 5, tzinfo=UTC)
    calls = []

    def predict(titles: list[str]) -> list[list[float]]:
        calls.append(titles)
        return [[0.86 if k in {"sad", "aggressive"} else 0.80 for k, _ in EXAMPLES]]

    try:
        with sessions.begin() as s:
            s.execute(
                text("""INSERT INTO playlist.playlist(playlist_id,owner_user_id,name)
                        VALUES (:id,:owner,:name)"""),
                info,
            )
            refs = [_track(s, principal, title=f"Track {i}")[0] for i in range(2)]
            for index, ref in enumerate([*refs, refs[0]]):
                s.execute(
                    text("""INSERT INTO playlist.playlist_entry(
                    playlist_id,user_track_ref_id,position_key,added_by_user_id)
                    VALUES (:id,:ref,:pos,:owner)"""),
                    {**info, "ref": ref, "pos": str(index)},
                )
            for ref in refs:
                s.execute(
                    text("""INSERT INTO library.track_metadata(user_track_ref_id,state,document)
                    VALUES (:ref,'READY','{"fields":{"moods":["sad","sad"]}}')"""),
                    {"ref": ref},
                )
        assert playlist_snapshot(sessions, other, proof) == {}
        assert playlist_snapshot(sessions, who, {key: "a" * 64}) == {}
        assert analyze_due(sessions, night, predict=predict) == 0
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, night + timedelta(hours=5), predict=predict) == 0
        with sessions.begin() as s:
            s.execute(text("SELECT pg_advisory_xact_lock(118, 4)"))
            assert analyze_due(sessions, night, predict=predict) == 0
        assert calls == []
        assert analyze_due(sessions, night, predict=predict) == 1
        assert analyze_due(sessions, night, predict=predict) == 0
        assert calls == [["Убиться"]]
        signature = sha256(("Убиться\n" + "\n".join(sorted(map(str, refs)))).encode()).hexdigest()
        assert playlist_snapshot(sessions, who, proof) == {
            str(key): {
                "signature": signature,
                "topics": {"sad": 0.8},
                "expires_ms": int(datetime(2026, 12, 23, tzinfo=UTC).timestamp() * 1000),
            }
        }
        assert playlist_snapshot(sessions, other, proof) == {}
        assert playlist_snapshot(sessions, who, {key: "a" * 64}) == {}
        assert analyze_due(sessions, night + timedelta(days=1), predict=predict) == 1
        assert len(calls) == 1
        with sessions.begin() as s:
            s.execute(
                text("""INSERT INTO library.user_track_preference
                (user_track_ref_id, preference) VALUES (:ref,'DISLIKED')"""),
                {"ref": refs[1]},
            )
        assert analyze_due(sessions, night + timedelta(days=2), predict=predict) == 1
        assert playlist_snapshot(sessions, who, proof) == {}
        assert len(calls) == 2  # A duplicate entry alone cannot establish consensus.
        with sessions.begin() as s:
            s.execute(
                text("DELETE FROM library.user_track_preference WHERE user_track_ref_id=:ref"),
                {"ref": refs[1]},
            )
            s.execute(
                text("""UPDATE library.track_metadata SET
                document='{"fields":{"moods":["aggressive"]}}'
                WHERE user_track_ref_id=ANY(:ids)"""),
                {"ids": refs},
            )
        day = night + timedelta(days=3)

        def fail(titles: list[str]) -> list[list[float]]:
            raise ValueError("model unavailable")

        with pytest.raises(ValueError):
            analyze_due(sessions, day, predict=fail)
        assert analyze_due(sessions, day, predict=predict) == 1
        snapshot = playlist_snapshot(sessions, who, proof)[str(key)]
        assert isinstance(snapshot, dict) and snapshot["topics"] == {"aggressive": 0.8}
        with sessions.begin() as s:
            s.execute(
                text("UPDATE playlist.playlist SET name='Другое' WHERE playlist_id=:id"), info
            )
        assert playlist_snapshot(sessions, who, proof) == {}
        assert analyze_due(sessions, day + timedelta(days=1), predict=predict) == 0
        new_proof = {key: sha256("Другое".encode()).hexdigest()}
        assert playlist_snapshot(sessions, who, new_proof) == {}
        assert analyze_due(sessions, day, predict=predict) == 0
        # A window spanning midnight still counts as a single night.
        following = day + timedelta(days=1, hours=23)
        assert analyze_due(sessions, following, hour_utc=23, predict=predict) == 1
        midnight = following + timedelta(hours=1)
        assert analyze_due(sessions, midnight, hour_utc=23, predict=predict) == 0
        assert calls[-1] == ["Другое"]
        with sessions.begin() as s:
            s.execute(
                text("UPDATE playlist.playlist SET deleted_at=now() WHERE playlist_id=:id"), info
            )
        assert analyze_due(sessions, day + timedelta(days=3), predict=predict) == 0
        assert playlist_snapshot(sessions, who, new_proof) == {}
    finally:
        engine.dispose()

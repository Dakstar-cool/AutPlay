"""Optional QA167 vector store tested against the released Vault schema."""

from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.confirmed_edition import musicbrainz_reference
from autplay.adapters.postgresql.models import LibraryEntryRow, UserTrackRefRow
from autplay.adapters.postgresql.qa167_vectors import MODEL, install, neighbors, publish_vectors
from autplay.domain.auth import Principal
from autplay.domain.qa167 import MODEL as CURRENT_MODEL
from sqlalchemy import create_engine, text
from sqlalchemy.exc import IntegrityError
from sqlalchemy.orm import Session, sessionmaker

from .conftest import DatabaseHarness
from .test_music_library import owner
from .test_track_metadata_acquisition import publish_audio

PROFILE = "a" * 64
OTHER = "b" * 64


def _audio(
    sessions: sessionmaker[Session], principal: Principal, vector: list[float]
) -> dict[str, Any]:
    with sessions.begin() as s:
        ref = UserTrackRefRow(
            user_id=principal.user_id,
            raw_title=str(uuid4()),
            raw_artist="QA167",
            resolution_status="UNRESOLVED",
        )
        s.add(ref)
        s.flush()
        ref_id = ref.user_track_ref_id
        s.add(
            LibraryEntryRow(
                user_id=principal.user_id,
                user_track_ref_id=ref_id,
                source="IMPORT",
                availability_status="LOCAL",
            )
        )
    variant = publish_audio(sessions, principal, ref_id)
    with sessions.begin() as s:
        recording, digest = s.execute(
            text("""
            SELECT recording_id, encode(o.sha256,'hex') FROM vault.audio_variant v
            JOIN vault.vault_object o USING(vault_object_id) WHERE audio_variant_id=:id
        """),
            {"id": variant},
        ).one()
    return {
        "recording_id": str(recording),
        "variant_id": str(variant),
        "input_sha256": digest,
        "profile_sha256": PROFILE,
        "model_sha256": CURRENT_MODEL,
        "vector": vector,
    }


def test_install_and_replay_on_released_schema(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    assert MODEL == CURRENT_MODEL
    database_harness.upgrade(empty_database_name, "0099_portable_kinds")
    engine = create_engine(database_harness.database_url(empty_database_name))
    sessions = sessionmaker(engine)
    try:
        user = owner(sessions)
        row = _audio(sessions, user, [0.2] * 9347)
        other = _audio(sessions, user, [0.3] * 9347)
        recording = UUID(row["recording_id"])
        with sessions.begin() as s:
            uid = user.user_id
            assert publish_vectors(s, uid, [row])["eligible"] == 1
            assert neighbors(s, uid, recording, PROFILE) == []
            with pytest.raises(ValueError, match="Install"):
                publish_vectors(s, uid, [row], apply=True)
            install(s)
            assert publish_vectors(s, uid, [row, other], apply=True)["applied"] == 2
            install(s)
            assert publish_vectors(s, uid, [row, other], apply=True)["unchanged"] == 2
            s.execute(
                text("""
                INSERT INTO vault.vault_replica
                    (vault_object_id,storage_backend,storage_key,replica_status,verified_at)
                SELECT vault_object_id,'LOCAL_FILESYSTEM',uuidv7()::text,'AVAILABLE',now()
                FROM vault.audio_variant
            """)
            )
            hits = neighbors(s, uid, recording, PROFILE)
            assert len(hits) == 1 and hits[0].similarity == pytest.approx(1, abs=1e-3)
            assert s.scalar(text("SELECT count(*) FROM ml.recording_embedding")) == 0
            artist = str(uuid4())
            external = musicbrainz_reference(s, "ARTIST", artist)
            external.artist_id = s.scalar(
                text("""
                SELECT artist_id FROM catalog.artist_credit_name
                JOIN catalog.recording USING(artist_credit_id) WHERE recording_id=:id
            """),
                {"id": hits[0].recording_id},
            )
            s.flush()
            s.execute(
                text("""
                INSERT INTO account.portable_record
                    (user_id,record_id,kind,document,content_hash,created_at,updated_at)
                VALUES (:owner,uuidv7(),'ARTIST_EXCLUSION',
                        jsonb_build_object('artist_id',CAST(:artist AS text),'excluded',true),
                        sha256('test'::bytea),now(),now())
            """),
                {"owner": uid, "artist": "mb:" + artist},
            )
            assert neighbors(s, uid, recording, PROFILE) == []
            s.execute(
                text("""
                UPDATE account.portable_record SET document=document || '{"excluded": false}'::jsonb
                WHERE kind='ARTIST_EXCLUSION'
            """)
            )
            assert neighbors(s, uid, recording, PROFILE) == hits
            for title, expected in (("matching title", []), (" ", hits)):
                s.execute(
                    text("UPDATE catalog.recording SET normalized_title=:title"), {"title": title}
                )
                assert neighbors(s, uid, recording, PROFILE) == expected
    finally:
        engine.dispose()


def test_profile_conflicts_and_visibility(database_url: str) -> None:
    engine = create_engine(database_url)
    sessions = sessionmaker(engine)
    try:
        user = owner(sessions)
        uid = user.user_id
        stranger = owner(sessions)
        seed = _audio(sessions, user, [1, 0])
        first = _audio(sessions, user, [4, 3])
        second = _audio(sessions, user, [0, 1])
        foreign = _audio(sessions, stranger, [1, 0])
        recording, a, b = [UUID(t["recording_id"]) for t in (seed, first, second)]
        with sessions.begin() as s:
            install(s)
            for vector in (
                [],
                [0.0],
                [1e-40],
                [True],
                ["1"],
                [float("inf")],
                [float("nan")],
                [1.0] * 9348,
            ):
                with pytest.raises(ValueError):
                    publish_vectors(s, uid, [{**seed, "vector": vector}], apply=True)
            for rows in (
                [seed, seed],
                [seed, {**first, "vector": [1]}],
                [seed, {**first, "profile_sha256": OTHER}],
                [{**seed, "model_sha256": OTHER}],
            ):
                with pytest.raises(ValueError):
                    publish_vectors(s, uid, rows, apply=True)
            for key, wrong in (("variant_id", str(uuid4())), ("input_sha256", "0" * 64)):
                assert publish_vectors(s, uid, [{**seed, key: wrong}], apply=True)["stale"] == 1
            assert publish_vectors(s, uid, [foreign], apply=True)["unavailable"] == 1
            assert publish_vectors(s, stranger.user_id, [foreign], apply=True)["applied"] == 1
            assert publish_vectors(s, uid, [seed], apply=True)["applied"] == 1
            for apply in (True, False):
                for bad_vector in ([1], [1, 1]):
                    with pytest.raises(ValueError, match="conflict"):
                        publish_vectors(s, uid, [{**seed, "vector": bad_vector}], apply=apply)
            with pytest.raises(IntegrityError), s.begin_nested():
                s.execute(text("UPDATE ml.qa167_vector SET embedding='[1,2,3]'"))
            assert publish_vectors(s, uid, [first, second], apply=True)["applied"] == 2
            alt = [{**t, "profile_sha256": OTHER, "vector": [1]} for t in (seed, second)]
            assert publish_vectors(s, uid, alt, apply=True)["applied"] == 2
            assert neighbors(s, stranger.user_id, recording, PROFILE) == []
            assert neighbors(s, uid, UUID(foreign["recording_id"]), PROFILE) == []
            assert [n.recording_id for n in neighbors(s, uid, recording, OTHER)] == [b]
            hits = neighbors(s, uid, recording, PROFILE)
            assert [n.recording_id for n in hits] == [a, b]
            assert [n.similarity for n in hits] == pytest.approx([0.8, 0])
            assert neighbors(s, uid, recording, PROFILE, limit=1) == hits[:1]
            assert neighbors(s, uid, recording, PROFILE, excluded_recording_ids=(a, a)) == hits[1:]
            refs = {hit.recording_id: hit.user_track_ref_id for hit in hits}
            s.execute(
                text("""
                INSERT INTO library.user_track_preference
                    (user_track_ref_id, preference, excluded_from_taste, updated_at)
                VALUES (:a,'DISLIKED',false,now()-interval '1 minute'),
                       (:b,'NEUTRAL',true,now()-interval '1 minute')
            """),
                {"a": refs[a], "b": refs[b]},
            )
            s.execute(
                text("""
                INSERT INTO library.portable_taste_signal
                    (user_id,record_id,user_track_ref_id,interaction,weight,occurred_at_ms,updated_at)
                VALUES (:owner,uuidv7(),:a,'LIKE',1,0,now()),
                       (:owner,uuidv7(),:b,'COMPLETE',1,0,now())
                """),
                {"owner": uid, "a": refs[a], "b": refs[b]},
            )
            assert neighbors(s, uid, recording, PROFILE) == []
            s.execute(text("DELETE FROM library.user_track_preference"))
            s.execute(
                text("""
                INSERT INTO library.portable_taste_signal
                    (user_id,record_id,user_track_ref_id,interaction,weight,occurred_at_ms,updated_at)
                VALUES (:owner,uuidv7(),:a,'DISLIKE',-1,1,now()),
                       (:owner,uuidv7(),:b,'SKIP',-1,1,now())
            """),
                {"owner": uid, "a": refs[a], "b": refs[b]},
            )
            assert neighbors(s, uid, recording, PROFILE) == hits[1:]
            s.execute(
                text("""
                INSERT INTO library.portable_taste_signal
                    (user_id,record_id,user_track_ref_id,interaction,weight,occurred_at_ms,updated_at)
                VALUES (:owner,uuidv7(),:ref,'EXCLUDE',0,2,now())
            """),
                {"owner": uid, "ref": refs[a]},
            )
            assert neighbors(s, uid, recording, PROFILE) == hits[1:]
            assert neighbors(s, uid, a, PROFILE) == []
            with s.begin_nested() as sp:
                s.execute(
                    text("""
                    INSERT INTO library.track_metadata(user_track_ref_id,document)
                    VALUES (:ref,'{"qa167_withdrawn": true}')
                    """),
                    {"ref": refs[b]},
                )
                assert publish_vectors(s, uid, [second], apply=True)["protected"] == 1
                assert neighbors(s, uid, recording, PROFILE) == []
                sp.rollback()
            with s.begin_nested() as sp:
                s.execute(text("UPDATE ml.qa167_vector SET input_sha256=sha256('wrong'::bytea)"))
                assert neighbors(s, uid, recording, PROFILE) == []
                sp.rollback()
            s.execute(
                text("""
                UPDATE library.library_entry SET removed_at=now() WHERE user_track_ref_id=:ref
            """),
                {"ref": refs[b]},
            )
            assert neighbors(s, uid, recording, PROFILE) == []
            s.execute(
                text("""
                INSERT INTO library.library_entry
                    (user_id,user_track_ref_id,source,availability_status)
                VALUES (:owner,:ref,'IMPORT','VAULT')
            """),
                {"owner": uid, "ref": refs[b]},
            )
            assert neighbors(s, uid, recording, PROFILE) == []
            assert publish_vectors(s, uid, [second], apply=True)["applied"] == 1
            assert neighbors(s, uid, recording, PROFILE) == hits[1:]
            s.execute(
                text("""
                UPDATE vault.vault_replica SET replica_status='MISSING'
                WHERE vault_object_id=(SELECT vault_object_id FROM vault.audio_variant
                                       WHERE audio_variant_id=:id)
            """),
                {"id": hits[1].audio_variant_id},
            )
            assert neighbors(s, uid, recording, PROFILE) == []
    finally:
        engine.dispose()

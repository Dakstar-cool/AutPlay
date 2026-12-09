from datetime import UTC, datetime, timedelta
from uuid import uuid4

import pytest
from autplay.adapters.postgresql.auth_runtime import SqlAlchemyAuthRepository
from autplay.application.music_account_reset import (
    MusicAccountReset,
    MusicResetConflict,
    music_reset_journal_epoch,
)
from autplay.application.sync import SyncError, SyncService
from autplay.domain.auth import AccountRole, Principal
from sqlalchemy import create_engine, text
from sqlalchemy.orm import sessionmaker

from .test_sync_runtime import _event
from .test_wave_runtime import _principal


def test_music_reset_preserves_login_and_fences_old_devices(database_url: str) -> None:
    engine = create_engine(database_url)
    try:
        sessions = sessionmaker(engine)
        with sessions.begin() as s:
            owner = _principal(s, "Reset owner")
            other = _principal(s, "Other account")
            offline = Principal(owner.user_id, uuid4(), uuid4(), AccountRole.USER)
            s.execute(
                text("""
                INSERT INTO account.device(device_id,user_id,device_name,platform,app_version)
                VALUES(:device,:owner,'Offline phone','ANDROID','1.1.4')
            """),
                {"device": offline.device_id, "owner": offline.user_id},
            )
            for subject in (owner, other, offline):
                s.execute(
                    text("""
                    INSERT INTO account.user_session(
                        session_id,user_id,device_id,refresh_token_hash,expires_at
                    ) VALUES(:session,:owner,:device,:digest,:expires)
                """),
                    {
                        "session": subject.session_id,
                        "owner": subject.user_id,
                        "device": subject.device_id,
                        "digest": uuid4().bytes + uuid4().bytes,
                        "expires": datetime.now(UTC) + timedelta(days=1),
                    },
                )
            for subject in (owner, other):
                s.execute(
                    text("""
                    WITH ref AS (
                        INSERT INTO library.user_track_ref(user_id,raw_title,raw_artist)
                        VALUES (:owner,'Song','Artist') RETURNING user_track_ref_id
                    ), entry AS (
                        INSERT INTO library.library_entry(user_id,user_track_ref_id,source)
                        SELECT :owner,user_track_ref_id,'LOCAL' FROM ref
                    )
                    INSERT INTO library.user_track_preference(user_track_ref_id,preference)
                    SELECT user_track_ref_id,'LIKED' FROM ref
                """),
                    {"owner": subject.user_id},
                )
                s.execute(
                    text(
                        "INSERT INTO playlist.playlist(owner_user_id,name) "
                        "VALUES(:owner,'Playlist')"
                    ),
                    {"owner": subject.user_id},
                )
                s.execute(
                    text("""
                    WITH recommendation AS (
                        INSERT INTO ml.recommendation_request(user_id,model_bundle_version,
                            candidate_policy_version,filter_policy_version,reranker_version,seed)
                        VALUES(:owner,'test','test','test','test',1)
                        RETURNING recommendation_request_id
                    )
                    INSERT INTO library.listening_event(user_id,device_id,user_track_ref_id,
                        started_at,played_ms,recommendation_request_id)
                    SELECT :owner,:device,ref.user_track_ref_id,clock_timestamp(),45000,
                           recommendation.recommendation_request_id
                    FROM recommendation CROSS JOIN library.user_track_ref ref
                    WHERE ref.user_id=:owner
                """),
                    {"owner": subject.user_id, "device": subject.device_id},
                )
                s.execute(
                    text("""
                    INSERT INTO account.portable_record(user_id,record_id,kind,document,
                        content_hash,created_at,updated_at)
                    VALUES(:owner,:record,'PREFERENCE','{}',:hash,clock_timestamp(),clock_timestamp())
                """),
                    {"owner": subject.user_id, "record": uuid4(), "hash": b"x" * 32},
                )
        sync = SyncService(engine, cursor_secret=b"x" * 32)

        def bind_body(actor: Principal, epoch: str) -> dict[str, object]:
            return {
                "protocol_version": 1,
                "user_id": str(actor.user_id),
                "device_id": str(actor.device_id),
                "server_profile_id": str(uuid4()),
                "journal_epoch": epoch,
                "device_name": "Android",
                "platform": "ANDROID",
                "app_version": "1.1.5",
            }

        # Give each pre-reset device its own immutable journal.

        previous_epoch = uuid4()
        old_body = bind_body(offline, str(previous_epoch))
        sync.bind(offline, old_body)
        offline_event = _event(
            offline,
            uuid4(),
            1,
            "USER_TRACK_REF_CREATED",
            "USER_TRACK_REF",
            {"raw_title": "Unsynced song", "raw_artist": "Artist"},
        )
        old_push = {**old_body, "events": [offline_event]}
        sync.bind(owner, bind_body(owner, str(uuid4())))
        service = MusicAccountReset(sessions)
        operation = uuid4()
        assert service.start(owner, operation, None) == {
            "reset_id": str(operation),
            "pending": True,
        }
        assert service.start(owner, operation, None)["pending"] is True
        assert service.status(offline)["pending"] is True
        assert sync.push(offline, old_push, uuid4())["acks"][0]["error"]["code"] == (
            "JOURNAL_RESET_REQUIRED"
        )
        assert service.status(other) == {"reset_id": None, "pending": False}
        with pytest.raises(SyncError, match="ACCOUNT_MUSIC_RESET_REQUIRED"):
            sync.bind(offline, old_body)
        with pytest.raises(MusicResetConflict):
            service.start(offline, uuid4(), operation)
        with pytest.raises(MusicResetConflict):
            service.acknowledge(other, operation, uuid4())
        with sessions() as s:
            authenticated = SqlAlchemyAuthRepository(s).load_active_principal(
                user_id=offline.user_id,
                device_id=offline.device_id,
                session_id=offline.session_id,
                now=datetime.now(UTC),
            )
            assert authenticated is not None
            assert authenticated.pending_music_reset_id == operation
            for subject, rows in ((owner, 0), (other, 1)):
                for query in (
                    "SELECT count(*) FROM library.library_entry WHERE user_id=:owner",
                    "SELECT count(*) FROM library.listening_event WHERE user_id=:owner",
                    "SELECT count(*) FROM ml.recommendation_request WHERE user_id=:owner",
                    "SELECT count(*) FROM account.portable_record WHERE user_id=:owner",
                    "SELECT count(*) FROM library.user_track_ref "
                    "WHERE user_id=:owner AND deleted_at IS NULL",
                    "SELECT count(*) FROM playlist.playlist "
                    "WHERE owner_user_id=:owner AND deleted_at IS NULL",
                    "SELECT count(*) FROM library.user_track_preference "
                    "JOIN library.user_track_ref USING(user_track_ref_id) WHERE user_id=:owner",
                ):
                    assert s.scalar(text(query), {"owner": subject.user_id}) == rows
                assert (
                    s.scalar(
                        text("SELECT status FROM account.user_account WHERE user_id=:owner"),
                        {"owner": subject.user_id},
                    )
                    == "ACTIVE"
                )
                assert (
                    s.scalar(
                        text(
                            "SELECT count(*) FROM account.user_session "
                            "WHERE user_id=:owner AND revoked_at IS NULL"
                        ),
                        {"owner": subject.user_id},
                    )
                    > 0
                )
        with pytest.raises(MusicResetConflict):
            service.acknowledge(offline, operation, previous_epoch)
        clean_epoch = music_reset_journal_epoch(operation, offline.device_id)
        assert service.acknowledge(offline, operation, clean_epoch)["pending"] is False
        assert service.acknowledge(offline, operation, clean_epoch)["pending"] is False
        with pytest.raises(SyncError, match="JOURNAL_RESET_REQUIRED"):
            sync.bind(offline, old_body)
        assert sync.push(offline, old_push, uuid4())["acks"][0]["error"]["code"] == (
            "JOURNAL_RESET_REQUIRED"
        )
        sync.bind(offline, {**old_body, "journal_epoch": str(clean_epoch)})
    finally:
        engine.dispose()

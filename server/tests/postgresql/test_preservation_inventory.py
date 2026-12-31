import hashlib
from uuid import uuid4

import pytest
from autplay.application.preservation_inventory import archived_inventory, inventory
from autplay.application.preservation_vault import held_file, retain_uploads
from sqlalchemy import text

from . import test_media_source

inventory_media = test_media_source.media


@pytest.mark.parametrize("inventory_media", ["ANDROID"], indirect=True)
def test_inventory_is_owner_scoped_and_repeatable(
    inventory_media: test_media_source.Harness,
) -> None:
    media = inventory_media
    owner = media.principal.user_id
    with media.sessions() as session:
        session.execute(text("SET TRANSACTION READ ONLY"))
        assert inventory(session, uuid4()) == []
        rows = inventory(session, owner)
        assert inventory(session, owner) == rows
        [row] = rows
        assert row["vault_object_id"] == media.object_id
        assert row["file_status"] == "in_vault"
        assert row["edition_status"] == "unknown"
    with media.sessions() as session:
        session.execute(
            text("UPDATE vault.vault_replica SET verified_at=NULL WHERE vault_object_id=:id"),
            {"id": media.object_id},
        )
        [missing] = inventory(session, owner)
        assert missing["file_status"] == "no_verified_file"
        assert missing["sha256"] is None
        session.execute(
            text("UPDATE library.library_entry SET removed_at=now() WHERE user_id=:owner"),
            {"owner": owner},
        )
        assert inventory(session, owner) == []


@pytest.mark.parametrize("inventory_media", ["ANDROID"], indirect=True)
def test_archived_inventory_groups_noncatalog_upload_and_verified_version(
    inventory_media: test_media_source.Harness,
) -> None:
    media = inventory_media
    owner = media.principal.user_id
    args = {
        "owner": owner,
        "device": media.principal.device_id,
        "recording": media.recording,
        "variant": media.variant,
        "object": media.object_id,
    }
    with media.sessions.begin() as session:
        # A canonical link by itself is not evidence that these bytes are original.
        assert archived_inventory(session, owner) == []
        session.execute(
            text("DELETE FROM vault.recording_canonical_variant WHERE recording_id=:recording"),
            args,
        )
        session.execute(
            text("""
                WITH job AS (
                    INSERT INTO jobs.job(job_type,schema_version,user_id)
                    VALUES ('IMPORT',1,:owner) RETURNING job_id
                )
                INSERT INTO vault.upload_session(
                    user_id,device_id,target_recording_id,idempotency_key,request_hash,
                    computed_sha256,expected_size,received_size,chunk_size,max_chunks,chunk_count,
                    staging_key,state,job_id,vault_object_id,audio_variant_id,
                    sealed_at,completed_at,expires_at
                )
                SELECT :owner,:device,:recording,'inventory-test',o.sha256,
                       o.sha256,o.byte_size,o.byte_size,1024,1,1,'test','COMMITTED',
                       job.job_id,:object,:variant,now(),now(),now()+interval '1 day'
                FROM job CROSS JOIN vault.vault_object o WHERE o.vault_object_id=:object
            """),
            args,
        )
        [upload] = archived_inventory(session, owner)
        assert upload["vault_object_id"] == media.object_id
        assert upload["uploads"] and not upload["versions"]
        assert held_file(session, owner, str(upload["sha256"])) == (media.object_id, media.variant)
        with session.begin_nested() as check:
            retain_uploads(session, owner)
            retain_uploads(session, owner)
            [retained] = archived_inventory(session, owner)
            evidence = retained["versions"]
            assert isinstance(evidence, list) and len(evidence) == 1
            assert evidence[0]["event"].startswith("upload-")
            # Existing protected uploads acquire a history entry when the media
            # worker later supplies a payload. A hash-only row is not a payload.
            payload = b"synthetic-chromaprint-evidence"
            session.execute(
                text("""
                INSERT INTO vault.audio_fingerprint(
                    audio_variant_id,algorithm,algorithm_version,duration_ms,
                    fingerprint_payload,fingerprint_hash
                )
                VALUES (:variant,'chromaprint','1.6.1',1000,:payload,NULL),
                       (:variant,'chromaprint','hash-only',1000,NULL,:digest)
                """),
                {**args, "payload": payload, "digest": hashlib.sha256(payload).digest()},
            )
            samples = text("""
                SELECT source,object_id,algorithm,digest,sequence,last_seen
                FROM discovery.preservation_print WHERE owner=:owner AND source='upload'
            """)
            retain_uploads(session, uuid4())
            assert not session.execute(samples, args).all()
            for block in ("corrupt=true", "decision='reject'", "removed_at=now()"):
                with session.begin_nested() as denied:
                    session.execute(
                        text(
                            f"UPDATE discovery.preservation_version SET {block} WHERE owner=:owner"
                        ),
                        args,
                    )
                    retain_uploads(session, owner)
                    assert not session.execute(samples, args).all()
                    denied.rollback()
            retain_uploads(session, owner)
            [sample] = session.execute(samples, args).all()
            assert sample.object_id == evidence[0]["event"].removeprefix("upload-")
            assert sample.algorithm == "vault:chromaprint:1.6.1"
            assert sample.digest == hashlib.sha256(payload).hexdigest()
            assert sample.sequence == 1
            retain_uploads(session, owner)
            assert session.execute(samples, args).all() == [sample]
            check.rollback()
        session.execute(
            text("""
                INSERT INTO discovery.preservation_case(owner,event,document)
                VALUES (:owner,'test','{}')
            """),
            args,
        )
        session.execute(
            text("""
                INSERT INTO discovery.preservation_version(
                    owner,event,revision,document,digest,object_id,variant_id,verified_at,restored_at
                )
                SELECT :owner,'test','one','{}',encode(sha256,'hex'),:object,:variant,now(),now()
                FROM vault.vault_object WHERE vault_object_id=:object
            """),
            args,
        )
    with media.sessions() as session:
        session.execute(text("SET TRANSACTION READ ONLY"))
        assert archived_inventory(session, uuid4()) == []
        [row] = archived_inventory(session, owner)
        assert row["uploads"] == upload["uploads"]
        assert row["local_available"] is True
        versions = row["versions"]
        assert isinstance(versions, list)
        [version] = versions
        assert version["verified_at"] and version["restored_at"]
        assert version["audio_variant_id"] == str(media.variant)
    with media.sessions() as session:
        session.execute(
            text("UPDATE library.library_entry SET removed_at=now() WHERE user_id=:owner"), args
        )
        [archived] = archived_inventory(session, owner)
        assert archived["versions"] and not archived["uploads"]
        session.execute(
            text("UPDATE discovery.preservation_version SET removed_at=now() WHERE owner=:owner"),
            args,
        )
        assert archived_inventory(session, owner) == []

"""Only audio already authorized for this owner can clear a pending intent."""

import hashlib
import json
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock, patch
from uuid import UUID, uuid4, uuid5

from autplay.adapters.external_collections import CollectionReader
from autplay.adapters.postgresql.catalogue_context import PostgresCatalogueContextRepository
from autplay.adapters.postgresql.models import (
    DeviceRow,
    ImportEntryRow,
    InternetAcquisitionRow,
    InternetSearchRow,
    JobRow,
    LibraryEntryRow,
    SyncEventRow,
    UploadSessionRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
)
from autplay.adapters.postgresql.models.playlist import ImportedTrackReferenceRow
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application import vault_recovery
from autplay.application.external_collections import ExternalCollections
from autplay.application.imports import ImportService
from autplay.application.job_worker import WorkerOutcome
from autplay.application.music_library import MusicLibraryService
from autplay.application.sync import _acquire_sync_owner_publish_lock, _bootstrap_projections
from autplay.application.vault_recovery import mark_ready, matched_pending_refs, reconcile_vault
from autplay.domain.auth import AccountRole, Principal
from autplay.domain.catalogue_context import CatalogueContextEntity, CatalogueTrackCard
from sqlalchemy import event, select, text
from sqlalchemy.orm import Session

from .test_import_identity_runtime import _run_import_worker
from .test_track_metadata import setup
from .test_track_metadata_acquisition import publish_audio


def _pending(s: Session, owner: UUID, source: str) -> UUID:
    ref = UserTrackRefRow(
        user_id=owner,
        raw_title="Original",
        raw_artist="Artist",
        raw_duration_ms=180000,
        resolution_status="UNRESOLVED",
    )
    s.add(ref)
    s.flush()
    s.add(
        LibraryEntryRow(
            user_id=owner,
            user_track_ref_id=ref.user_track_ref_id,
            source=source,
            availability_status="PENDING",
        )
    )
    s.flush()
    return ref.user_track_ref_id


def test_import_link_is_owned_repeatable_and_syncs_both_projections(database_url: str) -> None:
    engine, sessions, principal, ready, _ = setup(database_url)
    owner = principal.user_id
    try:
        variant = publish_audio(sessions, principal, ready)
        with sessions.begin() as s:
            recording = s.get_one(UserTrackRefRow, ready).recording_id
            assert recording is not None
            linked = _pending(s, owner, "IMPORT")
            pending = _pending(s, owner, "IMPORT")
            s.add(
                ImportedTrackReferenceRow(user_track_ref_id=linked, source_recording_id=recording)
            )
            s.add(UserTrackPreferenceRow(user_track_ref_id=linked, preference="LIKED"))
            job = JobRow(
                user_id=owner,
                state="CANCELLED",
                job_type="music.collection.track",
                schema_version=1,
                payload={"ref": str(linked)},
            )
            s.add(job)
            s.flush()
            assert not matched_pending_refs(s, owner)
            assert matched_pending_refs(s, owner, include_cancelled=True) == {linked}
            assert not mark_ready(s, uuid4(), pending, recording)
            assert not mark_ready(s, owner, pending, uuid4())
            checksum = s.scalar(
                text(
                    "SELECT o.sha256 FROM vault.audio_variant v JOIN vault.vault_object o "
                    "USING(vault_object_id) WHERE audio_variant_id=:variant"
                ),
                {"variant": variant},
            )
            assert checksum is not None
            assert not mark_ready(s, owner, pending, recording, expected_sha256=b"?" * 32)
            assert reconcile_vault(s, owner, include_cancelled=True)["applied"] == 0
            assert not reconcile_vault(s, uuid4(), include_cancelled=True, apply=True)["matched"]
            result = reconcile_vault(s, owner, include_cancelled=True, apply=True)
            assert result["published"] == 1 and result["retired"] == 0
            assert reconcile_vault(s, owner, include_cancelled=True, apply=True)["applied"] == 0
            assert s.get_one(UserTrackPreferenceRow, linked).preference == "LIKED"
            assert s.get_one(JobRow, job.job_id).state == "CANCELLED"
            assert s.get_one(UserTrackRefRow, linked).recording_id is None
            assert mark_ready(s, owner, pending, recording, expected_sha256=checksum)
            assert mark_ready(s, owner, pending, recording)
            assert not mark_ready(s, owner, pending, uuid4())
            assert (
                PostgresVaultRuntime(s).resolve_owner_playback_variant(
                    owner,
                    pending,
                    include_catalog=True,
                )
                == variant
            )
            events = list(
                s.scalars(
                    select(SyncEventRow).where(
                        SyncEventRow.user_id == owner,
                        SyncEventRow.aggregate_id.in_([pending, linked]),
                    )
                )
            )
            assert len(events) == 2
            for event in events:
                assert isinstance(event.payload, dict)
                assert event.payload["recording_id"] == str(recording)
            projection = _bootstrap_projections(s, owner, include_editions=True)
            assert (
                len(
                    [
                        r
                        for r in projection
                        if r[0] == "USER_TRACK_REF"
                        and r[1] in (linked, pending)
                        and r[3]["recording_id"] == str(recording)
                    ]
                )
                == 2
            )
            s.execute(text("UPDATE vault.vault_replica SET replica_status='MISSING'"))
            assert not mark_ready(s, owner, pending, recording)
    finally:
        engine.dispose()


def test_cancelled_collection_needs_stable_provider_identity(database_url: str) -> None:
    engine, sessions, principal, ready, _ = setup(database_url)
    owner = principal.user_id
    try:
        track = {
            "id": "12",
            "title": "Original",
            "artists": [{"name": "Artist"}],
            "durationMs": 180000,
        }
        source = Mock(
            return_value={
                "result": {"title": "test", "tracks": [{"track": track}], "trackCount": 1},
            }
        )
        service = ExternalCollections(sessions, CollectionReader(source))
        operation = uuid4()
        page = service.start(
            owner,
            operation,
            "https://music.yandex.ru/users/test/playlists/8",
            favorites=True,
            new_copy=False,
        )
        service.confirm(owner, operation, page["revision"])
        publish_audio(sessions, principal, ready)
        with sessions.begin() as s:
            job = s.scalars(select(JobRow).where(JobRow.job_type == "music.collection.track")).one()
            job.state = "CANCELLED"
            s.flush()
            # Same title, artist and duration are insufficient.
            assert not matched_pending_refs(s, owner, include_cancelled=True)
            recording = s.get_one(UserTrackRefRow, ready).recording_id
            s.execute(
                text("""
                INSERT INTO identity.source_provider
                    (provider_key,display_name,adapter_id,adapter_version)
                VALUES ('yandex','Test source','test','1') ON CONFLICT DO NOTHING
            """)
            )
            s.execute(
                text("""
                INSERT INTO identity.external_reference
                    (provider_id,external_entity_type,external_id,recording_id)
                SELECT provider_id,'TRACK','12',:recording
                FROM identity.source_provider WHERE provider_key='yandex'
            """),
                {"recording": recording},
            )
            assert not matched_pending_refs(s, owner)
            assert reconcile_vault(s, owner, apply=True, include_cancelled=True)["published"] == 1
            assert s.get_one(JobRow, job.job_id).state == "CANCELLED"
    finally:
        engine.dispose()


def _acquisition(
    s: Session, principal: Principal, ref: UUID, mbid: UUID, variant: UUID | None
) -> UUID:
    repo = PostgresCatalogueContextRepository(s)
    now = datetime.now(UTC)
    card = CatalogueTrackCard(CatalogueContextEntity.RECORDING, mbid, mbid, "Original", "Artist")
    context = repo.create(principal.user_id, uuid4(), card, now)
    candidate = {
        "provider": "YouTube",
        "candidate_id": "alternative",
        "policy": "studio-track-v1",
        "duration_ms": 180000,
        "title": "Original",
        "artist": "Artist",
    }
    search = InternetSearchRow(
        search_id=uuid4(),
        user_id=principal.user_id,
        query="selection",
        candidates=[candidate],
        snapshot_sha256=b"a" * 32,
        expires_at=now + timedelta(days=1),
    )
    job = JobRow(
        job_type="music.internet.acquire",
        user_id=principal.user_id,
        schema_version=1,
        state="COMPLETED" if variant else "FAILED",
        completed_at=now,
    )
    s.add_all([search, job])
    s.flush()
    repo.bind_search(principal.user_id, search.search_id, "selection", context)
    s.add(
        InternetAcquisitionRow(
            acquisition_id=uuid4(),
            user_id=principal.user_id,
            device_id=principal.device_id,
            search_id=search.search_id,
            candidate_id="alternative",
            selected_snapshot=candidate,
            job_id=job.job_id,
            state="READY" if variant else "FAILED",
            user_track_ref_id=ref,
            audio_variant_id=variant,
        )
    )
    s.flush()
    return job.job_id


def test_search_retires_only_unused_placeholder_with_verified_source(database_url: str) -> None:
    engine, sessions, principal, ready, _ = setup(database_url)
    owner = principal.user_id
    try:
        variant = publish_audio(sessions, principal, ready)
        with sessions.begin() as s:
            mbid = uuid4()
            _acquisition(s, principal, ready, mbid, variant)
            remove, protected, mismatch = [_pending(s, owner, "SEARCH") for _ in range(3)]
            for ref in (remove, protected, mismatch):
                MusicLibraryService.prepare_in_transaction(s, owner, ref)
                _acquisition(s, principal, ref, uuid4() if ref == mismatch else mbid, None)
            s.add(UserTrackPreferenceRow(user_track_ref_id=protected, preference="LIKED"))
            s.flush()
            assert matched_pending_refs(s, owner) == {remove, protected}
            before = reconcile_vault(s, owner)
            assert before["protected"] == 1 and not before["applied"]
            result = reconcile_vault(s, owner, apply=True)
            assert result["retired"] == 1 and result["applied"] == 1
            assert not reconcile_vault(s, owner, apply=True)["applied"]
            for row in s.scalars(select(LibraryEntryRow).where(LibraryEntryRow.user_id == owner)):
                assert (row.removed_at is not None) == (row.user_track_ref_id == remove)
                if row.user_track_ref_id == remove:
                    event = s.scalars(
                        select(SyncEventRow).where(
                            SyncEventRow.aggregate_id == row.library_entry_id
                        )
                    ).one()
                    assert isinstance(event.payload, dict)
                    assert event.payload["removed_at_ms"]
                    assert event.server_row_version == row.row_version
            assert s.get_one(UserTrackRefRow, remove).deleted_at is None
            assert s.get_one(UserTrackPreferenceRow, protected).preference == "LIKED"
    finally:
        engine.dispose()


def test_recheck_protects_late_actions_and_batches_the_owner_update(database_url: str) -> None:
    engine, sessions, principal, ready, _ = setup(database_url)
    owner = principal.user_id
    try:
        variant = publish_audio(sessions, principal, ready)
        with sessions.begin() as s:
            mbid = uuid4()
            _acquisition(s, principal, ready, mbid, variant)
            refs = [_pending(s, owner, "SEARCH") for _ in range(96)]
            for ref in refs:
                MusicLibraryService.prepare_in_transaction(s, owner, ref)
                _acquisition(s, principal, ref, mbid, None)
            entry = s.scalars(
                select(LibraryEntryRow).where(LibraryEntryRow.user_track_ref_id == refs[0])
            ).one()
            statements = 0

            def count_queries(*_: object) -> None:
                nonlocal statements
                statements += 1

            def late_action(session: Session, user_id: UUID) -> None:
                # The discovery pass has finished, but a user preference arrived before publication.
                assert statements >= 4
                session.add(UserTrackPreferenceRow(user_track_ref_id=refs[-1], preference="LIKED"))
                session.flush()
                _acquire_sync_owner_publish_lock(session, user_id)

            event.listen(engine, "before_cursor_execute", count_queries)
            try:
                with patch.object(vault_recovery, "_acquire_sync_owner_publish_lock", late_action):
                    result = reconcile_vault(s, owner, apply=True)
            finally:
                event.remove(engine, "before_cursor_execute", count_queries)
            assert result["matched"] == 96
            assert result["protected"] == 1
            assert result["retired"] == 95
            assert statements <= 15
            assert entry.removed_at is not None
            assert matched_pending_refs(s, owner) == {refs[-1]}
    finally:
        engine.dispose()


def test_only_empty_expired_bridge_draft_retires_for_a_verified_link(database_url: str) -> None:
    engine, sessions, principal, ready, _ = setup(database_url)
    owner = principal.user_id
    identity = hashlib.sha256(b"receipt").hexdigest()
    external = "acquisition:" + identity
    payload = json.dumps(
        [
            {
                "title": "Original",
                "artist": "Artist",
                "external_id": external,
                "duration_ms": 180000,
                "provider": "verified-local-acquisition",
            }
        ]
    ).encode()
    device = uuid5(owner, "autplay-acquisition-vault-bridge-v1")
    entry_id = uuid5(owner, identity)
    declared = hashlib.sha256(b"original audio").digest()
    try:
        with sessions.begin() as s:
            s.add(
                DeviceRow(
                    device_id=device,
                    user_id=owner,
                    device_name="Importer",
                    platform="OTHER",
                    app_version="acquisition-bridge-1",
                )
            )
        actor = Principal(owner, device, uuid4(), AccountRole.OWNER)
        service = ImportService(sessions)
        receipt = service.start(
            actor, payload=payload, format_name="JSON", schema_version="1", mode="LIBRARY_ONLY"
        )
        assert _run_import_worker(sessions) is WorkerOutcome.COMPLETED
        (entry,) = service.report(actor, receipt.import_job_id).entries
        assert entry.decision_id is not None
        service.review(
            actor,
            receipt.import_job_id,
            entry.import_entry_id,
            predecessor_decision_id=entry.decision_id,
            action="CREATE_RECORDING",
            selected_rank=None,
            idempotency_key=external,
        )
        variant = publish_audio(sessions, principal, ready)
        with sessions.begin() as s:
            imported = s.get_one(ImportEntryRow, entry.import_entry_id)
            draft = imported.user_track_ref_id
            recording = imported.selected_recording_id
            target = s.get_one(UserTrackRefRow, ready).recording_id
            assert draft and recording and target and recording != target
            origin = _pending(s, owner, "IMPORT")
            s.add(UserTrackPreferenceRow(user_track_ref_id=origin, preference="LIKED"))
            placeholder = LibraryEntryRow(
                library_entry_id=entry_id,
                user_id=owner,
                user_track_ref_id=draft,
                source="IMPORT",
                availability_status="PENDING",
            )
            now = datetime.now(UTC)
            upload = UploadSessionRow(
                user_id=owner,
                device_id=device,
                target_recording_id=recording,
                idempotency_key=external,
                request_hash=b"x" * 32,
                declared_sha256=declared,
                expected_size=1024,
                chunk_size=1024,
                max_chunks=1,
                staging_key=uuid4().hex,
                created_at=now - timedelta(days=2),
                expires_at=now - timedelta(days=1),
            )
            s.add_all([placeholder, upload])
            s.flush()
            audio = s.execute(
                text("""
                SELECT o.sha256 FROM vault.vault_object o
                JOIN vault.audio_variant v USING(vault_object_id)
                WHERE v.audio_variant_id=:variant
            """),
                {"variant": variant},
            ).scalar_one()
            ref_version = s.get_one(UserTrackRefRow, draft).row_version
            input_digest = hashlib.sha256(payload).digest()

            def retire(
                *,
                apply: bool = False,
                owner_id: UUID = owner,
                digest: bytes = audio,
                receipt_digest: bytes = declared,
                payload_digest: bytes = input_digest,
                key: str = identity,
            ) -> bool:
                return vault_recovery.retire_bridge_draft(
                    s,
                    owner_id,
                    draft=draft,
                    origin=origin,
                    target=target,
                    expected_sha256=digest,
                    receipt_identity=key,
                    receipt_sha256=receipt_digest,
                    receipt_input_sha256=payload_digest,
                    apply=apply,
                )

            assert not retire(apply=True)
            assert mark_ready(s, owner, origin, target, expected_sha256=audio)
            assert retire()
            assert placeholder.removed_at is None
            assert not retire(owner_id=uuid4(), apply=True)
            assert not retire(digest=declared, apply=True)
            assert not retire(receipt_digest=audio, apply=True)
            assert not retire(payload_digest=audio, apply=True)
            assert not retire(key="0" * 64, apply=True)
            upload.device_id = principal.device_id
            s.flush()
            assert not retire(apply=True)
            upload.device_id = device
            upload.received_size = 5
            s.flush()
            assert not retire(apply=True)
            upload.received_size = 0
            upload.expires_at = now + timedelta(days=1)
            s.flush()
            assert not retire(apply=True)
            upload.expires_at = now - timedelta(days=1)
            upload.state = "EXPIRED"
            upload.completed_at = now
            upload.error_code = "expired"
            s.flush()

            def late_like(session: Session, user_id: UUID) -> None:
                session.add(UserTrackPreferenceRow(user_track_ref_id=draft, preference="LIKED"))
                session.flush()
                _acquire_sync_owner_publish_lock(session, user_id)

            with s.begin_nested() as example:
                with patch.object(vault_recovery, "_acquire_sync_owner_publish_lock", late_like):
                    assert not retire(apply=True)
                assert not retire()
                example.rollback()
            with s.begin_nested() as missing:
                s.execute(text("UPDATE vault.vault_replica SET replica_status='MISSING'"))
                assert not retire(apply=True)
                missing.rollback()
            with s.begin_nested() as duplicate:
                s.add(
                    UploadSessionRow(
                        user_id=owner,
                        device_id=device,
                        target_recording_id=recording,
                        idempotency_key=external + ":renew:" + upload.upload_session_id.hex,
                        request_hash=b"y" * 32,
                        declared_sha256=declared,
                        expected_size=1024,
                        chunk_size=1024,
                        max_chunks=1,
                        staging_key=uuid4().hex,
                        created_at=now - timedelta(days=2),
                        expires_at=now - timedelta(days=1),
                    )
                )
                s.flush()
                assert not retire(apply=True)
                duplicate.rollback()
            assert retire(apply=True)
            assert not retire(apply=True)
            assert placeholder.removed_at is not None
            assert s.get_one(UserTrackRefRow, draft).row_version == ref_version
            assert s.get_one(UserTrackPreferenceRow, origin).preference == "LIKED"
            assert s.get_one(ImportedTrackReferenceRow, origin).source_recording_id == target
            assert s.get_one(JobRow, receipt.delivery_job_id).state == "COMPLETED"
            assert s.get_one(UploadSessionRow, upload.upload_session_id).state == "EXPIRED"
            event_row = s.scalars(
                select(SyncEventRow).where(SyncEventRow.aggregate_id == entry_id)
            ).one()
            assert event_row.event_type == "LIBRARY_ENTRY_UPSERTED"
            assert event_row.server_row_version == placeholder.row_version
            assert isinstance(event_row.payload, dict) and event_row.payload["removed_at_ms"]
    finally:
        engine.dispose()

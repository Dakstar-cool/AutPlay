"""One owner's explicit mood withdrawal, replay and bounded version change."""

from typing import Any
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import SyncEventRow
from autplay.adapters.postgresql.models.track_metadata import (
    TrackMetadataRevisionRow,
    TrackMetadataRow,
)
from autplay.application import metadata_projection, track_metadata
from autplay.application.mood_maintenance import maintain_moods
from autplay.application.sync import _bootstrap_projections
from autplay.application.track_metadata_worker import TrackMetadataHandler
from autplay.domain.metadata_execution import MetadataAudioTarget
from autplay.domain.track_metadata import AUDIO_MOOD_VERSION
from autplay.domain.vault import OpaqueStorageKey, Sha256Digest, VerifiedStagedFile
from sqlalchemy import select, text
from sqlalchemy.orm import Session, sessionmaker

from .test_track_metadata import setup
from .test_track_metadata_acquisition import AcquisitionWork, Provider, claim, publish_audio


def synced(
    sessions: sessionmaker[Session], owner: UUID, ref_id: UUID, view: dict[str, Any]
) -> None:
    with sessions() as session:
        boot = _bootstrap_projections(session, owner)
        assert next(item[3] for item in boot if item[0] == "USER_TRACK_REF")["metadata_v1"] == view
        event = session.scalar(
            select(SyncEventRow)
            .where(SyncEventRow.aggregate_id == ref_id)
            .order_by(SyncEventRow.server_row_version.desc())
        )
        assert event is not None and isinstance(event.payload, dict)
        assert event.payload["metadata_v1"] == view
        assert (
            session.get_one(TrackMetadataRevisionRow, (ref_id, view["revision"])).snapshot == view
        )


@pytest.mark.parametrize("old_version", [5, AUDIO_MOOD_VERSION])
def test_withdrawal_publishes_a_new_revision_without_destructive_edits(
    database_url: str, old_version: int, monkeypatch: pytest.MonkeyPatch
) -> None:
    engine, sessions, principal, ref_id, service = setup(database_url)
    owner = principal.user_id
    try:
        variant = publish_audio(sessions, principal, ref_id)
        service.command(
            principal, ref_id, operation_id=uuid4(), expected_revision=0, action="REFRESH"
        )
        lease, context = claim(sessions)
        with monkeypatch.context() as patch:
            patch.setattr(track_metadata, "AUDIO_MOOD_VERSION", old_version)
            patch.setattr(metadata_projection, "AUDIO_MOOD_VERSION", old_version)
            service.apply_worker(
                ref_id,
                1,
                context,
                audio_variant_id=variant,
                inferred_moods=("calm",),
                catalogue_moods=("mtg_jamendo_audio", f"{variant}:track", ("energy",)),
                state="READY",
            )
            with sessions.begin() as s:
                PostgresJobRepository(s).complete(lease.fence)
            original = service.get(principal, ref_id)
            assert original["fields"]["moods"] == ["calm", "energy"]
            synced(sessions, owner, ref_id, original)

        with sessions.begin() as s:
            preview = maintain_moods(s, owner, [ref_id], version=old_version, action="withdraw")
            assert preview["eligible"] == 1 and preview["applied"] == 0
            assert (
                maintain_moods(
                    s, uuid4(), [ref_id], version=old_version, action="withdraw", apply=True
                )["unavailable"]
                == 1
            )
        assert service.get(principal, ref_id)["revision"] == original["revision"]
        for wanted in (1, 0):
            with sessions.begin() as s:
                assert (
                    maintain_moods(
                        s, owner, [ref_id], version=old_version, action="withdraw", apply=True
                    )["applied"]
                    == wanted
                )
        hidden = service.get(principal, ref_id)
        assert hidden["revision"] == original["revision"] + 1 and "moods" not in hidden["fields"]
        assert "audio_moods_v1" not in hidden and "audio_mood_version" not in hidden
        synced(sessions, owner, ref_id, hidden)
        with sessions() as s:
            row = s.get_one(TrackMetadataRow, ref_id)
            assert row.document["audio_moods_v1"] == ["calm"]
            assert (
                s.get_one(TrackMetadataRevisionRow, (ref_id, original["revision"])).snapshot
                == original
            )
        if old_version != AUDIO_MOOD_VERSION:
            with sessions.begin() as s, pytest.raises(ValueError):
                maintain_moods(
                    s, owner, [ref_id], version=old_version, action="restore", apply=True
                )
        else:
            # Neither a replaced file nor a quarantined one can re-publish its old moods.
            for replaced in (True, False):
                with sessions() as s:
                    if replaced:
                        row = s.get_one(TrackMetadataRow, ref_id)
                        row.document = {**row.document, "audio_variant_id": str(uuid4())}
                        s.flush()
                    else:
                        s.execute(text("UPDATE vault.vault_object SET commit_status='QUARANTINED'"))
                    result = maintain_moods(
                        s, owner, [ref_id], version=old_version, action="restore", apply=True
                    )
                    assert result["unavailable"] == 1 and not result["applied"]
                    s.rollback()
            with sessions.begin() as s:
                assert (
                    maintain_moods(
                        s, owner, [ref_id], version=old_version, action="refresh", apply=True
                    )["unchanged"]
                    == 1
                )
                assert (
                    maintain_moods(
                        s, owner, [ref_id], version=old_version, action="restore", apply=True
                    )["applied"]
                    == 1
                )
            restored = service.get(principal, ref_id)
            assert restored["fields"] == original["fields"]
            assert restored["revision"] == hidden["revision"] + 1
            synced(sessions, owner, ref_id, restored)
        assert service.enqueue_missing(owner) == 0
    finally:
        engine.dispose()


@pytest.mark.parametrize("manual", [False, True])
def test_refresh_an_older_version_once_and_keep_manual_tags(
    database_url: str, manual: bool, monkeypatch: pytest.MonkeyPatch
) -> None:
    engine, sessions, principal, ref_id, service = setup(database_url)
    owner = principal.user_id
    variant = publish_audio(sessions, principal, ref_id)
    try:
        service.command(
            principal, ref_id, operation_id=uuid4(), expected_revision=0, action="REFRESH"
        )
        lease, context = claim(sessions)
        with monkeypatch.context() as patch:
            patch.setattr(track_metadata, "AUDIO_MOOD_VERSION", 5)
            patch.setattr(metadata_projection, "AUDIO_MOOD_VERSION", 5)
            service.apply_worker(
                ref_id,
                1,
                context,
                audio_variant_id=variant,
                inferred_moods=("energy",),
                state="READY",
            )
        with sessions.begin() as s:
            PostgresJobRepository(s).complete(lease.fence)
        assert service.enqueue_missing(owner) == 0
        if manual:
            for tag in (["Focus"], None):
                service.command(
                    principal,
                    ref_id,
                    operation_id=uuid4(),
                    expected_revision=service.get(principal, ref_id)["revision"],
                    action="EDIT",
                    fields={"moods": tag},
                )
                with sessions.begin() as s:
                    assert (
                        maintain_moods(
                            s, owner, [ref_id], version=5, action="withdraw", apply=True
                        )["protected"]
                        == 1
                    )
                    assert (
                        maintain_moods(s, owner, [ref_id], version=6, action="refresh", apply=True)[
                            "protected"
                        ]
                        == 1
                    )
                view = service.get(principal, ref_id)
                assert view["fields"]["moods"] == tag
                synced(sessions, owner, ref_id, view)
            return
        with sessions.begin() as s:
            assert maintain_moods(s, owner, [ref_id], version=6, action="refresh")["eligible"] == 1
            assert (
                maintain_moods(s, owner, [ref_id], version=6, action="refresh", apply=True)[
                    "applied"
                ]
                == 1
            )
        with sessions.begin() as s:
            assert (
                maintain_moods(s, owner, [ref_id], version=6, action="refresh", apply=True)["busy"]
                == 1
            )
        lease, context = claim(sessions)
        work = AcquisitionWork()
        audio = MetadataAudioTarget(
            uuid4(),
            variant,
            uuid4(),
            OpaqueStorageKey("synthetic"),
            VerifiedStagedFile(1024, Sha256Digest(b"x" * 32)),
        )
        TrackMetadataHandler(service, work, Provider(), audio=audio, freeze_renewals=lambda: None)(
            context, lease
        )
        assert work.requests == [True]
        with sessions.begin() as s:
            PostgresJobRepository(s).complete(lease.fence)
        current = service.get(principal, ref_id)
        assert current["fields"]["moods"] == ["calm"] and current["audio_mood_version"] == 6
        synced(sessions, owner, ref_id, current)
        with sessions.begin() as s:
            assert (
                maintain_moods(s, owner, [ref_id], version=6, action="refresh", apply=True)[
                    "unchanged"
                ]
                == 1
            )
        assert service.enqueue_missing(owner) == 0
        assert service.get(principal, ref_id) == current
    finally:
        engine.dispose()

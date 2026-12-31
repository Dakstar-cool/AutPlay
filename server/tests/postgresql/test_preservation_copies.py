"""Receipt evidence is specific to the owner, bridge device, variant and bytes."""

import base64
from collections.abc import Iterator
from datetime import UTC, datetime
from pathlib import Path
from unittest.mock import Mock
from uuid import UUID, uuid4, uuid5

import pytest
from autplay.adapters.postgresql.models import (
    AudioFingerprintRow,
    AudioVariantRow,
    DeviceRow,
    LibraryEntryRow,
    UserAccountRow,
    UserTrackRefRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.application.music_library import MusicLibraryService
from autplay.application.preservation_copies import (
    copy_report,
    record_receipt,
    refresh_receipt_prints,
)
from sqlalchemy import create_engine, text
from sqlalchemy.orm import Session, sessionmaker

_DIGEST = "b" * 64
_SIZE = 4_000_000
_DURATION = 227149
_YOUTUBE = {"provider": "YOUTUBE", "source_id": "av_-0123456"}


def seed_upload(
    sessions: sessionmaker[Session],
    owner: UUID,
    *,
    digest: str,
    size: int,
    duration_ms: int,
    payload: bytes | None,
    bridge: bool = True,
) -> UUID:
    """Seed a real resolved library link and committed upload in the isolated test DB."""
    device = uuid5(owner, "autplay-acquisition-vault-bridge-v1") if bridge else uuid4()
    ref, obj, variant = uuid4(), uuid4(), uuid4()
    now = datetime.now(UTC)
    with sessions.begin() as s:
        if s.get(DeviceRow, device) is None:
            s.add(
                DeviceRow(
                    device_id=device,
                    user_id=owner,
                    device_name="Fixture",
                    platform="OTHER",
                    app_version="acquisition-bridge-1",
                )
            )
        s.add(
            UserTrackRefRow(
                user_track_ref_id=ref,
                user_id=owner,
                raw_title=f"Fixture {ref.hex}",
                raw_artist="Test",
                resolution_status="UNRESOLVED",
            )
        )
        s.flush()
        s.add(
            LibraryEntryRow(
                user_id=owner,
                user_track_ref_id=ref,
                source="IMPORT",
                availability_status="VAULT",
            )
        )
        s.flush()
        recording = MusicLibraryService.prepare_in_transaction(s, owner, ref)
        s.add(
            VaultObjectRow(
                vault_object_id=obj,
                sha256=bytes.fromhex(digest),
                byte_size=size,
                detected_mime_type="audio/flac",
                commit_status="COMMITTED",
                committed_at=now,
            )
        )
        s.flush()
        s.add(
            AudioVariantRow(
                audio_variant_id=variant,
                recording_id=recording,
                vault_object_id=obj,
                codec="flac",
                container="flac",
                sample_rate_hz=48000,
                channels=2,
                duration_ms=duration_ms,
                validation_status="VALID",
            )
        )
        s.flush()
        s.add(
            VaultReplicaRow(
                vault_object_id=obj,
                storage_backend="LOCAL_FILESYSTEM",
                storage_key=digest,
                replica_status="AVAILABLE",
                verified_at=now,
            )
        )
        if payload is not None:
            s.add(
                AudioFingerprintRow(
                    audio_variant_id=variant,
                    algorithm="chromaprint",
                    algorithm_version="1.6.1",
                    duration_ms=duration_ms,
                    fingerprint_payload=payload,
                )
            )
        s.flush()
        s.execute(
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
                SELECT :owner,:device,:recording,:key,o.sha256,o.sha256,o.byte_size,
                       o.byte_size,1048576,4096,:chunks,:staging,'COMMITTED',job.job_id,
                       :object,:variant,now(),now(),now()+interval '1 day'
                FROM job CROSS JOIN vault.vault_object o WHERE o.vault_object_id=:object
            """),
            dict(
                owner=owner,
                device=device,
                recording=recording,
                key="acquisition:" + digest,
                chunks=(size + 1048575) // 1048576,
                staging=uuid4().hex,
                object=obj,
                variant=variant,
            ),
        )
    return variant


def synthetic_print(count: int = 1813) -> bytes:
    """Compress incrementing synthetic words as an algorithm 1 fixture."""
    deltas: list[int] = []
    for word in range(1, count + 1):
        deltas.extend([1] * (word ^ (word - 1)).bit_length() + [0])
    bits = sum(value << (i * 3) for i, value in enumerate(deltas))
    encoded = (
        b"\x01" + count.to_bytes(3, "big") + bits.to_bytes((3 * len(deltas) + 7) // 8, "little")
    )
    return base64.urlsafe_b64encode(encoded).rstrip(b"=")


type Copies = tuple[sessionmaker[Session], UUID]
_SOUNDCLOUD = {"provider": "SOUNDCLOUD", "source_id": "91981234"}


@pytest.fixture
def copies(database_url: str) -> Iterator[Copies]:
    engine = create_engine(database_url, hide_parameters=True)
    sessions = sessionmaker(engine)
    owner = uuid4()
    try:
        with sessions.begin() as s:
            s.add(UserAccountRow(user_id=owner, display_name="Test owner", role="OWNER"))
        yield sessions, owner
    finally:
        engine.dispose()


def _upload(
    copies: Copies, payload: bytes | None, digest: str = _DIGEST, *, bridge: bool = True
) -> UUID:
    sessions, owner = copies
    return seed_upload(
        sessions,
        owner,
        digest=digest,
        size=_SIZE,
        duration_ms=_DURATION,
        payload=payload,
        bridge=bridge,
    )


def test_bridge_measures_only_authorized_bytes_when_vault_has_no_full_print(
    copies: Copies, tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    sessions, owner = copies
    _upload(copies, synthetic_print(948))
    audio = tmp_path / "fixture.wav"
    payload = synthetic_print()
    decoder = Mock(return_value=payload)
    monkeypatch.setattr("autplay.application.preservation_copies.full_chromaprint", decoder)
    with sessions.begin() as s:
        args = (s, owner, "yt_dlp", _YOUTUBE, _DIGEST, _SIZE)
        assert record_receipt(*args, audio=audio, preview=True) == "missing_print"
        assert record_receipt(*args, audio=audio, variant=uuid4()) == "unverified"
        decoder.assert_not_called()
        answers = iter([True, False])
        assert record_receipt(*args, audio=audio, permitted=lambda: next(answers)) == "disabled"
        decoder.assert_called_once_with(audio, _DIGEST)
        assert copy_report(s, owner)["total"] == 0
        decoder.reset_mock()
        assert record_receipt(*args, audio=audio) == "ready"
        assert record_receipt(*args, audio=audio) == "unchanged"
        decoder.assert_called_once_with(audio, _DIGEST)
        assert (
            s.scalar(text("SELECT fingerprint_payload FROM discovery.preservation_copy")) == payload
        )


def test_preview_is_read_only_and_receipt_requires_owner_bridge_and_exact_file(
    copies: Copies,
) -> None:
    sessions, owner = copies
    variant = _upload(copies, synthetic_print())
    other_digest = "c" * 64
    other_variant = _upload(copies, synthetic_print(), other_digest, bridge=False)
    other = uuid4()
    with sessions.begin() as s:
        s.add(UserAccountRow(user_id=other, display_name="Another owner", role="OWNER"))
    with sessions.begin() as s:
        s.execute(text("SET TRANSACTION READ ONLY"))
        assert (
            record_receipt(
                s, owner, "yt_dlp", _YOUTUBE, _DIGEST, _SIZE, variant=variant, preview=True
            )
            == "ready"
        )
        assert (
            record_receipt(s, owner, "youtube", None, _DIGEST, _SIZE, preview=True) == "missing_id"
        )
    with sessions.begin() as s:
        assert record_receipt(s, other, "youtube", _YOUTUBE, _DIGEST, _SIZE) == "unverified"
        assert record_receipt(s, owner, "youtube", _YOUTUBE, "a" * 64, _SIZE) == "unverified"
        assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE + 1) == "unverified"
        assert (
            record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE, variant=other_variant)
            == "unverified"
        )
        assert record_receipt(s, owner, "youtube", _YOUTUBE, other_digest, _SIZE) == "unverified"
        assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, 0) == "invalid"
        with s.begin_nested() as denied:
            s.execute(
                text("UPDATE vault.vault_replica SET verified_at=NULL WHERE storage_key=:digest"),
                {"digest": _DIGEST},
            )
            assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE) == "unverified"
            denied.rollback()
        assert s.scalar(text("SELECT count(*) FROM discovery.preservation_copy")) == 0
        assert (
            record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE, variant=variant)
            == "ready"
        )
        assert copy_report(s, owner)["ready"] == 1
        assert copy_report(s, other)["total"] == 0


def test_publication_and_digest_both_distinguish_copies(copies: Copies) -> None:
    sessions, owner = copies
    other_digest = "c" * 64
    first, second = synthetic_print(), synthetic_print(1812)
    _upload(copies, first)
    _upload(copies, second, other_digest)
    another = {"provider": "YOUTUBE", "source_id": "Xv_-0123456"}
    with sessions.begin() as s:
        assert record_receipt(s, owner, "yt_dlp", _YOUTUBE, _DIGEST, _SIZE) == "ready"
        assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE) == "unchanged"
        assert record_receipt(s, owner, "youtube", another, _DIGEST, _SIZE) == "ready"
        assert record_receipt(s, owner, "youtube", _YOUTUBE, other_digest, _SIZE) == "ready"
        assert record_receipt(s, owner, "soundcloud", _SOUNDCLOUD, _DIGEST, _SIZE) == "ready"
    with sessions() as s:
        rows = s.execute(
            text("""
            SELECT provider,publication_id,digest,fingerprint_payload
            FROM discovery.preservation_copy
            WHERE owner=:owner AND proof='receipt' AND byte_size=:size AND duration_ms=:duration
                AND algorithm='chromaprint-1' AND fingerprint_at IS NOT NULL
        """),
            dict(owner=owner, size=_SIZE, duration=_DURATION),
        ).all()
        assert set(rows) == {
            ("youtube", _YOUTUBE["source_id"], _DIGEST, first),
            ("youtube", another["source_id"], _DIGEST, first),
            ("youtube", _YOUTUBE["source_id"], other_digest, second),
            ("soundcloud", _SOUNDCLOUD["source_id"], _DIGEST, first),
        }
        report = copy_report(s, owner)
        assert report["total"] == report["ready"] == len(report["recent"]) == 4
        assert report["missing_id"] == report["missing_print"] == 0
        assert all(row["full"] and "fingerprint_payload" not in row for row in report["recent"])


def test_unknown_id_is_a_gap_until_receipt_supplies_it_even_if_vault_print_is_gone(
    copies: Copies,
) -> None:
    sessions, owner = copies
    payload = synthetic_print()
    variant = _upload(copies, payload)
    slug = {"provider": "SOUNDCLOUD", "source_id": "artist/track"}
    with sessions.begin() as s:
        assert record_receipt(s, owner, "soundcloud", slug, _DIGEST, _SIZE) == "missing_id"
        assert record_receipt(s, owner, "soundcloud", None, _DIGEST, _SIZE) == "unchanged"
        assert record_receipt(s, owner, "soundcloud", _YOUTUBE, _DIGEST, _SIZE) == "unchanged"
        report = copy_report(s, owner)
        assert report["total"] == report["missing_id"] == 1
        assert report["ready"] == report["missing_print"] == 0
        assert report["recent"][0]["publication_id"] == ""
        s.execute(
            text("DELETE FROM vault.audio_fingerprint WHERE audio_variant_id=:variant"),
            {"variant": variant},
        )
    with sessions.begin() as s:
        assert record_receipt(s, owner, "soundcloud", _SOUNDCLOUD, _DIGEST, _SIZE) == "ready"
        assert record_receipt(s, owner, "soundcloud", None, _DIGEST, _SIZE) == "unchanged"
        assert s.execute(
            text("SELECT publication_id,fingerprint_payload FROM discovery.preservation_copy")
        ).one() == (_SOUNDCLOUD["source_id"], payload)


def test_prefix_is_missing_until_full_print_arrives_and_refresh_preserves_it(
    copies: Copies,
) -> None:
    sessions, owner = copies
    variant = _upload(copies, synthetic_print(948))
    with sessions.begin() as s:
        assert (
            record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE, preview=True)
            == "missing_print"
        )
        assert copy_report(s, owner)["total"] == 0
        assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE) == "missing_print"
        assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE) == "unchanged"
        refresh_receipt_prints(s, owner)
        report = copy_report(s, owner)
        assert report["total"] == report["missing_print"] == 1
        assert report["ready"] == report["missing_id"] == 0
        stored = text("SELECT fingerprint_payload,fingerprint_at FROM discovery.preservation_copy")
        assert s.execute(stored).one() == (None, None)
        replace = text(
            "UPDATE vault.audio_fingerprint SET fingerprint_payload=:data "
            "WHERE audio_variant_id=:variant"
        )
        payload = synthetic_print()
        s.execute(replace, dict(variant=variant, data=payload))
        refresh_receipt_prints(s, uuid4())
        assert s.execute(stored).one() == (None, None)
        refresh_receipt_prints(s, owner)
        saved = s.execute(stored).one()
        assert saved.fingerprint_payload == payload and saved.fingerprint_at is not None
        s.execute(replace, dict(variant=variant, data=synthetic_print(1812)))
        refresh_receipt_prints(s, owner)
        assert record_receipt(s, owner, "youtube", _YOUTUBE, _DIGEST, _SIZE) == "unchanged"
        assert s.execute(stored).one() == saved
        assert copy_report(s, owner)["ready"] == 1

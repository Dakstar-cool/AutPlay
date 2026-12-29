"""Revalidate a personal wave answer in the caller's short PostgreSQL transaction."""

from uuid import UUID

from sqlalchemy import func, select
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models import (
    AudioVariantRow,
    LibraryEntryRow,
    PortableTasteSignalRow,
    RecordingRow,
    UserSessionRow,
    UserTrackPreferenceRow,
    UserTrackRefRow,
    VaultObjectRow,
    VaultReplicaRow,
)
from autplay.adapters.postgresql.vault_runtime import PostgresVaultRuntime
from autplay.application.music_library import MusicError, MusicLibraryService
from autplay.application.vault_uploads import VaultPrincipal
from autplay.domain.auth import Principal


class WaveAnswerAccessDenied(PermissionError):
    """The same rejection for absent, foreign, inaccessible and withdrawn data."""

    def __init__(self) -> None:
        super().__init__("WAVE_ANSWER_ACCESS_DENIED")


def _require_available_audio(session: Session, recording_id: UUID) -> None:
    # A library flag alone can outlive a quarantined or missing Vault replica.
    variant, obj, replica = AudioVariantRow, VaultObjectRow, VaultReplicaRow
    ready = session.scalar(
        select(variant.audio_variant_id)
        .join(obj, obj.vault_object_id == variant.vault_object_id)
        .join(replica, replica.vault_object_id == obj.vault_object_id)
        .where(
            variant.recording_id == recording_id,
            variant.validation_status == "VALID",
            variant.deleted_at.is_(None),
            obj.commit_status == "COMMITTED",
            replica.storage_backend == "LOCAL_FILESYSTEM",
            replica.replica_status == "AVAILABLE",
            replica.verified_at.is_not(None),
        )
        .order_by(variant.audio_variant_id, replica.vault_replica_id)
        .limit(1)
        .with_for_update(read=True)
    )
    if ready is None:
        raise WaveAnswerAccessDenied()


def _require_allowed_taste(session: Session, owner: UUID, ref_id: UUID) -> None:
    # Follow the P11 snapshot's selection and precedence of portable taste signals.
    pref = UserTrackPreferenceRow
    native = session.execute(
        select(pref.preference, pref.excluded_from_taste, pref.updated_at)
        .where(pref.user_track_ref_id == ref_id)
        .with_for_update(read=True)
    ).one_or_none()
    signal = PortableTasteSignalRow
    portable = session.execute(
        select(signal.interaction, signal.weight, signal.updated_at)
        .where(
            signal.user_id == owner,
            signal.user_track_ref_id == ref_id,
            (signal.interaction == "EXCLUDE")
            | ((signal.interaction == "DISLIKE") & (signal.weight < 0))
            | ((signal.interaction == "LIKE") & (signal.weight > 0)),
            signal.occurred_at_ms <= func.floor(func.extract("epoch", func.now()) * 1000),
            signal.updated_at <= func.now(),
        )
        .order_by(signal.occurred_at_ms.desc(), signal.record_id)
        .limit(1)
        .with_for_update(read=True)
    ).one_or_none()
    if portable is not None and (native is None or portable.updated_at > native.updated_at):
        if portable.interaction in ("EXCLUDE", "DISLIKE"):
            raise WaveAnswerAccessDenied()
    elif native is not None and (native.excluded_from_taste or native.preference == "DISLIKED"):
        raise WaveAnswerAccessDenied()


def require_wave_owner(session: Session, actor: Principal) -> None:
    """Lock the authenticated owner even when the answer set is empty."""
    if actor.pending_music_reset_id is not None:
        raise WaveAnswerAccessDenied()
    # This holds the sync owner lock, fences revocation and checks both reset generations.
    try:
        MusicLibraryService._lock_device_command(session, actor)
    except MusicError as error:
        if error.retryable:
            raise
        raise WaveAnswerAccessDenied() from None


def require_wave_answer_access(session: Session, actor: Principal, recording_id: UUID) -> None:
    """Keep the caller's read or mutation fenced until that transaction finishes."""
    require_wave_owner(session, actor)
    ref, entry, recording = UserTrackRefRow, LibraryEntryRow, RecordingRow
    target = session.execute(
        select(ref.user_track_ref_id, entry.availability_status)
        .select_from(ref)
        .join(entry, entry.user_track_ref_id == ref.user_track_ref_id)
        .join(recording, recording.recording_id == ref.recording_id)
        .where(
            ref.user_id == actor.user_id,
            ref.recording_id == recording_id,
            ref.resolution_status == "RESOLVED",
            ref.deleted_at.is_(None),
            entry.user_id == actor.user_id,
            entry.removed_at.is_(None),
            entry.availability_status.in_(("LOCAL", "VAULT", "EXTERNAL")),
            recording.identity_status == "ACTIVE",
            recording.deleted_at.is_(None),
        )
        .with_for_update()
    ).one_or_none()
    # Recheck the existing owner and redirect policy after acquiring the library locks.
    if target is None or not PostgresVaultRuntime(session).authorize_target(
        VaultPrincipal(actor.user_id, actor.device_id), recording_id
    ):
        raise WaveAnswerAccessDenied()
    _require_allowed_taste(session, actor.user_id, target.user_track_ref_id)
    if target.availability_status == "VAULT":
        _require_available_audio(session, recording_id)
    # Waiting for the library, taste or Vault locks can outlive this session.
    if not session.scalar(
        select(UserSessionRow.expires_at > func.clock_timestamp()).where(
            UserSessionRow.session_id == actor.session_id
        )
    ):
        raise WaveAnswerAccessDenied()

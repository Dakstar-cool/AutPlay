"""Typed M6-C administrative commands; browser actors never become Android principals."""

from __future__ import annotations

from dataclasses import dataclass
from uuid import UUID

from .web_admin import WebActor

WAITING_JOB_CANCELLED = "web.waiting_job_cancelled"
# These jobs can end at the queue boundary without a separate domain state transition.
QUEUE_CANCELLABLE_TYPES = frozenset(
    {
        "music.collection.track",
        "music.metadata.enrich",
        "music.playlist.artist",
        "music.playlist.plan",
        "music.playlist.track",
    }
)
MANAGED_DEVICE_REVOKED = "web.managed_device_revoked"
MANAGED_SESSION_REVOKED = "web.managed_session_revoked"
MANAGED_BROWSER_SESSION_REVOKED = "web.managed_browser_session_revoked"
MANAGED_SESSIONS_REVOKED = "web.managed_sessions_revoked"
MANAGED_ACCOUNT_DISABLED = "web.managed_account_disabled"
MANAGED_ACCOUNT_SUSPENDED = "web.managed_account_suspended"
MANAGED_ACCOUNT_RESTORED = "web.managed_account_restored"


@dataclass(frozen=True, slots=True)
class JobSelection:
    mode: str
    ids: tuple[UUID, ...]
    digest: str | None = None

    def __post_init__(self) -> None:
        if (
            self.mode not in ("cancel", "retry")
            or not 1 <= len(self.ids) <= 20
            or len(set(self.ids)) != len(self.ids)
        ):
            raise ValueError("invalid job selection")
        if self.digest is not None and len(self.digest) != 64:
            raise ValueError("invalid job preview")


@dataclass(frozen=True, slots=True)
class AdminCommand:
    actor: WebActor
    operation_id: UUID
    target_id: UUID
    request_sha256: bytes
    reason_code: str | None = None
    managed_user_id: UUID | None = None
    expected_account_version: int | None = None
    selection: JobSelection | None = None
    expected_job_version: int | None = None

    def __post_init__(self) -> None:
        if len(self.request_sha256) != 32:
            raise ValueError("request_sha256 must contain 32 bytes")
        if self.reason_code is not None and not 1 <= len(self.reason_code) <= 64:
            raise ValueError("reason_code must contain 1..64 characters")
        if self.expected_account_version is not None and (
            type(self.expected_account_version) is not int or self.expected_account_version < 1
        ):
            raise ValueError("expected_account_version must be positive")
        if self.expected_job_version is not None and (
            type(self.expected_job_version) is not int or self.expected_job_version < 1
        ):
            raise ValueError("expected_job_version must be positive")


__all__ = ("AdminCommand",)

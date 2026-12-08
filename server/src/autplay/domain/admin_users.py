"""Bounded account directory projections for the server owner."""

from dataclasses import dataclass
from datetime import datetime
from enum import StrEnum
from uuid import UUID

from autplay.domain.resource_admission import AccountLimits
from autplay.domain.resource_policy import QuotaUsageSummary


class AccountSort(StrEnum):
    IDENTITY = "identity"
    ROLE = "role"
    STATUS = "status"
    CREATED = "created"


@dataclass(frozen=True, slots=True)
class ManagedAccount:
    user_id: UUID
    public_id: str | None
    role: str
    status: str
    created_at: datetime
    version: int

    @property
    def label(self) -> str:
        return f"@{self.public_id}" if self.public_id else str(self.user_id)


@dataclass(frozen=True, slots=True)
class ManagedDevice:
    device_id: UUID
    name: str
    platform: str
    last_seen_at: datetime | None
    revoked: bool


@dataclass(frozen=True, slots=True)
class ManagedSession:
    kind: str
    device_name: str | None
    status: str
    issued_at: datetime
    expires_at: datetime


@dataclass(frozen=True, slots=True)
class ManagedAccountPage:
    accounts: tuple[ManagedAccount, ...]
    next_after: UUID | None


@dataclass(frozen=True, slots=True)
class ManagedAccountDetails:
    account: ManagedAccount
    devices: tuple[ManagedDevice, ...]
    sessions: tuple[ManagedSession, ...]
    limits: AccountLimits | None
    usage: QuotaUsageSummary | None
    next_device: UUID | None
    next_session: UUID | None

"""Per-account subscription policy and provenance of successful additions."""

from datetime import datetime
from uuid import UUID

from sqlalchemy import BigInteger, CheckConstraint, DateTime, ForeignKey, Index, Text, text
from sqlalchemy.orm import Mapped, mapped_column

from ..base import Base


class FollowPolicyRow(Base):
    __tablename__ = "follow_policy"
    __table_args__ = (
        CheckConstraint("provider IN ('YouTube')", name="follow_policy_provider_check"),
        CheckConstraint("revision >= 1", name="follow_policy_revision_check"),
        {"schema": "discovery"},
    )

    user_id: Mapped[UUID] = mapped_column(
        ForeignKey("account.user_account.user_id", ondelete="CASCADE"), primary_key=True
    )
    enabled: Mapped[bool] = mapped_column(server_default=text("false"))
    include_guests: Mapped[bool] = mapped_column(server_default=text("false"))
    include_reissues: Mapped[bool] = mapped_column(server_default=text("false"))
    provider: Mapped[str] = mapped_column(Text)
    revision: Mapped[int] = mapped_column(BigInteger, server_default=text("1"))


class FollowAdditionRow(Base):
    __tablename__ = "follow_addition"
    __table_args__ = (
        Index(
            "follow_addition_owner_time", "user_id", text("added_at DESC"), text("request_id DESC")
        ),
        {"schema": "discovery"},
    )

    request_id: Mapped[UUID] = mapped_column(
        ForeignKey("discovery.internet_acquisition.acquisition_id", ondelete="CASCADE"),
        primary_key=True,
    )
    user_id: Mapped[UUID] = mapped_column(
        ForeignKey("account.user_account.user_id", ondelete="CASCADE")
    )
    track_id: Mapped[UUID] = mapped_column(
        ForeignKey("library.user_track_ref.user_track_ref_id", ondelete="CASCADE")
    )
    added_at: Mapped[datetime] = mapped_column(
        DateTime(timezone=True), server_default=text("now()")
    )

"""Private explicit answers, separate from listening history and room events."""

from uuid import UUID

from sqlalchemy import BigInteger, CheckConstraint, ForeignKey, Text
from sqlalchemy.orm import Mapped, mapped_column

from ..base import Base


class WaveAnswerRow(Base):
    __tablename__ = "answer"
    __table_args__ = (
        CheckConstraint("length(theme) BETWEEN 1 AND 128", name="answer_theme_check"),
        CheckConstraint("revision > 0", name="answer_revision_check"),
        CheckConstraint("answered_at_ms > 0", name="answer_answered_at_ms_check"),
        CheckConstraint(
            "((choice IS NULL AND shown_at_ms IS NULL AND algorithm_version IS NULL"
            " AND position IS NULL) OR (choice IN ('STRONG','PARTIAL','NO','UNSURE')"
            " AND shown_at_ms BETWEEN 1 AND answered_at_ms"
            " AND algorithm_version='playlist-indirect-v1' AND position BETWEEN 8 AND 10)) IS TRUE",
            name="answer_payload_check",
        ),
        {"schema": "wave"},
    )
    user_id: Mapped[UUID] = mapped_column(
        ForeignKey("account.user_account.user_id", ondelete="CASCADE"), primary_key=True
    )
    recording_id: Mapped[UUID] = mapped_column(
        ForeignKey("catalog.recording.recording_id", ondelete="CASCADE"), primary_key=True
    )
    theme: Mapped[str] = mapped_column(Text, primary_key=True)
    revision: Mapped[int] = mapped_column(BigInteger)
    event_id: Mapped[UUID]
    choice: Mapped[str | None] = mapped_column(Text)
    answered_at_ms: Mapped[int] = mapped_column(BigInteger)
    shown_at_ms: Mapped[int | None] = mapped_column(BigInteger)
    algorithm_version: Mapped[str | None] = mapped_column(Text)
    position: Mapped[int | None]


class WaveAnswerReceiptRow(Base):
    __tablename__ = "answer_receipt"
    __table_args__ = (
        CheckConstraint("octet_length(digest)=32", name="answer_receipt_digest_check"),
        {"schema": "wave"},
    )
    user_id: Mapped[UUID] = mapped_column(
        ForeignKey("account.user_account.user_id", ondelete="CASCADE"), primary_key=True
    )
    event_id: Mapped[UUID] = mapped_column(primary_key=True)
    digest: Mapped[bytes]

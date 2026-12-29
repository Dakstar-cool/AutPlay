"""PostgreSQL storage for aggregate diagnostics and expiring delivery receipts."""

from uuid import UUID

from sqlalchemy import BigInteger, CheckConstraint, Index, Integer, SmallInteger, Text
from sqlalchemy.dialects.postgresql import UUID as PG_UUID
from sqlalchemy.orm import Mapped, mapped_column

from ..base import Base


class DiagnosticMinuteRow(Base):
    __tablename__ = "diagnostic_minute"

    minute: Mapped[int] = mapped_column(BigInteger, primary_key=True)
    source: Mapped[str] = mapped_column(Text, primary_key=True)
    stage: Mapped[str] = mapped_column(Text, primary_key=True)
    reason: Mapped[str] = mapped_column(Text, primary_key=True)
    status: Mapped[int] = mapped_column(SmallInteger, primary_key=True)
    version: Mapped[str] = mapped_column(Text, primary_key=True)
    count: Mapped[int] = mapped_column(BigInteger)
    last_second: Mapped[int] = mapped_column(SmallInteger)
    max_ms: Mapped[int] = mapped_column(Integer)
    __table_args__ = (
        CheckConstraint(
            "minute >= 0",
            name="diagnostic_minute_range",
        ),
        CheckConstraint(
            "stage IN ('discovery','login','register','complete','refresh','capabilities',"
            "'devices','pairing','recovery','account','sync','stream','vault','search',"
            "'wave','other')",
            name="diagnostic_stage",
        ),
        CheckConstraint(
            "reason IN ('ok','login_probe','auth','expired','revoked','identity','device_limit',"
            "'account_limit','data_limit','refresh_replay','reset_required',"
            "'conflict','rate_limit','invalid','forbidden','unavailable','timeout','disconnect',"
            "'server','client','other','dns','tls','offline','unreachable')",
            name="diagnostic_reason",
        ),
        CheckConstraint(
            "version = 'unknown' OR version ~ '^(0|[1-9][0-9]{0,2})([.](0|[1-9][0-9]{0,2})){2}$'",
            name="diagnostic_version",
        ),
        CheckConstraint(
            "count > 0 AND last_second BETWEEN 0 AND 59 AND max_ms BETWEEN 0 AND 86400000",
            name="diagnostic_value_range",
        ),
        CheckConstraint(
            "(source = 'api' AND status BETWEEN 100 AND 599) OR "
            "(source = 'android' AND status = 0 AND last_second = 0 AND max_ms = 0)",
            name="diagnostic_status",
        ),
        {"schema": "audit"},
    )


class DiagnosticBatchRow(Base):
    __tablename__ = "diagnostic_batch"

    source: Mapped[str] = mapped_column(Text, primary_key=True)
    batch_id: Mapped[UUID] = mapped_column(PG_UUID(as_uuid=True), primary_key=True)
    received_second: Mapped[int] = mapped_column(BigInteger)
    __table_args__ = (
        CheckConstraint("source IN ('android','api')", name="diagnostic_batch_source"),
        Index("ix_diagnostic_batch_time", "source", "received_second"),
        {"schema": "audit"},
    )

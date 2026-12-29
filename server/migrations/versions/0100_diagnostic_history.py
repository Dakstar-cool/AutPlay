"""Minute-level diagnostic counters and short-lived receipt keys, without user references."""

import sqlalchemy as sa
from alembic import op

revision = "0100_diagnostic_history"
down_revision = "0099_portable_kinds"
branch_labels = depends_on = None


def upgrade() -> None:
    op.create_table(
        "diagnostic_minute",
        sa.Column("minute", sa.BigInteger(), primary_key=True),
        sa.Column("source", sa.Text(), primary_key=True),
        sa.Column("stage", sa.Text(), primary_key=True),
        sa.Column("reason", sa.Text(), primary_key=True),
        sa.Column("status", sa.SmallInteger(), primary_key=True),
        sa.Column("version", sa.Text(), primary_key=True),
        sa.Column("count", sa.BigInteger(), nullable=False),
        sa.Column("last_second", sa.SmallInteger(), nullable=False),
        sa.Column("max_ms", sa.Integer(), nullable=False),
        sa.CheckConstraint(
            "minute >= 0",
            name="diagnostic_minute_range",
        ),
        sa.CheckConstraint(
            "stage IN ('discovery','login','register','complete','refresh','capabilities',"
            "'devices','pairing','recovery','account','sync','stream','vault','search',"
            "'wave','other')",
            name="diagnostic_stage",
        ),
        sa.CheckConstraint(
            "reason IN ('ok','login_probe','auth','expired','revoked','identity','device_limit',"
            "'account_limit','data_limit','refresh_replay','reset_required',"
            "'conflict','rate_limit','invalid','forbidden','unavailable','timeout','disconnect',"
            "'server','client','other','dns','tls','offline','unreachable')",
            name="diagnostic_reason",
        ),
        sa.CheckConstraint(
            "version = 'unknown' OR version ~ '^(0|[1-9][0-9]{0,2})([.](0|[1-9][0-9]{0,2})){2}$'",
            name="diagnostic_version",
        ),
        sa.CheckConstraint(
            "count > 0 AND last_second BETWEEN 0 AND 59 AND max_ms BETWEEN 0 AND 86400000",
            name="diagnostic_value_range",
        ),
        sa.CheckConstraint(
            "(source = 'api' AND status BETWEEN 100 AND 599) OR "
            "(source = 'android' AND status = 0 AND last_second = 0 AND max_ms = 0)",
            name="diagnostic_status",
        ),
        schema="audit",
    )
    op.create_table(
        "diagnostic_batch",
        sa.Column("source", sa.Text(), primary_key=True),
        sa.Column("batch_id", sa.UUID(), primary_key=True),
        sa.Column("received_second", sa.BigInteger(), nullable=False),
        sa.CheckConstraint("source IN ('android','api')", name="diagnostic_batch_source"),
        schema="audit",
    )
    op.create_index(
        "ix_diagnostic_batch_time",
        "diagnostic_batch",
        ["source", "received_second"],
        schema="audit",
    )


def downgrade() -> None:
    # Only transient diagnostic counters and their replay window expire on rollback.
    op.drop_table("diagnostic_batch", schema="audit")
    op.drop_table("diagnostic_minute", schema="audit")

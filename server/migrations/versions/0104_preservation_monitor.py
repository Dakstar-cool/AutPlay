"""Persist the last complete source snapshot and schedule targeted retries."""

from alembic import op

revision = "0104_preservation_monitor"
down_revision = "0103_admin_access"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""ALTER TABLE discovery.preservation_run ADD COLUMN source_filter text[];
    CREATE TABLE discovery.preservation_source (
        owner uuid NOT NULL REFERENCES account.user_account(user_id) ON DELETE CASCADE,
        source text NOT NULL,
        state jsonb NOT NULL,
        PRIMARY KEY(owner,source)
    )""")


def downgrade() -> None:
    op.execute("""DO $$ BEGIN
        IF EXISTS(SELECT FROM discovery.preservation_source) OR
           EXISTS(SELECT FROM discovery.preservation_run WHERE source_filter IS NOT NULL)
        THEN RAISE EXCEPTION 'preservation source history exists' USING ERRCODE='23514';
        END IF;
    END $$""")
    op.drop_table("preservation_source", schema="discovery")
    op.drop_column("preservation_run", "source_filter", schema="discovery")

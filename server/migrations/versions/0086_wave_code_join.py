"""Let hosts opt in to sharing room access by code."""

from alembic import op

revision = "0086_wave_code_join"
down_revision = "0085_artist_preferences"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("ALTER TABLE wave.room ADD COLUMN allow_code_join boolean NOT NULL DEFAULT false")


def downgrade() -> None:
    op.drop_column("room", "allow_code_join", schema="wave")

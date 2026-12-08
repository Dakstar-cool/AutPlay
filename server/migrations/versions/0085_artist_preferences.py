"""Include artist hearts in account-owned metadata."""

from alembic import op

revision = "0085_artist_preferences"
down_revision = "0084_account_suspension"
branch_labels = depends_on = None


def _replace(artist_preferences: bool) -> None:
    kinds = "'LISTENING','PREFERENCE','PLAYLIST','PLAYLIST_ENTRY','TASTE'"
    if artist_preferences:
        kinds += ",'ARTIST_PREFERENCE'"
    op.drop_constraint("portable_record_kind_check", "portable_record", schema="account")
    op.create_check_constraint(
        "portable_record_kind_check",
        "portable_record",
        f"kind IN ({kinds})",
        schema="account",
    )


def upgrade() -> None:
    _replace(True)


def downgrade() -> None:
    # PostgreSQL rejects the old constraint while artist hearts exist.
    _replace(False)

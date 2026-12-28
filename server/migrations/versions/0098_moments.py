"""Allow account-owned moment playlists and their independently versioned entries."""

from alembic import op

revision = "0098_moments"
down_revision = "0097_wave_answers"
branch_labels = depends_on = None


def _replace(moments: bool) -> None:
    kinds = "'LISTENING','PREFERENCE','PLAYLIST','PLAYLIST_ENTRY','TASTE','ARTIST_PREFERENCE'"
    if moments:
        kinds += ",'MOMENT_LIST','MOMENT_ENTRY'"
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
    # Let PostgreSQL refuse a lossy downgrade while any moment, including a tombstone, exists.
    _replace(False)

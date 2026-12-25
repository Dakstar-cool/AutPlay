"""Private, replaceable nightly playlist analysis. No titles or track lists are stored."""

from alembic import op

revision = "0096_playlist_themes"
down_revision = "0095_artist_subscription"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE playlist.wave_analysis (
            playlist_id uuid PRIMARY KEY
                REFERENCES playlist.playlist(playlist_id) ON DELETE CASCADE,
            name_digest text NOT NULL,
            checked_night date,
            input_digest text,
            signature text,
            topics jsonb NOT NULL DEFAULT '{}'::jsonb,
            CHECK (jsonb_typeof(topics) = 'object')
        );
        CREATE INDEX ix_wave_analysis_due
            ON playlist.wave_analysis (checked_night NULLS FIRST, playlist_id);
        REVOKE ALL ON playlist.wave_analysis FROM PUBLIC;
    """)


def downgrade() -> None:
    # Derived cache only. Eligible clients re-register their personal lists.
    op.execute("DROP TABLE playlist.wave_analysis")

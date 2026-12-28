"""Unify the two QA portable-record checks without rewriting rows or cursors."""

from alembic import context, op

revision = "0099_portable_kinds"
down_revision = "0098_artist_exclusions"
branch_labels = depends_on = None


def _replace(moments: bool) -> None:
    kinds = (
        "'LISTENING','PREFERENCE','PLAYLIST','PLAYLIST_ENTRY','TASTE',"
        "'ARTIST_PREFERENCE','ARTIST_EXCLUSION'"
    )
    if moments:
        kinds += ",'MOMENT_LIST','MOMENT_ENTRY'"
    op.drop_constraint("portable_record_kind_check", "portable_record", schema="account")
    op.create_check_constraint(
        "portable_record_kind_check", "portable_record", f"kind IN ({kinds})", schema="account"
    )


def upgrade() -> None:
    # This also runs on databases already stamped by the original Voice QA.
    _replace(True)


def downgrade() -> None:
    # The next downgrade restores and validates the Moments check. In that case
    # do not reject otherwise representable Moments by passing through Voice.
    if context.get_revision_argument() != "0098_moments":
        _replace(False)

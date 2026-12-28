"""Keep the pre-release Voice database stamp reachable after the Moments QA stamp.

The two QA builds added different values to the same CHECK on 0097. A normal
upgrade through both stamps must not replace the Moments CHECK with a narrower
one, even temporarily. Only a stop at the old Voice build needs its exact CHECK.
"""

from alembic import context, op

revision = "0098_artist_exclusions"
down_revision = "0098_moments"
branch_labels = depends_on = None


def _replace(exclusions: bool) -> None:
    kinds = "'LISTENING','PREFERENCE','PLAYLIST','PLAYLIST_ENTRY','TASTE','ARTIST_PREFERENCE'"
    if exclusions:
        kinds += ",'ARTIST_EXCLUSION'"
    else:
        kinds += ",'MOMENT_LIST','MOMENT_ENTRY'"
    op.drop_constraint("portable_record_kind_check", "portable_record", schema="account")
    op.create_check_constraint(
        "portable_record_kind_check", "portable_record", f"kind IN ({kinds})", schema="account"
    )


def upgrade() -> None:
    # The next revision installs the union in the same PostgreSQL transaction.
    # Use the narrow check for an explicit Voice target, including a partial ID
    # or a relative step. Unknown targets must fail closed on populated Moments.
    target = context.get_revision_argument()
    if isinstance(target, tuple) and len(target) == 1:
        target = target[0]
    if not isinstance(target, str) or "+" in target or revision.startswith(target):
        _replace(True)


def downgrade() -> None:
    # The old CHECK rejects the downgrade transaction if even one rule or removal exists.
    _replace(False)

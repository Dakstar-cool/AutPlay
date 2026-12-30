"""Record WebAuthn relying party and the last verified Admin Web origin."""

from alembic import op

revision = "0103_admin_access"
down_revision = "0102_vault_integrity"
branch_labels = depends_on = None


def upgrade() -> None:
    # A previous login timestamp cannot establish which domain was used.
    op.execute("""
ALTER TABLE account.web_passkey
  ADD COLUMN rp_id_sha256 bytea,
  ADD COLUMN verified_origin_sha256 bytea,
  ADD CONSTRAINT web_passkey_rp_id_sha256_check
    CHECK (octet_length(rp_id_sha256)=32),
  ADD CONSTRAINT web_passkey_verified_origin_sha256_check
    CHECK (octet_length(verified_origin_sha256)=32),
  ADD CONSTRAINT web_passkey_verified_origin_binding_check
    CHECK (verified_origin_sha256 IS NULL OR (rp_id_sha256 IS NOT NULL AND last_used_at IS NOT NULL));
""")


def downgrade() -> None:
    op.execute("""
LOCK TABLE account.web_passkey IN ACCESS EXCLUSIVE MODE;
DO $$ BEGIN
  IF EXISTS (SELECT 1 FROM account.web_passkey
             WHERE rp_id_sha256 IS NOT NULL OR verified_origin_sha256 IS NOT NULL) THEN
    RAISE EXCEPTION 'Refusing to discard passkey domain evidence';
  END IF;
END $$;
ALTER TABLE account.web_passkey
  DROP COLUMN verified_origin_sha256,
  DROP COLUMN rp_id_sha256;
""")

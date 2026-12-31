"""Owner-scoped publication evidence and full Chromaprint payloads per file."""

from alembic import op

revision = "0107_preservation_copy"
down_revision = "0106_preservation_origin"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE discovery.preservation_copy (
            owner uuid NOT NULL REFERENCES account.user_account(user_id) ON DELETE CASCADE,
            provider text NOT NULL,
            publication_id text NOT NULL DEFAULT '',
            digest text NOT NULL,
            byte_size bigint NOT NULL,
            duration_ms bigint NOT NULL,
            proof text NOT NULL,
            created_at timestamptz NOT NULL DEFAULT now(),
            algorithm text NOT NULL DEFAULT 'chromaprint-1',
            fingerprint_payload bytea,
            fingerprint_at timestamptz,
            PRIMARY KEY (owner, provider, publication_id, digest),
            CONSTRAINT preservation_copy_provider_check
                CHECK (provider IN ('youtube', 'soundcloud')),
            CONSTRAINT preservation_copy_publication_id_check CHECK (
                publication_id = ''
                OR (provider = 'youtube'
                    AND publication_id COLLATE "C" ~ '^[A-Za-z0-9_-]{11}$')
                OR (provider = 'soundcloud'
                    AND publication_id COLLATE "C" ~ '^[1-9][0-9]{0,18}$')
            ),
            CONSTRAINT preservation_copy_digest_check
                CHECK (digest COLLATE "C" ~ '^[a-f0-9]{64}$'),
            CONSTRAINT preservation_copy_byte_size_check CHECK (byte_size > 0),
            CONSTRAINT preservation_copy_duration_ms_check CHECK (duration_ms > 0),
            CONSTRAINT preservation_copy_proof_check CHECK (proof IN ('receipt', 'registry')),
            CONSTRAINT preservation_copy_algorithm_check CHECK (algorithm = 'chromaprint-1'),
            CONSTRAINT preservation_copy_fingerprint_check CHECK (
                (fingerprint_payload IS NULL) = (fingerprint_at IS NULL)
                AND (fingerprint_payload IS NULL
                    OR octet_length(fingerprint_payload) BETWEEN 20 AND 262144)
            )
        );
        CREATE INDEX preservation_copy_by_digest ON discovery.preservation_copy (owner, digest);
    """)


def downgrade() -> None:
    op.execute("""
        DO $$ BEGIN
          IF EXISTS (SELECT FROM discovery.preservation_copy) THEN
            RAISE EXCEPTION 'Refusing to erase archived copy evidence'
                USING ERRCODE='23514';
          END IF;
        END $$;
        DROP TABLE discovery.preservation_copy;
    """)

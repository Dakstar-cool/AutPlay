"""Explicit account subscriptions use public MusicBrainz IDs, independently of taste."""

from alembic import op

revision = "0095_artist_subscription"
down_revision = "0094_dispatch_pending"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE discovery.artist_subscription (
            user_id uuid NOT NULL REFERENCES account.user_account(user_id) ON DELETE CASCADE,
            artist_mbid uuid NOT NULL,
            subscription_id uuid NOT NULL DEFAULT uuidv7(),
            subscribed_at timestamptz NOT NULL DEFAULT now(),
            PRIMARY KEY (user_id, artist_mbid)
        );
        CREATE TABLE discovery.follow_policy (
            user_id uuid PRIMARY KEY REFERENCES account.user_account(user_id) ON DELETE CASCADE,
            enabled boolean NOT NULL DEFAULT false,
            include_guests boolean NOT NULL DEFAULT false,
            include_reissues boolean NOT NULL DEFAULT false,
            provider text NOT NULL CHECK (provider IN ('YouTube')),
            revision bigint NOT NULL DEFAULT 1 CHECK (revision >= 1)
        );
        CREATE TABLE discovery.follow_addition (
            request_id uuid PRIMARY KEY REFERENCES discovery.internet_acquisition(acquisition_id)
                ON DELETE CASCADE,
            user_id uuid NOT NULL REFERENCES account.user_account(user_id) ON DELETE CASCADE,
            track_id uuid NOT NULL REFERENCES library.user_track_ref(user_track_ref_id)
                ON DELETE CASCADE,
            added_at timestamptz NOT NULL DEFAULT now()
        );
        CREATE INDEX follow_addition_owner_time
            ON discovery.follow_addition (user_id, added_at DESC, request_id DESC);
        REVOKE ALL ON discovery.artist_subscription, discovery.follow_policy,
            discovery.follow_addition FROM PUBLIC;
    """)


def downgrade() -> None:
    op.execute("""
        LOCK TABLE discovery.artist_subscription, discovery.follow_policy,
            discovery.follow_addition IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (SELECT FROM discovery.artist_subscription)
                OR EXISTS (SELECT FROM discovery.follow_policy)
                OR EXISTS (SELECT FROM discovery.follow_addition) THEN
                RAISE EXCEPTION 'artist subscriptions exist' USING ERRCODE='23514';
            END IF;
        END $$;
        DROP TABLE discovery.follow_addition, discovery.follow_policy,
            discovery.artist_subscription;
    """)

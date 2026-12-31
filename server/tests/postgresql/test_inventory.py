"""Exact PostgreSQL object inventory and reference-drift tests."""

from __future__ import annotations

from typing import Any

from psycopg import Connection

from .conftest import REFERENCE_DDL_PATH, DatabaseHarness
from .schema_contract import (
    EXPECTED_EXPLICIT_INDEX_COUNT,
    EXPECTED_FUNCTION_COUNT,
    EXPECTED_TABLE_COUNT,
    EXPECTED_TRIGGER_COUNT,
    REFERENCE_SCHEMAS,
    parse_reference_names,
    snapshot_schema,
)

WAVE_RUNTIME_TABLES = frozenset(
    {
        ("wave", "room"),
        ("wave", "member"),
        ("wave", "invitation"),
        ("wave", "queue_entry"),
        ("wave", "command"),
        ("wave", "preflight"),
        ("wave", "timing_report"),
    }
)
WAVE_RUNTIME_INDEXES = frozenset(
    {"ix_wave_room_expiry", "ix_wave_member_presence", "ix_wave_preflight_room_recording"}
)
PORTABLE_TABLES = frozenset(
    {
        ("account", "portable_identity"),
        ("account", "portable_challenge"),
        ("account", "portable_record"),
        ("library", "portable_taste_signal"),
    }
)
PORTABLE_INDEXES = frozenset(
    {
        "portable_challenge_source_time",
        "portable_challenge_expiry",
        "portable_challenge_binding_commit",
        "portable_record_account_cursor",
        "portable_record_listening_aliases",
        "portable_taste_signal_account_cursor",
    }
)
PORTABLE_TRIGGERS = frozenset({"erase_portable_challenges"})
DEVICE_V2_TABLES = frozenset(
    {("account", "device_capability_revision"), ("account", "account_deletion_proof")}
)
DEVICE_V2_FUNCTIONS = frozenset(
    {
        "guard_device_capability_revision",
        "guard_device_profile_receipt",
        "guard_portable_v2_challenge",
        "guard_device_admission_v2",
        "valid_self_document_v2",
        "guard_self_device_v2",
        "valid_recovery_commit_v2",
        "valid_deletion_document_v2",
        "guard_deletion_proof_v2",
        "check_deletion_v2",
    }
)
DEVICE_V2_TRIGGERS = frozenset(
    {
        "device_capability_revision_guard",
        "device_capability_revision_no_truncate",
        "enrollment_receipt_contract_guard",
        "rotation_receipt_contract_guard",
        "portable_challenge_v2_guard",
        "admission_v2_guard",
        "trusted_key_v2_guard",
        "trusted_challenge_v2_guard",
        "admission_receipt_v2_guard",
        "admission_web_v2_guard",
        "self_pairing_v2_guard",
        "self_command_v2_guard",
        "deletion_proof_v2_guard",
        "deletion_proof_v2_no_truncate",
        "deletion_proof_v2_result",
        "deletion_request_v2_original",
        "deletion_cancel_v2_original",
    }
)

NATIVE_CAPTURE_TABLES = frozenset({("ml", "sona_native_capture")})
NATIVE_CAPTURE_INDEXES = frozenset({"sona_native_capture_owner_time", "sona_native_capture_expiry"})
NATIVE_CAPTURE_TRIGGERS = frozenset(
    {
        "guard_sona_native_capture",
        "erase_sona_native_capture_consent",
        "erase_sona_native_capture_account",
    }
)

A1B_TABLES = frozenset(
    {
        ("discovery", "bulk_operation"),
        ("discovery", "bulk_operation_item"),
        ("discovery", "candidate"),
        ("discovery", "source_authorization"),
        ("importing", "web_import_operation_receipt"),
    }
)
A1B_INDEXES = frozenset(
    {
        "ix_bulk_operation_item_candidate",
        "ix_bulk_operation_owner_time",
        "ix_discovery_candidate_owner_state",
        "ix_source_authorization_owner_expiry",
        "uq_source_authorization_current_scope",
    }
)
A1C_TABLES = frozenset(
    {
        ("discovery", "artist_policy"),
        ("discovery", "artist_policy_revision"),
        ("discovery", "run"),
        ("discovery", "run_page"),
        ("discovery", "run_candidate"),
        ("discovery", "acquisition_attempt"),
        ("discovery", "candidate_action_receipt"),
    }
)
A1C_INDEXES = frozenset(
    {
        "ix_artist_policy_due",
        "ix_discovery_run_policy_slot",
        "ix_acquisition_attempt_candidate",
        "ix_candidate_action_receipt_candidate",
        "uq_acquisition_attempt_active_candidate",
    }
)
A1C_FUNCTIONS = frozenset(
    {"reject_artist_policy_binding_mutation", "reject_artist_policy_revision_mutation"}
)
A1C_TRIGGERS = frozenset(
    {"trg_artist_policy_binding_immutable", "trg_artist_policy_revision_immutable"}
)
S1B_TABLES = frozenset(
    {
        ("account", "device_admission"),
        ("account", "device_admission_nonce"),
        ("account", "device_admission_exchange_receipt"),
        ("account", "device_admission_rate_window"),
        ("account", "device_admission_web_operation_receipt"),
        ("account", "device_key_block"),
        ("account", "trusted_device_key"),
        ("account", "trusted_device_reenrollment_challenge"),
    }
)
S1B_INDEXES = frozenset(
    {
        "ix_device_admission_cleanup",
        "ix_device_admission_poll_expiry",
        "uq_device_admission_locator",
        "uq_device_admission_pending_key",
        "ix_device_key_block_active",
        "ix_trusted_reenrollment_challenge_expiry",
        "ix_device_admission_receipt_expiry",
        "admission_v2_binding_commit",
        "ix_device_admission_web_operation_receipt_expiry",
        "ix_device_admission_rate_window_expiry",
    }
)
S1C_TABLES = frozenset(
    {
        ("social", "friend_request"),
        ("social", "friendship"),
        ("social", "user_block"),
        ("social", "presence_settings"),
        ("social", "presence_heartbeat"),
        ("social", "friend_room_invitation"),
        ("social", "wave_push_subscription"),
        ("social", "wave_push_delivery"),
        ("social", "wave_share"),
        ("social", "operation_receipt"),
        ("social", "rate_window"),
    }
)
S1C_INDEXES = frozenset(
    {
        "uq_social_pending_friend_request",
        "ix_social_friend_request_target",
        "ix_social_user_block_active",
        "ix_social_presence_fresh",
        "ix_social_room_invitation_target",
        "wave_push_subscription_user_idx",
        "wave_push_delivery_ready_idx",
        "wave_push_delivery_device_idx",
        "ix_wave_share_friendship",
        "ix_wave_share_recipient",
        "uq_social_pending_room_target",
        "ix_social_operation_receipt_expiry",
        "ix_social_rate_window_expiry",
    }
)
S1C_TRIGGERS = frozenset(
    {
        "trg_social_account_retire",
        "trg_social_account_delete",
        "trg_social_retire_device_push",
        "trg_social_retire_account_push",
    }
)
S2_TABLES = frozenset({("social", "profile_statistics_settings")})
S1D_TABLES = frozenset(
    {
        ("social", "guest_invitation"),
        ("social", "guest_session"),
        ("social", "guest_operation_receipt"),
        ("social", "guest_preflight"),
        ("social", "guest_timing_report"),
        ("social", "guest_rate_window"),
    }
)
S1D_INDEXES = frozenset(
    {
        "ix_social_guest_invitation_room_state",
        "ix_social_guest_invitation_expiry",
        "ix_social_guest_session_room_state",
        "ix_social_guest_session_expiry",
        "ix_social_guest_operation_expiry",
        "ix_social_guest_preflight_expiry",
        "ix_social_guest_timing_reported",
        "ix_social_guest_rate_expiry",
    }
)
S1D_TRIGGERS = frozenset(
    {
        "trg_social_guest_invitation_retire",
        "trg_social_guest_account_retire",
        "trg_social_guest_device_retire",
        "trg_social_guest_user_session_retire",
        "trg_social_guest_room_retire",
    }
)
PA2_TABLES = frozenset(
    {
        ("account", "account_invitation"),
        ("account", "account_registration_receipt"),
        ("account", "account_provisioning_link"),
        ("account", "account_provisioning_operation_receipt"),
        ("account", "account_provisioning_rate_window"),
    }
)
PA2_INDEXES = frozenset(
    {
        "ix_account_invitation_expiry",
        "ix_account_registration_receipt_expiry",
        "ix_account_provisioning_rate_expiry",
    }
)
R1B_TABLES = frozenset(
    {
        ("ml", "recommendation_temporal_event"),
        ("ml", "recommendation_adaptive_profile"),
        ("ml", "recommendation_temporal_snapshot"),
    }
)
R1B_INDEXES = frozenset(
    {
        "ix_recommendation_temporal_event_owner_watermark",
        "ix_recommendation_temporal_event_retention",
        "ix_recommendation_adaptive_profile_owner_cutoff",
        "ix_recommendation_temporal_snapshot_owner_retention",
    }
)
R1B_FUNCTIONS = frozenset(
    {
        "protect_sona_shadow_binding",
        "protect_recommendation_temporal_event",
        "protect_recommendation_adaptive_profile",
        "protect_recommendation_temporal_snapshot",
    }
)
R1B_TRIGGERS = frozenset(
    {
        "tr_recommendation_request_sona_shadow_immutable",
        "tr_recommendation_temporal_event_immutable",
        "tr_recommendation_adaptive_profile_immutable",
        "tr_recommendation_temporal_snapshot_immutable",
    }
)
POST_0030_TABLES = frozenset(
    {
        ("jobs", "worker_health"),
        ("social", "public_id_registration"),
        ("account", "account_deletion_hold"),
        ("account", "account_deletion_request"),
        ("account", "account_purge_receipt"),
        ("account", "account_quota_override"),
        ("account", "account_recovery_credential"),
        ("account", "account_recovery_operation"),
        ("account", "dispatch_control"),
        ("account", "dispatch_pending"),
        ("account", "internal_io_policy"),
        ("account", "quota_operation_receipt"),
        ("account", "resource_admission"),
        ("account", "resource_grant_cursor"),
        ("account", "resource_io_execution"),
        ("account", "resource_io_permit"),
        ("account", "resource_quota_policy"),
        ("account", "self_device_pairing"),
        ("account", "self_pairing_command"),
        ("account", "self_pairing_rate"),
        ("account", "training_consent"),
        ("account", "training_consent_operation"),
        ("account", "web_passkey"),
        ("account", "web_passkey_ceremony"),
        ("account", "web_passkey_revocation"),
        ("discovery", "internet_acquisition"),
        ("discovery", "internet_search"),
        ("discovery", "internet_catalogue_context"),
        ("discovery", "internet_search_context"),
        ("library", "metadata_artwork"),
        ("library", "metadata_execution"),
        ("library", "catalog_execution"),
        ("library", "metadata_provider_gate"),
        ("library", "track_metadata"),
        ("library", "track_metadata_revision"),
        ("ml", "training_checkpoint"),
        ("ml", "training_cleanup_claim"),
        ("ml", "training_execution"),
        ("ml", "training_participant"),
        ("ml", "training_publication_revocation"),
        ("ml", "training_run"),
        ("vault", "ingest_cleanup_claim"),
        ("vault", "ingest_cleanup_execution"),
        ("vault", "ingest_execution"),
        ("vault", "orphan_object_claim"),
        ("vault", "provider_maintenance"),
        ("vault", "provider_staging"),
        ("vault", "upload_cleanup_claim"),
    }
)
POST_0030_INDEXES = frozenset(
    {
        "internet_search_owner_time",
        "internet_catalogue_context_owner_time",
        "ix_admission_account_state",
        "ix_admission_lease_expiry",
        "ix_admission_waiting",
        "ix_deletion_request_deadline",
        "ix_deletion_request_pending_user",
        "ix_ingest_cleanup_pending",
        "ix_io_execution_owner",
        "ix_io_execution_unclosed",
        "ix_io_execution_writer",
        "ix_io_permit_expiry",
        "ix_io_permit_operation",
        "ix_provider_staging_cleanup",
        "ix_provider_staging_scratch_pending",
        "ix_provider_staging_target",
        "ix_quota_receipt_created",
        "ix_recovery_operation_expiry",
        "ix_recovery_operation_user",
        "ix_self_pairing_command_ceremony",
        "ix_self_pairing_expiry",
        "ix_self_pairing_rate_expiry",
        "ix_self_pairing_user_expiry",
        "ix_training_participant_owner",
        "ix_upload_cleanup_pending",
        "ix_web_passkey_ceremony_expiry",
        "ix_web_passkey_ceremony_user",
        "ix_web_passkey_user",
        "ix_web_session_passkey",
        "uq_ingest_cleanup_execution_claim",
        "uq_ingest_execution_staging",
        "uq_ingest_execution_upload",
        "uq_metadata_execution_ref",
        "uq_orphan_object_claim_active",
        "uq_provider_maintenance_active",
        "uq_training_execution_run_open",
    }
)
POST_0030_FUNCTIONS = frozenset(
    {
        "admit_internal_io",
        "advance_training_cleanup_claim",
        "authorize_training_execution_transition",
        "exclude_ingest_cleanup_writer",
        "guard_catalog_actor_erasure",
        "guard_purge_receipt",
        "lock_training_execution_identity",
        "privacy_entity_allowed",
        "privacy_owner_allowed",
        "privacy_request_for_owner",
        "protect_acquisition_authority",
        "protect_finalized_ingest_upload",
        "protect_ingest_cleanup_claim",
        "protect_ingest_cleanup_execution",
        "protect_ingest_execution",
        "protect_ingest_upload",
        "protect_internal_io_workload",
        "protect_internet_ingest_lineage",
        "protect_metadata_evidence",
        "protect_metadata_execution",
        "protect_catalog_execution",
        "protect_catalogue_context",
        "protect_metadata_provider_gate",
        "protect_music_snapshot",
        "protect_orphan_object_claim",
        "protect_provider_maintenance",
        "protect_provider_scratch",
        "protect_provider_staging",
        "protect_training_execution",
        "protect_training_publication_seal",
        "protect_upload_cleanup_claim",
        "protect_upload_cleanup_owner",
        "protect_upload_maintenance_target",
        "protect_vault_integrity_job",
        "queue_ingest_cleanup",
        "verify_dispatch_commit",
    }
)
POST_0030_TRIGGERS = frozenset(
    {
        "a_internal_io_admission",
        "a_training_execution_identity",
        "acquisition_attempt_authority_guard",
        "advance_training_cleanup_claim",
        "check_account_deletion",
        "check_deletion_account",
        "dispatch_extra_commit",
        "finalized_ingest_upload_guard",
        "guard_catalog_actor_erasure",
        "guard_deletion_request",
        "guard_last_owner",
        "guard_purge_receipt",
        "guard_recovery_credential",
        "guard_recovery_operation",
        "guard_training_checkpoint",
        "guard_training_cleanup_claim",
        "guard_training_consent",
        "guard_training_consent_operation",
        "guard_training_participant",
        "guard_training_publication_revocation",
        "guard_training_run",
        "ingest_cleanup_claim_guard",
        "ingest_cleanup_execution_guard",
        "ingest_cleanup_queue",
        "ingest_cleanup_writer_guard",
        "ingest_execution_guard",
        "ingest_upload_guard",
        "internal_io_workload_guard",
        "internet_acquisition_authority_guard",
        "internet_acquisition_lineage_guard",
        "internet_search_immutable",
        "internet_selection_immutable",
        "internet_upload_lineage_guard",
        "lock_owner_lifecycle",
        "m_training_io_admission",
        "metadata_artwork_immutable",
        "metadata_execution_guard",
        "catalog_execution_guard",
        "internet_catalogue_context_immutable",
        "internet_search_context_immutable",
        "metadata_provider_gate_guard",
        "metadata_revision_immutable",
        "orphan_object_claim_guard",
        "provider_maintenance_guard",
        "provider_scratch_guard",
        "provider_staging_guard",
        "require_training_checkpoint_publication",
        "resource_io_execution_guard",
        "training_consent_work_changed",
        "training_execution_guard",
        "training_owner_unavailable",
        "upload_cleanup_claim_guard",
        "upload_cleanup_owner_guard",
        "upload_maintenance_target_guard",
        "vault_integrity_job_guard",
        "verify_training_registration",
        "z_training_publication_seal_guard",
    }
)


def test_migrated_database_has_exact_named_inventory(
    database_harness: DatabaseHarness, database_name: str
) -> None:
    """Compare exact migration object names with the independent reference SQL."""
    expected = parse_reference_names(REFERENCE_DDL_PATH)
    with database_harness.connect(database_name) as connection:
        snapshot = snapshot_schema(connection)
        table_names = {(str(row[0]), str(row[1])) for row in snapshot.tables}
        index_names = {str(row[1]) for row in snapshot.explicit_indexes}
        function_names = {str(row[0]) for row in snapshot.functions}
        trigger_names = {str(row[2]) for row in snapshot.triggers}
        activation_row = connection.execute(
            "SELECT count(*) FROM identity.match_policy_activation"
        ).fetchone()
        if activation_row is None or not isinstance(activation_row[0], int):
            raise AssertionError("activation count query returned no integer")
        activation_count = activation_row[0]
        extensions = dict(
            connection.execute(
                """
                SELECT extname, extversion FROM pg_extension
                WHERE extname IN ('pg_trgm', 'vector')
                """
            ).fetchall()
        )
        ann_row = connection.execute(
            """
            SELECT count(*)
            FROM pg_class index_class
            JOIN pg_index i ON i.indexrelid = index_class.oid
            JOIN pg_am am ON am.oid = index_class.relam
            WHERE am.amname IN ('hnsw', 'ivfflat')
            """
        ).fetchone()
        if ann_row is None or not isinstance(ann_row[0], int):
            raise AssertionError("ANN index count query returned no integer")
        ann_count = ann_row[0]

    assert len(table_names) == EXPECTED_TABLE_COUNT
    assert len(index_names) == EXPECTED_EXPLICIT_INDEX_COUNT
    assert len(function_names) == EXPECTED_FUNCTION_COUNT
    # Trigger names are table-scoped and some names are intentionally reused;
    # the contract count covers catalog rows while the set below covers names.
    assert len(snapshot.triggers) == EXPECTED_TRIGGER_COUNT
    assert {(row[0], row[1]) for row in snapshot.triggers if row[2] == "dispatch_extra_commit"} == {
        ("account", "resource_admission"),
        ("vault", "ingest_execution"),
        ("vault", "ingest_cleanup_execution"),
        ("vault", "provider_maintenance"),
        ("library", "metadata_execution"),
        ("ml", "training_execution"),
    }
    assert table_names == (
        expected.tables
        | A1B_TABLES
        | A1C_TABLES
        | S1B_TABLES
        | S1C_TABLES
        | S2_TABLES
        | S1D_TABLES
        | PA2_TABLES
        | R1B_TABLES
        | {
            ("ml", "sona_collection_window"),
            ("catalog", "browse_page"),
            ("discovery", "artist_subscription"),
            ("discovery", "follow_policy"),
            ("discovery", "follow_addition"),
            ("discovery", "catalog_download"),
            ("importing", "collection_import"),
            ("discovery", "preservation_case"),
            ("discovery", "preservation_check"),
            ("discovery", "preservation_copy"),
            ("discovery", "preservation_origin"),
            ("discovery", "preservation_print"),
            ("discovery", "preservation_run"),
            ("discovery", "preservation_decision"),
            ("discovery", "preservation_runtime"),
            ("discovery", "preservation_source"),
            ("discovery", "preservation_version"),
            ("playlist", "shared_snapshot"),
            ("playlist", "imported_track_reference"),
            ("playlist", "wave_analysis"),
            ("wave", "answer"),
            ("wave", "answer_receipt"),
            ("social", "friend_request_push_delivery"),
            ("account", "online_playback"),
            ("audit", "diagnostic_batch"),
            ("audit", "diagnostic_minute"),
        }
        | POST_0030_TABLES
        | PORTABLE_TABLES
        | NATIVE_CAPTURE_TABLES
        | DEVICE_V2_TABLES
        | WAVE_RUNTIME_TABLES
    )
    assert index_names == (
        expected.indexes
        | A1B_INDEXES
        | A1C_INDEXES
        | S1B_INDEXES
        | S1C_INDEXES
        | S1D_INDEXES
        | PA2_INDEXES
        | R1B_INDEXES
        | POST_0030_INDEXES
        | PORTABLE_INDEXES
        | NATIVE_CAPTURE_INDEXES
        | WAVE_RUNTIME_INDEXES
        | {
            "ix_wave_analysis_due",
            "ix_diagnostic_batch_time",
            "self_pairing_v2_binding_commit",
            "ix_deletion_proof_user",
            "catalog_download_owner_idx",
            "follow_addition_owner_time",
            "collection_import_owner_collection",
            "preservation_pending",
            "preservation_by_digest",
            "preservation_by_variant",
            "preservation_copy_by_digest",
            "ix_friend_request_push_ready",
            "ix_friend_request_push_device",
        }
    )
    assert function_names == (
        expected.functions
        | A1C_FUNCTIONS
        | R1B_FUNCTIONS
        | POST_0030_FUNCTIONS
        | DEVICE_V2_FUNCTIONS
        | {"reset_wave_answers"}
    )
    assert trigger_names == (
        expected.triggers
        | S1C_TRIGGERS
        | A1C_TRIGGERS
        | S1D_TRIGGERS
        | R1B_TRIGGERS
        | POST_0030_TRIGGERS
        | PORTABLE_TRIGGERS
        | NATIVE_CAPTURE_TRIGGERS
        | DEVICE_V2_TRIGGERS
        | {"reset_wave_answers"}
    )
    assert ("importing", "match_candidate") not in table_names
    assert activation_count == 0
    assert extensions == {"pg_trgm": "1.6", "vector": "0.8.6"}
    assert ann_count == 0


def test_migration_schema_has_no_unexplained_reference_ddl_drift(
    database_harness: DatabaseHarness,
    database_name: str,
    reference_database_name: str,
) -> None:
    """Compare catalog structure from migrations and normative reference DDL."""
    database_harness.downgrade(database_name, "0019_m6_web_admin_runtime")
    with database_harness.connect(database_name) as migrated_connection:
        # Wave was created by 0015 but is outside the frozen reference SQL.
        # Verify its exact historical inventory independently of that comparison.
        full = snapshot_schema(migrated_connection)
        assert {row for row in full.tables if row[0] == "wave"} == WAVE_RUNTIME_TABLES
        assert {row[1] for row in full.explicit_indexes if row[0] == "wave"} == WAVE_RUNTIME_INDEXES
        assert not any(row[0] == "wave" for row in full.triggers)
        migrated = snapshot_schema(migrated_connection, module_schemas=REFERENCE_SCHEMAS)
    with database_harness.connect(reference_database_name) as reference_connection:
        reference = snapshot_schema(reference_connection)

    assert migrated == reference


def _portable_reference_sql() -> str:
    ddl = REFERENCE_DDL_PATH.read_text(encoding="utf-8")
    block = ddl.split("-- BEGIN PORTABLE ACCOUNT 0066 REFERENCE\n", 1)[1].split(
        "-- END PORTABLE ACCOUNT 0066 REFERENCE", 1
    )[0]
    return "\n".join(
        line.removeprefix("-- | ") for line in block.splitlines() if line.startswith("-- | ")
    )


def _portable_privacy_definitions(connection: Connection[Any]) -> tuple[tuple[Any, ...], ...]:
    return tuple(
        connection.execute(
            """
            SELECT pg_get_functiondef(name::regprocedure) FROM unnest(ARRAY[
              'account.erase_portable_challenges()', 'account.purge_account(uuid,uuid)'
            ]) name ORDER BY name
            """
        ).fetchall()
    )


def test_portable_additive_reference_matches_migrated_schema_and_privacy_functions(
    database_harness: DatabaseHarness,
    empty_database_name: str,
) -> None:
    """Check the independently stored 0066 reference without changing the historic 0019 baseline."""
    database_harness.upgrade(empty_database_name, "0065_internet_catalogue_context")
    with database_harness.connect(empty_database_name) as connection:
        connection.execute(_portable_reference_sql(), prepare=False)
        reference = snapshot_schema(connection)
        reference_privacy = _portable_privacy_definitions(connection)
    # Both sides are exactly 0066. The shared head template is intentionally
    # 0074; never downgrade it or compare it against this frozen reference.
    migrated_database = database_harness.create_database()
    try:
        database_harness.upgrade(migrated_database, "0066_portable_local_account")
        with database_harness.connect(migrated_database) as connection:
            assert snapshot_schema(connection) == reference
            assert _portable_privacy_definitions(connection) == reference_privacy
    finally:
        database_harness.drop_database(migrated_database)


def test_native_collection_reference_matches_migrated_schema(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    ddl = REFERENCE_DDL_PATH.read_text(encoding="utf-8")
    block = ddl.split("-- BEGIN SONA COLLECTION 0067 REFERENCE\n", 1)[1].split(
        "-- END SONA COLLECTION 0067 REFERENCE", 1
    )[0]
    reference_sql = "\n".join(
        line.removeprefix("-- | ") for line in block.splitlines() if line.startswith("-- | ")
    )
    database_harness.upgrade(empty_database_name, "0066_portable_local_account")
    with database_harness.connect(empty_database_name) as connection:
        connection.execute(reference_sql, prepare=False)
        reference = snapshot_schema(connection)
    migrated_database = database_harness.create_database()
    try:
        database_harness.upgrade(migrated_database, "0067_sona_native_collection")
        with database_harness.connect(migrated_database) as connection:
            assert snapshot_schema(connection) == reference
    finally:
        database_harness.drop_database(migrated_database)

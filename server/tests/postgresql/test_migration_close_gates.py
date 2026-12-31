"""Durable close-gates for the P02 Alembic chain and PUBLIC privileges."""

from __future__ import annotations

from typing import Any

import pytest
from psycopg import Connection
from sqlalchemy.exc import DBAPIError

from .conftest import DatabaseHarness

REVISION_PAIRS = (
    ("0107_preservation_copy", "0106_preservation_origin"),
    ("0106_preservation_origin", "0105_preservation_archive"),
    ("0105_preservation_archive", "0104_preservation_monitor"),
    ("0104_preservation_monitor", "0103_admin_access"),
    ("0103_admin_access", "0102_vault_integrity"),
    ("0102_vault_integrity", "0101_admin_deletion"),
    ("0101_admin_deletion", "0100_diagnostic_history"),
    ("0100_diagnostic_history", "0099_portable_kinds"),
    ("0099_portable_kinds", "0098_artist_exclusions"),
    ("0098_artist_exclusions", "0098_moments"),
    ("0098_moments", "0097_wave_answers"),
    ("0097_wave_answers", "0096_playlist_themes"),
    ("0096_playlist_themes", "0095_artist_subscription"),
    ("0095_artist_subscription", "0094_dispatch_pending"),
    ("0094_dispatch_pending", "0093_dispatch_commit"),
    ("0093_dispatch_commit", "0092_dispatch_control"),
    ("0092_dispatch_control", "0091_ingest_restore_cleanup"),
    ("0091_ingest_restore_cleanup", "0090_track_liked_at"),
    ("0090_track_liked_at", "0089_account_music_reset"),
    ("0089_account_music_reset", "0088_online_playback"),
    ("0088_online_playback", "0087_friend_request_push"),
    ("0087_friend_request_push", "0086_wave_code_join"),
    ("0086_wave_code_join", "0085_artist_preferences"),
    ("0085_artist_preferences", "0084_account_suspension"),
    ("0084_account_suspension", "0083_wave_shares"),
    ("0083_wave_shares", "0082_wave_invitation_push"),
    ("0082_wave_invitation_push", "0081_artist_onboarding"),
    ("0081_artist_onboarding", "0080_external_collections"),
    ("0080_external_collections", "0079_music_preservation"),
    ("0079_music_preservation", "0078_playlist_snapshots"),
    ("0078_playlist_snapshots", "0077_catalog_browse_pages"),
    ("0077_catalog_browse_pages", "0076_internet_search_25"),
    ("0076_internet_search_25", "0075_sona_collection_window"),
    ("0075_sona_collection_window", "0074_device_deletion_v2"),
    ("0074_device_deletion_v2", "0073_device_recovery_v2"),
    ("0073_device_recovery_v2", "0072_device_self_v2"),
    ("0072_device_self_v2", "0071_device_admission_v2"),
    ("0071_device_admission_v2", "0070_device_portable_contract_v2"),
    ("0070_device_portable_contract_v2", "0069_device_profile_contract_v2"),
    ("0069_device_profile_contract_v2", "0068_device_capability_revision"),
    ("0068_device_capability_revision", "0067_macos_platform_foundation"),
    ("0067_macos_platform_foundation", "0067_sona_native_collection"),
    ("0067_sona_native_collection", "0066_portable_local_account"),
    ("0066_portable_local_account", "0065_internet_catalogue_context"),
    ("0065_internet_catalogue_context", "0064_metadata_catalog_gate"),
    ("0064_metadata_catalog_gate", "0063_social_public_id"),
    ("0063_social_public_id", "0062_cpu_worker_health"),
    ("0062_cpu_worker_health", "0061_admission_device_name"),
    ("0061_admission_device_name", "0060_local_bridge_authority"),
    ("0060_local_bridge_authority", "0059_training_publication_seal"),
    ("0059_training_publication_seal", "0058_training_privacy_fence"),
    ("0058_training_privacy_fence", "0057_training_execution"),
    ("0057_training_execution", "0056_training_checkpoint"),
    ("0056_training_checkpoint", "0055_training_work"),
    ("0055_training_work", "0054_training_consent"),
    ("0054_training_consent", "0053_privacy_purge"),
    ("0053_privacy_purge", "0052_account_deletion"),
    ("0052_account_deletion", "0051_account_recovery"),
    ("0051_account_recovery", "0050_metadata_execution"),
    ("0050_metadata_execution", "0049_internal_io_budget"),
    ("0049_internal_io_budget", "0048_ingest_cleanup"),
    ("0048_ingest_cleanup", "0047_ingest_execution"),
    ("0047_ingest_execution", "0046_upload_cleanup"),
    ("0046_upload_cleanup", "0045_orphan_missing"),
    ("0045_orphan_missing", "0044_inventory_maintenance"),
    ("0044_inventory_maintenance", "0043_orphan_object_claim"),
    ("0043_orphan_object_claim", "0042_provider_maintenance"),
    ("0042_provider_maintenance", "0041_provider_scratch"),
    ("0041_provider_scratch", "0040_provider_staging"),
    ("0040_provider_staging", "0039_internet_ingest_lineage"),
    ("0039_internet_ingest_lineage", "0038_worker_resource_wait"),
    ("0038_worker_resource_wait", "0037_acquisition_authority"),
    ("0037_acquisition_authority", "0036_resource_io_execution"),
    ("0036_resource_io_execution", "0035_resource_admission"),
    ("0035_resource_admission", "0034_self_device_pairing"),
    ("0034_self_device_pairing", "0033_web_passkeys"),
    ("0033_web_passkeys", "0032_track_metadata"),
    ("0032_track_metadata", "0031_music_library"),
    ("0031_music_library", "0030_temporal_snapshot_retention"),
    ("0030_temporal_snapshot_retention", "0029_sona_shadow_binding"),
    ("0029_sona_shadow_binding", "0028_adaptive_recommend_shadow"),
    ("0028_adaptive_recommend_shadow", "0027_public_access_invite_only"),
    ("0027_public_access_invite_only", "0026_s1d_guest_room_access"),
    ("0026_s1d_guest_room_access", "0025_a1c_automation_runtime"),
    ("0025_a1c_automation_runtime", "0024_a1b_auth_closure"),
    ("0024_a1b_auth_closure", "0023_s2_profile_stats"),
    ("0023_s2_profile_stats", "0022_s1c_social_runtime"),
    ("0022_s1c_social_runtime", "0021_s1b_device_admission"),
    ("0021_s1b_device_admission", "0020_a1b_discovery_runtime"),
    ("0020_a1b_discovery_runtime", "0019_m6_web_admin_runtime"),
    ("0019_m6_web_admin_runtime", "0018_profile_lifecycle_cleanup"),
    ("0018_profile_lifecycle_cleanup", "0017_profile_pairing_runtime"),
    ("0017_profile_pairing_runtime", "0016_artist_id_sync_contract"),
    ("0016_artist_id_sync_contract", "0015_wave_runtime"),
    ("0015_wave_runtime", "0014_gpu_enrichment"),
    ("0014_gpu_enrichment", "0013_recommendation_runtime"),
    ("0013_recommendation_runtime", "0012_sync_runtime"),
    ("0012_sync_runtime", "0011_vault_runtime"),
    ("0011_vault_runtime", "0010_indexes_privileges"),
    ("0010_indexes_privileges", "0009_constraints_triggers"),
    ("0009_constraints_triggers", "0008_ml_history"),
    ("0008_ml_history", "0007_importing_identity_history"),
    ("0007_importing_identity_history", "0006_vault"),
    ("0006_vault", "0005_library_playlists"),
    ("0005_library_playlists", "0004_sync_jobs"),
    ("0004_sync_jobs", "0003_audit_identity"),
    ("0003_audit_identity", "0002_account_catalog"),
    ("0002_account_catalog", "0001_extensions_schemas"),
    ("0001_extensions_schemas", "base"),
)


def test_every_adjacent_revision_downgrades_and_upgrades(
    database_harness: DatabaseHarness,
    database_name: str,
) -> None:
    """Execute every supported adjacent pair rather than checking graph shape only."""

    assert _current_revision(database_harness, database_name) == REVISION_PAIRS[0][0]
    for revision, predecessor in REVISION_PAIRS:
        assert _current_revision(database_harness, database_name) == revision

        database_harness.downgrade(database_name, predecessor)
        expected_predecessor = None if predecessor == "base" else predecessor
        assert _current_revision(database_harness, database_name) == expected_predecessor

        database_harness.upgrade(database_name, revision)
        assert _current_revision(database_harness, database_name) == revision

        database_harness.downgrade(database_name, predecessor)
        assert _current_revision(database_harness, database_name) == expected_predecessor


def test_public_has_no_reference_object_access(
    database_connection: Connection[Any],
) -> None:
    """Prove every reference PUBLIC revoke through PostgreSQL's effective ACLs."""

    rows = database_connection.execute(
        """
        SELECT 'app_private_schema', count(*)
        FROM pg_namespace n,
             LATERAL aclexplode(
                 COALESCE(n.nspacl, acldefault('n', n.nspowner))
             ) acl
        WHERE n.nspname = 'app_private' AND acl.grantee = 0
        UNION ALL
        SELECT 'app_private_functions', count(*)
        FROM pg_proc p
        JOIN pg_namespace n ON n.oid = p.pronamespace,
             LATERAL aclexplode(
                 COALESCE(p.proacl, acldefault('f', p.proowner))
             ) acl
        WHERE n.nspname = 'app_private' AND acl.grantee = 0
        UNION ALL
        SELECT 'module_tables', count(*)
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace,
             LATERAL aclexplode(
                 COALESCE(c.relacl, acldefault('r', c.relowner))
             ) acl
        WHERE n.nspname IN (
                  'account', 'audit', 'catalog', 'identity', 'importing', 'jobs',
                  'discovery', 'library', 'ml', 'playlist', 'social', 'sync', 'vault', 'wave'
              )
          AND c.relkind IN ('r', 'p')
          AND acl.grantee = 0
        UNION ALL
        SELECT 'sync_sequences', count(*)
        FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace,
             LATERAL aclexplode(
                 COALESCE(c.relacl, acldefault('S', c.relowner))
             ) acl
        WHERE n.nspname = 'sync'
          AND c.relkind = 'S'
          AND acl.grantee = 0
        ORDER BY 1
        """
    ).fetchall()

    assert {str(name): int(count) for name, count in rows} == {
        "app_private_functions": 0,
        "app_private_schema": 0,
        "module_tables": 0,
        "sync_sequences": 0,
    }


def test_p12_downgrade_refuses_to_destroy_registered_model(
    database_harness: DatabaseHarness,
    database_name: str,
) -> None:
    """A downgrade is executable only while every P12-owned data surface is empty."""

    head_before = _current_revision(database_harness, database_name)
    assert head_before == REVISION_PAIRS[0][0]
    with database_harness.connect(database_name) as connection:
        connection.execute(
            """
            INSERT INTO ml.embedding_model (
                model_key, version, task, source, source_revision, artifact_filename,
                artifact_format, artifact_byte_size, artifact_manifest, manifest_sha256,
                weights_sha256, license_id, runtime, runtime_revision, inference_precision,
                input_sample_rate_hz, segment_duration_ms, preprocessing_version,
                preprocessing_manifest, preprocessing_sha256, license_review_reference,
                pooling_strategy, dimension, status
            ) VALUES (
                'downgrade-guard', '1', 'AUDIO_EMBEDDING', 'fixture://reviewed', '1',
                'model.bin', 'fixture', 1, '{}'::jsonb, %s, %s, 'fixture', 'fixture', '1',
                'fp32', 16000, 10000, '1', '{}'::jsonb, %s, 'review://fixture', 'mean', 3,
                'BENCHMARK'
            )
            """,
            (b"m" * 32, b"w" * 32, b"p" * 32),
        )
        model_before = connection.execute(
            "SELECT * FROM ml.embedding_model WHERE model_key='downgrade-guard'"
        ).fetchall()
        purge_before = _purge_definition(connection)
        connection.commit()

    with pytest.raises(DBAPIError, match="refusing destructive P12 downgrade"):
        database_harness.downgrade(database_name, "0013_recommendation_runtime")
    assert _current_revision(database_harness, database_name) == head_before
    with database_harness.connect(database_name) as connection:
        assert _purge_definition(connection) == purge_before
        assert (
            connection.execute(
                "SELECT * FROM ml.embedding_model WHERE model_key='downgrade-guard'"
            ).fetchall()
            == model_before
        )


def test_local_bridge_downgrade_refuses_durable_admission(
    database_harness: DatabaseHarness, empty_database_name: str
) -> None:
    database_harness.upgrade(empty_database_name)
    head_before = _current_revision(database_harness, empty_database_name)
    assert head_before == REVISION_PAIRS[0][0]
    with database_harness.connect(empty_database_name) as connection:
        owner = connection.execute(
            "INSERT INTO account.user_account (display_name,role) "
            "VALUES ('bridge-downgrade','OWNER') RETURNING user_id"
        ).fetchone()
        assert owner is not None
        device = connection.execute(
            "INSERT INTO account.device "
            "(user_id,device_name,platform,app_version) "
            "VALUES (%s,'Bridge','OTHER','test') RETURNING device_id",
            (owner[0],),
        ).fetchone()
        assert device is not None
        connection.execute(
            """
            INSERT INTO account.resource_admission (
              operation_id,user_id,authority_generation,authority_kind,device_id,
              kind,resource_type,resource_id,target_id,request_sha256,state,
              generation,created_at,updated_at,enqueued_at,terminal_at,attachment_revision
            ) VALUES (
              gen_random_uuid(),%s,1,'LOCAL_BRIDGE',%s,'TRANSFER','UPLOAD_INTENT',
              gen_random_uuid(),gen_random_uuid(),%s,'RELEASED',0,
              now(),now(),now(),now(),0
            )
            """,
            (owner[0], device[0], b"b" * 32),
        )
        admission_before = connection.execute(
            "SELECT * FROM account.resource_admission WHERE authority_kind='LOCAL_BRIDGE'"
        ).fetchall()
        purge_before = _purge_definition(connection)
        connection.commit()

    with pytest.raises(DBAPIError, match="refusing local bridge authority downgrade"):
        database_harness.downgrade(empty_database_name, "0059_training_publication_seal")
    assert _current_revision(database_harness, empty_database_name) == head_before
    with database_harness.connect(empty_database_name) as connection:
        assert _purge_definition(connection) == purge_before
        assert (
            connection.execute(
                "SELECT * FROM account.resource_admission WHERE authority_kind='LOCAL_BRIDGE'"
            ).fetchall()
            == admission_before
        )


def test_p12_downgrade_refuses_after_blocking_legacy_active_model(
    database_harness: DatabaseHarness,
) -> None:
    """A legacy lifecycle change cannot be silently retained by downgrade."""

    database_name = database_harness.create_database()
    try:
        database_harness.upgrade(database_name, "0013_recommendation_runtime")
        with database_harness.connect(database_name) as connection:
            connection.execute(
                """
                INSERT INTO ml.embedding_model (
                    model_key, version, task, weights_sha256, license_id, runtime,
                    inference_precision, input_sample_rate_hz, segment_duration_ms,
                    preprocessing_version, pooling_strategy, dimension, status
                ) VALUES (
                    'legacy-active', '1', 'AUDIO_EMBEDDING', %s, 'legacy', 'legacy',
                    'fp32', 16000, 10000, '1', 'mean', 3, 'ACTIVE'
                )
                """,
                (b"w" * 32,),
            )
            connection.commit()

        database_harness.upgrade(database_name, "0014_gpu_enrichment")
        with database_harness.connect(database_name) as connection:
            status = connection.execute(
                "SELECT status FROM ml.embedding_model WHERE model_key = 'legacy-active'"
            ).fetchone()
        assert status == ("BLOCKED",)

        with pytest.raises(DBAPIError, match="refusing destructive P12 downgrade"):
            database_harness.downgrade(database_name, "0013_recommendation_runtime")
        assert _current_revision(database_harness, database_name) == "0014_gpu_enrichment"
    finally:
        database_harness.drop_database(database_name)


def _purge_definition(connection: Connection[Any]) -> str:
    row = connection.execute(
        "SELECT pg_get_functiondef('account.purge_account(uuid,uuid)'::regprocedure)"
    ).fetchone()
    assert row is not None and isinstance(row[0], str)
    return row[0]


def _current_revision(database_harness: DatabaseHarness, database_name: str) -> str | None:
    with database_harness.connect(database_name) as connection:
        exists = connection.execute(
            "SELECT to_regclass('public.alembic_version') IS NOT NULL"
        ).fetchone()
        if exists is None or not bool(exists[0]):
            return None
        row = connection.execute("SELECT version_num FROM public.alembic_version").fetchone()
    return None if row is None else str(row[0])

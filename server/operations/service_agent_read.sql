-- Apply in the migrated Sona database as its owner, in one transaction.
-- Provision a dedicated unprivileged autplay_control_reader with CONNECT
-- separately. It must own no objects and have no other roles or grants.

GRANT USAGE ON SCHEMA account, jobs, vault TO autplay_control_reader;

-- HostChecks.check: bind the exact operation to a fresh, live owner session.
GRANT SELECT (
    server_instance_id, user_id, web_session_id, token_generation, operation_id,
    request_sha256, action, target_type, target_id, outcome, terminal_at
) ON account.web_terminal_receipt TO autplay_control_reader;
GRANT SELECT (
    server_instance_id, user_id, web_session_id, token_generation,
    issued_at, revoked_at, absolute_expires_at, idle_expires_at
) ON account.web_session TO autplay_control_reader;
GRANT SELECT (user_id, role, status, deleted_at)
    ON account.user_account TO autplay_control_reader;

-- HostChecks.worker: heartbeat, running jobs and retained executions.
GRANT SELECT (server_instance_id)
    ON account.server_instance TO autplay_control_reader;
GRANT SELECT (server_instance_id, process_id, running, observed_at, busy)
    ON jobs.worker_health TO autplay_control_reader;
GRANT SELECT (state) ON jobs.job TO autplay_control_reader;
GRANT SELECT (finished_at) ON jobs.job_attempt TO autplay_control_reader;
GRANT SELECT (closed_at) ON vault.ingest_execution TO autplay_control_reader;
GRANT SELECT (closed_at) ON vault.ingest_cleanup_execution TO autplay_control_reader;
GRANT SELECT (closed_at) ON vault.provider_maintenance TO autplay_control_reader;
GRANT SELECT (operation_id, closed_at)
    ON account.resource_io_execution TO autplay_control_reader;
GRANT SELECT (operation_id, resource_type)
    ON account.resource_admission TO autplay_control_reader;

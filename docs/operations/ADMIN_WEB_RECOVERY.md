# Sona service control and emergency recovery

This is an opt-in Linux pilot. Rehearse on an isolated host before enabling it.
Keep a copy of this guide and independent access to the console outside Sona.
The normal page is **Maintenance → Services and recovery** at
`/admin/maintenance/services`. The private network and the regular sign-in
method stay in place. The rescue console is a separate, temporary process on
the host. Neither endpoint accepts scripts, SQL, file paths or Docker arguments.

## Choose a recovery path

| What you see | First action | Evidence before proceeding |
| --- | --- | --- |
| The app cannot connect, AdminWeb still opens | Check Maintenance, then Services. Start the stopped mobile API or stream if appropriate. | Docker reports healthy. Check sign-in, sync and playback on a trusted device. |
| CPU work is stuck | Review jobs, leases, open operations and the heartbeat. Restart only a free worker. | A different process publishes a fresh heartbeat. Inspect the job queue again. |
| AdminWeb, the API or PostgreSQL is stopped | Use the temporary console below. Start one existing container at a time. | Confirm each result and recheck the dependencies after every start. |
| No heartbeat, failed health check, missing container, busy worker or unverified volume | Inspect logs, service configuration, storage and outstanding work on the host. | Resolve the specific fault. Never force a restart or point at a substitute volume to clear a warning. |
| Docker, host or storage failed, or database files appear damaged | Stop here. Preserve logs, prevent writes and use independent console access. | Recover the host and verify a consistent copy in isolation before restoring access. |

No server backup is created or scheduled here. The Saturday 03:00 whole-host
copy is managed externally. Verify its timestamp, completeness and restore
procedure independently. For a database restore use the applicable steps of
[Backup and restore](BACKUP_RESTORE.md) and reconcile the independent
[deletion ledger](../design/AutPlay_Account_Deletion_Contract_v1.md) before
permitting reads, sync, jobs or purge. A recovered old database can include
accounts erased since the copy. Never restore that ledger from the old copy.
For missing media follow [Vault file recovery](OBSERVABILITY.md#vault-file-recovery).

## Emergency access with Sona offline

1. From a trusted workstation verify the SSH host key and the target host.
   Confirm the data volumes, Vault, secrets and deletion evidence are present.
   Stop if a snapshot restore, storage migration or deployment is active.
   Do not start a second copy of the same Sona instance.
2. Use a private SSH account with the access described under installation.
   Reserve local port 18786 exclusively for this session. Keep the terminal
   open. The example uses an existing private SSH alias `sona-private`.

   ```sh
   ssh -t -o ExitOnForwardFailure=yes -L 127.0.0.1:18786:/run/autplay-control/rescue/control.sock sona-private sudo -u autplay-control /opt/autplay-control/bin/python -I -m autplay.entrypoints.service_agent --rescue
   ```

3. Open `http://127.0.0.1:18786/admin/rescue/login?lang=ru` locally in a
   fresh private browser window. Enter the code printed once in the terminal.
   Do not forward the code, put it in a URL or save it in logs. The process
   requires a terminal and a matching Host and Origin. Five failed attempts
   lock out that code. A successful login consumes it. The session expires
   ten minutes after launch. No server TCP listener or public reverse proxy
   is needed. A local operator on the host can use the same command and
   forwarding through private SSH to the host itself.
4. Start PostgreSQL only when it is stopped and the existing PG18 cluster
   passes the volume check. The helper checks the Docker ID, PGDATA, writable
   mount and source, PG_VERSION and the control file's version and system ID.
   These markers identify the cluster. They do not prove data integrity,
   consistency, freshness or successful recovery. If logs show corruption,
   stop and use the independent restore procedure.
5. Wait for healthy PostgreSQL and a read of the pinned Sona instance.
   Start the private AdminWeb and mobile API as required. Check that the
   private address and passkeys work. If the panel responds but access was
   lost, use the existing `autplay-admin web-session-invite --user-id <owner UUID>`
   procedure from a trusted interactive console on the correct instance.
   The rescue session cannot issue invitations or change accounts.
6. Verify worker prerequisites, including mounts, the independent deletion
   ledger and pending deletions, before starting CPU work. Check streaming
   and run the [post-recovery checks](#post-recovery-checks). Close the
   session in the panel, close the browser window and terminate the SSH
   tunnel. Closing the page does not cancel an accepted operation.

## Results and timeouts

- Normal actions require an active OWNER who signed in within ten minutes.
  A preview binds a single action to the browser session and observed state
  for 90 seconds. PostgreSQL records the authorization under `web.service_*`.
  The host checks a matching approval up to 30 seconds old and rechecks the
  session, generation and role before acting. Browser POSTs require the
  exact origin and CSRF proof.
- Both consoles share `/var/lib/autplay-control/operations.sqlite3`. Each
  attempt admitted by the host has an operation UUID, action, timestamp,
  origin (normal or rescue), outcome and bounded reason. The normal audit
  event carries the same request UUID and records authorization only. For
  rescue attribution retain the independent SSH and sudo audit records.
- One operation can run at a time. Allow three seconds between operations
  and 90 seconds between requests for the same action. Double submission of
  an accepted UUID returns its recorded state. An interrupted attempt appears
  as unconfirmed after 180 seconds. On timeout or network loss, use the
  original result link or recent history. Check the actual service and host
  log before a new request. No background replay occurs.
- The worker shares a file lock for every work cycle. The helper reserves
  that lock exclusively while the agent repeats the work checks. It compares
  the worker's mounted inode with the host file, requests SIGTERM and waits
  up to 20 seconds for shutdown or a restart by Docker. It never escalates
  to SIGKILL. Readiness can take another 60 seconds, followed by up to 45
  seconds for a fresh heartbeat from a new process.
- Cleanup covers only the agent's own CPU diagnostic snapshots older than
  24 hours. Review count, allocated space and age. The agent rechecks the
  exact plan and reports removed and skipped files plus measured free-space
  gain capped at the blocks removed. Concurrent writes can reduce that
  number. Cleanup excludes the operation history, logs, backups, Vault,
  database files and pending uploads. Use a local filesystem supporting
  `O_TMPFILE`, `/proc/self/fd` and `renameat2`.

## Install on an isolated Linux host

Use a single rootful local Docker Engine, systemd, one CPU worker, one
PostgreSQL 18 instance and distinct private and mobile API containers.
The templates assume `/usr/bin/docker` and `/var/run/docker.sock`.
Do not enable on a shared public API, a remote Docker context, replicas,
rootless Docker, nested mounts or untrusted storage. No account needs
membership in the Docker group. Treat the short-lived broker and its
root-owned code as privileged because it can access the Docker daemon.

1. Install the matching server wheel and locked dependencies in a dedicated,
   root-owned Python environment `/opt/autplay-control` using the Python
   version in `server/pyproject.toml`. Keep the interpreter, its parent
   directories, packages and units outside all service-writable locations.
   Avoid editable installs. Verify imports, templates and static files as
   the service user. Create an unprivileged system account and primary group
   `autplay-control` with no login shell. Create two distinct groups
   `autplay-web-control` and `autplay-rescue`. Add the service user to both.
   Grant the trusted SSH operator only the rescue group and permission to run
   the exact rescue command above as `autplay-control`. Require a private
   authenticated terminal. Keep the two groups separate from container UIDs.
2. Install [the tmpfiles configuration](../../deploy/operations/autplay-service-control.conf)
   at `/etc/tmpfiles.d/autplay-service-control.conf` and run
   `systemd-tmpfiles --create /etc/tmpfiles.d/autplay-service-control.conf`
   before provisioning containers. Verify the same boot ordering. Preserve
   `worker.lock` for the full lifetime of the running worker. Replacing the
   file changes its inode and blocks restarts.
3. For the split development stack, set `AUTPLAY_SERVICE_CONTROL_GID` to the
   numeric GID of `autplay-web-control`. Layer
   [compose.service-control.yaml](../../deploy/compose/compose.service-control.yaml)
   after `compose.admin-local.yaml` and validate the merged configuration.
   For an independently deployed private AdminWeb container apply the same
   socket path, read-only directory bind and supplementary group to that
   private container only. Apply the read-only file bind and gate variable
   to `worker-cpu`. Verify the worker starts with the new code. Keep the
   public API, proxy and stream free of these mounts. Never mount the host
   Docker socket, broker socket, entire control directory or rescue socket.
4. In the migrated database create a dedicated `autplay_control_reader`
   LOGIN with CONNECT only, no ownership, no inherited grants and no special
   privileges. Apply [the column grants](../../server/operations/service_agent_read.sql)
   as the database owner in one transaction. Check effective privileges,
   including PUBLIC. Configure the private libpq service below using a
   pre-existing host-only route to PostgreSQL. On a Linux bridge use the
   database's verified private address and update it after replacements.
   This overlay publishes no database port. Use a dedicated mode 0600
   passfile owned by the service user. Keep passwords outside the repository.

   ```ini
   # /etc/autplay-control/pg_service.conf
   [autplay-control]
   host=<private database address>
   port=5432
   dbname=autplay
   user=autplay_control_reader
   passfile=/etc/autplay-control/pgpass
   ```

5. Set `/etc/autplay-control` to root:autplay-control mode 0750. Use the same
   ownership and 0640 for the service file and `targets.json`. Record the
   Sona instance UUID and full, distinct, lowercase 64-hex container IDs
   obtained with `docker inspect --type container --format '{{.Id}}'` on
   each trusted target. Pin PostgreSQL's local volume source observed at
   `/var/lib/postgresql` and the decimal identifier from
   `SELECT system_identifier FROM pg_control_system()` on the known healthy
   database. The example below uses placeholders. Omit the top-level
   `postgres` object to keep database startup blocked. An omitted container
   is unavailable. Recheck bindings after every authorized replacement and
   restart the agent. Do not edit them while an action is active.

   ```json
   {
     "instance": "<Sona server UUID>",
     "containers": {
       "postgres": "<postgres ID>",
       "admin": "<private AdminWeb ID, api in split Compose>",
       "api": "<mobile-api ID>",
       "worker": "<worker-cpu ID>",
       "stream": "<stream ID>"
     },
     "postgres": {
       "source": "<absolute host path of the mounted volume>",
       "system_id": "<decimal cluster identifier>"
     }
   }
   ```

6. Install the [agent](../../deploy/operations/autplay-service-agent.service),
   [broker socket](../../deploy/operations/autplay-service-broker.socket) and
   [broker template](../../deploy/operations/autplay-service-broker@.service)
   under `/etc/systemd/system`, owned by root. Run `systemd-analyze verify`
   on all three files. Reload systemd and enable the broker socket and agent
   on the test host. The helper runs once per connection through systemd
   [socket activation](https://www.freedesktop.org/software/systemd/man/latest/systemd.socket.html).
   Only the service UID can connect to the broker. The web group can reach
   only the agent. The rescue socket exists during manual recovery only.
   Validate [local SSH forwarding](https://man.openbsd.org/ssh.1#L) before an outage.

## Post-recovery checks

- Confirm the expected Sona identity, database readiness, latest audit events,
  owner login and trusted devices. Verify sync cursors with one test client.
- Check job progress and outstanding attempts, one known media file, playback
  and Vault integrity. Compare operation history with the issue you observed.
- Disable access if any binding, role, health observation or identity is wrong.
  Preserve timestamps, operation IDs and sanitized diagnostics.

## Acceptance and rollback

On a disposable copy verify boot with no agent, disabled controls, stale
sessions, a demoted owner, simultaneous consoles, interrupted requests, a
busy worker, a worker that ignores SIGTERM, a missing gate, a failed health
check, an empty or wrong PG volume, a stale container ID and lost connectivity
after acceptance. Exercise one real graceful restart, cold start of each
stopped service and emergency sign-in with the API and database offline.
Verify that ordinary users and the public API cannot reach either console.
Check boot ordering again after reboot. Record results before any rollout.

To disable control, let accepted work finish, close rescue, stop and disable
the agent and broker socket, and verify no broker instance is active. No
normal Sona process depends on the agent staying online. Keep the gate file
until the worker is redeployed without its optional mount and variable.
Remove the optional web mount, group and variable in the same planned
deployment. Revoke the dedicated database role and operator authorization
if retiring the feature. Retain the protected history for troubleshooting.

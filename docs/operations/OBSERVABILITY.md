# AutPlay RC1 observability and failure runbook

See the [Admin Web improvement plan](../development/ADMIN_WEB_PLAN.md) for milestones and acceptance criteria.

## Current executable surface

API and stream expose `/health/live` and Prometheus `/metrics`; API also exposes dependency-aware
`/health/ready`. GPU readiness never participates in core readiness. Current runtime metrics are:

- `autplay_http_requests_total{method,route,status}`;
- `autplay_http_request_duration_seconds{method,route}`;
- `autplay_readiness{component}`;
- `autplay_wave_timing_milliseconds{measurement}`;
- `autplay_wave_failures_total{kind}`.

Labels are bounded. Room/user/device/Recording identifiers, tokens, URLs, paths and payloads are
forbidden as metric labels. Structured logs use sanitized request IDs and the existing recursive
redaction boundary.

## Owner directory

Open **Users** to search by part of a login or by account UUID. Counts cover
the whole directory. Select a role and state to narrow the results. Each
account shows devices and trust, active sessions, effective limits and up to
eight recent decisions by the signed-in owner. The individual quota link
appears only for accounts the existing quota policy lets that owner edit.

End a session to require sign-in again. Unlink a device to close its sessions
and revoke trusted reenrollment. Suspend an account to stop access temporarily.
Disabling an account also removes its social connections. For full erasure,
follow [administrative deletion](../design/AutPlay_Account_Deletion_Contract_v1.md#administrative-deletion).
Check **Pending deletion** for deadlines, including requests made in the app.
If a deadline has passed, check the CPU worker, outstanding work and holds.
The worker uses the independent deletion ledger during purge and restore.

## Owner maintenance checks

Open **Maintenance** from **Overview** or **Server**. Both the page at
`/admin/maintenance` and the JSON download at `/admin/maintenance/report.json`
require the current OWNER session. Select **Check again** after a change.
Failures and warnings appear first. Missing observations remain **No data**.

The API check uses the PostgreSQL connection and migration probe, the deletion
service's in-process readiness flag and, when enabled, a read of overdue catalog
executions. It does not open the deletion ledger or exercise OS process isolation.
Use the internal `/health/ready` probe for the active containment check. If the
database check fails, the page skips the remaining database views. If the API
or session database is completely offline, use the private operator channel.
For host installation, start and restart conditions, operation history and
the temporary console, see [Service control and emergency recovery](ADMIN_WEB_RECOVERY.md).
Service control is disabled by default. Once installed, the host agent observes
service health without browser traffic. See [Automatic recovery](ADMIN_WEB_RECOVERY.md#automatic-recovery)
for confirmed incidents, the manual trial, individual authorizations, attempt
budgets and the independent host switch.

The job queue covers the server. Replica and disk counters cover the server's
Vault, while upload counters describe the signed-in owner's uploads. Worker and
disk measurements have their own observation times. Reviewing these counters
does not launch a Vault scan, retry a job or restart a service.

**Download JSON report** takes a fresh reading. Its timestamp and counts can
differ from the open page. The file `sona-diagnostics.json` contains schema
version 1, UTC timestamps, scope labels, fixed check results and numeric counts.
The response is marked `no-store`. Keep the downloaded file private and review it
before sharing. The server does not send the report to third parties.

With connection history enabled, select **7 days** or **30 days**. The report
includes the exact period and daily error counts, and up to ten groups by
source, stage, reason, HTTP status and client version. The page links to the
first three groups. `truncated` indicates more groups. The separate
`vault_operations` list contains up to five recent operations requested by
this owner, independent of the error period. It includes action, state, time,
counters, cancellation status and a fixed error code. A null section means the
corresponding observation failed. Empty lists mean no matching observations.

### Repairing jobs and uploads

Use **Jobs** to inspect the last attempt and worker signal. Preview the
selection and check the number of eligible jobs. A retry applies only to
supported failed jobs under the acting account. An expired lease or missing
worker signal does not establish that the previous process exited. Wait for
the worker to reconcile outstanding attempts. Cancellation of running work
takes effect at a safe point. Recheck the operation and the original issue.
If the response was lost, follow the operation lookup link before submitting
another request. A pending receipt is not evidence that the request failed.

For failed uploads, check free space, source access and the original failure
in **Storage**. When acquisition is available, a track link can prefill a
source search. Selecting a source requires a separate action. An interrupted
client upload may require sending the file again from the original device.
For account or device limits, open **Users** and review the affected account
before ending a session, unlinking a device or restoring access.

## Vault file recovery

Use **Server → Maintenance → Vault checks and recovery** or the link in
**Storage**. The route `/admin/vault/integrity` requires OWNER. These actions
cover the server's shared local Vault. They never accept an arbitrary path,
shell command, uploaded program or external download URL. They do not restore
accounts, deleted records, the catalog database or a whole server.

### Prepare a recovery source

1. Deploy matching API and CPU worker code with migration
   `0102_vault_integrity` following the [migration procedure](CI_RELEASE.md#admin-web-revision-after-the-original-1112-build).
   Verify worker health and the primary Vault mount. Preserve an independent
   copy before any recovery exercise. Use a disposable environment for drills.
2. Select a trusted snapshot containing the expected version of the files.
   Extract or mount only its Vault root, read-only, for the CPU worker.
   Preserve the original immutable file permissions and layout, including
   `objects/aa/bb/<sha256>` (first and next two hex digits) and the
   `staging/` directory. The source must be separate from the live root.
   Never mount the whole server backup into the API.
3. Set `AUTPLAY_VAULT_REPLICA_ROOT` to an absolute, non-overlapping directory
   in both API and worker configurations. The API checks configuration only.
   The worker needs read access to that mount, write access to the primary
   Vault and enough space above `AUTPLAY_VAULT_LOW_DISK_BYTES`. Leave the
   setting unset to disable file recovery. Checks and index updates still work.
   Scheduled server backups remain independent. Selecting a snapshot, mounting
   it and verifying its provenance are operator tasks outside AdminWeb.

### Run and verify

1. **Check files** previews the registered objects. On confirmation, the CPU
   worker checks size and SHA-256. It records missing files, marks a proven
   damaged local copy corrupt and leaves quarantined files isolated. It does
   not delete files. A read or mount failure stops the pass. Check the mount
   first if many files appear missing. Preserve damaged files separately for
   investigation before any manual replacement.
2. **Restore files** previews the missing candidates and their total size.
   The worker verifies source bytes, checks space, stages a new file, checks
   authorization again and publishes without overwriting an existing file.
   If a source file is absent or mismatched, other eligible files can still
   be restored. Inspect the counters even on failure. A source mount error,
   low space or a changed target stops the operation. Correct the cause,
   check the files again and prepare a fresh plan.
3. **Update index** verifies eligible bytes again and repairs missing or stale
   local replica records for known committed objects. A restored file only
   becomes available through this step. Unknown objects are never imported.
4. **Check again** and verify that the counts for missing, damaged, unavailable
   and pending index entries match expectations. Confirm playback from an
   authorized client during acceptance. Retain the diagnostic report. Unmount
   the source only after the operation is finished and remove its configuration
   when no longer needed.

The plan is signed for the owner's session. An outdated plan must be reopened.
The normal CPU queue tracks progress and the isolated worker holds the durable
maintenance reservation until exit is confirmed. The operation page refreshes
while visible. A stop request targets the selected job and keeps completed
changes. After a lost response use the lookup link or recent history. A fresh
scan can rediscover files published just before an interruption. If exit is
unconfirmed, verify process ownership through the operator channel and keep the
reservation intact. Do not retry by clearing the reservation. A schema downgrade
refuses unfinished integrity jobs and retained integrity reservations, including
closed execution evidence. Use the approved recovery procedure for that build.

## Investigating a connection error

Select **Investigate error** from the overview or open a result in connection
history. The selected reason shows a short check and links to tools enabled for
the current role. Aggregated reports contain no account identifier. Verify the
account with the person reporting the issue before changing access. Opening a
diagnostic link only reads data. Actions retain their own confirmation and audit
rules. Admin Web accepts no arbitrary commands or executable scripts.

## Authenticated Web Admin health cards

The dashboard at `/admin/` shows API, PostgreSQL, CPU worker, Vault and the job
queue. The update time is local to the browser. **Server details** contains the
build, capability revision and configured addresses. The dashboard does not poll
the backup agent. Existing backup schedules are independent of this view.

Open **Administrative audit** to search actions you performed and events targeting
your account. The search matches part of an action code, target type or reason
code, ignoring case. For example, enter `web.login` to find browser login events.
It applies before pagination. Use **Latest events** to return to the newest matches.
Only enter event codes in the search box. The search term appears in the page URL.

Use **Jobs** to inspect progress and open the waiting queue. **Music and transfers**
contains the track title and artist normalization control. **Music acquisition**
contains the single-track form when the acquisition agent is configured.

The CPU process publishes its latest observation every five seconds in `jobs.worker_health`
(migration `0062_cpu_worker_health`). One row per personal server bounds retention. A new reporting
process fences older writers and their shutdown reports. No worker IDs, paths or job payloads reach
the browser. Identity must resolve to exactly one server; ambiguous identity leaves telemetry absent.

CPU utilization is the cgroup-v2 `cpu.stat` usage delta divided by elapsed time and the smaller of
`cpu.max` quota and effective CPU set. It covers the container and child processes, including media
tools. Memory uses `memory.current` / `memory.max` (container accounting, including cache). Missing
controllers or unlimited memory limits remain unknown; unsupported hosts never fabricate zero.
The independent reporter runs while a job is executing and while the worker is idle. Telemetry uses
an independent short-transaction pool; collection/publishing errors never change job/lease outcomes.

The dashboard refreshes health cards every ten seconds. A stopped process or heartbeat older than
thirty seconds is shown as no contact, with expired load values hidden. A browser unable to refresh
for thirty seconds also hides its previous readings. Queue/active-job counts are scoped to the
current account and CPU-supported job types. Idle describes process activity, not low CPU usage.

Vault warnings show counts of missing/corrupt/quarantined replicas, quarantined objects and the
current account's quarantined uploads. Both dashboard and Vault detail use the same warning rule.
These are persisted integrity observations, not a live disk capacity or mount probe.

### Connection and error diagnostics

Open the Sona admin dashboard at `/admin/` and find **Connections and errors**
under API performance. The summary shows the latest error and the most frequent
one when different. Expand the table for stage, outcome, HTTP status, request
count, latest occurrence in browser time and maximum request duration. Close the
table and move focus outside API performance to resume automatic refresh.

- Compare the reported time with discovery, sign-in or registration, completion,
  capabilities and devices. A successful response only confirms that stage on
  the server. It cannot confirm that Android persisted the session.
- A sign-in challenge returning 403 can precede normal registration. This check
  is counted separately. A failure during completion or renewal is a different
  event. Check the reason before assuming that a password is wrong.
- A disconnect or server failure can follow a 2xx header during transfer. An
  interrupted stream can also be the result of stopping playback. Compare the
  pattern with sync, Vault and playback failures around the same time.
- If no events match, check missing sources, service restarts and the network
  path to Sona. The panel covers matched API requests observed by the reporting
  processes. DNS failures, TLS handshakes and requests stopped by an upstream
  proxy are outside this window.

Counts describe requests across the server. They cannot be grouped by person,
device or session. The diagnostic window contains only predefined categories,
status codes, counters, timestamps and durations. No request URLs, headers,
identifiers, credentials, exception text or payloads are added. Each API process
keeps 30 one-minute buckets in memory and loses its window on restart. The
dashboard uses the existing private metrics peers when configured. Missing
peers, older peers without diagnostics and requests beyond the limit of 24
distinct groups per minute per process are flagged. The table shows up to 32
groups, prioritizing recent failures, and reports how many more are hidden.

#### Database pressure in 1.1.10

For API requests that fail before headers, lock waits, canceled statements,
transaction timeouts and SQLAlchemy pool timeouts appear as HTTP 503 with
outcome `timeout`. Deadlocks and serialization failures appear as `unavailable`.
Correlate the time with `request_database_unavailable` and `request_completed`
using the request ID in server logs. The database event carries a fixed reason
and SQLSTATE when available. A canceled statement (57014) can also result from
explicit cancellation. Verify the cause in PostgreSQL before adjusting limits.
See [PostgreSQL error codes](https://www.postgresql.org/docs/18/errcodes-appendix.html)
and [lock ordering](https://www.postgresql.org/docs/18/explicit-locking.html).

The shared Bearer check reports a temporary store failure as 503
(`unavailable`) before calling the protected operation. A rejected token still
returns 401. Authentication failures caused by unavailable storage and safe
reads may include `Retry-After: 5`. For a write interrupted after admission,
check the operation result or follow its receipt protocol before retrying.
The middleware never replays requests. Existing route-specific responses
remain in effect. After streaming starts, a failed transfer retains the
original status and is counted as interrupted.

#### Connection history in 1.1.10

The **Connection history** link opens `/admin/connection-history` for OWNER and ADMIN
sessions. The older `/admin/diagnostics` link still redirects to the audit log.
Choose **Errors only** to exclude successful requests and sign-in probes from both
the chart and the table. Select a row's result to inspect matching events for that
source, stage and version. The dashboard links directly to the last seven days of errors.
Select the last 7 or 30 days, source, app version, stage and result. Daily totals use
UTC. Individual timestamps use browser time. Each row groups a source, version,
stage, reason and status. Totals include all matching rows even when the table
shows only the first 100 groups. Different sources can describe the same incident.
Android reports have minute precision, with no HTTP code or duration.

The overview checks the current and previous four minute buckets for groups of at
least five errors with the same source, stage and reason. Up to five groups appear
in descending order of frequency. A link opens the corresponding history across
the versions involved. The warning clears as the events age out. This is an
in-panel warning with no external notification. Retries on one phone can trigger
it. Delayed reports are evaluated by event time. The app supplies its version
in `X-AutPlay-Android-Version` on supported API requests. Treat versions and
Android events as client reports. Missing or invalid versions appear as unknown.

Upgrade Sona first. Alembic revision `0100_diagnostic_history` follows
`0099_portable_kinds` and adds two tables in `audit`. Downgrading that step
discards the diagnostic history and delivery receipts. All reporting instances
share the database. A bounded in-memory writer sends aggregated API events
approximately every 15 seconds and flushes on graceful shutdown. A crash or
prolonged database outage can lose unflushed observations. Check process logs for
`diagnostics_buffer_full`, `diagnostics_storage_limit`, `diagnostics_write_unavailable`
and `diagnostics_purge_unavailable`. The report excludes events older than
30 days. Hourly cleanup also removes stale receipts. Per source and minute,
up to 16 distinct versions are retained before additional versions fall into
unknown. Storage admits up to 128 distinct groups per source and minute.

Android keeps a private queue of up to 128 grouped observations for up to 7 days.
The client records DNS, TLS, offline, timeout, unreachable and disconnected
outcomes on supported HTTPS API calls. Direct Media3 transfers, guest links and
external sites are outside this client collector. A successful authenticated
request to the matching trusted server enables delivery. Failures before sign-in
can only appear after such a connection. A phone that never reconnects cannot
deliver its reports. Android does not refresh credentials for diagnostics.

`POST /api/v1/diagnostics/network` requires the existing Bearer session.
The JSON payload is limited to 8192 bytes and 32 entries. Each entry contains
only the UTC minute, numeric app version, stage, network reason and count.
The random batch UUID is reused on retry and deduplicated for seven days.
The endpoint accepts up to 120 new batches per minute across the deployment.
It returns 204 on acceptance or duplicate, 400 on invalid input, 413 for an
oversized body, 429 on capacity limits and 503 when storage is unavailable.
Report delivery is excluded from the diagnostic window to prevent feedback loops.

## Minimum dashboard panels

| Panel | Query/measure | Alert |
| --- | --- | --- |
| API availability | request rate and non-4xx 5xx ratio | 5xx >1% for 5 min |
| API latency | p50/p95/p99 from HTTP histogram | p95 above endpoint SLO for 10 min |
| Dependency readiness | `min(autplay_readiness)` by component | required component 0 for 2 min |
| Wave command lag | p95 `command_lag` | >250 ms in trusted-local profile |
| Wave start skew/drift | p95 `start_skew`/`drift` | >150 ms / >100 ms |
| Wave failures | rate by bounded `buffer`/`rejoin` kind | sustained increase for 5 min |
| Backup | last verified generation and restore-drill age from operator record | age >24 h / drill >90 d |

Queue age/depth, Vault capacity/corruption, stream-start latency, sync cursor lag and GPU telemetry
remain required production panels when their collectors are wired. Their absence is visible in the
RC checklist and is not represented as a passing production monitoring deployment.

## Failure response

| Failure | Core behavior | Operator response |
| --- | --- | --- |
| PostgreSQL unavailable | Android local library/playback continues; server fails closed | restore DB, verify readiness and sync cursors before reconnect |
| Vault unavailable | metadata/local playback continue; server stream/ingest unavailable | keep objects logically present, restore mount/replica, reconcile |
| GPU/model unavailable | API/playback/CPU recommendations continue | keep ML pending; never activate unreviewed fallback weights |
| Provider/network unavailable | local/Vault content continues | bounded retry/circuit state; no secret scraping |
| Low storage | existing safe reads continue | pause ingest/download, reclaim only declared cache, alert |
| Worker restart | committed work persists | wait for lease expiry, verify fenced retry/checkpoint |
| Corrupt blob | other variants/catalog remain | quarantine, restore verified replica, no identity merge |


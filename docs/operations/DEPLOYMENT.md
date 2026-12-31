# Production Deployment Boundary

## Android and Sona 1.1.14

Follow the [upgrade procedure from 1.1.13](CI_RELEASE.md#upgrade-1114).
The repository owner may personally approve one production request for
`v1.1.14` at `7c0fd371d0b0965db6473cffbc69070baf053e7f`. The workflow
checks the owner's identity, release tag and commit against the approval
history and release inputs. Restore the environment's self-review restriction
as soon as the run ends, including after cancellation or failure.

Before migration, verify a joint PostgreSQL and Vault backup, restore it in
isolation and rehearse the upgrade from `0103_admin_access` to
`0107_preservation_copy`. Keep the independent ledgers and verify worker
startup. The review exception leaves the signing, audit, recovery, migration,
acceptance and operator decision requirements in force.

## Android and Sona 1.1.13

Follow the [upgrade procedure from 1.1.11 or 1.1.12](CI_RELEASE.md#upgrade-1113)
and [release notes](../release/RELEASE_NOTES_1.1.13.md). Android build 62 keeps
Room 37. Verify the direct upgrade from public build 60 and record upgrades
from intermediate build 61 separately. Sona requires the single
`0103_admin_access` head. Inspect the live schema before choosing the migration
path. Both original tags use `0100_diagnostic_history`. Intermediate
administrative builds may already have applied some or all of the migrations.

Bind the exact source, signed APK, server archive and operator components to
the target acceptance. For 1.1.13 only, the owner authorized solo approval
and waived the requirement to confirm a backup generation or restore drill
before an in-place switch on an existing, verified `0103_admin_access` host.
Record recovery as unverified. Keep all existing backups, volumes, independent
ledgers and previous containers. This exception does not authorize migration,
data removal or changes to the backup service. Stop if the schema differs.
Domain, DNS and transport changes follow
their own [Admin Web acceptance](ADMIN_WEB_ACCESS.md); installing this release
does not authorize an untested network switch.

## Sona with administrative account deletion and Vault integrity jobs

For builds containing `0101_admin_deletion`, `0102_vault_integrity` or
`0103_admin_access`, follow the [Admin Web migration
procedure](CI_RELEASE.md#admin-web-revision-after-the-original-1112-build).
Preserve the independent ledger and verify the worker can finish due purges.
Check the matching migration head and retain Vault maintenance reservations.
See [Vault file recovery](OBSERVABILITY.md#vault-file-recovery) for the optional
read-only source, the required layout and the operator acceptance procedure.

## Android and Sona 1.1.12

Follow the [1.1.11 → 1.1.12 procedure](CI_RELEASE.md#upgrade-1112) and
[release notes](../release/RELEASE_NOTES_1.1.12.md). Record the approval,
recovery generation, immutable artifacts and acceptance results for each target.

| Component | Update in place | Check before resuming use |
| --- | --- | --- |
| Sona 1.1.11 | Deploy the 1.1.12 Linux x86-64 CPU image for API, Web Admin, Stream and workers. The original tag keeps `0100_diagnostic_history`. The first administrative deletion build uses `0101_admin_deletion` and the first Vault integrity build uses `0102_vault_integrity`. Passkey domain checks require `0103_admin_access`. | Verify readiness, retained data and history, sync, playback permissions and [shared acquisition](SHARED_ACQUISITION.md#перед-обновлением) if enabled. |
| Android 1.1.11 | Install the signed `app.autplay` build 61 over build 60 with the same signer. Keep Room 37 and all application data. | Compare profile, library, downloads, playback position and queue. Check restart, offline access and sync. |

Test the server first with the previous Android client. Compare first and
repeat [Wave responses and concurrent packs](SONA_OWNER_RECOMMENDATIONS.md#large-libraries-in-1112)
on the target library. Record any timeouts and HTTP 503 responses. The Linux
test fixture does not establish a production latency bound. Retain the previous
installation until the target checks and operator approval are complete.

## Android and Sona 1.1.11

Follow the [upgrade and recovery procedure](CI_RELEASE.md#upgrade-1111) before
switching traffic. The [release notes](../release/RELEASE_NOTES_1.1.11.md) cover
changes since 1.1.9. The 1.1.10 tag records an acceptance build. Its artifacts and
test results do not qualify a 1.1.11 deployment.

| Starting installation | Sona before the Android update | Android with the same signer |
| --- | --- | --- |
| 1.1.9 | With writers stopped, migrate `0099_portable_kinds` to `0100_diagnostic_history`. | Install build 60 over 58. Room advances from 36 to 37. |
| 1.1.10 | Verify the existing `0100_diagnostic_history` head. Retain the history and receipts without rerunning the migration. | Install build 60 over 59. Room stays at 37. |

Use the approved Linux x86-64 CPU image for the API, Web Admin, Stream and workers.
Verify the archive hash and immutable image identity for the same commit. Check
[shared acquisition](SHARED_ACQUISITION.md#перед-обновлением) separately if enabled.
Test recommendations with a large library, playback, sync and access isolation before
upgrading the client. A 1.1.9 process cannot resume against the 0100 schema.

Each target requires its own data-preserving upgrade, resource review and
network and recovery checks. Keep the development and trusted-LAN Compose examples
away from public traffic and production data. See the [production readiness plan](PRODUCTION_READINESS_PLAN.md)
and [public edge procedure](PUBLIC_EDGE_PA3.md).

No checked-in workflow currently deploys, pushes an OCI image, creates a GitHub Release, signs an
APK with a production key or runs a migration against a persistent target. This is an intentional
fail-closed boundary, not a missing success claim.

## Decisions to confirm for the exact live production deployment

The operator must explicitly choose and record all of the following:

1. Linux x86_64 target and access model (for example, an on-host self-hosted runner or a reviewed
   SSH transport with pinned host identity).
2. Container registry and immutable image naming/retention policy.
3. Public or trusted-LAN network boundary, domain and TLS/reverse-proxy topology. Review
   any change to the approved API and streaming endpoints before switching traffic.
4. Production PostgreSQL roles, storage lifecycle and non-destructive migration authority.
5. Secret delivery mechanism for database and auth material; values must never enter GitHub logs,
   workflow artifacts, Compose YAML or repository files.
6. PostgreSQL/Vault backup destination, retention, encryption, restore drill schedule, RPO and RTO.
7. Android distribution channel, application ID/version policy and production signing custody.
8. Rollout health gate, rollback procedure and operator responsible for approval.

Some choices have historical PA3 evidence, but every item must be rebound to the exact release and
target configuration. Missing choices cannot be guessed by a provider-neutral repository change.

## Required production gate

### Requesting approval for a Sona rollout

Use the [Production approval workflow](../../.github/workflows/production-approval.yml)
from protected `master`. Limit the `production` environment to that branch.
Require an authorized reviewer and never use an administrator bypass.
Prevent self-review except for the single 1.1.14 request described above.
Keep server access and signing material on the operator side.

1. Prepare a local UTF-8 request file for one rollout. Include a unique request ID,
   an expiry within the audit window, the target, the release tag and source commit,
   SHA-256 values for the signed APK, server archive, image configuration, operator
   components and final manifest, and the recovery status, acceptance plan and rollback records.
   Keep the file private and exclude credentials. Give the reviewer the local
   record through the agreed private channel.
2. Dispatch the workflow with the stable tag, full release commit and SHA-256 of
   the exact request file. The reviewer must compare the job summary to that record
   before approving. Use a new request and run for any change or expired approval.
3. Before switching services, independently verify the workflow path, trusted
   master revision, run inputs, successful jobs and the run's approval history.
   Require one explicit approval for this environment by the agreed reviewer,
   distinct from the initiator unless the repository owner is acting alone on
   the exact 1.1.14 commit pinned by the workflow. Restore the self-review
   restriction after the run. Recheck the request digest, expiry, tag, artifacts
   and live preconditions. Record the run ID with the operator decision.

The workflow records approval only. It has read access, creates no deployment
record, and cannot access the server. A successful check alone cannot authorize a
local deployment. All target checks and decisions below still apply.

### Deployment controls

After the decisions are accepted, the deployment implementation must:

- consume an immutable image digest produced from a green commit;
- use a protected GitHub `production` environment and prevent self-approval where the repository
  plan supports it, subject to the 1.1.14 exception above;
- back up PostgreSQL and Vault as one named generation before any migration;
- validate the expected Alembic head before and after the change;
- deploy without destructive database or Vault fallback;
- wait for API, worker and stream readiness using redacted diagnostics;
- run an owner-isolation and Range-stream smoke against synthetic data;
- roll back process/image state without rolling schema backward or deleting user data;
- record commit, image digest, migration head, backup generation and health result.

The first live deployment is an external action and still requires an explicit target-specific
approval even after these manifests exist.

# Production Deployment Boundary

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

After the decisions are accepted, the deployment implementation must:

- consume an immutable image digest produced from a green commit;
- use a protected GitHub `production` environment and prevent self-approval where the repository
  plan supports it;
- back up PostgreSQL and Vault as one named generation before any migration;
- validate the expected Alembic head before and after the change;
- deploy without destructive database or Vault fallback;
- wait for API, worker and stream readiness using redacted diagnostics;
- run an owner-isolation and Range-stream smoke against synthetic data;
- roll back process/image state without rolling schema backward or deleting user data;
- record commit, image digest, migration head, backup generation and health result.

The first live deployment is an external action and still requires an explicit target-specific
approval even after these manifests exist.

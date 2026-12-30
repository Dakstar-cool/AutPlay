# Sona 1.1.12 for AutPlay

Sona runs the API, Vault audio streaming and background jobs on Linux x86-64.
The [release notes](../docs/release/RELEASE_NOTES_1.1.12.md) describe the Android
features that use these services. For a persistent installation, follow the
[deployment guide](../docs/operations/DEPLOYMENT.md).

## Upgrading Sona to 1.1.12

Upgrade Sona before the Android app. Rehearse the
[upgrade and recovery procedure](../docs/operations/CI_RELEASE.md#upgrade-1112)
on an isolated copy. The [migration](migrations/README.md) advances PostgreSQL
from `0099_portable_kinds`, `0100_diagnostic_history`, `0101_admin_deletion` or
`0102_vault_integrity` to `0103_admin_access` for builds with passkey domain checks.
Verify existing diagnostic data, deletion requests, maintenance reservations
and browser passkeys. Keep the existing
server identity, the independent deletion and consent ledgers, and the matching
database and Vault backup. Test playback and sync with the earlier client
before updating Android. With a [large library](../docs/operations/SONA_OWNER_RECOMMENDATIONS.md#large-libraries-in-1111),
check the first wave and a repeat alongside an offline pack. Record response
times, HTTP statuses and the actual start of playback separately.

## Processes and checks

| Command | What to check |
| --- | --- |
| `autplay-api` | `/health/ready` checks readiness. Keep Web Admin on the administrative API only. |
| `autplay-stream` | Check `/health/live`, then request a byte range as the owner and verify denial for another account. |
| `autplay-worker-cpu` | `--check-readiness` verifies the database, schema and applicable storage policy without polling for a job. |
| `autplay-admin` | Use the [local owner and browser setup](../deploy/compose/README.md#optional-loopback-administrative-web) for first access. |

The API, Stream and CPU worker each support `--check-config`. A valid configuration
alone does not establish database readiness. The [Compose guide](../deploy/compose/README.md)
covers the local profiles and optional processes. The [GPU worker](../gpu/README.md)
has separate dependencies.

## Operating the service

- [Connection history](../docs/operations/OBSERVABILITY.md#connection-history-in-1110)
  groups recent API requests and Android network failures by stage, version and outcome.
- [My Wave](../docs/operations/SONA_OWNER_RECOMMENDATIONS.md#personal-wave-in-1110)
  uses CPU 10 and input schema 11. The unfamiliar-only filter requires a positive
  match from the [QA167 audio index](../docs/operations/QA167_VAULT.md).
- [Personal releases](../docs/operations/ARTIST_RELEASES.md) run in the continuous
  Vault bridge when enabled. The [shared queue](../docs/operations/SHARED_ACQUISITION.md#перед-обновлением)
  has its own agent, launcher and downloader image. Keep them on the same revision as Sona.
- [Vault recovery](../docs/operations/VAULT_RECOVERY.md) starts with a read-only
  comparison of recordings, local files and receipts.
- [Session logout](../contracts/openapi/README.md#deferred-logout) covers pending
  requests to a previous server. The [Wave room guide](../docs/development/WAVE_ROOMS.md)
  covers shared playback and guest access.

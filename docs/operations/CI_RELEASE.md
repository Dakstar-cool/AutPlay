# CI and Release-Candidate Delivery

## Configured workflows

| Workflow | Trigger | Gate or artifact |
| --- | --- | --- |
| `ci-server.yml` | Pull request, `master`, manual, weekly cold run | Full server suite across eight parallel jobs, each with disposable PostgreSQL cleanup |
| `ci-android.yml` | Pull request, `master`, manual | Two parallel Android builds, lint, shared and app JVM tests, three APK variants, and seven-day build evidence |
| `ci-android-connected.yml` | Manual, twice-weekly schedule | Full connected suite and process-death checks on API 26, gapless audio on API 33, seven-day test evidence |
| `ci-acquisition.yml` | Pull request, `master`, manual | Acquisition dependency lock, static checks and Linux tests |
| `ci-gpu-static.yml` | GPU/server-path pull request/`master`, manual | Isolated GPU lock/lint/format/type/unit checks on a CPU runner |
| `ci-training.yml` | Pull request, `master`, manual | Sona training dependencies, static checks and tests in the Linux CUDA environment without hardware claims |
| `release-candidate.yml` | Version tag or manual selection of an existing tag | Unsigned APK, CPU Docker image archive, commit/artifact-bound release-audit package and SHA-256 manifest retained for 14 days |

`Server / Linux` requires all eight server jobs to pass. Each job runs its cases serially against
its own disposable PostgreSQL instance and reports its 25 slowest test phases.
[The test selector](../../server/tests/conftest.py) assigns each file to exactly one job.
All jobs collect the full suite with the same Python packages. Only `core` installs Chromium.

| Job | Checks |
| --- | --- |
| `core` | Contract and release tests, server static checks, browser tests and all remaining server cases |
| `access` | `test_device_admission_v2.py`, portable accounts and public access |
| `device` | Remaining device tests, including admission migrations and device portability |
| `self` | Device self-pairing and recovery |
| `sync` | Base sync binding, protocol and history validation |
| `history` | Sync binding deletion history |
| `media` | PostgreSQL tests for catalog, discovery, dispatch, ingest, internet, media sources, metadata, providers, resources, tracks, uploads and Vault |
| `concurrency` | Sync binding concurrency and device self-pairing authority rechecks |

`Android host / Linux` requires both Android builds. The `debug` job runs the shared JVM
tests, Android lint and unit tests, then assembles the debug APK. The `release` job builds
the trusted LAN and unsigned release APKs, including R8 and release lint. Both jobs use the
same pinned tools and strict dependency verification. Debug uses up to two Gradle workers.
Release uses one worker and a 3 GiB Kotlin daemon heap limit to keep the two variants'
compilations from competing for memory.
The host job combines their one-day intermediate artifacts, checks all three APKs, the lint
report and unit test results, and publishes `android-host-<sha>` for seven days.

The acquisition, GPU and Sona training suites have dedicated workflows.

The local Linux checks remain available as `bash scripts/check.sh` for the full check,
`bash scripts/check.sh --server-only` for the full server suite, and
`bash scripts/check.sh --android-only` for Android host checks. These commands still run the
full selected suites in one invocation. To reproduce a single Android job, use
`bash scripts/check.sh --android-shard debug` or `bash scripts/check.sh --android-shard release`.

### Reusing checks for delivery

Tag delivery and manual delivery use the verified tag commit from `git rev-parse HEAD`.
After a push to `master`, wait for all fifteen jobs to finish before tagging. The
[CI verifier](../../scripts/candidate_ci.py) checks GitHub Actions for that exact SHA and
repository. It requires all eight server shards and both Android builds, both aggregate results,
acquisition, GPU static and SONA training. Each workflow must have a single successful push run with its
complete job set and successful test steps. The verifier checks the run IDs and attempt numbers
again after reading the jobs and logs the accepted attempts.

Missing or ambiguous results, a skipped job or step, a filtered GPU workflow, a rerun in
progress or an unavailable API trigger the full `bash scripts/check.sh` on the tag.
Pull request, scheduled and manual CI results cannot qualify. Keep the required job and step
names in sync with CI changes.

After successful verification the candidate still runs the full bootstrap and builds a new
release APK with strict dependency verification. Both paths build the CPU image, collect the
Android dependency report, generate and verify the release audit, and hash the bundle. Signing,
acceptance and publication requirements stay the same.

Normal CI uses `contents: read`. Candidate delivery also uses `actions: read` for the verifier.
Checkout credentials are not persisted.
Manual candidate delivery checks out the named existing tag, verifies that it resolves to the
recorded commit and derives artifact identity from that commit. Candidate delivery cannot create a
GitHub Release, push an image, read a signing/deployment secret or deploy.

## Release-audit gate

For a separately authorized local development RC, `scripts/build-p14-rc.ps1` uses
`uv run --frozen --offline --no-sync` with the project Python environment to run the same
Android device checks as the audit. Prepare the interpreter and environment before building.
The checks bind the development APK hash to installation, foreground and background
observations, package permissions, process termination and a fresh launch. Missing device
observations cannot establish a physical A55 pass. The signed release still needs clean
installation, an upgrade, and the full playback scenarios on both target phones.

`scripts/release_audit_gate.py` turns the credential-free collectors in
`scripts/p14_release_audit.py` into a fresh, independently verifiable evidence package. Generation
creates CycloneDX 1.5 SBOMs, clean `uv audit` results, the complete Python/Android license
inventory, the repository secret scan and provenance for the exact named release inputs. The
provenance records the immutable source commit/tree and each input artifact's filename, byte size
and SHA-256.

The generator refuses a source commit other than checked-out `HEAD`, tracked source changes,
pre-existing evidence output, missing inputs or non-clean audit results. The separate `verify`
invocation accepts only a lowercase full commit, an exact named artifact set and evidence no older
than 24 hours. It re-hashes every evidence file and input artifact, rejects missing/extra evidence,
validates the semantic PASS conditions, and rejects future-dated, expired, malformed, symlinked or
path-escaping evidence. Generation and verification need dependency metadata/network access for
the audits, but no signing key, production credential, live deployment or physical device.

Generation and independent verification both reject empty component inventories, audits
covering zero packages, findings that contradict a clean summary and scans with zero files
or bytes. Each of the six license inventories must contain identified dependencies with
license evidence. The reported counts and publication review obligations must match those
entries. Each installed Python package must appear in its project's CycloneDX inventory,
including the project component. A platform-specific package may be in the lock without
being installed on the audit host.

Both supported release paths invoke `generate` and then `verify` before writing their outer
manifest/checksum. `package-release.ps1` binds the unsigned, development-signed and trusted-LAN
APKs, development certificate, CPU server archive and installer ZIP. `release-candidate.yml` binds
its unsigned APK and CPU server archive. The evidence index is then itself bound by the outer
manifest and `SHA256SUMS`.

## Supply-chain pins

| Action | Exact commit | Upstream release |
| --- | --- | --- |
| `actions/checkout` | `3d3c42e5aac5ba805825da76410c181273ba90b1` | `v7.0.1` |
| `astral-sh/setup-uv` | `36300bab3f61b84e19f32b6bd26b7897f3c7e951` | `v10.4.2` |
| `actions/setup-java` | `d1374f8ac74474200d16ef8ecee22c7ae7a51880` | `v6.3.0` |
| `actions/upload-artifact` | `cf430e030ddbb5b0abf93d22962f4752f3646cd9` | `v7.0.2` |
| `ReactiveCircus/android-emulator-runner` | `a421e43855164a8197daf9d8d40fe71c6996bb0d` | `v2.38.0` |

The action commits were resolved from official upstream tags and verified commits. The hosted Linux
jobs download the versioned Microsoft OpenJDK `17.0.20+8-LTS` x64 archive from the official
Microsoft URL and verify SHA-256
`69479b83a0e4408cc24d4dfb551db3759ba145ddce6131c6806a97d7bd8604cd` before passing it to
`setup-java` as a local JDK file. This preserves ADR-013 while the action's Microsoft version
catalog does not expose that exact release. Dependabot may propose monthly action updates, but
proposals still require exact-pin review and the affected gates.

### Sona music provider updates

Dependabot checks the server's locked yt-dlp, EJS, certifi and bgutil plugin plus the
Compose image for the token service once a week. It groups available updates into
one pull request. The server CI checks the frozen dependency graph. The Compose
gate checks that the token service image has a digest and matches the Python
plugin's release version.

To qualify a provider update for Sona, run an approved track through the
isolated Internet acquisition worker on the target network. Record the provider
exit, the sealed handoff, the committed Vault object and matching SHA-256. Ship
the reviewed lockfile and image digest in the verified server release.

## Validation state

- YAML syntax, full-SHA action references and read-only workflow permissions: PASS.
- Release-audit validator unit coverage proves acceptance of a matching package and fail-closed
  rejection of stale evidence, source mismatch, artifact replacement, missing evidence and a
  vulnerability result that is non-clean even when its index hash is updated.
- Canonical Windows gate on the `v1.0.0` candidate source tree: PASS; Android
  lint/unit/debug/trusted-LAN/release-R8, 301 contract/release tests, 300 acquisition tests, 87
  training tests and 2,238 server tests against PostgreSQL 18.4/pgvector 0.8.6, with documented
  platform/image skips and exact cleanup.
- Isolated GPU static gate in that run: PASS; lint/format/mypy and 41 tests, with two expected
  Windows symlink skips. No accelerator/model claim is made.
- Independent read-only review: version/source binding and GPU path-trigger findings fixed; no
  remaining Critical/Major workflow finding.
- Previous hosted Android, server and GPU runs exposed a missing Microsoft JDK catalog entry,
  runner-image SDK drift, missing Playwright browser installation, Linux-only subprocess typing and
  Vault fixture failures, a lifecycle concurrency assertion mismatch, and stale GPU lock metadata.
  The replacement uses the verified exact JDK archive, an isolated pinned Android SDK, pinned
  Chromium installation, platform-safe fixtures and imports, and a regenerated GPU lock.
- Replacement pull request hosted evidence: [Android PASS with the v7 artifact upload step executed](https://github.com/Dakstar-cool/AutPlay/actions/runs/32493803039),
  [Server PASS](https://github.com/Dakstar-cool/AutPlay/actions/runs/32493802712), and
  [GPU static PASS](https://github.com/Dakstar-cool/AutPlay/actions/runs/32493803015).

## Release and deployment boundary

The candidate bundle is delivery evidence, not a production release. It is intentionally unsigned
and private to the workflow run. Production signing, GitHub Release/registry publication and live
deployment require the explicit decisions and approval in [`DEPLOYMENT.md`](DEPLOYMENT.md).

The repository's explicitly approved development distributions are assembled by
`scripts/package-release.ps1` from an immutable local tag. The `v0.4.0` path produces a hardened
APK, a separately identified trusted-LAN APK, and a CPU-only `linux/amd64` server-installer ZIP.
The script runs the canonical gates, verifies both APK manifests and the retained development
signer, exports the public certificate, creates and reloads the Docker image archive, runs the
combined admin/mobile runtime smoke, requires the release-audit gate, and generates
`release-manifest.json` and `SHA256SUMS` for the release evidence archive. The public download
selection is described below.
This local path is also the supported fallback when hosted CI minutes are unavailable. It does
not push an image to a registry, perform production signing, or deploy/migrate a persistent
target. Installation and pairing are documented in [`INSTALL_AND_PAIR.md`](INSTALL_AND_PAIR.md).

After the Android production packager creates the exact APK and its
`android-production-manifest.json`, `scripts/finalize_production_release.py` is the credential-free
integration point. It accepts those files, the exact Android dependency report, a Docker image
archive and optional additional publishable payloads. It independently verifies Android
package/version/source/signer/Room identity, derives and verifies the Docker config digest from the
archive, requires a single linear Alembic head, and runs release-audit `generate` plus `verify` over
the copied immutable payloads with the `PRODUCTION_INPUTS_AUDIT_ONLY` boundary.

The finalizer publishes atomically under `dist/production/` and writes
`production-release-manifest.json` plus `SHA256SUMS`. The manifest is deliberately classified as
`PRODUCTION_RELEASE_CANDIDATE`: it may record `production_signed=true` for the exact APK, but always
records `production_deployed=false` and blocks activation pending target acceptance and operator
approval. The audit sub-package also retains its evidence-only boundary and never claims signing or
deployment. No caller may rewrite either boundary into `PRODUCTION_RELEASE` merely because the
local finalizer passed.

<a id="upgrade-1114"></a>

## Upgrading from 1.1.13 to 1.1.14

The [1.1.14 release notes](../release/RELEASE_NOTES_1.1.14.md) cover Android
build 63 and Sona with Watcher 2.2. Android keeps Room 37. Sona moves from
`0103_admin_access` to `0107_preservation_copy`.

1. Verify the approved commit, CI jobs and test steps, signed APK, server archive,
   image digest, operator components and fresh audit for `v1.1.14`. Follow the
   [production gate](DEPLOYMENT.md#required-production-gate) for this target.
2. Confirm the starting head. Stop writers, preserve the independent ledgers
   and record account, queue, receipt and Vault counts. Back up PostgreSQL and
   Vault as [one generation](BACKUP_RESTORE.md#backup-generation). Verify an
   [isolated restore](BACKUP_RESTORE.md#isolated-restore) and rehearse the
   [migration](../../server/migrations/README.md#rehearsing-the-upgrade),
   including worker startup, before migrating the target.
3. Check the single 0107 head and compare retained data before restarting
   the matching API, Admin Web, Stream and workers. On shared acquisition hosts,
   align the agent, launcher, downloader image and Vault bridge with the same
   commit. Verify readiness, owner isolation, authorized byte ranges, sync and
   playback with Android build 62.
4. Install the signed `app.autplay` build 63 over build 62 with the same signer.
   Verify that the profile, library, downloads, queue and position survive.
   Check offline playback of a downloaded track, recovery after a temporary
   server outage and sync after restart. Test registration and QR pairing
   separately on a test profile.

On failure, keep writes paused and preserve the current data. Sona 1.1.13
expects 0103. Use a compatible image or a forward fix on 0107. Never downgrade
the live schema. Reopen intake after target acceptance and operator approval.

<a id="upgrade-1113"></a>

## Upgrading from 1.1.11 or 1.1.12 to 1.1.13

The [1.1.13 release notes](../release/RELEASE_NOTES_1.1.13.md) cover Android
build 62 and the consolidated Sona revision. The prior public Android release
is 1.1.11 (60). Keep the intermediate `v1.1.12` tag immutable. No intermediate
installation is needed for the direct upgrade.

1. Verify the approved source commit, all applicable CI jobs and test steps
   against that revision's workflows, signed APK identity, server archive,
   operator components and fresh audit. Bind the target decision and acceptance
   evidence under [DEPLOYMENT.md](DEPLOYMENT.md).
2. Determine the actual starting head. Preserve the independent privacy ledger.
   For an in-place update on the owner's existing single `0103_admin_access` head,
   apply the [1.1.13 operator decision](DEPLOYMENT.md#android-and-sona-1113).
   Preserve existing backups and compare database and Vault state before
   and after switching. For all other targets, back up PostgreSQL and Vault
   as one generation and verify restoration in isolation before proceeding.
   The 1.1.11 and original 1.1.12 tags use `0100_diagnostic_history`.
   Rehearse the [migration](../../server/migrations/README.md) from 0100,
   0101 or 0102 on the isolated copy. Stop writers before migrating the target
   to the single `0103_admin_access` head. When the single head is already
   `0103_admin_access`, verify the existing state and skip migration.
3. Start the matching API, Admin Web, Stream, workers and configured service
   agent. Check readiness, retained data, owner isolation, authorized byte ranges,
   sync and playback with the previous Android client. On build 60, record the
   first and repeated My Wave requests during a simultaneous offline pack refresh.
   Capture HTTP status, server duration and time to first sound separately.
   If shared acquisition is enabled, align the agent, launcher, downloader image
   and Vault bridge with the same source revision while preserving the queue
   and receipts.
4. Reauthenticate Admin Web sessions issued before origin binding. Keep the
   existing approved private route until the separate domain/network acceptance
   is complete. Test Vault integrity and recovery on isolated data, and verify
   the configured service-control permissions before enabling recovery actions.
5. Test the exact signed `app.autplay` build 62 directly over the public build 60
   with the same signer. Keep the 61 → 62 check separate for installations of
   build 61. Record each starting version and any untested path. Keep the
   existing installation and data on the Galaxy M52. Room remains 37.
   Preserve and compare the profile, library, downloads,
   queue and position. Check first-run registration with a separate test profile,
   QR pairing, account recovery, device access and explicit profile sync. Check
   cache clearing, retained downloads, wave artwork, weekly release order,
   background/offline playback and restart. Record clean installation separately
   under the agreed device conditions.

On failure, pause writes and retain the current generation. Restore prior
processes only when they remain compatible with the current schema and writes;
otherwise use a compatible forward fix. Never downgrade the live schema or
clear Android data. Reopen intake after target acceptance and operator approval.

<a id="upgrade-1112"></a>

## Admin Web revision after the original 1.1.12 build

Check the head packaged with the approved Sona build. The original `v1.1.12`
tag uses `0100_diagnostic_history`. The first administrative deletion build
uses `0101_admin_deletion`. The first build with Vault integrity jobs uses
`0102_vault_integrity`. Builds with passkey domain checks require
[`0103_admin_access`](../../server/migrations/README.md). Rehearse the migration and a
verified restore in isolation, then stop writers and migrate before starting
the matching services. Preserve the independent privacy ledger outside the
database backup. Check readiness and the owner directory with a test account.
Observe the existing Vault maintenance reservations and internal I/O budget.
Check that the migration leaves existing passkey domain fields empty. Test
sign-in on both devices at the intended private address. Use a forward fix
if a downgrade would discard administrative decisions, integrity reservations
or passkey domain evidence.

All browser sessions and unspent invitations issued before origin binding
require fresh sign-in even if the address stays the same. Their rows can
still occupy admission slots. Before reopening browser access, follow
[the address and recovery procedure](ADMIN_WEB_ACCESS.md) for each affected
administrator. Verify independent terminal access first. Retain the prior
private route for rollback without enabling two origins on the same database.

## Upgrading from 1.1.11 to the original 1.1.12 build

The [release notes](../release/RELEASE_NOTES_1.1.12.md) cover Android build 61
and Sona for Linux x86-64. Both databases keep their existing schemas. Record
the [deployment decision](DEPLOYMENT.md) and acceptance results for the exact
artifacts. A development APK, an emulator run and a synthetic performance test
each cover only their own inputs.

1. Verify the approved commit and tree for `v1.1.12`, the applicable workflows
   and their test steps. Check the delivery archive, production signature,
   audit inputs and expiry, image digest and operator components against the same
   revision. Keep the 1.1.11 images, configuration and installation available.
2. Rehearse on an isolated copy. Pause intake, drain writers and record the
   account, library, queue, diagnostic history and Vault baseline. Identify the
   recovery generation for PostgreSQL and Vault and check the
   [restore evidence](BACKUP_RESTORE.md#isolated-restore). Verify that the
   installed revision and the single [Alembic head](../../server/migrations/README.md)
   both equal `0100_diagnostic_history`. Stop on any mismatch. No migration
   or reinitialization is required.
3. Switch the API, Web Admin, Stream and workers together. Check readiness,
   schema, baseline counts, sync, authorized byte ranges and denial to a
   different account. If [shared acquisition](SHARED_ACQUISITION.md#перед-обновлением)
   is enabled, verify its components from the release commit and preserve the
   control directory, queue, receipts, source permissions and bandwidth budget.
   Verify one agent, a fresh heartbeat, game mode acknowledgement and a test job.
4. With the previous client, test a large library. Record the first and repeated
   [My Wave requests](SONA_OWNER_RECOMMENDATIONS.md#large-libraries-in-1112)
   and a simultaneous pack refresh. Record HTTP status, server duration,
   client wait and time to first sound separately. Confirm history is retained
   only with valid consent. On an isolated fixture, check concurrent Web Admin
   login, second-device sync, session limits and withdrawal during ranking.
   Do not change a live listener's consent for a test.
5. Test the same-signer upgrade of `app.autplay` from build 60 to 61 under the
   agreed device conditions. Keep the existing installation and data on the
   Galaxy M52. Room stays at 37. Compare the profile, library, downloads,
   queue order, Wave paths, current track and position before and after the
   update. Check background playback, restart, return from a room, offline
   playback and sync. Check the 4-second ordinary request budget, the
   15-second Unfamiliar first page and refill, and the wheel, new releases
   and artist pages. Use a separate test profile for interrupted registration.
   Record clean installation and other devices separately, including any
   untested paths and approved exceptions.

On failure, pause writes and retain the current data and evidence. Restore the
previous processes and matching operator configuration only after confirming
compatibility with the current schema and writes. Otherwise use a compatible
forward fix. Never downgrade a live database or clear Android data. Reopen
intake in stages after target acceptance and operator approval.

<a id="upgrade-1111"></a>

## Upgrading to 1.1.11

The [1.1.11 release notes](../release/RELEASE_NOTES_1.1.11.md) cover changes since
the public 1.1.9 release. Keep the 1.1.10 acceptance tag intact. It has no GitHub
Release and is not an intermediate installation step.

1. Verify the approved commit and the tree for `v1.1.11`. Check the applicable jobs
   and their test steps against that revision's workflows. Verify the delivery archive,
   Android signature, audit scope and expiry, image identity and operator kit for the
   same revision. Repeat the checks for this release even if 1.1.10 passed a similar
   test. Record the [target and approval](DEPLOYMENT.md), with separate evidence for
   each baseline, artifact and device.
2. Rehearse on an isolated copy. Pause intake, drain writers, retain the previous
   installation and record the account, library, queue and Vault state. Back up
   PostgreSQL and Vault as one generation and [verify restoration](BACKUP_RESTORE.md#isolated-restore).
   Inspect the [full Alembic revision](../../server/migrations/README.md) with writers stopped.
   - From 1.1.9, apply the [migration](../../server/migrations/versions/0100_diagnostic_history.py)
     from `0099_portable_kinds` to `0100_diagnostic_history`. Verify the new diagnostic tables.
   - From 1.1.10 on `0100_diagnostic_history`, keep the existing schema, connection
     history and diagnostic receipts. Skip the migration. Stop on any other starting
     revision or multiple heads.
3. Confirm that `0100_diagnostic_history` is the only head. Compare state with the
   baseline, then start the matching API, Admin Web, Stream and workers. With the
   previous client, verify readiness, sync, authorized byte ranges and denial to
   another account. Request My Wave from a large library, check that recommendations
   arrive within the existing request deadline, then play and pause the selected track.
   Check [connection history](OBSERVABILITY.md#connection-history-in-1110) with and
   without the Android version header. Keep the page off the mobile API.
4. For [shared acquisition](SHARED_ACQUISITION.md#перед-обновлением), align the agent,
   launcher, downloader image and Vault bridge with the release commit. Keep the queue,
   receipts, source permissions, existing network budget and control directory. Confirm
   one agent, a fresh heartbeat and a test job. On the [home profile](../../tools/local_music_acquisition/NETWORK_BUDGET.md#домашний-профиль-1110),
   verify that game mode takes effect only after the agent acknowledges the request.
5. Test the signed `app.autplay` build 60 under the agreed device conditions. Keep
   installation and in-place upgrades separate. With the same signer, check
   [Room 36 → 37](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/RoomUpgrade117Test.kt)
   when upgrading from build 58. Old entries retain their order and have null
   `queue_entry.wave_path` values. Build 59 already uses Room 37. Preserve its existing
   entries and paths. Verify the profile, library, downloads, playback position and queue.
   On a large library, check the first page and refill of Unfamiliar within 15 seconds
   each. Confirm that ordinary ranking still uses the 4-second deadline.
   Pause a large queue before first sound, then check resume, background playback,
   restart and sync. Record any untested paths separately.

On failure, freeze writes and establish whether a migration committed. Only return
to the retained processes if their schema and data formats still match the target
and no incompatible writes have occurred. A 1.1.9 image cannot serve schema 0100.
After a committed migration, preserve the current generation and use a compatible
forward fix. Never downgrade a live schema or clear Android data. Reopen intake in
stages after target acceptance and operator approval.

<a id="upgrade-1110"></a>

## Upgrading from 1.1.9 to 1.1.10

Upgrade Sona first. Rehearse on an isolated copy and record the commit, signed APK hash,
image digests, backup generation and operator decision for the [target](DEPLOYMENT.md).

1. Pause intake, drain writers and retain the old installation. Back up PostgreSQL and
   Vault together and [verify the restore](BACKUP_RESTORE.md#isolated-restore). With
   workers stopped, apply the [migration](../../server/migrations/versions/0100_diagnostic_history.py)
   from `0099_portable_kinds` to the single head `0100_diagnostic_history`. Check the new
   `audit.diagnostic_minute` and `audit.diagnostic_batch` tables and compare account,
   Vault and queue state with the baseline.
2. Start the matching API, Admin Web, Stream and workers. Check readiness, sync and
   playback with 1.1.9, including an authorized byte range and denial to another account.
   Keep `AUTPLAY_ADMIN_WEB_ENABLED` confined to the admin service. As OWNER or ADMIN,
   open [Connection history](OBSERVABILITY.md#connection-history-in-1110) at
   `/admin/connection-history`. Check version filtering with and without the Android
   version header. Confirm the mobile endpoint cannot serve the admin page.
3. For [shared acquisition](SHARED_ACQUISITION.md#перед-обновлением), update the agent,
   launcher, downloader image and bridge from the same commit. Preserve the queue,
   receipts and `AUTPLAY_ADMIN_ACQUISITION_CONTROL_ROOT`. Run only one agent per queue.
   Verify a fresh heartbeat and a test job. On the [home profile](../../tools/local_music_acquisition/NETWORK_BUDGET.md#домашний-профиль-1110),
   check the agent's `ACQUISITION_NETWORK_BUDGET` path and verify that the OWNER sees
   game mode take effect only after the agent acknowledges it.
4. Test a clean install and a same-signer upgrade of `app.autplay` from build 58 to 59
   under the agreed device conditions. [Room 36 → 37](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/RoomUpgrade117Test.kt)
   adds nullable `queue_entry.wave_path`. Check that old entries retain their order and
   have null paths. Reopen the app and verify the profile, library, downloads, current
   track and position. Repeat playback, background, restart and sync checks with 1.1.10.

On failure, freeze writes. If the candidate has accepted no new writes, stop it and
switch back to the intact 1.1.9 installation and its matching agent configuration.
After new writes, preserve the current generation and use a compatible forward fix.
Never downgrade the live schema or clear Android data. Reopen intake in stages after
the owner accepts the target checks.

<a id="rehearsing-the-118-upgrade-and-recovery"></a>

## Rehearsing the 1.1.9 upgrade and recovery

Upgrade directly from 1.1.7 to 1.1.9. No intermediate release or tag is required.
Use the [candidate notes](../release/RELEASE_NOTES_1.1.9.md) and record the exact commit,
APK hash, server image digest and backup generation for each rehearsal.

The designated release operator owns the stop decision and the recovery log. Record the
operator and the owner approving the switch under the [deployment gate](DEPLOYMENT.md).
Keep one writer. Treat the following as a rehearsal on isolated copies until the exact
signed client, images and target have passed their own checks.

1. Record Android package, signer, build 56 and Room 28, the 1.1.7 server head
   `0090_track_liked_at`, agent and bridge hashes, queue positions, leases and receipts.
   Pause intake, drain writers and retain the original installation. Check free space
   separately for the database and WAL, Vault, temporary working files and the recovery
   copy. Verify a [backup generation](BACKUP_RESTORE.md#isolated-restore) and retain the
   independent deletion and consent ledgers.
2. With workers stopped, migrate the isolated copy once from `0090_track_liked_at` to the single
   [expected head](../../server/src/autplay/adapters/postgresql/readiness.py)
   `0099_portable_kinds`. The chain passes through `0097_wave_answers`,
   `0098_moments` and `0098_artist_exclusions` in that order. Use the full revision
   IDs since the numeric prefix is shared. Compare the resulting schema with a fresh
   install. Check existing portable records and cursors, then verify both moment entries
   and artist exclusions on the upgraded copy. Verify that both new tables for
   [private answers](../design/AutPlay_Wave_Answers_v1.md) start empty. Confirm that
   a previous client never starts this exchange and that an unsupported server leaves
   the QA client's local decisions intact. Revision 0096 adds a private cache for
   [nightly playlist analysis](../../gpu/README.md#playlist-themes).
   Revision 0095 includes artist subscriptions, follow settings and publication history. Reject the
   earlier unnumbered QA database. Never deploy a rehearsal database. After an object-only
   restore, run [vault-init and verify the Vault layout](BACKUP_RESTORE.md#isolated-restore)
   before starting Stream. Check that the restored object hashes and modification times
   are unchanged. Start the matching API and Stream with admission configured
   in verified static B. Drain direct reads and writes before activating budgets.
   Check the [entry points and pool limits](RESOURCE_MEASUREMENT.md#маршруты-и-пулы-бд-в-118).
   Keep external work paused. Reconcile unfinished jobs and
   any pending grants before admitting new work.
3. Start the compatible acquisition agent first. Verify its fresh heartbeat and
   `catalogue_cancel_version=1` before allowing cancellations. Check bridge version,
   receipt hashes and existing publication checkpoints before resuming the bridge
   and workers. A 1.1.7 agent understands pause only. Keep cancelled queues isolated
   from legacy resume commands, including requests already in the spool.
4. Check the previous client against the approved server contract before opening access.
   Verify that clients without support for moments or artist exclusions receive only
   compatible records and cannot overwrite the new data. Check each capability separately.
   Upgrade `app.autplay` in place with the same signer from 1.1.7 (56) to 1.1.9 (58).
   Verify [Room 28 → 29 → 30 → 31 → 32 → 33 → 34 → 35 → 36](../../apps/android/src/main/kotlin/app/autplay/data/local/AutPlayDatabase.kt).
   Reopen the populated database and verify playlists, tracks, pending mutations and
   foreign keys. Record the separate `app.autplay.qa` migration tests independently
   from the production package update.
   Also cover the [upgrade from a QA database at 30](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/ListeningHistoryRetentionTest.kt).
   Check that prior wave choices survive without fabricated events or timestamps.
   Verify the [31 → 32 migration](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/WaveAnswerQueueTest.kt)
   and confirm the private outbox starts empty. In the QA pilot, verify that a lost
   acknowledgement survives restart, an edit on another phone requires a decision
   and music reset removes both decisions and pending receipts.
   Verify [32 → 33](../../apps/android/src/main/kotlin/app/autplay/data/local/WaveQuestionDisplayMigration.kt)
   from a displayed question, a quiet queue and an unseen slot. Check the last
   displayed recording across a restart and an intervening unseen question.
   Confirm that deleting the recording, resetting music or unlinking the account
   clears the local marker and that it never enters the outbox.
   Verify moment ranges and transitions at 34, manual queue entries and artist exclusions
   at 35, and the separate qualified listening history at 36. Check both
   [populated QA schemas at 34](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/JointReleaseUpgradeTest.kt).
   Do not infer listening days from pre-upgrade clips. Check that pauses between clips
   contribute no listening time.
   Verify playlist ownership and eligibility for analysis, queue
   identity and position, local bytes and permissions, manual edits, subscriptions,
   current consent and a new write. Keep automatic work paused on any mismatch.

### Choosing a recovery path

- **Policy failure.** On stale metrics, lost coordination or unconfirmed quotas, stop
  expansion and select B. Verify the applied mode and real service limits before
  resuming background work. Drain in-flight operations without restarting Stream.
- **Code failure.** On failed readiness, repeated startup failure or a playback or
  authorization regression, freeze writes and drain workers. Before new writes, the
  previous intact installation can take over after the candidate stops. After new
  writes, retain the current generation. Use a compatible build or a forward fix.
  An isolated 0090 clone can test the previous code. Never downgrade a live database,
  bypass the migration guards or start 1.1.7 on any schema other than 0090.
  Preserve moment entries, artist exclusions, tombstones and cursors. A narrower
  portable-record constraint can reject a downgrade. Never delete rows to force it.
  Keep the Android database intact and use a compatible forward fix after migration.
  On an isolated clone, reverting 0097 refuses to discard personal answers or receipts,
  even after an explicit withdrawal. Reverting 0096 drops the derived playlist cache. Reverting
  0095 refuses to discard subscriptions, follow settings or publication history.
  Preserve the current database and restore
  a verified pre-upgrade backup if required.
- **Data failure.** On corruption, missing bytes or unreconciled writes, keep both
  installations offline for writes. Restore the verified generation to a fresh
  database and Vault. Reconcile later changes and both independent ledgers before
  admitting traffic. Preserve every newer write and withdrawal. A failed comparison
  keeps the restored copy offline.

After any switch, the operator records readiness, authorized playback and denied access,
decoded audio, queue age and attempts, active slots, CPU and I/O pressure, available
space and sync status. Check a fresh process against the same state and verify that
cancelled work stays stopped and published receipts remain unique. Reopen intake in
stages only after the owner accepts the results. Recheck audio and pressure under load
before enabling dynamic limits.

## Upgrading Sona from 1.1.6 to 1.1.7

The 1.1.6 readiness check expects `0089_account_music_reset`. Version 1.1.7 expects
`0090_track_liked_at`. An image switch alone cannot restore service on the other schema.

1. Complete [target approval and health checks](DEPLOYMENT.md). Verify the release and rollback
   image digests, the current head and the [full backup generation](BACKUP_RESTORE.md), including
   every parent needed for incremental Vault objects. Test the restore on an isolated instance.
2. Keep the 1.1.6 installation intact with writes stopped. Rehearse the upgrade on an isolated
   copy. Verify the new head, existing account state, Vault integrity, API, worker and stream
   readiness, owner isolation, byte ranges and sync from both Android versions. Keep public writes
   closed until the target passes these checks.
3. Before accepting writes, a failed cutover can return traffic to the verified, unchanged 1.1.6
   installation after stopping the candidate. Keep a single writer. After accepting writes,
   preserve the new state and reconcile it before any recovery. Use a compatible image or a
   forward fix. Never restore an older snapshot over newer writes or downgrade the live schema.

The [migration](../../server/migrations/versions/0090_track_liked_at.py) refuses a downgrade when
like dates or portable `wave_activity` fields would be lost or become unreadable by the old
client. This guard only covers those data formats. It does not certify a rollback.

## GitHub Release downloads

Publish an approved draft with `scripts/github_release.py`. The public production downloads
are the signed Android APK and one Sona server package for Linux x86-64. The Mac Community DMG
accompanies versions released on macOS. For `v1.1.14`, upload exactly
`autplay-1.1.14-production.apk` and `autplay-server-v1.1.14.docker.tar.gz`.
For `v1.1.13`, upload exactly
`autplay-1.1.13-production.apk` and `autplay-server-v1.1.13.docker.tar.gz`.
For `v1.1.12`, upload exactly
`autplay-1.1.12-production.apk` and `autplay-server-v1.1.12.docker.tar.gz`.
The corresponding `v1.1.11` downloads remain
`autplay-1.1.11-production.apk` and `autplay-server-v1.1.11.docker.tar.gz`.
On hosts running shared acquisition, include the [acquisition agent, launcher and image
in the same rollout](SHARED_ACQUISITION.md#перед-обновлением). Build them from the same
source revision as Sona. The operator bundle stays private and is not a third release asset.
Before publication, verify that the default branch contains the matching two-file rule in
[`scripts/github_release.py`](../../scripts/github_release.py). The
[release download check](../../.github/workflows/release-downloads.yml) reads that branch
on publication and edits.
GitHub supplies the ZIP and tar.gz source archives from the version tag. The publisher labels the
server download and links it separately in the release notes.

1. Complete the existing signing, audit and target acceptance steps. Keep manifests, checksums,
   dependency reports, verification JSON, logs and audit ZIPs in the release evidence directory
   or the CI artifacts.
2. Create the draft with its user-facing notes and the exact approved source commit. For the Android
   update dialog, include a `## Что нового` or `## What's new` section with up to three short
   bullets that describe the changes most useful to listeners. List fixes in a separate
   `## Исправления` section. Check links and screenshots against the revision containing
   the published documentation. Keep the tag on the approved source commit. Push the version tag before
   publishing and pass the explicit paths to the verified packages. The command below uses the
   Android and Sona release set. Include the DMG path for versions released on macOS.

   ```sh
   gh release create "$tag" --draft --verify-tag --target "$source_commit" --notes-file "$notes"
   uv run --frozen python scripts/github_release.py publish "$tag" --source-commit "$source_commit" \
     "$android_apk" "$server_package"
   ```

3. The publisher checks the remote tag, the complete draft asset list and the uploaded SHA-256
   digests before making the draft public. An unexpected attachment stops publication. Remove it
   from the draft and rerun the same command. An interrupted upload can be retried with the
   same files. For an approved prerelease, mark the draft with `--prerelease` and supply the
   signed installers and server distribution selected for that release.
4. Use `uv run --frozen python scripts/github_release.py check "$tag"` for a read-only check.
   GitHub Actions runs the same check on release publication and edits. An administrator can
   also run it after changing attachments through the GitHub UI.

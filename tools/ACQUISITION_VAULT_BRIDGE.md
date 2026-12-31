# Completed downloads to the personal Vault

`acquisition_vault_bridge.py` is a privileged **local operator** process. It publishes completed
acquisition receipts through the existing import, identity-review, resumable-upload and fenced
Vault ingestion services. It opens no network listener and creates no bearer credentials.

Run it in the matching CPU server runtime with the normal API settings/secret-file configuration,
read-only mounts for acquisition roots, the existing writable Vault volume, and a private writable
checkpoint directory. The service account needs read access to receipt/audio files and write access
to its Vault and checkpoint directories. Do not expose download directories through a web server.

```text
python acquisition_vault_bridge.py --root /music --state /checkpoints --owner OWNER_UUID --provision-device
```

For [personal new releases](../docs/operations/ARTIST_RELEASES.md), append
`--personal-releases vault` to the owner's existing continuous bridge command.
`--personal-releases metadata` refreshes the same catalogues without queueing audio.
The default is `off`. The bridge does not install a client or schedule a phone download.
Keep each owner's checkpoint directory private and separate. The optional Jamendo ID
must be readable by the bridge itself as well as by the API.

Android playlist imports enqueue catalog requests after the recipient syncs the playlist.
Confirmed external playlist and favorites imports queue one request per named track as part of
saving the collection. A track shared by multiple imports for the same account has one request.
This work uses the playlist lane, which runs before daily popular-release downloads.
The continuous bridge processes these requests in one background lane when Internet music
and the shared server catalog are enabled. The bridge uses the configured Internet music
provider, including its runtime and token provider, and stages pending audio under
`--state/playlist-audio`. Imported entries and likes belong to the recipient. Up to five
additional catalog tracks per artist use the existing verified operator publication path.

Repeat `--root` for additional explicitly selected roots. Each completed item must have
`tracks/<key>/receipt.json` and the receipt's `<provider>/<filename>` beneath that directory.
Receipts must contain the full SHA-256, exact byte length, positive duration and declared metadata.
The first run explicitly provisions one deterministic owner device; revoking that device stops
publication. Use a process supervisor with restart-on-failure and preserve the checkpoint volume.
The provisioned device is represented by the narrow `LOCAL_BRIDGE` authority introduced in
`0060_local_bridge_authority`. It creates no `account.user_session`, cannot authorize playback or
download, and is accepted only for an owned `UPLOAD_INTENT`. Every chunk consumes the measured
transfer budget, runs in the retained Vault child, commits only after current account/device/grant
revalidation, and releases its permit after exact child-exit acknowledgement.

The process:

1. Checks receipt containment, file stability and full content hash.
2. Imports exact metadata and creates a distinct recording through the existing explicit review
   command. Similar titles/artists never silently merge recordings.
3. Uploads with stable replay keys through the ordinary quota, retained-process and commit-guard
   path; the CPU workers then perform normal media validation and ingestion.
4. Selects the upload's verified audio variant only when no canonical choice exists.
5. Confirms owner-scoped playback resolution, then publishes `VAULT` availability and catalog sync
   events in the same library transaction.

PostgreSQL owns jobs, upload offsets, identity and library state. Checkpoints cache their IDs and
are atomically persisted; re-execution after a process failure replays existing operations.
One advisory file lock prevents two publishers sharing a checkpoint directory. Eight bounded I/O
threads process independent identities, and new completions take priority over archive backfill.
Completed identities are checkpointed immediately, without waiting for unrelated uploads. Pending
worker results are checked again after one second; new receipts are scanned every two seconds.
Workers may run independently using the existing PostgreSQL lease/fencing implementation.

`status.json` reports receipt/state counts, invalid receipts, scan timing and in-flight work. `NEEDS_REVIEW`
keeps a stable error code without publishing unverified audio. In particular, equal file hashes with
different declared recording identities must not be forcibly merged or have their checkpoints
deleted to suppress an identity conflict. Check owner-scoped existing playback and review the
identity evidence first. Interrupted uploads resume at the server's offset.

The Android app binds its existing device journal before syncing and refreshes through WorkManager
every five seconds while in the foreground. Background operation remains governed by Android's
WorkManager constraints. Actual time from file completion to playback also includes server media
verification; the app does not advertise a file as ready before that verification succeeds.

Validation covers real PostgreSQL/filesystem publication, replay after each command, immutable-byte
tampering, malformed receipt isolation, fresh-arrival priority during backfill, zero fabricated
user sessions, `LOCAL_BRIDGE`-only admissions, exact permit/execution cleanup and device revocation.
Use the normal disposable PostgreSQL fixture for
`server/tests/postgresql/test_acquisition_bridge.py`.

## Retiring a queue copy after publication

`tools/acquisition_vault_handoff.py` is a separate operator process. It leaves the
bridge's read-only acquisition mounts unchanged. Use the same version of the API,
bridge, operator, host agent and queue worker. Stop older workers before enabling
retirement. An older queue cannot understand a receipt without its audio.

Run the operator in the server Python environment with `server/src` and
`tools/local_music_acquisition/src` on `PYTHONPATH`, the existing API settings and
the owner's bridge checkpoints. Vault and checkpoints need read access only.
Use a private, persistent, empty index directory per owner, outside all other roots.
Only the operator can write it. The agent and worker must be able to read it.
Keep the index in backups. It contains receipt metadata and no audio.

1. Review candidates with the default report. No audio, index, checkpoints or
   database rows are changed. Each `--root` is an explicit queue output directory.
   The flat legacy directory is unsupported. Avoid parallel scans.

   ```sh
   python tools/acquisition_vault_handoff.py --root /music --state /checkpoints \
     --owner "$OWNER_UUID" --index /published --include-existing
   ```

2. Use `--index-only` to initialize the index and register valid publications
   while keeping all audio. Add `--include-existing` for pre-upgrade receipts
   only after reviewing the report. An older bridge may need to finish its
   metadata handoff before a receipt qualifies. Do not edit its checkpoints.
3. Configure the agent environment with `ACQUISITION_VAULT_INDEX` set to the
   absolute host path of this index and `ACQUISITION_VAULT_OWNER` set to the
   canonical owner UUID. The launcher binds just the index read-only. Keep
   one shared output for jobs that could overlap before publication.
4. Once reuse has been verified, `--apply --watch` checks new managed receipts
   every minute and releases eligible queue audio after the active queue yields
   its lock. An ordinary invocation without `--apply` never removes audio.
   Keep `--include-existing` out of the continuous command. An explicit one-off
   migration can use it with `--apply` after separate review. Keep a backup.

The operator requires a regular single-link file, the correct queue key, exact
source signature and SHA-256, published checkpoint, scheduled matching metadata,
active owner and bridge device, matching committed or reused upload, current
owner playback resolution to that upload and independent verification of the
stored Vault object. For an identical recording the bridge skips metadata and
upload work. The operator then requires a fresh, unique match in the owner's
canonical library by identity, duration and exact digest. Upgrades must pass
this match as well. A rejected alternative (`kept`) stays in staging.
The operator checks for changes under the queue lock before release.
Any conflict, missing evidence, policy hold or failed check keeps the source.
The index is flushed before `receipt.json` becomes `stored.json`. Only the
specific audio file can then be removed. Attribution and other files remain.
A restart between those steps repeats verification before finishing the release.

The queue reuses only the same normalized request key, including edition and
catalogue constraints. A local marker alone cannot authorize reuse. `downloaded`
remains the compatible job status with `stored_in_vault` on reconciled jobs.
Queue verification checks the receipt against the owner index for retired files.
The catalog separately checks live playback and reports missing or conflicting
publications for review without requesting a replacement from a provider.
If the index is lost, stop the worker and restore it from backup. Never replace
it with an empty directory or delete the retained markers.

To pause retirement, stop only the handoff process. Leave the read-only index
available to all queues. Switching back to a pre-upgrade worker requires
restoring its audio and original receipts first.


### Automatic handoff on Sona

The host runs `autplay-vault-handoff.service` separately from the bridge.
The web queue mounts its owner's publication index read-only and writes
`vault_handoff_owner` into new receipts. Only the eight bridge output roots
listed in `acquisition_vault_sona.py` and the unit are enrolled. Standalone
playlist jobs, pre-enrollment files and unmarked receipts stay outside the
policy. Do not run a second handoff process against the same queues.

The service checks for changes about every 30 seconds. A queue holding
`.acquisition.lock` retains its files until it releases the lock. A reader
detected by `fuser`, an uncertain result or a failed verification defers the
operation. The service compares the source and local Vault object against
the receipt, confirms the exact published upload and owner playback in a
read-only transaction, then writes the index and a private recovery record.
Only the matching download and its empty provider directory can be removed.
A retained `stored.json` lets the worker reuse the verified publication.

For Sona's older bridge, only the exact 11-field published checkpoint
without metadata fields qualifies for the compatibility path. Any metadata
field requires a matching scheduled metadata digest. The generic operator
continues to require that digest for every release.

Check `systemctl is-active autplay-vault-handoff.service` and the timestamp
and counters in `/run/autplay-vault-handoff/status.json`. The released count
covers the current process lifetime. Back up `published`, `backup/automatic`
and `/etc/autplay-vault-handoff.json` with the original migration receipts.
The private configuration pins the owner, enrollment time and hashes of
the deployed worker, launcher and publication modules. A mismatch suspends
retirement. Revalidate the queue and replay a test receipt before updating
those hashes. Preserve the enrollment time across upgrades.

## Music Preservation Watcher

Use the [Watcher acceptance criteria](../docs/development/MUSIC_PRESERVATION_PLAN.md),
[connection and restore guide](../docs/development/PRESERVATION_REGISTRY.md) and
[2.1 search settings](../docs/development/PRESERVATION_SEARCH.md).
Deploy the matching API and bridge with migrations through `0107_preservation_copy`.
Provider search is opt-in. The bridge can compare uploads in an authorized
local catalogue without sending queries. A ranked candidate never supplies
a grant, changes the archive edition or queues a download.
The bridge needs the same private Vault root as Sona, plus ffmpeg and ffprobe
on its executable search path for local archive imports.

The long-running bridge checks the owner's registry for changes every minute.
A full scan is due on first launch and seven days after the previous full pass.
Admin Web can request a full run or retry one source. Automatic retries after
1, 5 and 30 minutes leave the last complete snapshot intact. PostgreSQL retains
the original run history and the evidence for each version.

Start with `report` in `<bridge --state>/preservation/mode.txt` (the default).
The scanner records findings in PostgreSQL without importing media. The
continuous bridge checks the existing Vault layout and never creates missing
directories at startup. A metadata-only installation may mount that Vault
read-only. Keep the private checkpoint directory writable. The Watcher mode
only controls preservation. Ordinary receipts, playlist imports and other
upload jobs still require a writable Vault when active.

Compare the read-only [inventory](../docs/development/PRESERVATION_INVENTORY.md)
to the trusted owner export. Make sure the Vault is writable before switching
to `enabled` for the intended selection. The same Watcher rechecks the mode
before importing and continues to verify stored bytes against SHA-256.
Enabling also retains existing validated uploads from this owner's devices.
The local worker runs independently of internet music and public catalog settings.
Set `paused` to stop claims and enqueueing while keeping retained objects,
decisions, history and manual checks. Let in-flight work finish its current
safe step and verify the worker is disabled in Admin Web. Do not downgrade
a populated archive or delete the registry to pause it.

The bundled registry, MusicBrainz withdrawn-release catalogue, Guardian music feed and
US iTunes edition lookups work without credentials. Additional curated sources live under
`<bridge --state>/preservation/feeds/*.json`. Each file contains an array of observations
or an object with a `url` pointing to an HTTPS JSON array. Use a stable `event` across
sources and revisions. Records carry `kind` (track, album, catalog or lead), `artist`,
`title`, `version`, `scope`, `date` (ISO date or empty), `reason`, `url`, `confidence`
(review or confirmed) and `status` (reported, historical, active, restored or retracted).
A source can include `original_sha256` to check an identified edition in Vault.

The legacy provider path requires internet music to be enabled.
Supply existing acquisition rights in the bridge-owned
`<bridge --state>/preservation/originals.json`. A licensing system can maintain this
file by atomic rename. Its keys are event IDs. Each entry identifies the original with
the same artist, title and version as the case, SHA-256 of the downloadable file,
duration in milliseconds and the existing provider's candidate ID. Set `allow_vault`
for an acquisition and storage grant and supply its `rights_url` and timezone-aware
`expires_at`. News reports and community feeds cannot issue grants. The worker
rechecks the grant on use and verifies the file digest and source tags before ingest.
Queued jobs have priority 1. An album or catalogue can list its original recordings in
a `tracks` array. Each item supplies its own stable `event`, `artist`, `title`, `version`
and optional `original_sha256`. The watcher checks and acquires those tracks individually
using their own grants. A retracted collection or a removed track stops pending acquisitions.
A collection without an identified track list and unconfirmed reports remain informational.

### Watcher 2.2 historical publication receipts

Run the backfill with the API's Python environment and database settings. Put
`server/src` and `tools/local_music_acquisition/src` on `PYTHONPATH`. Use the
same owner UUID, private handoff index and bridge checkpoint directory as above.
Mount both directories read-only. The command consults the configured PostgreSQL
database and local index only. It never requests provider data or opens audio files.

Start with a report. This runs each lookup in a read-only transaction and prints
only aggregate counts.

```sh
python tools/acquisition_preservation_backfill.py --owner "$OWNER_UUID" \
  --index /published --state /checkpoints
```

Each indexed receipt must match its owner, track key and receipt checksum.
The lookup uses the exact file SHA-256 and size to find that owner's verified
bridge upload, even if a different variant now plays. A valid YouTube video ID
or numeric SoundCloud track ID must come from matching source metadata. Search
hits and titles cannot fill a missing ID. A saved ID alone cannot establish
which publication appeared first.

Each receipt contributes to one bucket. `ready` means both a publication ID and
a full Chromaprint fingerprint are available. `missing_id` takes precedence
when both are absent. `missing_print` means only the full fingerprint is absent.
`unsupported` counts other providers, `invalid` counts rejected index entries
and `unverified` counts receipts without a verified owner upload.

To save the available evidence after reviewing the counts, the archive must
already be `enabled` in `/checkpoints/preservation/mode.txt`.

```sh
python tools/acquisition_preservation_backfill.py --owner "$OWNER_UUID" \
  --index /published --state /checkpoints --apply
```

Each receipt commits separately. Repeating the command after an interruption
is safe. Previously saved associations with no new evidence count as `unchanged`.
Invalid entries produce a nonzero exit status even when other entries succeed.

# Shared test fixtures

Use bounded synthetic inputs in this directory. Keep real accounts, tokens,
device identities, playlists and recordings out of fixture files.

| Area | Starting point |
| --- | --- |
| Synchronization | [Sync vectors](sync/v1/README.md) include duplicate events, cursor handling and listening history. |
| Portable accounts | [Record examples](portable-account/v1/record-contract-cases.json) and [Moments](portable-account/v1/moment-record-cases.json) cover the portable data format. |
| Pairing and access | The [pairing manifest](profile-pairing/v1/artifact-manifest.json) and [registration manifest](public-access/v1/artifact-manifest.json) pin the approved contract files. |
| Discovery and recommendations | [Discovery scenarios](discovery/v1/scenario-vectors.json) and [recommendation scenarios](recommendations/v1/scenario-vectors.json) describe expected contract behavior. |

Run `uv run --frozen pytest tests/contract` from the repository root. For 1.1.12
the [Voice example](../../scripts/qa/fixtures/voice_wait.json) lives with its
[offline analysis tool](../../scripts/qa/voice_wait.py). See the
[acceptance guide](../e2e/README.md) for checks requiring a device or a server.

# PostgreSQL migrations for Sona

The single Alembic head is [`0107_preservation_copy`](versions/0107_preservation_copy.py).
It follows [`0106_preservation_origin`](versions/0106_preservation_origin.py),
[`0105_preservation_archive`](versions/0105_preservation_archive.py),
[`0104_preservation_monitor`](versions/0104_preservation_monitor.py) and
[`0103_admin_access`](versions/0103_admin_access.py).
The [readiness probe](../src/autplay/adapters/postgresql/readiness.py) checks the
full revision ID. Use full IDs when inspecting the chain because two earlier
revisions share the `0098` prefix.

## Rehearsing the upgrade

Follow the [1.1.13 → 1.1.14 upgrade procedure](../../docs/operations/CI_RELEASE.md#upgrade-1114).
Verify an [isolated restore](../../docs/operations/BACKUP_RESTORE.md#isolated-restore)
of PostgreSQL and Vault before changing a persistent installation. Stop writers
and record the account, queue, receipt and Vault state on the rehearsal copy.

From the repository root, point `AUTPLAY_DATABASE_URL_FILE` at the private
connection file for the isolated database. Leave `AUTPLAY_DATABASE_URL` and
`AUTPLAY_TEST_DATABASE_URL` unset. Inspect the chain and the target before upgrading.

```sh
uv run --project server --frozen alembic -c server/alembic.ini heads
uv run --project server --frozen alembic -c server/alembic.ini current
```

Confirm the starting revision on the isolated copy. Sona 1.1.9 uses
[`0099_portable_kinds`](versions/0099_portable_kinds.py). Sona 1.1.10, 1.1.11 and
the original 1.1.12 tag use [`0100_diagnostic_history`](versions/0100_diagnostic_history.py).
The first Admin Web build with administrative deletion uses [`0101_admin_deletion`](versions/0101_admin_deletion.py).
The first build with Vault integrity jobs uses `0102_vault_integrity`.

Sona 1.1.13 uses `0103_admin_access`. From that revision, use the 1.1.14
checkout to apply 0104 through 0107 in order. Watcher 2.0 uses 0105,
2.1 uses 0106 and 2.2 uses 0107. Skip the upgrade only if `0107_preservation_copy` is
already the sole revision. Keep writers stopped and investigate any unknown
or multiple heads.

```sh
uv run --project server --frozen alembic -c server/alembic.ini upgrade 0107_preservation_copy
uv run --project server --frozen alembic -c server/alembic.ini current
```

Confirm the single `0107_preservation_copy` head. Compare accounts, queues,
receipts and Vault objects with the recorded baseline. Verify that existing
versions, search results and grants remain intact. When applying 0107 for
the first time, check that `discovery.preservation_copy` is empty before the
bridge starts. Migration 0107 never infers publication IDs or full fingerprints
from previous search results or short fingerprints. Configure
[metadata search](../../docs/development/PRESERVATION_SEARCH.md) separately.
Set the archive mode to `paused` to suspend work while preserving the schema.
Downgrades refuse to discard snapshots, cached results and fingerprint history.

## Checks by revision

Revision 0100 stores aggregated observations in `audit.diagnostic_minute`
and short-lived delivery receipts in `audit.diagnostic_batch`.
Both start empty only on the fresh 0099 → 0100 migration.
After starting the matching API, check
[connection history](../../docs/operations/OBSERVABILITY.md#connection-history-in-1110)
with and without the Android version header.

Revision 0101 records the previous account status only for `admin-v1` deletion
requests. Verify that existing device requests retain their original evidence
and that the owner can cancel an administrative request before the 720-hour
deadline. Cancellation requires a fresh web decision by the active owner.
The same private purge process applies after the deadline.

Revision 0102 adds `INTEGRITY` to the existing `vault.provider_maintenance` slot.
Verify that earlier reservations and exit evidence are unchanged. A new
reservation requires a live `vault.integrity` job lease for an active owner.
The existing internal I/O budget still applies. Cancelling a job does not
release a running child process's slot until its exit is confirmed.

Revision 0103 adds two nullable SHA-256 digests to `account.web_passkey`.
Check that both fields are empty on existing keys immediately after applying
0103. Preserve any digests recorded since then when upgrading to 0107.
The relying party ID identifies the registration domain. A
successful passkey sign-in records the verified HTTPS origin and login time.
Verify each device separately on the intended domain. Keep the local CLI
available during the test.

Revision 0107 keys each copy by owner, service, publication ID and file SHA-256.
An empty publication ID preserves a gap in a legacy receipt. A missing full
Chromaprint leaves both the payload and its timestamp empty. Downgrade to 0106
refuses to discard any copy evidence, including incomplete rows.

Downgrade to 0102 is blocked once any key has either digest, even after
revocation. To roll back a domain change, restore the previous private
address and matching configuration while keeping the current schema.
Downgrade to 0101 refuses to abandon unfinished integrity jobs or discard
any integrity reservation, including closed ones. Preserve the evidence and
use a forward fix once an integrity reservation has been recorded.
Downgrade to 0100 refuses to discard any retained administrative decision,
including cancelled requests. Downgrading 0100 drops both diagnostic tables.
A 1.1.9 image requires 0099.
Follow the recovery procedure for the actual schema and retained data. Never downgrade a live
database to make an older worker start.

## Maintaining the chain

The original `0001`–`0010` revisions use the immutable
[reference SQL](reference_v1.sql). Keep this input intact. Review generated DDL
against the physical contract and use the [migration](../tests/postgresql/test_migrations.py)
and [catalog inventory](../tests/postgresql/test_inventory.py) tests to cover
functions, triggers, extensions, constraints, privileges and expression indexes.
Check the SHA-256 of the reference SQL before execution. Earlier migrations must
remain independent of later revisions and the mutable design copy. Downgrades
must never use `CASCADE`. A destructive production change requires its own
expand, backfill and verification plan and explicit operator approval.

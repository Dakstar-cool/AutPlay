# PostgreSQL migrations for Sona 1.1.12

The single Alembic head is [`0100_diagnostic_history`](versions/0100_diagnostic_history.py).
It follows [`0099_portable_kinds`](versions/0099_portable_kinds.py) from Sona 1.1.9.
The [readiness probe](../src/autplay/adapters/postgresql/readiness.py) checks the
full revision ID. Use full IDs when inspecting the chain because two earlier
revisions share the `0098` prefix.

## Rehearsing the upgrade

Follow the [upgrade procedure for Sona 1.1.12](../../docs/operations/CI_RELEASE.md#upgrade-1112).
Verify an [isolated restore](../../docs/operations/BACKUP_RESTORE.md#isolated-restore)
of PostgreSQL and Vault before changing a persistent installation. Stop writers
and record the account, queue and Vault state on the rehearsal copy.

From the repository root, point `AUTPLAY_DATABASE_URL_FILE` at the private
connection file for the isolated database. Leave `AUTPLAY_DATABASE_URL` and
`AUTPLAY_TEST_DATABASE_URL` unset. Inspect the chain and the target before upgrading.

```sh
uv run --project server --frozen alembic -c server/alembic.ini heads
uv run --project server --frozen alembic -c server/alembic.ini current
```

For a 1.1.10 or 1.1.11 installation already on `0100_diagnostic_history`, verify the
existing tables and preserve their rows. No further migration is required.

For the 1.1.9 rehearsal, confirm `0099_portable_kinds` and run the following
against that same isolated copy with writers still stopped.

```sh
uv run --project server --frozen alembic -c server/alembic.ini upgrade 0100_diagnostic_history
uv run --project server --frozen alembic -c server/alembic.ini current
```

Check the new tables before starting the API. `audit.diagnostic_minute` holds
aggregated observations and `audit.diagnostic_batch` holds short-lived delivery
receipts. Both start empty only on the fresh 0099 → 0100 migration. Compare
account, queue and Vault state with the recorded baseline. After starting the matching API, check
[connection history](../../docs/operations/OBSERVABILITY.md#connection-history-in-1110)
with and without the Android version header.

Downgrading this revision drops both tables. A 1.1.9 image requires 0099.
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

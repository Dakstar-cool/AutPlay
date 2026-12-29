# Sync golden vectors v1

These bounded, non-personal JSON vectors express protocol semantics rather than
a sync engine implementation. `valid-cases.json` contains machine-readable
expected outcomes for duplicate/reorder/gap/conflict/tombstone/cursor/bootstrap,
unknown-value, size-limit, reset, and P00-D006/R1 cases. `invalid-cases.json`
contains schema rejection examples. `schema-examples.json` proves one valid
language-neutral instance for every public response/request schema beyond the
standalone client-event example embedded in push.

`user-interaction-*.json` freezes canonical logical listening,
actual-impression and direct-feedback validation, attribution, semantic
rejection and RFC 8785 hash outcomes. P07-P09 implementations consume these
cases; P11 preserves the request/rank/recording contract when candidate
generators change.

## Verifying 1.1.10 behavior

Run `uv run --frozen pytest tests/contract/test_sync_contract_v1.py` from
the repository root to check the wire examples. The
[PostgreSQL sync test](../../../../server/tests/postgresql/test_sync_runtime.py)
separately checks how Sona interprets a listening event after sync and after
a duplicate push. It distinguishes total plays, deliberate listens and
recommendation plays in a schema 11 snapshot. See the
[history rules](../../../../docs/operations/SONA_OWNER_RECOMMENDATIONS.md#personal-wave-in-1110).

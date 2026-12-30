# AutPlay OpenAPI contracts

The [v1 documents](v1/) describe individual HTTP operations. Check the handler
and its tests for deployment settings, feature flags and implementation status.

## Deferred logout

AutPlay 1.1.12 supports [`POST /api/v1/account/sessions/deferred-logout`](v1/autplay-deferred-logout.openapi.json).
When the previous Sona server is unavailable, Android can keep a signed request
for later delivery. The session may remain active until Sona confirms the operation.
A new login starts a separate session family.

- Send the same [signed envelope](../deferred-logout/v1/deferred-logout.schema.json)
  on retry after a lost response. Sona returns the same terminal receipt.
- Keep the request within 2,048 bytes. The endpoint rejects `Authorization` headers.
  It verifies the account and device signatures on the request.
- Treat the envelope as sensitive. Keep it out of logs, diagnostics and screenshots.

See the [HTTP tests](../../server/tests/runtime/test_deferred_logout.py) and
[session-family tests](../../server/tests/postgresql/test_portable_deferred_logout.py).

## Other boundaries

| Area | Contract and implementation |
| --- | --- |
| Pairing | The [M5A proposal](v1/autplay-profile-pairing.openapi.json) retains its original draft status. See the [current routes](../../server/src/autplay/entrypoints/profile_pairing_http.py) and [pairing checks](../../tests/e2e/README.md). |
| Account access | [Registration by invitation](v1/autplay-public-access.openapi.json), [adding a device](v1/autplay-self-device-pairing.openapi.json), [recovery](v1/autplay-account-recovery.openapi.json) and [deletion](v1/autplay-account-deletion.openapi.json) use separate requests. |
| Sync | [Device binding and sync](v1/autplay-sync.openapi.json) use opaque cursors. Use the returned cursor as supplied. Only `server_sequence` establishes the order of returned events. |
| Wave | The [room API](v1/autplay-wave.openapi.json) covers shared playback, account membership and guest access. See the [room guide](../../docs/development/WAVE_ROOMS.md). |

Run `uv run --frozen pytest tests/contract` from the repository root for the
versioned contract tests. The deferred logout tests above exercise the server separately.

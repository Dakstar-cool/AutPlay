# Public access contracts

The [invitation API](../openapi/v1/autplay-public-access.openapi.json) and
[v1 schemas](v1/) describe account creation by invitation. The
[artifact manifest](../../tests/fixtures/public-access/v1/artifact-manifest.json)
records the `IMPLEMENTED_PA2` contract and its examples.

Choose the document that matches the action on the phone.

- To create an account, use an [account invitation](v1/account-invitation-document.schema.json).
- To add a device to an existing account, use [self-pairing](../openapi/v1/autplay-self-device-pairing.openapi.json)
  or the [profile pairing flow](../openapi/README.md#other-boundaries).
- To join a shared listening room as a guest, use a [room invitation](../../docs/development/WAVE_ROOMS.md).
- To close an existing session on an unavailable previous server, Android
  1.1.11 uses a [deferred logout request](../openapi/README.md#deferred-logout).

An account invitation is a secret application document. Keep it out of HTTP
paths, queries, URL fragments, the clipboard, logs, diagnostics, screenshots
and exports.

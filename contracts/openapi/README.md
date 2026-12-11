# AutPlay OpenAPI contracts

The [Wave API](v1/autplay-wave.openapi.json) describes room playback, account membership and the separate guest capability. AutPlay 1.1.6 adds room-scoped profile thumbnails for signed-in members. The [room guide](../../docs/development/WAVE_ROOMS.md) covers sharing, removal and acceptance tests.

`v1/autplay-profile-pairing.openapi.json` is the Product M5A proposal and is explicitly
`DRAFT_NOT_IMPLEMENTED`; it does not imply an available route before M5B evidence.

`v1/autplay-sync.openapi.json` is the versioned OpenAPI 3.1 source for the
authenticated device binding and sync boundary.  Cursor values are opaque
strings: the explicit `server_sequence` inside a returned event is ordered,
but clients must never derive, parse, or construct cursors from it.

This file is a static language-neutral contract. P04 does not mount these
operations in the P03 FastAPI process. `openapi-spec-validator==0.9.0` validates
the document inside `uv run --frozen pytest tests/contract`.

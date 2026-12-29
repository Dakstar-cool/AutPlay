# Release discovery contracts

`v1/` contains the accepted Post-MVP A1A provider-neutral application/Web contract and the additive
A1C automation policy. Contract artifacts do not activate automation: the A1C operator gate remains
false by default and owner policy is separately required.

`v1/automation-command.schema.json` is the strict executable schema for A1C policy, run-now,
select, retry, and ignore mutations. Its owner-derived `operation_id` namespace is shared across
all A1C actions for one owner; divergent reuse fails with `operation_conflict`.

The schemas deliberately omit owner input. Runtime derives owner from the authenticated Web actor
and revalidates it at every application and worker boundary.

## Personal releases in 1.1.11

The [personal release watcher](../../docs/operations/ARTIST_RELEASES.md)
runs in the continuous Vault bridge when the owner enables it. It checks
subscriptions and artists with at least one hour of listening history.
The `metadata` setting refreshes the feed. The `vault` setting can also
submit eligible recordings to the [owner's shared queue](../../docs/operations/SHARED_ACQUISITION.md).
A release appears on Android Home only when the current profile has access to
at least one of its recordings in Vault. Showing a release starts no download
on the phone.

Keep the watcher settings separate from the A1C automation policy above.
A catalogue match alone grants no permission to fetch audio.

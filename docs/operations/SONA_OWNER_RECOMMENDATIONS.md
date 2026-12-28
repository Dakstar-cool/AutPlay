# Owner-verified recommendation policy v2

The catalogue's `PROVISIONAL` identity is intentional: explicit owner upload creates a resolved
user-track reference, not a globally reconciled Recording. Do not bulk-promote these identities.
P11 v1 required ACTIVE and offline LOCAL, which excluded this catalogue entirely.

`cpu-baseline:2` accepts PROVISIONAL only with an owned resolved reference, its current applied
USER review (CREATE_RECORDING or ACCEPT, bound to this owner/reference/Recording), and a canonical
VALID audio variant. Audio must satisfy the existing playback authority: an active owned library
entry, no Recording redirect, COMMITTED object and AVAILABLE, verified LOCAL_FILESYSTEM replica.
Historical owner uploads need not have an acquisition record; playback uses the library ACL.
Dislikes, exclusion, missing audio, foreign ownership and merged/deprecated identity still fail closed.

Offline packs can rank such owned VAULT tracks. They do not claim that the device has downloaded
them: Android's existing localCandidates/baseOrder/rerank intersects the pack with local availability.
The public RAW_JSON pack remains version 1. No Android protocol change or identity migration is needed.

The input document is schema 2, with a declared 1024-track selection bound and the existing stable
most-recent ordering. This is the complete frozen candidate universe for Sona, not an adapter-time
truncation. Owner decision and audio variant IDs are frozen into the snapshot and respective hashes.
V1 pipeline manifests, 5000-track snapshots and replay remain readable with their original rules.
The native dataset adapter verifies either version, including original ranking replay.

2026-11-11 read-only production comparison: v1 selected 5000, admitted 0, returned 0; v2 selected
1024, admitted 1015, returned 25 on recommendations, home and offline_pack. Nine candidates lacked
verified canonical audio. SQL times were 0.315 s and 0.262 s in this observation, not a load benchmark.
Production data and identity statuses were not changed by that comparison.

This resolves candidate eligibility only. Old source-provenance gaps remain quarantined, and real
recommended impressions/finalized listens plus real audio embeddings are still necessary for training.

## Short-term interest from Favorites

Android records `playback_source=FAVORITES_MANUAL` on the finalized listening event for the track
selected in Favorites. Replays and automatic transitions keep the ordinary library source.
Connected `cpu-baseline:4` requests use the latest qualifying start in the owner's history. The
score addition falls linearly from 0.30 to 0.15 at 24 hours, then to zero at 72 hours. The input
snapshot freezes the age for replay. Offline packs retain their regular ranking.

## Artist coverage after a bulk import

AutPlay 1.1.7 pairs input snapshot schema 6 with the existing `cpu-baseline:5`
pipeline. The snapshot still contains at most 1024 recordings. For connected
requests, recent qualifying Favorites plays take priority. Within the remaining
space, selection reserves up to one page (100 recordings) for different artists,
then fills the snapshot by addition time with recording ID as the tie-breaker.
Offline capture uses the same reserve without the short-term Favorites signal.
The existing starter-artist pass can still reorder and trim the selection.

The reserve takes the newest eligible recording per credit. For complete credits,
it groups candidates by the first artist ID. A credit with an unconfirmed member
keeps its own credit ID, so it cannot displace the lead artist's solo entry in
that step. Credits without members use the normalized name when known and the
credit ID otherwise.

The reserve checks up to 200 representatives using the ranker's rules for duos.
Two billing orders of an exclusive duo share one slot. This requires at least
two distinct release groups and no independent billing in the catalog.
An independent solo recording can rule out a duo even outside the owner's
library. Other collaborations keep the first artist as the representative.
A continuation skips queued recordings when assigning reserve slots. They can
still carry history in ordinary slots and remain excluded from the final results.

The database checks audio evidence for up to 1124 candidates before trimming
to 1024. The extra 100 slots cover the reserve. An offline request drops the
priority of a reserved VAULT recording unless the owner has a matching review
and verified audio. The mandatory owner, identity, availability and exclusion
checks still run in the pipeline. A full page of playable results depends on
the eligible tracks.

The ranker, repeat caps and public pack format are unchanged. Retained requests
replay with their original snapshot and manifest. The 1.1.6 snapshot reader
recognizes schemas 1–5. After a server rollback it treats schema 6 input as
unavailable for algorithmic replay. Exact replay of the retained result still
works. Keep the matching 1.1.7 reader for recomputation and leave the stored
schema and hash intact. Migration `0090_track_liked_at` also refuses a
downgrade once like dates are present. Preserve the current database and
use a verified pre-upgrade backup if a return to 1.1.6 is required. Run
[`test_recommendation_runtime.py`](../../server/tests/postgresql/test_recommendation_runtime.py)
for the 1024-recording import, continuation and replay across versions, and
[`test_recommendation_owner_policy.py`](../../server/tests/postgresql/test_recommendation_owner_policy.py)
for the verified owner upload and loss of availability.

## Local checks for Sona training input

Run this from the repository root with the locked server environment. The tests use generated
accounts, captures and listening events.

```powershell
uv run --project server --frozen python -m pytest -q -c server/pyproject.toml server/tests/test_sona_native_dataset.py server/tests/test_sona_source_preflight.py server/tests/test_sona_source_planning.py
```

The native dataset adapter v2 requires the entire seven-day label window to end before both
the database observation time and the next split boundary, if present. The final millisecond
still accepts labels. An unfinished window counts as `OPEN_LABEL_WINDOW` and a window crossing
the split counts as `PURGED_LABEL_WINDOW`. A private listen cannot become a label or a history
token for a later example. Audit retains the underlying facts under the existing retention policy.
The adapter version distinguishes these derived examples without modifying the original captures.

The fixtures check both time boundaries, the signed Android seed in a schema 6 capture, and the
link between an impression and a finalized listen. Structural validity alone grants no permission
to train. Current consent, source approval and execution checks still apply.

## Weekly native capture audit

Use the read-only `autplay.entrypoints.sona_native_dataset` audit with the same
`--train-end`, `--validation-end` and approved `--excluded-events-file` for both
observations. Retain the timestamped counts locally. Check the current consent ledger
before each comparison. Never edit a stored capture to make it pass.

- Compare `stored_capture_count`, `capture_count` and `capture_decode_rejections` first.
  Consent failures precede payload access. For approved rows, `capture_decode_diagnostics`
  groups failures by snapshot version, stage, field and reason. Unknown versions and
  malformed JSON use the fixed label `unknown`.
- Compare `unique_listening_events`, `unique_listening_gaps` and `unique_excluded_listens`
  separately. They count distinct owner/event pairs in decoded captures only.
  One excluded outcome can invalidate several histories. Rejection reasons overlap.
- For preference events with unproven provenance, `unique_preference_gaps` counts
  distinct owner/event pairs and `preference_gap_captures` counts affected requests.
  `preference_gap_occurrences` counts each appearance in a decoded snapshot.
  `preference_gap_occurrences_without_binding` is the subset with no frozen
  binding object. Its presence alone cannot establish validity. Never fill gaps
  from a current library. Treat fields missing in older reports as unknown.
- Record changes in the cohort, retention and exclusions alongside the count differences.
  An aggregate change cannot prove an individual repair. Check original events within
  the authorized environment. The audit never starts training.

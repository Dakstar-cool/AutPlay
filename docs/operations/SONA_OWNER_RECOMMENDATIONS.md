# Owner-verified recommendation policy v2

## Unfamiliar tracks in My Wave

The Android **Unfamiliar** chip starts a fresh online My Wave session. It sends
`unfamiliar_only: true` to `POST /recommendations` with `GENERAL` context and
requires the same flag in the response. The flag is optional and is omitted
from ordinary requests, responses and replay documents. Home and offline packs
do not accept it. The session keeps the flag on restart and on each refill,
alongside the IDs already in the queue. Tap the selected chip to return to
ordinary My Wave.

Sona restricts the draw to neutral recordings with no listening history across
the owner's sessions, including themed plays and skips. The normal owner signals
still define the QA167 profile. Only positive similarity scores from that profile
qualify. Missing vectors, missing taste evidence or an unavailable index cannot
produce a match. Replay uses the frozen score and the original filter.

The phone also checks local ratings and listening history by recording before
replacing or extending the queue, including the current unfinished listen.
When transferring playback to another device the checkpoint carries
`unfamiliar_only: true` and a null `wave_mode`. A compatible phone restores
the filter. Older readers receive a finite queue to avoid ordinary refills.
A failed or empty request leaves the current
queue intact. The chip never takes a preloaded ordinary ranking, samples random
library tracks or recycles earlier songs to fill an empty page.

## Large libraries in 1.1.12

The [upgrade from 1.1.11](CI_RELEASE.md#upgrade-1112) keeps input schema 11,
`cpu-baseline:10`, pack format and replay data. No library reset, retraining or
index rebuild is required. Install the Sona update to get the server changes.

- With the QA167 index available, ordinary Wave and pack requests compute
  their candidate page and preference evidence from a common owner-specific
  selection. Queue exclusions and offline availability apply only to the
  page. The audio profile still uses the entire visible library. The separate
  Unfamiliar selection still excludes known recordings before sampling.
- Ranking and history preparation finish before the account row is locked.
  Sona checks the active account and revalidates the consent revision and
  independent evidence before saving a training capture. A withdrawal can
  abort the transaction. A request without consent cannot save a capture.
  Concurrent Web Admin login and device activity retain their access checks
  and session limits.
- In one API process a pack request waits up to two seconds for Wave requests
  already running for that owner. This wait precedes database checkout.
  Requests in different processes or with the pack already running may overlap.
  The PostgreSQL statement timeout stays at five seconds.
- Android skips a refresh when Home has a valid fresh pack. Otherwise the
  worker has a five-second initial delay, checks the cache, waits for an
  active Wave in that profile and confirms the binding before fetching.
  A user can still start a Wave during a pack download. Ordinary ranking keeps
  its four-second deadline and Unfamiliar keeps fifteen seconds per page.
  The Unfamiliar compass stays on the wheel through themes, pairs and triples.

Compare first and repeat requests with the same library, seeds, profile and
consent. Check the returned order, scores and explanations. Start a pack
during a Wave, then reverse the order. Record status and duration for both
requests, and verify both histories when collection is enabled and authorized.
Use disposable data for withdrawal and cold-buffer tests. Keep host cache,
server duration, mobile network and time to first sound separate in the report.

On the synthetic Linux fixture with 16,354 tracks and history collection
enabled, all 40 ordinary Waves returned 50 items in 1.20–1.97 seconds.
All 15 concurrent packs returned HTTP 200 in 2.52–3.03 seconds. The five
series included both 2- and 2,048-dimensional embeddings. PostgreSQL buffers
were cleared before each series. The operating system file cache could stay
warm. These are FastAPI TestClient measurements without phone transport or
playback. Five of six Windows requests exceeded two seconds. Check actual
target latency and failures separately. Resource exhaustion, database outages
and serialization failures can still result in HTTP 503.

## Large libraries in 1.1.11

Sona now looks up the latest catalog edition for each candidate by recording ID.
When the catalog and track metadata leave the edition unknown, the
[rotation query](../../server/src/autplay/adapters/postgresql/recommendation_rotation.py)
can reuse one lookup table of the owner's unambiguous direct downloads. This
avoids repeated scans that could cause recommendation requests to time out.
For Unfamiliar, Sona selects the active audio profile once per query and
subtracts known recordings before sampling. The ranking policy and stored
snapshot format remain the same as in 1.1.10.

On a large library, check both the first page and a refill. Android 1.1.11
allows up to 15 seconds for Unfamiliar. Ordinary requests and background
preparation retain their 4-second deadline. Cancelling either request should
stop it immediately and preserve the queue.

## Personal Wave in 1.1.10

New requests use input schema 11 (`audio_similarity_v11`) with `cpu-baseline:10`.
The change takes effect when Sona builds the next input. No data migration,
retraining, library reset or change to the public pack format is required.
Existing queues and packs retain their original order until replaced.
Use Android 1.1.12 or 1.1.11 for new offline packs. The 1.1.10 acceptance build also
supports these packs. Clients on 1.1.9 may reject
candidate contribution ranks 1,001–1,024. The page size limit is unchanged.

- Portable playback outcomes (`COMPLETE` and `SKIP`) no longer set or clear
  ratings. The reader selects the latest explicit like, dislike or exclusion
  before comparing it with the native preference. This also applies to old
  synchronized events. Keep those events for history and historical replay.
- Recommendations and Wave playback do not create organic artist affinity.
  Other plays need 30 seconds or 90% completion. The same threshold applies
  to the temporary boost for a manual selection in Favorites.
- Input schemas 7–11 freeze `owner_organic_play_count` in the hashed snapshot.
  The counter covers the owner's general listening history through the request
  transaction, including recordings outside the current shortlist and tracks
  that are no longer available. Excluded events, special Wave sessions and
  future timestamps do not count. A missing count cannot serve as zero.
- CPU 6–10 keep the original startup bonus at zero plays. After `n` qualifying
  plays it multiplies the initial weight by `20/(20+n) * max(0, 1-n/100)`.
  The 20-play prior is inherited from CPU 5. The linear taper retires startup
  evidence after 100 plays. Imported and onboarding artist weights remain in
  the snapshot for replay. Explicit track preferences, organic affinity and
  repeat limits remain active. Download source is absent from scoring.
- The database rotates tracks, releases and artists by UTC day and request
  seed before applying the first limit. For neutral songs within an artist
  a seeded track draw determines whether an untagged song goes first.
  When a tagged song goes first, each known release gets an equal chance,
  irrespective of track count. Further rounds interleave releases.
  Pending, unavailable and vetoed items cannot occupy ordinary selection slots. Normally at most
  2,048 library candidates need audio checks. If the shortlist is full and
  fewer than 1,024 pass, the recovery query checks eligibility before limiting
  results. Active publications outside the library can supplement the pool.
- For explicit likes, schemas 10 and 11 draw a ticket per distinct eligible recording.
  The best ticket per artist selects the first song and competes for admission
  to the liked shortlist (normally 256 of 2,048). A release with multiple
  liked songs therefore has several chances to represent its artist. Further
  turns interleave releases and wait until every artist has had a turn.
  The second draw includes the representative's recording ID so a different
  song can compete at a repeated seed. The draw stays independent of the
  first stage. Track counts from unrated imports have no effect on these odds.
  Recent manual plays, queue priority and the recovery query remain in force.
- Use the latest nondeleted catalog release for a recording. The fallback
  uses a valid MusicBrainz release ID from the owner's metadata or a single
  unambiguous edition from a completed, directly linked catalog download.
  A discography's artist ID never identifies a release. Unknown release keys
  stay null. Only the resulting key enters the snapshot, never order details.
- In a large library the second draw targets 64 liked candidates per 1,024
  tracks. It reserves a playable page first. Small pools and a shortage of
  playable alternatives can increase the share of likes. CPU 9 and 10 apply
  `ceil(min(limit,20)/4)` to the opening and `ceil(max(limit-20,0)/4)`
  independently to the rest of the page. A 50-track queue can contain five
  likes in its first 20 and eight more in positions 21–50. These are ceilings.
  A shortage of alternatives can allow extra likes. The two-per-artist and
  one-per-known-release caps apply across both segments. A recent favorite can
  win its artist's turn without being pinned across all requests.
- The final snapshot holds at most 1,024 tracks. Continuations put unqueued
  choices first and can keep queued history in spare slots. CPU 7–10 exclude
  queued songs before generation. The repeat limit groups unresolved credits
  by display name and preserves distinct confirmed namesakes.
- Schemas 9–11 record two counts for every candidate. They cover other distinct
  recordings with an explicit like from this owner, grouped by performer
  and known release. The evidence comes from the eligible online library
  before either sampling limit, including liked songs already in the queue.
  Dislikes, exclusions, unresolved ownership and unavailable recordings
  contribute nothing. A missing release never links unrelated recordings.
- CPU 8–10 add `related_likes` to neutral candidates. For `a` other artist likes
  and `r` other release likes the bonus is
  `min(0.36, 0.20*a/(a+3) + 0.24*r/(r+1))`. The artist part is zero if the
  sampled structured credit already contributes a like for this artist.
  CPU 9 and 10 give liked candidates one eighth of the same formula, capped at
  0.045. Only other liked recordings contribute to either count.
  No recommendation writes a new rating or updates a stored artist weight.
- After selection, schema 11 optionally scores audio similarity using the
  [QA167 index](QA167_VAULT.md). Use one model and the profile with the most
  live owner recordings, breaking ties by profile digest. Sum unit vectors
  separately for explicit likes and deliberate plays, once per song in each
  group. Remove each candidate's own contribution from both sums. Weight
  cosine similarity to the two directions by 0.65 and 0.35 respectively.
  Use the available direction at full weight if the other is undefined.
  Freeze the signed result in millionths and the profile digest. Missing
  index, access, vector or usable evidence yields two nulls. CPU 9 and 10 add
  `0.20 * max(0, similarity)` for positive matches. Replay reads the
  snapshot without consulting the index. Raw embeddings stay in PostgreSQL.
- CPU 10 changes only the ranker. Its seeded uniform draw `u` adds
  `0.40 * exploration * u` to explicit likes. CPU 9 uses 0.125 and CPU 8
  uses 0.35. Neutral songs receive
  `0.60 * exploration * min(8, -log(max(1-u, 1e-12)))` in CPU 10.
  CPU 8 and 9 use 0.50 for the same curve.
- For liked songs the raw freshness value above 0.40 can confer up to 0.30
  extra points simply because of release age. CPU 10 scales this excess by
  `max(0, 1 - exploration / 0.20)` before applying the 0.50 weight.
  Lower values and neutral songs retain the original freshness scores.
  At zero exploration CPU 9 and 10 give identical scores and order.
  The snapshot and the raw source evidence are unchanged.
- After enforcing the page caps,
  the reranker spaces likes across the first 20, favors higher scores within
  each group and aims for seven different opening artists where possible.
  CPU 9 and 10 continue spacing likes through the rest of the queue, preserving
  the chosen set in each segment and the relative rank within each group
  in the continuation. CPU 8 keeps the old order beyond position 20.
  Zero exploration disables the draw and both reordering steps.

Retained CPU 1–5 requests keep their original page-based decay, including
CPU 5 requests captured with schema 7. CPU 6 replays its saved schema 7
and previous diversity policy. CPU 7 replays schema 8 with its original
exploration score and order. Verify exact and
algorithmic replay against the stored request, seed and snapshot. A 1.1.9
reader cannot recompute schemas 7–11 on rollback. Keep the 1.1.10 reader available
and leave the stored inputs intact. Group R15 evidence separately by CPU and
snapshot version. CPU 8 replays both 9 and 10 with identical ranking logic.
Keep those two selection policies in separate R15 cohorts. CPU 9 and 10
both use schema 11 with shadow 6 and 7 respectively. Use shadow 5 for
CPU 8, shadow 4 for CPU 7, shadow 3 for CPU 6
and shadow 2 for CPU 5. Training eligibility still requires the full evaluation.

## Historical policy v2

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

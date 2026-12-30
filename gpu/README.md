# AutPlay isolated GPU worker

## Choosing a process for 1.1.12

| Task | Process and inputs |
| --- | --- |
| Tag verified Vault audio and prepare similarity vectors for My Wave | Follow the [QA167 guide](../docs/operations/QA167_VAULT.md). This uses a separate operator process. |
| Evaluate optional CLAP embeddings | Use the [P12 worker](#optional-audio-embeddings) with a reviewed registry entry. |
| Compare a learned model with the CPU ranker | Use the [Sona-Lite shadow endpoint](#sona-lite-shadow-endpoint) and the [R15 evaluation procedure](../docs/development/R15_EVALUATION.md). |
| Classify playlists for Android QA builds | Use the [playlist worker](#playlist-themes) with the matching E5 files. The stable Android client keeps playlist analysis local. |

When upgrading from 1.1.9 or 1.1.10, rebuild any enabled GPU worker from the same
revision as Sona. The [database head](../server/migrations/README.md) is
`0101_admin_deletion` for builds with administrative account deletion. An older image can fail its schema check.

This uv project is intentionally separate from `server/`. Its lock, image and imports are not part
of the API/CPU worker dependency graph. It contains the pinned ONNX Runtime CUDA adapter and actual
durable enrichment-worker composition, but every model remains experimental until a reviewed
artifact and an on-server benchmark prove a quality or throughput benefit.

Device selection accepts `auto`, `uuid:<GPU UUID>`, `pci:<PCI bus ID>` or `index:<n>`. `auto`
filters incompatible devices and deterministically prefers compute capability, total VRAM, free
VRAM and then GPU UUID. Benchmarks record the complete selected-device snapshot.

The current server target is an RTX 3060 12 GB (GA106, compute capability 8.6), not an application
requirement. Compatibility defaults are capability-based (compute capability 7.0 and 4 GiB VRAM)
and may be changed with `AUTPLAY_GPU_MIN_COMPUTE_MAJOR`,
`AUTPLAY_GPU_MIN_COMPUTE_MINOR` and `AUTPLAY_GPU_MIN_MEMORY_MIB` without changing job or business
logic. A future compatible GPU is discovered automatically; UUID/PCI/index provides an override.

Production worker startup also requires:

- `AUTPLAY_GPU_MODEL_ID`, identifying a registry row in `BENCHMARK` or another eligible state with
  runtime `ONNX_RUNTIME_CUDA`, revision `1.26.0`, artifact format `ONNX` and precision `FP32`;
- the reviewed model bytes at
  `<AUTPLAY_GPU_MODEL_CACHE_ROOT>/objects/<sha256-prefix>/<weights-sha256>`;
- the ordinary worker database/Vault settings and a local verified Vault replica.

The worker verifies registry eligibility, artifact path/size/SHA-256 and CUDA provider binding
before claiming a job. Missing hardware, configuration or reviewed bytes fails only this optional
process. `--check-readiness` intentionally checks accelerator and database infrastructure without
loading a large model; use `--once` for one real durable worker tick.

## Optional audio embeddings

The P12 CLAP worker produces audio vectors for similarity experiments. QA167 uses its
own feature extractors to publish tags for Waves and the wheel. It does not consume
the P12 queue or require a running P12 container. Leave the `gpu` profile off when
there is no embedding work. Stopping the worker preserves existing vectors.

Build the GPU image from the same revision as the deployed server. The worker verifies
configured local ledgers and checks the exact Alembic head required by its bundled
`autplay-server` before acquiring any restore locks. A compatible database still has
to pass both restore guards. On `database_migration_mismatch`, keep the worker stopped
and replace the stale image. Never downgrade the database to start a model.

For a reviewed embedding job, use the configured Compose project and overlays with
`run --rm --no-deps ml-gpu autplay-ml-gpu --check-readiness` first. Only after a
successful check use `run --rm --no-deps ml-gpu autplay-ml-gpu --once` for a single
tick. The optional service has automatic restart disabled. Check old standalone
containers separately, as their restart policies survive a Compose update.

Use `scripts/test-p12-gpu.ps1` for a host-installed `uv` workflow or
`scripts/test-p12-gpu.sh` on a Linux Docker/NVIDIA Container Toolkit host. The Docker gate builds
the isolated image and runs list, deterministic selection and configuration checks with no network,
no volumes, a read-only root filesystem and exact-name cleanup. PCI selectors accept both NVML's
legacy four-digit and current eight-digit domain forms.

## Sona-Lite shadow endpoint

Checkpoint R1B-5 adds an inference-only mode that is deliberately separate from the durable P12
worker:

```text
autplay-ml-gpu --serve-sona-shadow
```

It always binds `127.0.0.1` and exposes exactly `POST /internal/sona/v1/infer` plus the
identity-only readiness probe `GET /internal/sona/v1/ready`. Configure the port with
`AUTPLAY_GPU_SONA_BIND_PORT` and provide all three immutable identities:

- `AUTPLAY_GPU_SONA_ARTIFACT_SHA256` for the content-addressed ONNX bytes;
- `AUTPLAY_GPU_SONA_MODEL_MANIFEST_SHA256` for the canonical model manifest;
- `AUTPLAY_GPU_SONA_TOKENIZER_SHA256` for the exact Semantic-ID tokenizer used by the CPU server.

The artifact, `<artifact>.manifest.json` and `<artifact>.commit.json` must already exist under the
configured model cache. Startup verifies every hash before CUDA session creation. The endpoint has
strict request/response size and schema bounds. The canonical request carries the owner UUID needed
for end-to-end snapshot/hash binding, but the worker does not log or persist it, write recommendation
items or create impressions. Access from another host must terminate in an authenticated
SSH/Tailscale tunnel whose remote destination is still loopback.

## Playlist themes

M04 runs as a separate `autplay-ml-gpu --playlist-themes` process on the Sona GPU host.
It reads synchronized playlist names and aggregate track tags for the owner. It needs no
audio mount or training corpus. The mobile app registers owner-named lists with an
authenticated digest of the title. Playlist identifiers and names stay out of worker logs.

Use the GPU image built from the deployed server revision and its exact migration head.
On the GPU server, provision only `model.onnx` and `tokenizer.json` from the pinned
[multilingual E5 small revision](https://huggingface.co/intfloat/multilingual-e5-small/tree/614241f622f53c4eeff9890bdc4f31cfecc418b3/onnx).
The [worker](src/autplay_gpu/playlist_themes.py) checks file sizes and SHA-256 before loading.
Keep the files outside the repository and images. The worker makes no model downloads.

Layer [compose.playlist.yaml](../deploy/compose/compose.playlist.yaml) after the
[production overlays](../deploy/compose/README.md#pa3-public-edge-candidate-blocked-from-wan).
Use the existing database secret and both retained ledgers. Set `AUTPLAY_PLAYLIST_GPU_IMAGE`
to the reviewed image, `AUTPLAY_PLAYLIST_MODEL_DIR` to the absolute model directory on
the server and `AUTPLAY_GPU_DEVICE_SELECTOR` to the 3060 UUID on multi-GPU hosts.
Enable the `playlist` profile alongside `runtime` for the `playlist-gpu` service.
Infrastructure readiness verifies device, database and ledgers. Validate the mounted model
on the server before activation, using synthetic data with no database access.

```sh
python -m autplay_gpu.playlist_check /path/to/playlist-e5 --device 0
```

Use the index of the intended visible CUDA device. The [check](src/autplay_gpu/playlist_check.py)
runs the worker's pinned tokenizer, ONNX session and classifier on five synthetic names.
Eight cases cover positive matches, negations, an empty list and an ambiguous name with
three different sets of votes. The JSON reports exact matches, topic precision and recall,
the fraction of cases with an assignment, and the number of false assignments on negative
cases. Exit 0 means all eight technical expectations matched, 1 means a mismatch and 2
means the check could not run. These probes cannot establish quality on personal lists.
Unit tests with fixed scores can be run separately with
`python -m pytest -q tests/test_playlist_worker.py` from the GPU project.

`AUTPLAY_PLAYLIST_NIGHT_HOUR_UTC` defaults to 0. The four-hour window allows retries
after a restart. A transaction lock serializes batches of 64. Each list completes once
per window. Changes in the title, track set, usable votes, model or examples trigger
inference. CUDA failures roll the batch back and delay the next attempt by five minutes.
The model session is released between batches. Android ignores a result after a title
or membership change and expires it at midnight UTC three days after the window date.

Only the naming device enrolls lists. A second QA device sends the same title digests
with `read_only: true` to `/artist-onboarding/playlist-themes`. This never enrolls an
import. Each returned entry includes `owner_user_id` and `playlist_id`. Both devices
verify the current binding, title, track signature and expiry before caching or using it.
The API rechecks effective votes and membership on read. Legacy title-only enrollments
need a new confirmation from the naming device and a nightly pass. Older responses
without owner information are ignored. Local title matching remains available for
owner-named lists independently of this QA feature.

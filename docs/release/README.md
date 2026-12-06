# Release evidence index

Use release documents as immutable snapshots of the source, artifact, device and environment they
name. A newer date does not automatically make a report authoritative for a different artifact.

## Current entry points

- [AutPlay 1.1.1](RELEASE_NOTES_1.1.1.md) covers the Android library, playlist editing and Sona downloads. The developer section records the Android and Sona changes that affect integration and deployment.
- [`RELEASE_NOTES_1.0.11.md`](RELEASE_NOTES_1.0.11.md) describes the Android, Mac Community and Sona server release.

- [`RELEASE_NOTES_1.0.8.md`](RELEASE_NOTES_1.0.8.md) describes the public Android 1.0.8 release,
  compatible 0066 server image, exact signed artifact and physical M52 acceptance scope.
- [`RELEASE_NOTES_1.0.0.md`](RELEASE_NOTES_1.0.0.md) records the historical first-production candidate
  boundary. It does not claim publication or deployment without the generated release manifest and
  target evidence.
- [`RELEASE_NOTES_0.4.0.md`](RELEASE_NOTES_0.4.0.md) describes the published development release.
- [`SECURITY_REVIEW.md`](SECURITY_REVIEW.md) records the current security boundary and identifies
  which evidence is historical.
- [`../operations/PRODUCTION_READINESS_PLAN.md`](../operations/PRODUCTION_READINESS_PLAN.md) owns
  future production work and current blockers.
- [`../operations/CI_RELEASE.md`](../operations/CI_RELEASE.md) owns current CI/release mechanics.

## Historical reports

Dated Admin, Android, acquisition, audit, metadata and recovery reports preserve exact evidence for
their named run. Do not load this directory as one context bundle, combine counts from different
snapshots, or promote a disposable/M52 result to an A55/production-target claim. Open only the
report referenced by the active task or production plan.

Generated files under `evidence/`, `sbom/` and `artifacts/` support their parent report. They are
not instructions and never authorize deployment, credential use or persistent-data mutation.

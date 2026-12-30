# Android and Sona acceptance checks

Use the [1.1.12 upgrade procedure](../../docs/operations/CI_RELEASE.md#upgrade-1112)
to plan device acceptance. Record which server archive, APK and device were tested.
Run device cases only on agreed hardware and networks. Keep installation and
upgrade checks separate so a clean install cannot erase the upgrade baseline.

| Scenario | Check | Test starting point |
| --- | --- | --- |
| Upgrade | Install build 61 with the same signer over 60. Room stays at 37. Use separate preserved baselines for 58 → 61 (Room 36 → 37) and 59 → 61 (Room 37). Check queue order, profile, downloads and playback position. | [Room migration](../../apps/android/src/androidTest/kotlin/app/autplay/data/local/RoomUpgrade117Test.kt) |
| Account access | Confirm pending logout survives a temporary failure and an unrelated session stays active. | [Android worker](../../apps/android/src/androidTest/kotlin/app/autplay/work/DeferredLogoutWorkerTest.kt) and [server session tests](../../server/tests/postgresql/test_portable_deferred_logout.py) |
| My Wave | In a large library, check both the first page and a refill. Android allows up to 15 seconds for Unfamiliar and 4 seconds for ordinary requests and background preparation. Cancel a pending request and verify it stops immediately. A cancelled, empty or failed Unfamiliar request must preserve the queue. Exclude recent local listens. | [Timeout and cancellation tests](../../apps/android/src/test/kotlin/app/autplay/application/recommendation/PersonalWaveFetchTest.kt) and [Personal Wave tests](../../apps/android/src/androidTest/kotlin/app/autplay/application/recommendation/PersonalWaveFallbackRoomTest.kt) |
| Wave and pack | Measure the first and repeated requests on a large library with history enabled. Check the two-second target, HTTP status, pack refresh and playback independently. A cached result cannot prove an online response. | [Pack scheduling](../../apps/android/src/main/kotlin/app/autplay/work/RecommendationPackWorker.kt) |
| Playback | Pause a large queue before the first sound. Check that the player stays paused after the stream opens. Then verify seek, background playback and restart. Test owner access and rejection of a second account on the same server. | [Stream checks](../../server/tests/runtime/test_stream_api.py) and [paired observations](../../scripts/qa/stream_pairs.py) |
| Library | Check automatic Vault results and play a saved excerpt from the Moments list. | [Vault search](../../apps/android/src/androidTest/kotlin/app/autplay/ui/VaultAutoSectionTest.kt) and [Moments](../../apps/android/src/androidTest/kotlin/app/autplay/ui/playlist/JointMomentPlayTest.kt) |

The [pairing harness](../../scripts/m5b_profile_pairing_e2e.py) uses a disposable
API and PostgreSQL instance and a side-by-side Android installation. It sends a
one-time invitation over the loopback ADB connection. The [Wave guide](../../docs/development/WAVE_ROOMS.md#checks)
covers room playback and guests.

For Voice timing analysis, run `python scripts/qa/voice_wait.py scripts/qa/fixtures/voice_wait.json`
from the repository root. This offline example uses synthetic observations. It
provides no measurement of microphone behavior or battery use on an actual phone.

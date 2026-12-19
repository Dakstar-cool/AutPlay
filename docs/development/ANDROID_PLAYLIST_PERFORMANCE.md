# Android playlist browse measurements

Use disposable QA installs and synthetic data. Record APK SHA-256, source revision,
application ID, phone model, Android version, display refresh rate, and compilation
mode for each run. Keep both versions on the same display settings, with battery
saver off, at comparable temperature and with the same network conditions.

## Repeatable local probe

Build a side-by-side debug APK and the instrumentation APK with the pinned wrapper
and one worker. Install both on the same isolated emulator or QA phone. Run the
same probe APK against each target APK signed by the same QA key. The probe only
runs when explicitly enabled in an unpaired `app.autplay.qa` or
`app.autplay.qa.releasecheck` installation. For a release check on a phone
already used for QA, use the separate releasecheck installation and its matching test APK.
It inserts playlists with 20 and 5,200 entries, unique entry IDs, repeated track
refs, local metadata, and some entries with no audio. It restores the app settings.
Remove the disposable installation after collecting evidence.

```powershell
.\gradlew.bat --console=plain --max-workers=1 --dependency-verification=strict '-Pautplay.qaSideBySide=true' :apps:android:assembleDebug :apps:android:assembleDebugAndroidTest
adb -s SERIAL install -r TARGET.apk
adb -s SERIAL install -r TEST.apk
adb -s SERIAL shell am instrument -w -e class app.autplay.ui.playlist.PlaylistScrollProbe -e playlistScrollProbe true app.autplay.qa.test/androidx.test.runner.AndroidJUnitRunner
adb -s SERIAL logcat -d -s AutPlayPlaylistProbe:I
```

Record the first open and two repeat opens per size. Each timed scroll records five
fast swipes in browse and edit through Android's input command. The probe reports time from the test click to the
first visible row, the share of observed frames exceeding the budget, p95 frame
overrun, sample peak PSS, and cumulative process peak RSS. Record the observer's
dropped callback count alongside these figures. On Android 12 and newer the
frame budget comes from the window. Older versions in this probe use a fixed
60 Hz budget. The debug runs include the instrumentation process and Android accessibility polling during the open sample. Use them to reproduce relative changes on the same environment.

To measure browsing during import, add `-e playlistImport true` to the instrument
command and omit `playlistOpeningOnly`. After the baseline visits, the probe
reopens the 5,200-entry playlist and swipes while importing audio from the test
APK through the local library repository. The importer waits 100 ms between
writes and leaves playlist membership unchanged. The `browse-import` segment
requires both visible movement and at least one committed import during the
swipes. Record `importedDuringSwipes` alongside the frame metrics. Use a fresh
disposable installation for the next comparison.

## Galaxy M52 and A55

Run the debug probe once on each phone as a fixture check. Keep its app data for
the tuned-build test. Use it to compare two side-by-side, release-minified QA APKs
signed with the same disposable QA key. On the first pass, open the direct
**My Music → Playlists** route, compare first and repeat opens of the two fixtures,
and run the same five fast swipes in each mode. Save a separate Android Studio
system trace for opening and for swipes. Use the actual frame timeline for p95
overrun and missed deadlines and sample app PSS during each segment. Capture the
Room reads, work off the UI thread, allocations, Compose frames, and image
decoding in the system trace when available.

Repeat the swipe segments while playing a locally imported synthetic audio file,
then with a controlled test-server sync that inserts several entries before the
visible range and changes visible metadata. For the sync pass, import equivalent
synthetic playlists into a disposable paired account and apply changes from a
second client. Pause at a numbered row near a page
boundary, note its identity and top offset, and compare them during and after the
updates. Repeat the open and scroll runs with the phone offline. Record latency,
frame counts, p95 overrun, missed deadlines and peak memory by device, APK, list
size, mode and load condition.

Use a separate functional pass on the same fixtures.

- Browse past rows 64 and 128, jump to the last row, and return to the start.
- Inspect number, cover or placeholder, title and artist. Enable TalkBack and
  check the control labels and the reorder handle's Move up and Move down actions.
- Move the occurrence at a page boundary up and then down. Verify the other
  occurrence of the same track retains its own position.
- Remove an occurrence and undo within five seconds. Verify its position.
  Remove again, let five seconds elapse, and verify after reopening offline.
- Add a track and confirm it is first. Import a fresh fixture with a non-sorted
  order and duplicates and verify that source order.
- Use playback from the start and from a later occurrence, downloads, and a
  share snapshot. Compare the complete order by entry ID and confirm that
  repeating an audio file needs only one device download.

[Frame timing metrics](https://developer.android.com/topic/performance/benchmarking/macrobenchmark-metrics)

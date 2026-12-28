package app.autplay.application.portableaccount

import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

enum class PortableAccountDataSyncOutcome { COMPLETE, CONTINUE }

/** One finite pass with bounded capture, download, and upload. */
class PortableAccountDataSync(
    private val repository: PortableAccountDataRepository,
    private val transport: PortableAccountDataTransport,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val maxPages: Int = 12,
    private val deadlineMs: Long = 60_000,
) {
    init { require(maxPages in 1..32 && deadlineMs in 1..90_000) }

    suspend fun run(accountId: String, profileId: String): PortableAccountDataSyncOutcome {
        PortableAccountDataCodec.uuid(accountId); PortableAccountDataCodec.uuid(profileId)
        repository.beginPass(accountId, profileId)
        val scopes = repository.scopes(accountId)
        check(scopes.size <= 32 && scopes.any { it.profileId == profileId }) { "ACCOUNT_SCOPE_REQUIRED" }
        var pages = 0
        val started = monotonicNanos()
        fun exhausted(): Boolean = pages >= maxPages || monotonicNanos() - started >= TimeUnit.MILLISECONDS.toNanos(deadlineMs)
        val artistSource = PortableAccountDataCodec.ARTIST_PREFERENCES_SOURCE
        val artistCursor = "remote:$artistSource"
        var artistSupported = true
        while (!repository.cursor(accountId, profileId, artistCursor).complete) {
            coroutineContext.ensureActive()
            if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
            val cursor = repository.cursor(accountId, profileId, artistCursor)
            val page = try {
                transport.download(accountId, artistSource, PortableDataCursor(cursor.cursorTime, cursor.cursorId))
            } catch (error: PortableAccountDataException) {
                // Older servers only understand the original sources. Keep the edits for a future pass.
                if (error.code != "account_request_invalid") throw error
                artistSupported = false
                break
            }
            repository.applyPage(accountId, profileId, artistSource, page)
            pages++
        }
        if (artistSupported) {
            while (!repository.legacyArtistPreferencesCaptured(accountId)) {
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                val complete = repository.captureLegacyArtistPreferences(accountId)
                pages++
                if (complete) break
            }
            while (true) {
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                if (repository.captureArtistAliases(accountId, profileId)) break
                pages++
            }
            while (true) {
                val page = repository.uploadPage(accountId, profileId, artistPreferences = true) ?: break
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                transport.upload(accountId, page.records)
                repository.acknowledgeUpload(accountId, profileId, page.throughRevision, artistPreferences = true)
                pages++
            }
        }
        for (scope in scopes.sortedBy { it.profileId }) for (kind in PortableAccountDataRepository.localKinds) {
            while (!repository.cursor(accountId, profileId, "local:${scope.profileId}:$kind").complete) {
                coroutineContext.ensureActive()
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                repository.capturePage(accountId, profileId, scope, kind); pages++
            }
        }
        suspend fun upload(): Boolean {
            while (true) {
                coroutineContext.ensureActive()
                val page = repository.uploadPage(accountId, profileId) ?: return true
                if (exhausted()) return false
                transport.upload(accountId, page.records)
                repository.acknowledgeUpload(accountId, profileId, page.throughRevision,
                    omittedWave = transport.waveActivitySupported == false && page.records.any { "wave_activity" in it.document },
                    omittedLikeDates = transport.likeDatesOmitted && page.records.any { "liked_at_ms" in it.document })
                pages++
            }
        }
        if (!upload()) return PortableAccountDataSyncOutcome.CONTINUE
        for (source in PortableAccountDataCodec.sources) {
            while (true) {
                val cursor = repository.cursor(accountId, profileId, "remote:$source")
                if (cursor.complete) break
                coroutineContext.ensureActive()
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                val page = transport.download(accountId, source, PortableDataCursor(cursor.cursorTime, cursor.cursorId))
                repository.applyPage(accountId, profileId, source, page); pages++
            }
        }
        // A full last download page can exhaust the budget. Persisted cursors still require
        // continuation until the final upload is acknowledged, even when all sources are complete.
        if (!upload()) return PortableAccountDataSyncOutcome.CONTINUE
        // A continuation can start with a fresh transport after the last GET exhausted the
        // previous worker's budget. A full POST can prove support too, a legacy fallback cannot.
        while (transport.waveActivitySupported != false) {
            val page = repository.pendingWavePage(accountId, profileId) ?: break
            if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
            transport.upload(accountId, page.records)
            if (transport.waveActivitySupported == false) break
            repository.acknowledgeWavePage(accountId, profileId, page.throughRevision)
            pages++
        }
        while (!transport.likeDatesOmitted) {
            coroutineContext.ensureActive()
            val page = repository.pendingLikeDatePage(accountId, profileId) ?: break
            if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
            if (page.records.isNotEmpty() && !transport.retryLikeDates(accountId, page.records)) break
            repository.acknowledgeLikeDatePage(accountId, profileId, page.throughRevision)
            pages++
        }
        if (!repository.moments.transfer(accountId, profileId, scopes, transport, ::exhausted) { pages++ })
            return PortableAccountDataSyncOutcome.CONTINUE
        // Probe only after ordinary data has drained. Old servers and read-only rollbacks
        // keep the separate exclusion outbox intact without delaying ordinary ACKs.
        if (transport.artistExclusionsSupported == false) {
            // A newly confirmed MBID can already be retained while waiting for the server upgrade.
            repository.bindExclusions(accountId, profileId)
        } else try {
            val source = PortableAccountDataCodec.EXCLUSIONS_SOURCE
            while (true) {
                val state = repository.cursor(accountId, profileId, "remote:$source")
                if (state.complete) break
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                val page = transport.download(accountId, source, PortableDataCursor(state.cursorTime, state.cursorId))
                coroutineContext.ensureActive()
                repository.applyPage(accountId, profileId, source, page)
                pages++
            }
            // A new WorkManager pass can resume after the last GET. Recheck capability
            // before sending private rules to a server that may have rolled back.
            if (transport.artistExclusionsSupported == null) {
                val state = repository.cursor(accountId, profileId, "remote:$source")
                val page = transport.download(accountId, source, PortableDataCursor(state.cursorTime, state.cursorId))
                coroutineContext.ensureActive()
                repository.applyPage(accountId, profileId, source, page)
                if (page.next != null) return PortableAccountDataSyncOutcome.CONTINUE
            }
            if (transport.artistExclusionsSupported == true) repository.bindExclusions(accountId, profileId)
            while (transport.artistExclusionsSupported == true) {
                val page = repository.exclusionPage(accountId, profileId) ?: break
                if (exhausted()) return PortableAccountDataSyncOutcome.CONTINUE
                val winners = transport.uploadExclusions(accountId, page.records)
                coroutineContext.ensureActive()
                repository.acknowledgeExclusions(accountId, profileId, page, winners)
                pages++
            }
        } catch (error: PortableAccountDataException) {
            if (error.transient || error.code != "account_request_invalid") throw error
        }
        repository.finishPass(accountId, profileId)
        return PortableAccountDataSyncOutcome.COMPLETE
    }
}

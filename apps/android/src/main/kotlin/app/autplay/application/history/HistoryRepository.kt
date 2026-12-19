package app.autplay.application.history

import androidx.room3.withReadTransaction
import app.autplay.application.importing.LEGACY_PROFILE_ID
import app.autplay.application.library.decoded
import app.autplay.application.library.names
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.RETAINED_LISTENING_EVENTS
import app.autplay.data.local.dao.AccountHistoryPresentationRow
import app.autplay.data.local.dao.HistoryPresentationRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

data class HistoryCursor(val startedAtMs: Long, val listeningEventId: String)

data class HistoryItem(
    val listeningEventId: String,
    val localUserTrackRefId: String?,
    val title: String?,
    val artist: String?,
    val startedAtMs: Long,
    val playedMs: Long,
    val trackDurationMs: Long?,
    val completionRatio: Double?,
    val excludedFromTaste: Boolean,
)

data class HistoryPage(
    val items: List<HistoryItem>,
    val nextCursor: HistoryCursor?,
)

/** Reads the owner's saved listens without writing projected rows back into the playback journal. */
class HistoryRepository(private val database: AutPlayDatabase) {
    suspend fun loadPage(
        profileId: String?,
        cursor: HistoryCursor? = null,
        pageSize: Int = DEFAULT_PAGE_SIZE,
        accountId: String? = null,
    ): HistoryPage = readPage(profileId, accountId, cursor, pageSize.coerceIn(1, MAX_PAGE_SIZE))

    /** Re-read the requested window when aliases or records change so pages share one ordering. */
    fun observeWindow(profileId: String?, accountId: String?, size: Int): Flow<HistoryPage> {
        require(size in 1..MAX_PAGE_SIZE)
        return database.invalidationTracker.createFlow(
            "listening_event", "user_track_ref", "track_metadata_projection", "local_mutation_outbox",
            "portable_account_record", "portable_listening_alias", "portable_account_scope",
        ).map { readPage(profileId, accountId, null, size) }.distinctUntilChanged()
    }

    private suspend fun readPage(
        profileId: String?,
        accountId: String?,
        cursor: HistoryCursor?,
        size: Int,
    ): HistoryPage = database.withReadTransaction {
        val profile = profileId ?: LEGACY_PROFILE_ID
        val owner = accountId?.let { database.portableAccountDao().scope(profile)?.accountId }
        // A stale profile during an account switch must not fall back to its native history.
        if (owner != null && owner != accountId) return@withReadTransaction HistoryPage(emptyList(), null)
        val rows = if (owner != null) {
            database.historyDao().accountPresentationPage(
                owner, profile, cursor?.startedAtMs, cursor?.listeningEventId, size + 1,
            )
        } else {
            val native = if (cursor == null) database.historyDao().presentationFirstPage(profile, size + 1)
            else database.historyDao().presentationNextPage(profile, cursor.startedAtMs, cursor.listeningEventId, size + 1)
            native.map { it.forHistory() }
        }
        val page = rows.take(size)
        val nativeIds = page.filter { it.trackKey == null }.mapNotNull { it.localUserTrackRefId }.distinct()
        val metadata = nativeIds.chunked(MAX_PAGE_SIZE).flatMap {
            database.trackMetadataDao().forTracks(profile, it)
        }.associateBy { it.localUserTrackRefId }
        val unresolvedKeys = page.filter { it.localUserTrackRefId == null }.mapNotNull { it.trackKey }.distinct()
        val tracks = resolveTracks(profile, unresolvedKeys)
        val items = page.map { row ->
            val localMetadata = row.localUserTrackRefId?.takeIf { row.trackKey == null }?.let(metadata::get)
            val names = localMetadata?.decoded().names(row.title, row.artist)
            HistoryItem(
                listeningEventId = row.listeningEventId,
                localUserTrackRefId = row.localUserTrackRefId ?: tracks[row.trackKey],
                title = names.title,
                artist = names.artist,
                startedAtMs = row.startedAtMs,
                playedMs = row.playedMs,
                trackDurationMs = row.trackDurationMs,
                completionRatio = if (row.trackKey == null) row.completionRatio else {
                    row.trackDurationMs?.takeIf { it > 0 }?.let { (row.playedMs.toDouble() / it).coerceIn(0.0, 1.0) }
                },
                excludedFromTaste = row.excludedFromTaste,
            )
        }
        val next = items.lastOrNull()?.takeIf { rows.size > size }?.let {
            HistoryCursor(it.startedAtMs, it.listeningEventId)
        }
        HistoryPage(items, next)
    }

    private suspend fun resolveTracks(profile: String, keys: List<String>): Map<String, String> = buildMap {
        val library = database.libraryDao()
        for (batch in keys.chunked(MAX_PAGE_SIZE)) {
            library.trackRefsByServerIds(profile, batch, batch.size).forEach {
                it.serverUserTrackRefId?.let { key -> putIfAbsent(key, it.localUserTrackRefId) }
            }
            library.trackRefs(batch, batch.size).filter { it.serverProfileId == profile && it.deletedAtMs == null }.forEach {
                putIfAbsent(it.localUserTrackRefId, it.localUserTrackRefId)
            }
            library.trackRefsByServerRecordings(profile, batch, batch.size).forEach {
                it.serverRecordingId?.let { key -> putIfAbsent(key, it.localUserTrackRefId) }
            }
            library.trackRefsByRecordings(profile, batch, batch.size).forEach {
                it.localRecordingId?.let { key -> putIfAbsent(key, it.localUserTrackRefId) }
            }
        }
    }

    private fun HistoryPresentationRow.forHistory() = AccountHistoryPresentationRow(
        listeningEventId, localUserTrackRefId, null, title, artist, startedAtMs, playedMs,
        trackDurationMs, completionRatio, excludedFromTaste,
    )

    companion object {
        const val DEFAULT_PAGE_SIZE: Int = 25
        const val MAX_PAGE_SIZE: Int = RETAINED_LISTENING_EVENTS
    }
}

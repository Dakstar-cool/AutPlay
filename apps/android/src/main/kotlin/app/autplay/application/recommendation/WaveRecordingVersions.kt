package app.autplay.application.recommendation

import app.autplay.data.local.dao.LibraryDao
import app.autplay.data.local.dao.RecentlyPlayedWaveRecording
import app.autplay.data.local.dao.WaveRecordingRow

private const val FAVORITE_HISTORY_DAYS = 30
internal const val LIKED_ORIGINAL_VERSION = "LIKED_ORIGINAL_VERSION"
private val variationRoles = setOf("REMIX", "COVER", "VERSION")

/** A single read of the owner's evidence per wheel refresh. Overlapping themes
 * still resolve song identity, variation eligibility and cooldown independently. */
internal class WaveSelectionHistory(
    private val dao: LibraryDao, private val profile: String, private val now: Long,
    private val pool: List<String>? = null,
) {
    private var recent: List<RecentlyPlayedWaveRecording>? = null
    private val likes = mutableMapOf<String, List<WaveRecordingRow>>()
    private var skips: List<VariationSkips>? = null
    private val favorites = mutableMapOf<Boolean, Set<String>>()

    /** A screen can stay open across a repeat window without a Room invalidation.
     * Include other copies of a song, even when their ref is not in this wheel. */
    fun nextRefreshAtMs(): Long? {
        var next = Long.MAX_VALUE
        val hasFavorites = favorites.values.any { it.isNotEmpty() }
        for (row in recent.orEmpty()) {
            val played = row.lastPlayedAtMs
            val age = now - played
            val window = when {
                hasFavorites && age < WAVE_DAY_MS / 4 -> WAVE_DAY_MS / 4
                age < WAVE_DAY_MS -> WAVE_DAY_MS
                age < 3 * WAVE_DAY_MS -> 3 * WAVE_DAY_MS
                age < 7 * WAVE_DAY_MS -> 7 * WAVE_DAY_MS
                else -> continue
            }
            next = minOf(next, played + window)
        }
        // retainedVariation rotates the available versions at midnight UTC.
        if (skips != null) next = minOf(next, (now / WAVE_DAY_MS + 1) * WAVE_DAY_MS)
        return next.takeUnless { it == Long.MAX_VALUE }
    }

    suspend fun played(): List<RecentlyPlayedWaveRecording> {
        recent?.let { return it }
        val history = mutableListOf<RecentlyPlayedWaveRecording>()
        var after = ""
        do {
            val page = dao.recentlyPlayedWaveRecordings(profile, now - 7 * WAVE_DAY_MS, now, after, 200)
            history.addAll(page)
            if (page.size < 200) break
            after = page.last().recording.refId
        } while (true)
        recent = history
        return history
    }

    suspend fun likedAfter(after: String) = if (pool == null) dao.likedWaveRecordings(profile, after, 200)
        else likes.getOrPut(after) { dao.likedWaveRecordings(profile, after, 200) }

    suspend fun variationCounts() = skips ?: dao.variationSkips(profile, now).also { skips = it }

    suspend fun favoriteRefs(candidates: List<String>, ranked: Boolean): Set<String> {
        val available = favorites.getOrPut(ranked) {
            (pool ?: candidates).chunked(400).flatMap { ids ->
                dao.favoriteWaveRefs(profile, now - FAVORITE_HISTORY_DAYS * WAVE_DAY_MS, now, ids, ranked)
            }.toSet()
        }
        return candidates.filterTo(hashSetOf(), available::contains)
    }
}

internal suspend fun LibraryDao.selectSongRefs(profile: String, ids: List<String>, now: Long, wave: Boolean,
    confirmedVariationRecordings: Set<String> = emptySet(), lessFrequentRecordings: Set<String> = emptySet(),
    queued: List<WaveRecordingRow> = emptyList(),
    queueSize: Int = 0, topRankedRefs: Set<String>? = null, balanceArtists: Boolean = false,
    generalWave: Boolean = false, preloaded: List<WaveRecordingRow>? = null,
    evidence: WaveSelectionHistory = WaveSelectionHistory(this, profile, now)): List<String> {
    if (ids.isEmpty()) return emptyList()
    val rows = (preloaded ?: waveRecordings(profile, ids)).associateBy { it.refId }
    val versions = rows.mapValues { waveVersion(it.value) }
    val surface = if (wave) "personal_wave" else "home"
    val counts = if (versions.values.any { it.kind != null }) evidence.variationCounts()
        .filter { it.surface == surface }.associateBy { it.kind } else emptyMap()
    val pending = versions.values.filter { it.alternate }.mapNotNull { it.song }.toMutableSet()
    // Keep scanning for a second owner of a matching name, including later pages.
    val textSongs = pending.filterIsInstance<WaveSongKey>().toSet()
    pending.removeAll(textSongs)
    val unlocked = mutableSetOf<WaveOrigin>()
    val likedSources = mutableListOf<WaveRecordingRow>()
    var after = ""
    while (pending.isNotEmpty() || textSongs.isNotEmpty()) {
        val page = evidence.likedAfter(after)
        for (row in page) {
            val liked = waveVersion(row)
            if (liked.alternate) continue
            val matches = listOfNotNull(liked.performance, row.recordingMbid?.let(::MusicBrainzRecording),
                liked.performance?.work?.let(::MusicBrainzWork)).filter { pending.remove(it) }
            unlocked.addAll(matches)
            if (matches.isNotEmpty() || liked.song in textSongs) likedSources.add(row)
        }
        if (page.size < 200) break
        after = page.last().refId
    }
    val history = evidence.played()
    val identities = WaveArtistIdentities(rows.values + queued + likedSources + history.map { it.recording })
    for (row in likedSources) {
        val liked = waveVersion(row)
        if (liked.song in textSongs) identities.song(row, liked)?.let(unlocked::add)
    }
    val eligible = ids.distinct().mapNotNull { id ->
        val version = versions[id] ?: return@mapNotNull null
        val row = rows.getValue(id)
        val reduce = counts[version.kind]?.frequent == true || row.catalogRecordingId in lessFrequentRecordings
        if (reduce && !retainedVariation(row.catalogRecordingId ?: id, now)) return@mapNotNull null
        // A server-confirmed relationship can arrive in a pack before metadata sync reaches this phone.
        if (row.catalogRecordingId in confirmedVariationRecordings && row.performanceRole !in variationRoles) return@mapNotNull null
        row.takeIf { !version.alternate || identities.song(row, version) in unlocked }
    }
    if (!wave) return selectSongs(eligible, history.map { it.recording } + queued, false, likedSources)
    val favoriteCandidates = eligible.filter { row ->
        !versions.getValue(row.refId).alternate && (topRankedRefs == null || row.refId in topRankedRefs)
    }.map { it.refId }
    val favorites = if (history.isNotEmpty() && favoriteCandidates.isNotEmpty() &&
        queueSize % WAVE_FAVORITE_SPACING + eligible.size >= WAVE_FAVORITE_SPACING - 1) {
        evidence.favoriteRefs(favoriteCandidates, ranked = topRankedRefs != null)
    } else emptySet()
    val artists = waveArtistKeys(eligible + queued + history.map { it.recording })
    // Sona normally limits a performer to two slots. Rebalance older packs and
    // credits which collapsed into a single performer after metadata sync.
    val crowded = generalWave && eligible.mapNotNull { artists[it.refId] }
        .groupingBy { it }.eachCount().values.any { it > 2 }
    val policy = WaveRepeatPolicy(history.map { it.recording to it.lastPlayedAtMs }, favorites, now, queueSize,
        balanceArtists || crowded, artists, allowRecentFallback = generalWave)
    val selected = selectSongs(eligible, queued, true, likedSources, repeatPolicy = policy)
    if (!generalWave || selected.size <= WAVE_PREVIEW_SIZE) return selected
    // Keep an imbalanced local sample provisional. The next refill can see
    // newly available alternatives instead of committing the entire tail.
    val batch = if (balanceArtists && selected.mapNotNull(artists::get).groupingBy { it }
            .eachCount().values.any { it * 2 > selected.size + 1 }) selected.take(WAVE_PREVIEW_SIZE) else selected
    if (history.isEmpty()) return batch
    val cooldown = recentArtistRun(recentWaveListens(profile, now - WAVE_DAY_MS, now), artists, now) ?: return batch
    val reserved = favorites + versions.filterValues { it.alternate }.keys
    return cooldown.space(selected, artists, reserved, queued.lastOrNull()?.let { artists[it.refId] }).take(batch.size)
}

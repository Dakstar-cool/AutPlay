package app.autplay.application.recommendation

import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.displayArtists
import app.autplay.data.local.dao.WaveListen
import app.autplay.data.local.dao.WaveRecordingRow

internal const val WAVE_PREVIEW_SIZE = 20
private const val RUN_MS = 90 * 60_000L
private const val RECOVERY_MS = 120 * 60_000L

internal fun leadArtist(credit: String?) = credit?.let { displayArtists(it).firstOrNull() }
    ?.let(::artistSearchKey)?.takeUnless { it.isBlank() || it == "unknown artist" || it == "unknown" || it == "<unknown>" }

/** Only bridge a legacy name to a catalog identity when it has a single possible owner. */
internal fun waveArtistKeys(rows: List<WaveRecordingRow>): Map<String, String?> {
    val names = rows.map { it.artist }.distinct().associateWith(::leadArtist)
    val ids = mutableMapOf<String, MutableSet<String>>()
    for (row in rows) {
        val name = names[row.artist] ?: continue
        val id = row.primaryArtistId ?: continue
        ids.getOrPut(name) { mutableSetOf() }.add(id)
    }
    return rows.associate { row ->
        val name = names[row.artist]
        val id = row.primaryArtistId ?: ids[name]?.singleOrNull()
        row.refId to (id?.let { "id:$it" } ?: name?.let { "name:$it" })
    }
}

/** Listening events retain the origin, but do not distinguish artist pages from other direct plays. */
internal fun recentArtistRun(listens: List<WaveListen>, artists: Map<String, String?>, now: Long): RecentArtistRun? {
    var previous: String? = null
    var end = 0L
    var total = 0L
    var recent: RecentArtistRun? = null
    for (listen in listens) {
        val artist = if (listen.origin == "ORGANIC" || listen.origin == "SEARCH") artists[listen.refId] else null
        val gap = listen.startedAtMs - end
        if (artist == null || artist != previous || gap !in -5_000L..5_000L) total = 0
        previous = artist
        end = listen.startedAtMs + listen.playedMs
        if (artist == null || end > now) continue
        total += if (total > 0) (listen.playedMs + minOf(gap, 0L)).coerceAtLeast(0) else listen.playedMs
        if (total >= RUN_MS && now - end < RECOVERY_MS) recent = RecentArtistRun(artist, now - end)
    }
    return recent
}

internal class RecentArtistRun(private val artist: String, private val elapsed: Long) {
    /** Exchange ordinary slots only. Keep the candidate set, reserved slots and source ranks intact. */
    fun space(ids: List<String>, artists: Map<String, String?>, reserved: Set<String>, previous: String?): List<String> {
        val result = ids.toMutableList()
        fun key(index: Int) = if (index < 0) previous else result.getOrNull(index)?.let(artists::get)
        val slots = ids.take(WAVE_PREVIEW_SIZE).indices.filter { key(it) == artist && ids[it] !in reserved }
        val keep = (slots.size * elapsed / RECOVERY_MS).toInt()
        for (index in slots.drop(keep)) {
            val alternative = (WAVE_PREVIEW_SIZE until result.size).firstOrNull { other ->
                val next = key(other)
                result[other] !in reserved && next != null && next != artist &&
                    next != key(index - 1) && key(other + 1) != artist &&
                    (other == index + 1 || (next != key(index + 1) && key(other - 1) != artist))
            } ?: continue
            java.util.Collections.swap(result, index, alternative)
        }
        return result
    }
}

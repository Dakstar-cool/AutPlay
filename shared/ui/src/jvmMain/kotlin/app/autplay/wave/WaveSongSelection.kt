package app.autplay.application.recommendation

import app.autplay.data.local.dao.WaveRecordingRow
import java.text.Normalizer
import java.util.Locale

internal val variationKinds = setOf("COVER", "REMIX", "LIVE")

private val bracketSuffix = Regex("""\s*[\[(]([^()\[\]]+)[\])]$""")
private val dashSuffix = Regex("""\s+[-–—]\s+([^-–—]+)$""")
private val liveLabel = Regex(
    """live(?: version| performance| session|\s+(?:at|in|from|on)\s+.+)?|концертная(?: версия| запись)?|живое (?:исполнение|выступление)(?: (?:в|на) .+)?""",
    RegexOption.IGNORE_CASE,
)
private val variantLabel = Regex(
    """(?:(?:.+\s+)?(?:remix|cover|ремикс|кавер)|(?:cover|кавер)\s+.+|originally by\s+.+|""" +
        """live(?:\s+(?:at|in|from|version)\b.*)?|(?:acoustic|instrumental|karaoke|demo|slowed|sped up|""" +
        """концертная|акустическая|инструментал|караоке|демо|аранжировка|реаранжировка|arrangement|rearrangement)(?: version| версия)?|radio edit)""",
    RegexOption.IGNORE_CASE,
)
private val coverArtist = Regex("""(?:originally by|кавер на)\s+(.+)|(.+?)\s+(?:cover|кавер)""", RegexOption.IGNORE_CASE)
private val coverLabel = Regex("""\b(?:cover|кавер)\b|^originally by\b""", RegexOption.IGNORE_CASE)
private val alternateKinds = setOf("LIVE", "REMIX", "EDIT", "DEMO", "COVER", "INSTRUMENTAL", "ACOUSTIC", "KARAOKE")
private val originalLabel = Regex(
    """(?:uncensored|explicit|без цензуры)(?: version)?|original (?:version|mix)|album version|(?:оригинальная|альбомная) версия""",
    RegexOption.IGNORE_CASE,
)
private val cleanLabel = Regex("""(?:clean|censored)(?: edit| version)?|с цензурой|цензурная версия""", RegexOption.IGNORE_CASE)
private val presentationLabel = Regex("""official (?:audio|video|music video)|lyrics?|hd|4k""", RegexOption.IGNORE_CASE)

internal sealed interface WaveOrigin
internal data class WaveSongKey(val artist: String, val title: String, val artistId: String? = null) : WaveOrigin
internal data class WorkRecording(val work: String, val recording: String) : WaveOrigin
internal data class MusicBrainzRecording(val id: String) : WaveOrigin
internal data class MusicBrainzWork(val id: String) : WaveOrigin
private data class CatalogRecording(val id: String) : WaveOrigin
private data class TrackRef(val id: String) : WaveOrigin
internal data class WaveVersion(val alternate: Boolean, val song: WaveOrigin?, val performance: WorkRecording? = null,
    val kind: String? = null)

private fun normalized(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
    .trim().lowercase(Locale.ROOT)

/** Confirmed covers use the work and recording IDs even when the displayed credits change. */
internal fun waveVersion(row: WaveRecordingRow): WaveVersion {
    if (row.performanceRole == "REMIX") {
        return WaveVersion(true, row.originalRecordingMbid?.takeUnless { it == row.recordingMbid }?.let(::MusicBrainzRecording), kind = "REMIX")
    }
    if (row.performanceRole == "COVER") {
        val origin = if (row.workMbid != null && row.originalRecordingMbid != null &&
            row.originalRecordingMbid != row.recordingMbid) WorkRecording(row.workMbid, row.originalRecordingMbid) else null
        return WaveVersion(true, origin, kind = "COVER")
    }
    var base = row.title.orEmpty().trim()
    val labels = mutableListOf<String>()
    row.versionText?.trim()?.let(labels::add)
    val pipeParts = base.split('|').map { it.trim() }
    val pipeLabels = pipeParts.drop(1).filter(liveLabel::matches)
    labels.addAll(pipeLabels)
    if (pipeLabels.isNotEmpty() && pipeLabels.size == pipeParts.size - 1) base = pipeParts.first()
    while (base.isNotEmpty()) {
        val suffix = bracketSuffix.find(base) ?: dashSuffix.find(base) ?: break
        val label = suffix.groupValues[1].trim()
        if (!variantLabel.matches(label) && !liveLabel.matches(label) && !cleanLabel.matches(label) &&
            !originalLabel.matches(label) && !presentationLabel.matches(label)) break
        if (suffix.range.first == 0) break
        labels.add(label)
        base = base.take(suffix.range.first).trimEnd()
    }
    val alternate = row.recordingKind in alternateKinds || labels.any { variantLabel.matches(it) || liveLabel.matches(it) || cleanLabel.matches(it) }
    val cover = row.recordingKind == "COVER" || labels.any(coverLabel::containsMatchIn)
    val kind = when {
        row.performanceRole == "VERSION" && row.livePerformance -> "LIVE"
        row.recordingKind in variationKinds -> row.recordingKind
        labels.any { variantLabel.matches(it) && coverLabel.containsMatchIn(it) } -> "COVER"
        labels.any { variantLabel.matches(it) && (it.endsWith("remix", true) || it.endsWith("ремикс", true)) } -> "REMIX"
        labels.any(liveLabel::matches) -> "LIVE"
        else -> null
    }
    if (row.performanceRole == "VERSION") return WaveVersion(true, row.workMbid?.let(::MusicBrainzWork), kind = kind)
    val performer = if (cover) labels.firstNotNullOfOrNull { value ->
        coverArtist.matchEntire(value)?.groupValues?.drop(1)?.firstOrNull { it.isNotBlank() }
    } else row.artist
    val key = if (performer.isNullOrBlank() || base.isBlank()) null
        else WaveSongKey(normalized(performer), normalized(base))
    val performance = if (!alternate && row.performanceRole == "PERFORMANCE" &&
        row.workMbid != null && row.recordingMbid != null) WorkRecording(row.workMbid, row.recordingMbid) else null
    return WaveVersion(alternate, key, performance, kind)
}

/** Text-only credits may join a single known artist, but cannot bridge namesakes.
 * A cover's primary ID belongs to the cover artist, not the named original. */
internal class WaveArtistIdentities(rows: Collection<WaveRecordingRow>) {
    private val byName = mutableMapOf<String, String?>()

    init {
        for (row in rows) {
            val name = row.artist?.let(::normalized) ?: continue
            val id = row.primaryArtistId?.takeIf(String::isNotBlank) ?: continue
            if (name !in byName) byName[name] = id
            else if (byName[name] != id) byName[name] = null
        }
    }

    fun song(row: WaveRecordingRow, version: WaveVersion): WaveOrigin? {
        val key = version.song as? WaveSongKey ?: return version.song
        val id = row.primaryArtistId?.takeIf { it.isNotBlank() && version.kind != "COVER" }
        return key.copy(artistId = id ?: byName[key.artist])
    }
}

internal const val WAVE_DAY_MS = 86_400_000L
internal const val WAVE_FAVORITE_SPACING = 10

internal data class WaveRepeatPolicy(
    val recent: List<Pair<WaveRecordingRow, Long>>,
    val favorites: Set<String>,
    val nowMs: Long,
    val queueSize: Int,
    val balanceArtists: Boolean = false,
    val artistKeys: Map<String, String?> = emptyMap(),
    val allowRecentFallback: Boolean = true,
)

/** Match known works and source recordings across titles. Ambiguous text never joins two known works. */
internal fun selectSongs(ranked: List<WaveRecordingRow>, history: List<WaveRecordingRow>, wave: Boolean,
    sources: List<WaveRecordingRow> = emptyList(),
    repeatPolicy: WaveRepeatPolicy? = null): List<String> {
    val rows = (ranked + history + sources + repeatPolicy?.recent.orEmpty().map { it.first }).distinctBy { it.refId }
    val versions = rows.associate { it.refId to waveVersion(it) }
    val identities = WaveArtistIdentities(rows)
    val songs = rows.associate { it.refId to identities.song(it, versions.getValue(it.refId)) }
    val worksByTitle = rows.filter { it.performanceRole != null && it.workMbid != null }
        .groupBy { songs[it.refId] }.mapValues { (_, same) -> same.mapNotNull { it.workMbid }.distinct() }
    fun keys(row: WaveRecordingRow): Set<WaveOrigin> = buildSet {
        add(TrackRef(row.refId))
        row.catalogRecordingId?.let { add(CatalogRecording(it)) }
        row.recordingMbid?.let { add(MusicBrainzRecording(it)) }
        if (row.performanceRole != null) {
            row.workMbid?.let { add(MusicBrainzWork(it)) }
            row.originalRecordingMbid?.let { add(MusicBrainzRecording(it)) }
        }
        val song = songs[row.refId]
        if (song is WaveSongKey && worksByTitle[song].orEmpty().size <= 1) add(song)
    }
    // A source recording may supply the only bridge between a retitled remix and a live performance.
    val parents = mutableMapOf<WaveOrigin, WaveOrigin>()
    fun root(key: WaveOrigin): WaveOrigin {
        var current = key
        while (true) {
            val parent = parents[current] ?: break
            current = parent
        }
        if (current != key) parents[key] = current
        return current
    }
    for (row in rows) {
        val first = root(TrackRef(row.refId))
        for (key in keys(row)) {
            val other = root(key)
            if (other != first) parents[other] = first
        }
    }
    val seen = history.mapTo(mutableSetOf()) { root(TrackRef(it.refId)) }
    val lastPlayed = mutableMapOf<WaveOrigin, Long>()
    for ((row, time) in repeatPolicy?.recent.orEmpty()) {
        val family = root(TrackRef(row.refId))
        lastPlayed[family] = maxOf(lastPlayed[family] ?: Long.MIN_VALUE, time)
    }
    val cutoff = repeatPolicy?.let { policy ->
        val available = ranked.asSequence().filterNot { row -> versions.getValue(row.refId).alternate }
            .map { row -> root(TrackRef(row.refId)) }.filterNot(seen::contains).distinct().toList()
        val target = minOf(20, (available.size + 1) / 2)
        val days = listOf(7L, 3L).firstOrNull { days ->
            available.count { family -> (lastPlayed[family] ?: Long.MIN_VALUE) <= policy.nowMs - days * WAVE_DAY_MS } >= target
        } ?: 1L
        policy.nowMs - days * WAVE_DAY_MS
    } ?: Long.MAX_VALUE
    // Exhaust the normal windows before recycling. Only already eligible originals
    // can return, ordered by the latest listen to any copy of the song.
    val recycle = wave && repeatPolicy?.allowRecentFallback == true && ranked.none { row ->
        val family = root(TrackRef(row.refId))
        !versions.getValue(row.refId).alternate && family !in seen &&
            (lastPlayed[family] ?: Long.MIN_VALUE) <= cutoff
    }
    val favorites = ArrayDeque<Pair<String, WaveOrigin>>()
    if (!recycle && repeatPolicy != null && repeatPolicy.favorites.isNotEmpty()) {
        val favoriteCutoff = repeatPolicy.nowMs - WAVE_DAY_MS / 4
        for (row in ranked) {
            if (row.refId !in repeatPolicy.favorites || versions.getValue(row.refId).alternate) continue
            val family = root(TrackRef(row.refId))
            val played = lastPlayed[family] ?: continue
            if (family !in seen && played > cutoff && played <= favoriteCutoff) favorites.addLast(row.refId to family)
        }
    }
    val selected = mutableListOf<String>()
    val reserved = mutableSetOf<String>()
    val deferred = ArrayDeque<Pair<String, WaveOrigin>>()
    var ordinarySinceVariant = 0
    fun addPending() {
        while (true) {
            val (id, family) = when {
                ordinarySinceVariant >= 19 && deferred.isNotEmpty() -> deferred.removeFirst()
                repeatPolicy != null && favorites.isNotEmpty() &&
                    (repeatPolicy.queueSize + selected.size + 1) % WAVE_FAVORITE_SPACING == 0 -> favorites.removeFirst()
                else -> return
            }
            if (!seen.add(family)) continue
            selected.add(id)
            reserved.add(id)
            if (versions.getValue(id).alternate) ordinarySinceVariant = 0 else ordinarySinceVariant++
        }
    }
    addPending()
    val order = if (recycle) ranked.sortedBy { lastPlayed[root(TrackRef(it.refId))] } else ranked
    for (row in order) {
        val family = root(TrackRef(row.refId))
        if (family in seen || (!recycle && (lastPlayed[family] ?: Long.MIN_VALUE) > cutoff)) continue
        if (recycle && versions.getValue(row.refId).alternate) continue
        if (wave && versions.getValue(row.refId).alternate) {
            deferred.addLast(row.refId to family)
        } else {
            selected.add(row.refId)
            seen.add(family)
            ordinarySinceVariant++
        }
        addPending()
    }
    if (!wave) return selected
    // Resolve the artist after deduplication, including reservations and the previous batch.
    val byId = ranked.associateBy(WaveRecordingRow::refId)
    fun artistOf(row: WaveRecordingRow): String? =
        if (repeatPolicy?.artistKeys.isNullOrEmpty()) waveArtistKey(row.artist) else repeatPolicy.artistKeys[row.refId]
    val choices = selected.map { id -> id to artistOf(byId.getValue(id)) }
    if (repeatPolicy != null) {
        return spaceWaveArtists(choices, reserved, versions, history.map(::artistOf),
            repeatPolicy.balanceArtists && !recycle)
    }
    val ordinary = choices.filterNot { it.first in reserved }.toMutableList()
    val artistCounts = ordinary.groupingBy { it.second }.eachCount().toMutableMap()
    var lastArtist: String? = null
    var earlierArtist: String? = null
    val exposure = history.groupingBy(::artistOf).eachCount().toMutableMap()
    return choices.mapIndexed { position, choice ->
        val (id, artist) = if (choice.first in reserved) choice else {
            val dominant = artistCounts.entries.firstOrNull { (artist, count) ->
                artist != null && artist != lastArtist && count * 2 > ordinary.size
            }?.key
            val spaced = ordinary.indexOfFirst { (_, artist) ->
                artist != null && artist != lastArtist && artist != earlierArtist
            }
            val reservedNext = choices.getOrNull(position + 1)?.takeIf { it.first in reserved }?.second
            val next = when {
                // In an odd, still separable batch the majority artist must go
                // first. Otherwise choosing rarer names can leave a repeated tail.
                dominant != null && artistCounts.getValue(dominant) * 2 == ordinary.size + 1 &&
                    dominant != reservedNext -> ordinary.indexOfFirst { it.second == dominant }
                reservedNext != null -> ordinary.indices.minWithOrNull(
                    compareBy<Int> { index ->
                        val candidate = ordinary[index].second
                        when {
                            candidate != null && candidate == lastArtist -> 3
                            candidate != null && candidate == reservedNext -> 2
                            candidate != null && candidate == earlierArtist -> 1
                            else -> 0
                        }
                    }.thenBy { exposure[ordinary[it].second] ?: 0 },
                ) ?: 0
                dominant != null -> ordinary.indexOfFirst { it.second == dominant }
                spaced >= 0 -> spaced
                else -> ordinary.indexOfFirst { (_, artist) -> artist != lastArtist }
            }
            ordinary.removeAt(next.coerceAtLeast(0)).also { (_, artist) ->
                artistCounts[artist] = artistCounts.getValue(artist) - 1
            }
        }
        exposure[artist] = (exposure[artist] ?: 0) + 1
        earlierArtist = lastArtist
        lastArtist = artist
        id
    }
}

/**
 * If a majority cannot alternate, divide its remaining songs between all
 * remaining gaps. Spending the other artists up front leaves an imported
 * discography at the end. A new batch always gives the first turn to a
 * different artist when possible.
 */
private fun spaceWaveArtists(
    choices: List<Pair<String, String?>>,
    reserved: Set<String>,
    versions: Map<String, WaveVersion>,
    history: List<String?>,
    balance: Boolean,
): List<String> {
    val ordinary = choices.filterNot { it.first in reserved }.toMutableList()
    val pending = ArrayDeque(choices.withIndex().filter { it.value.first in reserved })
    val counts = choices.groupingBy { it.second }.eachCount().toMutableMap()
    val exposure = history.groupingBy { it }.eachCount().toMutableMap()
    val lastPosition = mutableMapOf<String?, Int>()
    history.forEachIndexed { index, artist -> lastPosition[artist] = index }
    var last = history.lastOrNull()
    var previous = history.getOrNull(history.size - 2)
    var run = 0
    var sinceVariant = 0
    return buildList {
        while (ordinary.isNotEmpty() || pending.isNotEmpty()) {
            val reservation = pending.firstOrNull()
            val due = reservation?.takeIf { it.index <= size &&
                (!versions.getValue(it.value.first).alternate || sinceVariant >= 19) }
            val remaining = ordinary.size + pending.size
            val majority = counts.entries.firstOrNull { it.key != null && it.value * 2 > remaining }
            val dominant = majority?.key
            val gaps = remaining - (majority?.value ?: 0) + 1
            val inProgress = if (dominant == last) run else 0
            // Break an exact tie in favor of the alternative now, not a longer run.
            val targetRun = ((majority?.value ?: 0) + inProgress + (gaps - 1) / 2) / gaps
            val force = dominant != null && (dominant != last || (run > 0 && run < targetRun))
            val nextReserved = reservation?.takeIf { it.index == size + 1 }?.value?.second
            val useReserved = due != null && (ordinary.isEmpty() ||
                ((due.value.second == null || due.value.second != last || ordinary.none { it.second != last }) &&
                    (!force || dominant == due.value.second || ordinary.none { it.second == dominant })))
            val (id, artist) = when {
                useReserved -> pending.removeFirst().value
                ordinary.isEmpty() -> break // A shifted variant still needs 19 ordinary songs.
                else -> {
                    val index = ordinary.indices.minWithOrNull(compareBy<Int> { i ->
                        val candidate = ordinary[i].second
                        when {
                            force && candidate == dominant -> -1
                            candidate != null && candidate == last -> 3
                            candidate != null && candidate == nextReserved -> 2
                            candidate != null && candidate == previous -> 1
                            else -> 0
                        }
                    }.thenBy { if (balance) exposure[ordinary[it].second] ?: 0 else 0 }
                        .thenBy { if (balance) lastPosition[ordinary[it].second] ?: -1 else 0 }) ?: 0
                    ordinary.removeAt(index)
                }
            }
            lastPosition[artist] = history.size + size
            add(id)
            counts[artist] = counts.getValue(artist) - 1
            exposure[artist] = (exposure[artist] ?: 0) + 1
            sinceVariant = if (versions.getValue(id).alternate) 0 else sinceVariant + 1
            run = if (artist == last) run + 1 else 1
            previous = last
            last = artist
        }
    }
}

private val featuredArtist = Regex("""\s+(?:feat\.?|ft\.?|featuring)\s+""", RegexOption.IGNORE_CASE)

private fun waveArtistKey(credit: String?): String? = credit
    ?.let { featuredArtist.split(it, limit = 2).first() }
    ?.let(::normalized)
    ?.takeUnless { it in setOf("", "unknown artist", "<unknown>") }

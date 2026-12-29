package app.autplay

import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.musicSearchKey
import app.autplay.application.library.CoreReleaseSummary
import app.autplay.application.recommendation.ReleasePeriod
import app.autplay.application.recommendation.releasePeriod
import app.autplay.application.server.catalogueUuid
import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private val numericId = Regex("[1-9][0-9]{0,18}")

internal enum class ExternalMusicService(val wire: String, val baseUrl: String) {
    Apple("apple", "https://music.apple.com/album/"),
    Yandex("yandex", "https://music.yandex.ru/album/"),
    Jamendo("jamendo", "https://www.jamendo.com/album/"),
    ListenBrainz("listenbrainz", "https://musicbrainz.org/release/");

    fun accepts(mbid: String, artist: String, release: String): Boolean = when (this) {
        ListenBrainz -> artist == mbid && runCatching { catalogueUuid(release) }.getOrNull() == release
        else -> numericId.matches(artist) && numericId.matches(release)
    }
}

/** A read-only outbound link. A real MBID may supply a cover, never a playable/downloadable target. */
public class ExternalHomeRelease internal constructor(
    internal val service: ExternalMusicService,
    internal val artistMbid: String,
    internal val artistId: String,
    internal val releaseId: String,
    internal val artist: String,
    internal val title: String,
    internal val date: String,
) {
    init {
        require(catalogueUuid(artistMbid) == artistMbid && service.accepts(artistMbid, artistId, releaseId))
    }
    internal val key = "${service.wire}:$releaseId"
    internal val url = service.baseUrl + releaseId
    internal val coverMbid = releaseId.takeIf { service == ExternalMusicService.ListenBrainz }
}

internal data class ExternalReleaseFeed(
    val recent: List<ExternalHomeRelease> = emptyList(),
    val previous: ExternalHomeRelease? = null,
)

private val releaseFields = setOf("source", "artist_mbid", "artist_id", "release_id", "artist", "title", "date")

private fun JsonObject.string(key: String): String? =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.externalRefreshing(): Boolean = get("external_refreshing") == JsonPrimitive(true)

/** Caller supplies a resolved, unambiguous artist identity, never an artist search hit. */
internal fun JsonObject.externalReleases(expectedArtist: String, nameHint: String? = null): List<ExternalHomeRelease> {
    if (string("artist_mbid") != expectedArtist || runCatching { catalogueUuid(expectedArtist) }.getOrNull() != expectedArtist)
        return emptyList()
    val rows = get("external_releases") as? JsonArray ?: return emptyList()
    fun label(value: String?): String? = value?.takeIf { text ->
        text.length in 1..500 && text.isNotBlank() && text.none {
            it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069'
        }
    }
    return rows.take(25).mapNotNull { item ->
        val row = item as? JsonObject ?: return@mapNotNull null
        if (row.keys != releaseFields || row.string("artist_mbid") != expectedArtist) return@mapNotNull null
        val service = ExternalMusicService.entries.firstOrNull { it.wire == row.string("source") } ?: return@mapNotNull null
        val artistId = row.string("artist_id") ?: return@mapNotNull null
        val releaseId = row.string("release_id") ?: return@mapNotNull null
        if (!service.accepts(expectedArtist, artistId, releaseId)) return@mapNotNull null
        val artist = label(row.string("artist")) ?: return@mapNotNull null
        if (nameHint != null && artistSearchKey(artist) != artistSearchKey(nameHint)) return@mapNotNull null
        val title = label(row.string("title")) ?: return@mapNotNull null
        if (isHomeReissue(title)) return@mapNotNull null
        val date = row.string("date") ?: return@mapNotNull null
        // Validate granularity now. A valid future date is reconsidered on the next UTC day.
        if (releasePeriod(date, LocalDate.MAX, 0) == null) return@mapNotNull null
        ExternalHomeRelease(service, expectedArtist, artistId, releaseId, artist, title, date)
    }
}

internal fun List<ExternalHomeRelease>.externalFeedOn(today: LocalDate, daysBack: Long): ExternalReleaseFeed {
    val recent = mutableListOf<ExternalHomeRelease>()
    var earlier: ExternalHomeRelease? = null
    for (row in this) when (releasePeriod(row.date, today, daysBack)) {
        ReleasePeriod.Recent -> recent += row
        ReleasePeriod.Earlier -> if (row.date > earlier?.date.orEmpty()) earlier = row
        null -> Unit
    }
    return ExternalReleaseFeed(recent, earlier)
}

internal fun Collection<HomeReleaseFeed>.externalSnapshot(): ExternalReleaseFeed = ExternalReleaseFeed(
    flatMap { it.external.recent }.distinctBy { it.key },
    mapNotNull { it.external.previous }.maxByOrNull { it.date },
)

// Apple appends a format label to many album names. Keep the original display title.
private val formatSuffix = Regex("""\s+-\s+(single|ep)$""")
private fun releaseNameKey(title: String): String {
    val plain = musicSearchKey(title).replace(formatSuffix, "")
    return plain.filter { it.isLetterOrDigit() }.ifEmpty { plain }
}

/** Suppress duplicate suggestions only. Text similarity never grants navigation to a Vault edition. */
internal fun ExternalReleaseFeed.withoutDuplicates(ordinary: List<CoreReleaseSummary>): ExternalReleaseFeed {
    if (recent.isEmpty()) return this
    val known = ordinary.groupBy { releaseNameKey(it.title) }
    val knownEditions = ordinary.mapNotNullTo(mutableSetOf()) { it.mbid }
    val seen = mutableSetOf<Pair<String, String>>()
    val unique = recent.sortedWith(compareByDescending<ExternalHomeRelease> { it.date }
        .thenByDescending { it.coverMbid != null }).filter { row ->
        if (row.coverMbid in knownEditions) return@filter false
        val title = releaseNameKey(row.title)
        val duplicate = known[title].orEmpty().any { other ->
            val date = other.releaseDateText.orEmpty()
            date.length >= 7 && date.take(7) == row.date.take(7) &&
                artistSearchKey(other.artistName.orEmpty()) == artistSearchKey(row.artist)
        }
        !duplicate && seen.add(row.artistMbid to title)
    }
    return copy(recent = unique)
}

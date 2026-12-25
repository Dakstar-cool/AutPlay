package app.autplay.application.recommendation

import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.displayArtists
import java.time.LocalDate
import java.time.format.DateTimeParseException

// D04 rollout in 1.1.8. Restore three distinct tracks OR three distinct days in 1.1.9.
private const val RELEASE_ARTIST_THRESHOLD = 1

internal fun recommendedReleaseArtists(items: List<HomeRecommendationItem>,
                                      activity: List<app.autplay.data.local.dao.ReleaseArtistActivity>): Set<String> {
    val liked = mutableMapOf<String, MutableSet<String>>()
    val days = mutableMapOf<String, MutableSet<Long>>()
    for (signal in activity) for (name in displayArtists(signal.artist)) {
        val artist = artistSearchKey(name)
        signal.likedTrack?.let { liked.getOrPut(artist) { mutableSetOf() }.add(it) }
        if (signal.day >= 0) days.getOrPut(artist) { mutableSetOf() }.add(signal.day)
    }
    val qualified = (liked.keys + days.keys).filter {
        liked[it].orEmpty().size >= RELEASE_ARTIST_THRESHOLD || days[it].orEmpty().size >= RELEASE_ARTIST_THRESHOLD
    }.toSet()
    val recommended = items.sortedBy { it.displayPosition }.flatMap { displayArtists(it.artist) }
        .map(::artistSearchKey).filter { it in qualified }.distinct()
    return recommended.ifEmpty {
        qualified.sortedWith(compareByDescending<String> { liked[it].orEmpty().size }
            .thenByDescending { days[it].orEmpty().size }.thenBy { it })
    }.take(10).toSet()
}

internal fun isWeeklyArtistRelease(credit: String?, date: String?, artists: Set<String>, today: LocalDate): Boolean {
    if (date == null || artists.isEmpty()) return false
    val released = try { LocalDate.parse(date) } catch (_: DateTimeParseException) { return false }
    return released in today.minusDays(6)..today && displayArtists(credit.orEmpty()).any { artistSearchKey(it) in artists }
}

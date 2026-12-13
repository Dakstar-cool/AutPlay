package app.autplay.ui

import java.text.Collator
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal enum class LikedGrouping { Flat, Month, Genre, Mood }

internal data class LikedTrackGroup(
    val headerKey: String?,
    val title: String?,
    val tracks: List<CoreTrackUiItem>,
)

// Each track belongs to one bucket. The selected sort order is retained within it.
internal fun groupLikedTracks(
    tracks: List<CoreTrackUiItem>,
    grouping: LikedGrouping,
    locale: Locale,
    zone: ZoneId,
    unknownDate: String,
    unknownGenre: String,
): List<LikedTrackGroup> = when (grouping) {
    LikedGrouping.Flat, LikedGrouping.Mood -> listOf(LikedTrackGroup(null, null, tracks))
    LikedGrouping.Month -> {
        val format = DateTimeFormatter.ofPattern("LLLL yyyy", locale)
        tracks.groupBy { track ->
            track.likedAtMs?.let { YearMonth.from(Instant.ofEpochMilli(it).atZone(zone)) }
        }.entries.sortedWith(compareBy(nullsLast(reverseOrder())) { it.key }).map { (month, rows) ->
            LikedTrackGroup("library:month:$month",
                month?.format(format)?.replaceFirstChar { it.titlecase(locale) } ?: unknownDate, rows)
        }
    }
    LikedGrouping.Genre -> {
        val collator = Collator.getInstance(locale)
        tracks.groupBy { track ->
            track.genre?.trim()?.takeIf(String::isNotEmpty)?.lowercase(Locale.ROOT)
        }.entries.sortedWith(compareBy(nullsLast<String>(collator)) { it.key }).map { (genre, rows) ->
            LikedTrackGroup(genre?.let { "library:genre:$it" } ?: "library:genre-missing",
                if (genre == null) unknownGenre else rows.first().genre!!.trim(), rows)
        }
    }
}

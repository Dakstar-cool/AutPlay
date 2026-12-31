package app.autplay.application.recommendation

import app.autplay.application.artist.artistSearchKey
import app.autplay.application.artist.displayArtists
import app.autplay.data.local.dao.ArtistListeningTotal
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeParseException

/** Sum actual listening across credits. A recommendation, like or place in the top five is immaterial. */
internal fun releaseListeningTimes(history: List<ArtistListeningTotal>): Map<String, Long> {
    val totals = mutableMapOf<String, Long>()
    for (row in history) {
        if (row.listenedMs <= 0) continue
        for (artist in displayArtists(row.artist).map(::artistSearchKey).distinct()) {
            if (artist.length in 1..500) totals[artist] = (totals[artist] ?: 0L) + row.listenedMs
        }
    }
    return totals
}

internal fun recommendedReleaseArtists(history: List<ArtistListeningTotal>): Set<String> =
    recommendedReleaseArtists(releaseListeningTimes(history))

internal fun recommendedReleaseArtists(totals: Map<String, Long>): Set<String> =
    totals.entries.filter { it.value >= 3_600_000L }
        .sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
        .mapTo(linkedSetOf()) { it.key }

internal enum class ReleasePeriod { Recent, Earlier }

/** A month is a period in its own right. Never assign a day to it, even at a month boundary. */
internal fun releasePeriod(date: String?, today: LocalDate, daysBack: Long): ReleasePeriod? = try {
    when (date?.length) {
        7 -> {
            val month = YearMonth.parse(date)
            when {
                month.year < 1 || month > YearMonth.from(today) -> null
                month == YearMonth.from(today) -> ReleasePeriod.Recent
                else -> ReleasePeriod.Earlier
            }
        }
        10 -> {
            val day = LocalDate.parse(date)
            when {
                day.year < 1 || day > today -> null
                day >= today.minusDays(daysBack) -> ReleasePeriod.Recent
                else -> ReleasePeriod.Earlier
            }
        }
        else -> null
    }
} catch (_: DateTimeParseException) { null }

internal fun matchesReleaseArtist(credit: String?, artists: Set<String>): Boolean =
    artists.isNotEmpty() && displayArtists(credit.orEmpty()).any { artistSearchKey(it) in artists }

internal fun isWeeklyArtistRelease(credit: String?, date: String?, artists: Set<String>, today: LocalDate): Boolean =
    releasePeriod(date, today, 6) == ReleasePeriod.Recent && matchesReleaseArtist(credit, artists)

package app.autplay.ui

import app.autplay.ui.core.CoreProductSavedState
import app.autplay.ui.core.DetailKind
import app.autplay.ui.core.DetailTarget
import app.autplay.ui.core.LibraryFilter
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class LikedTrackGroupingTest {
    private val zone = ZoneId.of("Europe/Moscow")
    private fun group(rows: List<CoreTrackUiItem>, by: LikedGrouping) =
        groupLikedTracks(rows, by, Locale.forLanguageTag("ru"), zone, "Дата неизвестна", "Жанр не указан")

    @Test fun monthUsesLikeTimeInLocalZoneAndKeepsSortOrderWithUnknownLast() {
        val rows = listOf(null, "2024-12-31T21:00:00Z", "2024-12-31T20:59:59Z",
            "2025-01-21T11:00:00Z", "2024-01-10T00:00:00Z").mapIndexed { index, date ->
            CoreTrackUiItem("$index", "Track", null, likedAtMs = date?.let { Instant.parse(it).toEpochMilli() })
        }
        val grouped = group(rows, LikedGrouping.Month)
        assertEquals(listOf("Январь 2025", "Декабрь 2024", "Январь 2024", "Дата неизвестна"), grouped.map { it.title })
        assertEquals(listOf("1", "3", "2", "4", "0"), grouped.flatMap { it.tracks }.map { it.id })
    }

    @Test fun allSevenThousandTracksKeepTheirKeysAndAnchorsAcrossGroupingChanges() {
        val genres = listOf(" Rock ", "rock", "Блюз", null, " ", "null")
        val rows = List(7_000) {
            CoreTrackUiItem("$it", "Track", null, loved = true, genre = genres[it % genres.size],
                likedAtMs = if (it % 10 == 0) null else it * 86_400_000L)
        }
        val state = LibraryScreenUiState(true, rows, filter = LibraryFilter.Loved)
        val genre = group(rows, LikedGrouping.Genre)
        assertEquals(4, genre.size)
        assertEquals("Жанр не указан", genre.last().title)
        assertEquals(listOf("0", "1"), genre.single { it.title == "Rock" }.tracks.take(2).map { it.id })
        for (option in LikedGrouping.entries) {
            val groups = group(rows, option)
            val keys = libraryListKeys(state, groups)
            assertEquals("library:favorites-header", keys.first())
            assertEquals(7001 + groups.count { it.title != null }, keys.size)
            assertEquals(keys.size, keys.toSet().size)
            assertEquals(rows.toSet(), groups.flatMap { it.tracks }.toSet())
            assertEquals(rows.map { "library-track:${it.id}" }.toSet(), keys.filter { it.startsWith("library-track:") }.toSet())
        }
    }

    @Test fun albumDetailsSurviveHistoryAndSavedStateAndOlderFormatsRemainReadable() {
        val album = DetailTarget(DetailKind.CatalogRelease, "edition:1", "Июль. Часть 1", "Город: юг", "2024-05")
        val state = CoreProductSavedState(selectedDetail = album)
        assertEquals(state, CoreProductSavedState.decode(state.encode()))
        assertEquals(album, CoreProductSavedState.decodeHistory(CoreProductSavedState.encodeHistory(album)))
        val old = DetailTarget(DetailKind.CatalogRelease, "edition:1")
        assertEquals(old, CoreProductSavedState.decodeHistory("CatalogRelease:edition:1"))
        assertEquals(old, CoreProductSavedState.decode(listOf("3") + state.encode().drop(1).take(10))?.selectedDetail)
    }
}

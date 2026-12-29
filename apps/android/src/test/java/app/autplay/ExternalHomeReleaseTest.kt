package app.autplay

import app.autplay.application.library.CoreReleaseSummary
import java.time.LocalDate
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ExternalHomeReleaseTest {
    private val artist = "00000000-0000-4000-8000-000000000001"
    private val another = "00000000-0000-4000-8000-000000000002"
    private val today = LocalDate.parse("2026-12-24")

    private fun row(
        service: String = "apple", id: String = "123", name: String = "Lights", date: String = "2026-12-20",
        mbid: String = artist,
    ) = buildJsonObject {
        put("source", service)
        put("artist_mbid", mbid)
        put("artist_id", when (service) {
            "listenbrainz" -> mbid
            "spotify" -> "0123456789ABCDEFabcdef"
            else -> "23"
        })
        put("release_id", id)
        put("artist", "A Band")
        put("title", name)
        put("date", date)
    }

    private fun overview(vararg rows: JsonElement) = buildJsonObject {
        put("artist_mbid", artist)
        put("external_releases", JsonArray(rows.toList()))
    }

    @Test fun onlyTypedProviderIdsCanOpenFixedDestinations() {
        val page = overview(
            JsonNull, JsonObject(row() + ("url" to JsonPrimitive("https://invalid.example"))),
            row("unknown"), row(id = "0001"), row(id = "1?x"), row(id = "1/2"), row(id = "1".repeat(20)),
            row(mbid = another), row(name = " "), row(name = "Hidden\u202e"), row("spotify", "123"),
            row("spotify", "/".repeat(22)), row(date = "2026"), row(date = "2026-02-29"),
            JsonObject(row() + ("artist_id" to JsonPrimitive(123))), JsonObject(row() + ("release_id" to JsonPrimitive(123))),
            row("spotify", "0123456789ABCDEFabcdef"), row("yandex", "../1"), row("jamendo", "42#1"),
            row("listenbrainz", "543"), JsonObject(row("listenbrainz", another) + ("artist_id" to JsonPrimitive(another))),
            row(), row("yandex", "456", "Sky"), row("jamendo", "789"), row("listenbrainz", another),
        )
        assertTrue(page.externalReleases(another).isEmpty())
        assertTrue(page.externalReleases(artist, "Other artist").isEmpty())
        val links = page.externalReleases(artist, "a band")
        assertEquals(listOf("https://music.apple.com/album/123", "https://music.yandex.ru/album/456",
            "https://www.jamendo.com/album/789", "https://musicbrainz.org/release/$another"), links.map { it.url })
        assertEquals(listOf(null, null, null, another), links.map { it.coverMbid })
        assertEquals(25, overview(*Array(50) { row(id = (it + 1).toString()) }).externalReleases(artist).size)
        assertFalse(JsonObject(mapOf("external_refreshing" to JsonPrimitive("true"))).externalRefreshing())
    }

    @Test fun windowsKeepPrecisionPreferDaysAndExcludeFutureAndYearOnly() {
        val cards = overview(row(date = "2026-12"), row(id = "2", date = "2026-11"),
            row(id = "3", date = "2026-11-02"), row(id = "4", date = "2027-01"),
            row(id = "5", date = "2026-12-25"), row(id = "6", date = "2026-12-11"),
            row(id = "7", date = "2026")).externalReleases(artist)
        assertEquals(listOf("123"), cards.externalFeedOn(today, 6).recent.map { it.releaseId })
        assertEquals("6", cards.externalFeedOn(today, 6).previous?.releaseId)
        assertEquals(listOf("123", "6"), cards.externalFeedOn(today, 14).recent.map { it.releaseId })
        assertEquals("3", cards.externalFeedOn(today, 14).previous?.releaseId)
    }

    @Test fun linksStayIndependentAndNativeEditionsTakePrecedence() {
        val one = overview(row(), row(id = "2", name = "Another")).externalReleases(artist)
        val two = overview(row("yandex", "321"), row(id = "2", name = "Another")).externalReleases(artist)
        val feeds = listOf(one, two).map { HomeReleaseFeed(external = it.externalFeedOn(today, 6)) }
        val links = feeds.externalSnapshot()
        assertEquals(3, links.recent.size)
        assertEquals(2, links.withoutDuplicates(emptyList()).recent.size)
        val owned = CoreReleaseSummary("vault", "Lights", "A Band", "2026-12", ownedTrackCount = 1)
        assertEquals(listOf("Another"), links.withoutDuplicates(listOf(owned)).recent.map { it.title })
        val single = owned.copy(title = "LIGHTS! – Single", releaseDateText = "2026-12-01")
        assertEquals(listOf("Another"), links.withoutDuplicates(listOf(single)).recent.map { it.title })
        assertEquals(2, links.withoutDuplicates(listOf(single.copy(artistName = "Other"))).recent.size)
        assertTrue(feeds.all { it.cards.isEmpty() })
    }

    @Test fun exactEditionSuppressesTheSameReleaseEvenWithALocalizedTitle() {
        val links = overview(row(), row("listenbrainz", another), row("yandex", "7", "Lights - Single"))
            .externalReleases(artist).externalFeedOn(today, 6)
        assertEquals(another, links.withoutDuplicates(emptyList()).recent.single().coverMbid)
        val native = CoreReleaseSummary("vault", "Огни", "Другой вариант подписи", "2026-12", mbid = another)
        val exact = links.copy(recent = links.recent.filter { it.coverMbid != null })
        assertTrue(exact.withoutDuplicates(listOf(native)).recent.isEmpty())
    }

    @Test fun onlyCuratedNewGroupsSurviveAndExactDayWinsOverMonth() {
        val first = CoreReleaseSummary("old", "Back catalogue", "A Band", "2020", releaseGroup = "old-group")
        val repress = first.copy(stableId = "repress", releaseDateText = "2026-12-24")
        val new = CoreReleaseSummary("new", "Another", "A Band", "2026-12", releaseGroup = "new-group")
        val day = new.copy(stableId = "precise", releaseDateText = "2026-12-21")
        val baselineOnly = new.copy(stableId = "not-latest", releaseGroup = null)
        val latest = listOf(repress, new, day)
        val feed = releaseFeedOn(latest + listOf(first, baselineOnly), today, 6, latestCount = latest.size)
        assertEquals(listOf(day), feed.cards)
        assertNull(feed.lastRelease)
        assertEquals(listOf(new), releaseFeedOn(listOf(new), today, 6).cards)
        for (label in listOf("Reissue", "Remastered 2026", "Переиздание", "Ремастеринг")) {
            val title = "Old ($label)"
            assertTrue(releaseFeedOn(listOf(new.copy(title = title)), today, 6).cards.isEmpty())
            assertTrue(overview(row(name = title)).externalReleases(artist).isEmpty())
        }
    }
}

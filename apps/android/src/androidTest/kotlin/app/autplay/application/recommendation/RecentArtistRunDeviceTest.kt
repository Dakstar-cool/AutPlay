package app.autplay.application.recommendation

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.ListeningEventEntity
import app.autplay.data.local.entity.UserTrackPreferenceEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.domain.LocalId
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class RecentArtistRunDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val minutes = listOf(0, 60, 120, 1440)
    private val artists = listOf("Amber Peak", "Birch Bay", "Copper Hill", "Delta Lake", "Elm Field")
    private val candidates = List(40) { LocalId.random().value }
    private val prior = List(30) { LocalId.random().value }
    private val focus = candidates.filterIndexed { index, _ -> index % artists.size == 0 }

    @Test
    fun generalWaveRecoversAfterOneRunButStaysStableAcrossDays(): Unit = runBlocking {
        assumeTrue(context.packageName == "app.autplay.qa.musicshare")
        val report = File(context.cacheDir, "recent-artist-run.json")
        val data = JSONObject().put("minutesAfterEnd", JSONArray(minutes)).put("previewSize", 20)
        try {
            val split = measure(splitDays = true, evidence = JSONObject().also { data.put("twoDays", it) })
            val run = measure(splitDays = false, evidence = JSONObject().also { data.put("oneRun", it) })
            assertEquals(listOf(4, 4, 4, 4), split)
            assertEquals(listOf(0, 2, 4, 4), run)
        } finally {
            report.writeText(data.toString(2))
        }
    }

    private suspend fun measure(splitDays: Boolean, evidence: JSONObject): List<Int> {
        val name = "qa-recent-run-${LocalId.random().value}.db"
        val profile = LocalId.random().value
        val database = AutPlayDatabase.open(context, name)
        try {
            val dao = database.libraryDao()
            dao.upsertTrackRefs((candidates + prior).mapIndexed { index, ref ->
                val artist = if (index < candidates.size) artists[index % artists.size] else artists.first()
                UserTrackRefEntity(ref, null, null, null, "UNRESOLVED", "Signal $index", artist, null,
                    TRACK_MS, null, "LOCAL_ONLY", null, 0, 1, 1, null, profile)
            })
            suspend fun listen(ref: String, start: Long) {
                database.historyDao().insert(ListeningEventEntity(LocalId.random().value, ref, null,
                    start, TRACK_MS, TRACK_MS, 1.0, "ORGANIC", "GENERAL", null, "NONE", false,
                    "CLEAN", start + TRACK_MS, serverProfileId = profile))
            }

            // Keep the candidate order and last listen identical. Move the first 45 minutes back a day.
            prior.forEachIndexed { index, ref ->
                val offset = if (splitDays && index < 15) DAY_MS else 0L
                listen(ref, END_MS - (prior.size - index) * TRACK_MS - offset)
            }
            val history = dao.recentWaveListens(profile, END_MS - 2 * DAY_MS, END_MS)
            val played = history.sumOf { it.playedMs }
            val days = history.map { it.startedAtMs / DAY_MS }.distinct().size
            assertEquals(prior, history.map { it.refId })
            assertEquals(90 * 60_000L, played)
            assertEquals(if (splitDays) 2 else 1, days)
            evidence.put("playedMs", played).put("days", days).put("events", history.size)

            val counts = minutes.map { elapsed ->
                val selected = dao.selectSongRefs(profile, candidates, END_MS + elapsed * 60_000L,
                    wave = true, generalWave = true)
                assertEquals(candidates.size, selected.size)
                assertEquals(candidates.toSet(), selected.toSet())
                selected.take(20).count { it in focus }
            }
            evidence.put("first20Counts", JSONArray(counts))
            evidence.put("first20Percent", JSONArray(counts.map { it * 100 / 20 }))
            val small = dao.selectSongRefs(profile, focus, END_MS, wave = true, generalWave = true)
            assertEquals(focus, small)
            evidence.put("singleArtistLibrarySize", small.size)
            val otherWave = dao.selectSongRefs(profile, candidates, END_MS, wave = true, balanceArtists = true)
            assertEquals(candidates, otherWave)
            evidence.put("otherWaveUnchanged", otherWave == candidates)

            // Qualify a liked recording for the reserved slot only after measuring the ordinary slots.
            val favorite = focus.first()
            dao.upsertPreference(UserTrackPreferenceEntity(favorite, "LIKED", null, false, "SYNCED", 0, END_MS, profile))
            listen(favorite, END_MS - 5 * DAY_MS)
            listen(favorite, END_MS - 4 * DAY_MS)
            val withFavorite = dao.selectSongRefs(profile, candidates, END_MS, wave = true, generalWave = true)
            assertEquals("LIKED", dao.preference(favorite)?.preference)
            assertEquals(favorite, withFavorite[9])
            evidence.put("favoriteSlot", withFavorite.indexOf(favorite) + 1)
            return counts
        } finally {
            database.close()
            context.deleteDatabase(name)
        }
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        const val TRACK_MS = 180_000L
        const val END_MS = 20_000L * DAY_MS + DAY_MS / 2
    }
}

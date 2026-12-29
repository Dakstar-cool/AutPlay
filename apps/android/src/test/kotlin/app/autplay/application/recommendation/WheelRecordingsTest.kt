package app.autplay.application.recommendation

import app.autplay.data.local.dao.LibraryDao
import app.autplay.data.local.dao.RecentlyPlayedWaveRecording
import app.autplay.data.local.dao.WaveDurationRow
import app.autplay.data.local.dao.WaveRecordingRow
import app.autplay.data.local.entity.UserTrackRefEntity
import java.lang.reflect.Proxy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WheelRecordingsTest {
    private val parent = "running"
    private val branch = "mue:aggressive+running"

    private fun track(ref: String, server: String?, local: String? = null) = UserTrackRefEntity(
        localUserTrackRefId = ref, serverUserTrackRefId = null, localRecordingId = local,
        serverRecordingId = server, resolutionStatus = "RESOLVED", rawTitle = "Same title",
        rawArtist = "Same artist", rawAlbum = null, rawDurationMs = null, resolutionConfidence = null,
        syncState = "CLEAN", serverRowVersion = null, lastLocalSequence = 0, createdAtMs = 1,
        updatedAtMs = 1, deletedAtMs = null, serverProfileId = "owner",
    )

    @Test fun serverAliasesAloneCannotLaunchEitherLevelAndTheThirdRefUnlocksBoth() {
        val recordings = WheelRecordings()
        recordings.include(listOf(track("a", "R", "one"), track("b", "R", "two"), track("c", "S")))
        val candidates = recordings.Candidates()
        candidates.add("a")
        candidates.add("b")
        assertNull(candidates.mix(parent))
        assertNull(candidates.mix(branch, packId = "pack"))
        fun queue(refs: Set<String>) = selectSongs(refs.map {
            WaveRecordingRow(it, "Song $it", "Artist", null, null, catalogRecordingId = if (it == "c") "S" else "R")
        }, emptyList(), wave = true)
        assertEquals(1, queue(candidates.refs).size)

        candidates.add("c")
        val local = requireNotNull(candidates.mix(parent))
        val pack = requireNotNull(candidates.mix(branch, packId = "pack"))
        val mixes = mapOf(parent to local.copy(durationMs = 1_800_000L), branch to pack.copy(durationMs = 1_800_000L))
        assertEquals(listOf(parent), MueWheel.roots(12, HomeWheelSuggestions(mixes = mixes)))
        assertEquals(listOf(branch), MueWheel.children(parent, mixes))
        assertEquals(2, local.recordingCount)
        assertEquals(2, pack.recordingCount)
        assertEquals(setOf("a", "b", "c"), local.trackIds)
        assertEquals(2, queue(local.trackIds).size)
        assertEquals(setOf("b", "c"), queue(local.trackIds - "a").toSet())
    }

    @Test fun localAliasesDoNotCountTwiceAndTheLibraryAndPackQualifySeparately() {
        val recordings = WheelRecordings()
        recordings.include(listOf(track("a", null, "R"), track("b", null, "R"),
            track("c", "R"), track("R", null), track("other", null)))
        val library = recordings.Candidates()
        library.add("a")
        library.add("b")
        assertNull(library.mix(parent))
        library.add("c")
        val fallback = requireNotNull(library.mix(parent))
        assertEquals(2, fallback.recordingCount)
        val pack = recordings.Candidates()
        pack.add("a")
        pack.add("b")
        assertNull(pack.mix(parent, packId = "p", fallback = fallback))
        assertFalse(pack.add("missing"))
        pack.add("R")
        pack.add("other")
        val preferred = requireNotNull(pack.mix(parent, packId = "p", fallback = fallback))
        assertEquals(3, preferred.recordingCount)
        assertEquals(setOf("a", "b", "R", "other"), preferred.trackIds)
        assertEquals(setOf("a", "b", "c"), preferred.libraryFallbackIds)
        val signals = mapOf("a" to 0.4, "b" to 1.25, "c" to 1.0)
        assertEquals(2.25, recordings.contribution(preferred.trackIds + preferred.libraryFallbackIds) {
            signals[it] ?: 0.0
        }, 0.0)
    }

    @Test fun aliasesCannotExhaustTheCapBeforeASecondRecordingArrives() {
        val recordings = WheelRecordings()
        recordings.include(listOf(track("a", "R"), track("b", "R"), track("c", "R"), track("d", "S")))
        val candidates = recordings.Candidates(limit = 3)
        for (ref in listOf("a", "b", "c")) assertTrue(candidates.add(ref))
        assertFalse(candidates.full)
        assertTrue(candidates.add("d"))
        assertEquals(listOf("a", "b", "d"), requireNotNull(candidates.mix(parent)).trackIds.toList())
        assertFalse(candidates.add("a"))
        recordings.include(listOf(track("e", "T")))
        assertTrue(candidates.add("e"))
        assertTrue(candidates.full)
        assertEquals(listOf("a", "d", "e"), candidates.refs.toList())
    }

    @Test fun rankingUsesDistinctCountsForRootsAndChildren() {
        val aliases = setOf("a", "b", "c", "d")
        val sparse = HomeWheelMix(parent, null, aliases, recordingCount = 1, durationMs = 3_600_000L)
        val dense = HomeWheelMix("sport", null, setOf("e", "f", "g"), durationMs = 3_600_000L)
        val pair = "mue:running+genre:rock"
        fun roots(count: Int) = MueWheel.roots(12, HomeWheelSuggestions(
            mixes = mapOf(parent to sparse.copy(recordingCount = count), "sport" to dense)))
        fun children(count: Int) = MueWheel.children(parent, mapOf(
            branch to sparse.copy(genre = branch, recordingCount = count), pair to dense.copy(genre = pair)))
        assertEquals(listOf("sport"), roots(1))
        assertEquals(listOf("sport", parent), roots(2))
        assertEquals(listOf(pair), children(1))
        assertEquals(listOf(pair, branch), children(2))
    }

    @Test fun wheelUsesTheLaunchPolicyForDuplicatesHistoryAndIndependentSources(): Unit = runBlocking {
        val now = 42L * WAVE_DAY_MS
        val rows = listOf("a", "alias", "b", "c", "recent").associateWith { ref ->
            WaveRecordingRow(ref, if (ref == "alias") "A" else ref, "Artist", "SONG", null, catalogRecordingId = ref)
        }
        var historyReads = 0
        var recordingReads = 0
        val dao = Proxy.newProxyInstance(LibraryDao::class.java.classLoader, arrayOf(LibraryDao::class.java)) { _, method, args ->
            when (method.name) {
                "waveDurations" -> (args[1] as List<*>).map { WaveDurationRow(it as String, 900_000L) }
                "waveRecordings" -> {
                    recordingReads++
                    (args[1] as List<*>).map { rows.getValue(it as String) }
                }
                "recentlyPlayedWaveRecordings" -> {
                    historyReads++
                    listOf(RecentlyPlayedWaveRecording(rows.getValue("recent"), now - 1_000))
                }
                else -> error("Unexpected DAO call ${method.name}")
            }
        } as LibraryDao
        fun local(genre: String, vararg refs: String) = HomeWheelMix(genre, null, refs.toSet())
        val reading = NamedWaveMix.Reading.key
        val library = listOf(
            local(reading, "a", "alias"), local("sleep", "a", "recent"),
            local(parent, "a", "alias", "b"), local(branch, "a", "b"),
            local("calm", "a", "recent"), local("sport", "a", "b"),
        ).associateBy { it.genre }
        val ranked = listOf(
            local("sleep", "b", "recent"), local(parent, "a", "recent"),
            local(branch, "a", "c"), local("calm", "a", "c"), local("sport", "a", "b"),
        ).associate { it.genre to it.copy(packId = "pack") }
        val pack = PersonalWaveQueue.WheelPack("pack", now + 1_000, rows.keys, setOf("b"), emptySet(), emptySet())
        val suggestions = HomeWheelRanking.playableMixes(dao, "owner", now, library, ranked, pack)
        assertEquals(now + 1_000, suggestions.nextRefreshAtMs)
        val mixes = suggestions.mixes
        assertEquals(setOf(parent, branch, "calm", "sport"), mixes.keys)
        assertEquals(2, mixes.getValue(parent).recordingCount)
        assertNull(mixes.getValue(parent).packId)
        assertEquals("pack", mixes.getValue(branch).packId)
        assertEquals(setOf("a", "b"), mixes.getValue(branch).libraryFallbackIds)
        assertTrue(mixes.getValue("calm").libraryFallbackIds.isEmpty())
        assertNull(mixes.getValue("sport").packId)
        assertEquals(1, historyReads)
        assertEquals(1, recordingReads)

        // Even a completely hidden wheel must return when the second song becomes playable.
        val sleep = library.filterKeys { it == "sleep" }
        val hidden = HomeWheelRanking.playableMixes(dao, "owner", now, sleep, emptyMap(), null)
        assertTrue(hidden.mixes.isEmpty())
        val refresh = requireNotNull(hidden.nextRefreshAtMs)
        assertEquals(now - 1_000 + WAVE_DAY_MS, refresh)
        // The unplayed song covers the target of one original out of two, so this
        // particular mix keeps the full seven-day window at both early rechecks.
        val afterDay = HomeWheelRanking.playableMixes(dao, "owner", refresh, sleep, emptyMap(), null)
        assertTrue(afterDay.mixes.isEmpty())
        assertEquals(now - 1_000 + 3 * WAVE_DAY_MS, afterDay.nextRefreshAtMs)
        val afterThree = HomeWheelRanking.playableMixes(dao, "owner", requireNotNull(afterDay.nextRefreshAtMs),
            sleep, emptyMap(), null)
        assertTrue(afterThree.mixes.isEmpty())
        assertEquals(now - 1_000 + 7 * WAVE_DAY_MS, afterThree.nextRefreshAtMs)
        val visible = HomeWheelRanking.playableMixes(dao, "owner", requireNotNull(afterThree.nextRefreshAtMs),
            sleep, emptyMap(), null)
        assertEquals(2, visible.mixes.getValue("sleep").recordingCount)
        assertNull(visible.nextRefreshAtMs)
    }

    @Test fun thirtyMinutesIsInclusiveForAllThreeLevelsAndTheTwoSourcesDoNotPoolTime(): Unit = runBlocking {
        val triple = "mue:aggressive+running+genre:rock"
        val tags = HomeWheelRanking.mixTags(
            """{"revision":1,"state":"READY","fields":{"genres":["Rock"],"moods":["aggressive","running"]}}""")
        val keys = setOf("aggressive", "rock", parent, branch, "mue:running+genre:rock", "mue:aggressive+genre:rock", triple)
        assertTrue(tags.containsAll(keys))
        val tooShort = keys.associateWith { HomeWheelMix(it, null, setOf("a", "b"), durationMs = 1_799_999L) }
        assertTrue(MueWheel.roots(12, HomeWheelSuggestions(mixes = tooShort)).isEmpty())
        assertTrue(MueWheel.children(parent, tooShort).isEmpty())
        assertTrue(MueWheel.children(branch, tooShort).isEmpty())
        val times = mutableMapOf<String, Long?>("a" to 900_000L, "b" to 899_999L, "c" to 1L,
            "missing" to null, "bad" to -1L, "overflow" to Long.MAX_VALUE, "neighbor" to 3_600_000L)
        val dao = timedDao(times)
        val common = setOf("a", "b", "missing", "bad", "overflow", "neighbor")
        val library = keys.associateWith { key -> HomeWheelMix(key, null, if (key == triple) common else common + "c") }
        val pack = PersonalWaveQueue.WheelPack("pack", 500L, times.keys, emptySet(), emptySet(), emptySet())
        val primary = keys.associateWith { key -> HomeWheelMix(key, "pack", setOf("a", "c")) }
        suspend fun suggestions() = HomeWheelRanking.playableMixes(dao, "owner", 1L, library, primary, pack) { _, id ->
            id != "neighbor"
        }
        val short = suggestions()
        assertEquals(keys - triple, short.mixes.keys)
        assertTrue(short.mixes.values.all { it.durationMs == 1_800_000L && it.packId == null })
        assertTrue(parent in MueWheel.roots(12, short))
        assertTrue(branch in MueWheel.children(parent, short.mixes))
        assertFalse(triple in MueWheel.children(branch, short.mixes))
        times["b"] = 900_000L
        val full = suggestions()
        assertEquals(1_800_000L, full.mixes.getValue(triple).durationMs)
        assertTrue(triple in MueWheel.children(branch, full.mixes))
        times["b"] = 899_999L
        times["c"] = null
        assertTrue(suggestions().mixes.isEmpty())
    }

    @Test fun thirtyMinutesCanBeReachedPastTheFirstHundredShortTracks(): Unit = runBlocking {
        val times = (1..120).associate { "song-$it" to 15_000L }
        val mix = HomeWheelMix(parent, null, times.keys)
        val visible = HomeWheelRanking.playableMixes(timedDao(times), "owner", 1L,
            mapOf(parent to mix), emptyMap(), null).mixes.getValue(parent)
        assertEquals(120, visible.recordingCount)
        assertEquals(1_800_000L, visible.durationMs)
    }

    private fun timedDao(times: Map<String, Long?>): LibraryDao =
        Proxy.newProxyInstance(LibraryDao::class.java.classLoader, arrayOf(LibraryDao::class.java)) { _, method, args ->
            when (method.name) {
                "waveDurations" -> (args[1] as List<*>).map { WaveDurationRow(it as String, times[it]) }
                "waveRecordings" -> (args[1] as List<*>).map {
                    WaveRecordingRow(it as String, it, "Artist", "SONG", null, catalogRecordingId = it)
                }
                "recentlyPlayedWaveRecordings", "favoriteWaveRefs" -> emptyList<Any>()
                else -> error("Unexpected DAO call ${method.name}")
            }
        } as LibraryDao
}

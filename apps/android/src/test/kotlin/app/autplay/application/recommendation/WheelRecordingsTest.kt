package app.autplay.application.recommendation

import app.autplay.data.local.dao.WaveRecordingRow
import app.autplay.data.local.entity.UserTrackRefEntity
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
        val mixes = mapOf(parent to local, branch to pack)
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
        val sparse = HomeWheelMix(parent, null, aliases, recordingCount = 1)
        val dense = HomeWheelMix("sport", null, setOf("e", "f", "g"))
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
}

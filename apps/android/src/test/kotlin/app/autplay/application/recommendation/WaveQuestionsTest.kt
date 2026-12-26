package app.autplay.application.recommendation

import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionEntity
import app.autplay.data.local.entity.WaveSuitabilityEntity
import app.autplay.domain.LocalId
import app.autplay.playback.PlaybackUiState
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class WaveQuestionsTest {
    private val entries = List(12) {
        NewPlaybackQueueEntry(LocalId.random(), LocalId.random(), "WAVE", "LOCAL_THEN_VAULT")
    }
    private val keys = entries.associate { it.trackRefId.value to "s:${it.trackRefId.value}" }
    private val eighth = entries[7].trackRefId.value
    private fun plan(previous: WaveQuestionEntity? = null, snapshot: String = "one",
                     candidates: Set<String> = setOf(eighth), seed: Int = 0) =
        WaveQuestions.plan(previous, "p", snapshot, "running", entries, keys, candidates, Random(seed))
    private fun second() = requireNotNull(plan(plan(), "two"))
    private fun shown() = WavePrompt(second().copy(shownAtMs = 100L, shownCount = 1L), null)

    @Test fun onlyEverySecondEligibleQueueHasOneFixedSlot() {
        val first = requireNotNull(plan())
        assertNull(first.entry)
        assertNull(plan(first))
        assertNull(plan(first, "skip", emptySet()))
        val second = second()
        assertEquals(8, second.position)
        assertEquals(entries[7].queueEntryId.value, second.entry)
        assertEquals(eighth, second.refId)
        assertEquals(2L, second.eligibleQueues)
        assertNull(plan(second, "two"))
        assertNull(plan(second.copy(shownAtMs = 10L), "repeat"))
        assertNull(requireNotNull(plan(second, "three")).entry)
        assertNull(plan(first.copy(profile = "other"), "two"))
    }

    @Test fun selectionDoesNotReorderAndCoversOnlyEightNineAndTen() {
        val before = entries.toList()
        val positions = (1..80).map { seed -> plan(plan(), "next", keys.keys, seed)?.position }.toSet()
        assertEquals(setOf(8, 9, 10), positions)
        assertEquals(before, entries)
    }

    @Test fun shortQueuesDuplicateRecordingsUnavailableAndManuallyInsertedEntriesAreSkipped() {
        fun candidate(list: List<NewPlaybackQueueEntry>, identities: Map<String, String> = keys) =
            WaveQuestions.plan(plan(), "p", "two", "running", list, identities, setOf(eighth))
        assertNull(candidate(entries.take(9)))
        assertNull(candidate(entries, keys - eighth))
        assertNull(candidate(entries, keys + (entries[1].trackRefId.value to keys.getValue(eighth))))
        assertNull(candidate(entries.toMutableList().apply { set(7, entries[7].copy(sourceOrigin = "LIBRARY")) }))
    }

    @Test fun requirePreparedAudibleTrackAndRespectTasteExclusions() {
        val player = PlaybackUiState(queueSnapshotId = "two", queueEntryId = entries[7].queueEntryId.value,
            localUserTrackRefId = eighth, isPlaying = true, isPrepared = true)
        val track = requireNotNull(AudibleWaveTrack.from("p", player))
        for (invalid in listOf(player.copy(isPlaying = false), player.copy(isPrepared = false),
            player.copy(ended = true), player.copy(unavailableReason = "offline"), player.copy(queueEntryId = null),
            player.copy(sessionExcludedFromTaste = true), player.copy(listenExcludedFromTaste = true))) {
            assertNull(AudibleWaveTrack.from("p", invalid))
        }
        fun matches(current: AudibleWaveTrack = track, position: Long = 7L, theme: String = "running",
                    key: String = keys.getValue(eighth), slot: WaveQuestionEntity = second()) =
            WaveQuestions.matches(slot, current, position, theme, key)
        assertTrue(matches())
        for (other in listOf(track.copy(profile = "other"), track.copy(snapshot = "new"),
            track.copy(entry = "different"), track.copy(ref = "next"))) assertFalse(matches(other))
        assertFalse(matches(position = 8))
        assertFalse(matches(theme = "workout"))
        assertFalse(matches(key = "s:replacement"))
        assertFalse(matches(slot = second().copy(dismissed = true)))
    }

    @Test fun correctionsUndoAndReplaysKeepOneExplicitEvent() {
        val original = shown()
        val yes = WaveQuestions.change(original, WaveFit.STRONG, 200, "first")
        assertSame(yes, WaveQuestions.change(yes, WaveFit.STRONG, 201, "duplicate"))
        val changed = WaveQuestions.change(yes, WaveFit.NO, 220, "corrected")
        val response = requireNotNull(changed.answer)
        assertEquals("corrected", response.eventId)
        assertEquals(100L, response.shownAtMs)
        assertEquals(220L, response.answeredAtMs)
        assertEquals(8, response.queuePosition)
        assertEquals("running", response.theme)
        assertEquals(keys.getValue(eighth), response.recordingKey)
        assertEquals(1L, changed.slot.answeredCount)
        assertEquals(original, WaveQuestions.change(changed, null, 300, "undo"))
        assertThrows(IllegalArgumentException::class.java) {
            WaveQuestions.change(WavePrompt(second(), null), WaveFit.NO, 0, "not-shown")
        }
    }

    @Test fun unsureIsNeutralAndNoDoesNotChangeOtherThemes() {
        val lists = mapOf("gym" to mapOf("running" to .6, "workout" to 1.0))
        val members = listOf(PlaylistWaveMember("gym", eighth))
        fun weights(choice: WaveFit) = PlaylistWaveWeights.combine(lists, members,
            listOf(WaveSuitabilityEntity("p", eighth, "running", choice)))
        val neutral = weights(WaveFit.UNSURE)
        assertEquals(lists["gym"], neutral.byTrack[eighth])
        assertTrue(neutral.answered(eighth, "running"))
        assertFalse(neutral.rejects(eighth, "running"))
        val declined = weights(WaveFit.NO)
        assertTrue(declined.rejects(eighth, "running"))
        assertEquals(mapOf("workout" to 1.0), declined.byTrack[eighth])
        assertFalse(declined.rejects(eighth, "workout"))
        val partial = weights(WaveFit.PARTIAL).forTheme("running").getValue(eighth)
        assertTrue(partial > 1.0)
        assertTrue(partial < weights(WaveFit.STRONG).forTheme("running").getValue(eighth))
    }

    @Test fun unknownAndDuplicateAliasesDoNotCountAsAdditionalVotes() {
        val from = WaveSuitabilityEntity("p", "song", "workout", WaveFit.STRONG, "s:1")
        val to = from.copy(theme = "running", choice = WaveFit.PARTIAL)
        fun score(vararg answers: WaveSuitabilityEntity) =
            PlaylistThemes.Index(emptyMap(), answers.toList()).weights("Тренировка")
        assertEquals(score(), score(from, to.copy(choice = WaveFit.UNSURE)))
        assertEquals(score(from, to), score(from, to, from.copy(refId = "alias"), to.copy(refId = "alias")))
    }
}

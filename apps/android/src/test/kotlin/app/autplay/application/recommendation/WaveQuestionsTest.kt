package app.autplay.application.recommendation

import app.autplay.application.playback.NewPlaybackQueueEntry
import app.autplay.data.local.dao.PlaylistWaveMember
import app.autplay.data.local.entity.WaveFit
import app.autplay.data.local.entity.WaveQuestionDisplayEntity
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
                     candidates: Set<String> = setOf(eighth), seed: Int = 0,
                     lastShown: WaveQuestionDisplayEntity? = previous?.let(WaveQuestions::displayed)) =
        WaveQuestions.plan(previous, "p", snapshot, "running", entries, keys, candidates, Random(seed), lastShown)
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

    @Test fun interveningQuietQueueDoesNotForgetTheLastShownRecording() {
        val last = shown().slot.copy(dismissed = true)
        val ninth = entries[8].trackRefId.value
        val quiet = requireNotNull(plan(last, "three", setOf(ninth)))
        assertNull(quiet.entry)
        assertNull(quiet.shownAtMs)
        assertNull(quiet.position)
        assertEquals(1L, quiet.shownCount)
        assertEquals(0L, quiet.answeredCount)
        assertNull(quiet.refId)
        assertNull(quiet.recordingKey)
        val marker = requireNotNull(WaveQuestions.displayed(last))
        assertNull(plan(quiet, "repeat", lastShown = marker))
        val other = requireNotNull(plan(quiet, "next", setOf(eighth, ninth), lastShown = marker))
        assertEquals(4L, other.eligibleQueues)
        assertEquals(ninth, other.refId)
        assertEquals(9, other.position)
        assertNull(other.shownAtMs)
        assertFalse(other.dismissed)
    }

    @Test fun anAliasCannotRepeatAShownQuestionButAnUnseenSlotIsNotAVote() {
        val ninth = entries[8].trackRefId.value
        val quiet = requireNotNull(plan(shown().slot, "three", setOf(ninth)))
        val nextKeys = keys + (ninth to keys.getValue(eighth)) + (eighth to "s:other")
        assertNull(WaveQuestions.plan(quiet, "p", "four", "running", entries, nextKeys, setOf(ninth),
            lastShown = WaveQuestions.displayed(shown().slot)))
        val unshown = requireNotNull(plan(second(), "three", setOf(ninth)))
        assertEquals(eighth, requireNotNull(plan(unshown, "four")).refId)
    }

    @Test fun anUnseenScheduledQuestionCannotEraseTheLastRealDisplay() {
        val displayed = shown().slot.copy(dismissed = true)
        val a = requireNotNull(WaveQuestions.displayed(displayed))
        assertEquals(WaveQuestionDisplayEntity("p", eighth, keys.getValue(eighth)), a)
        assertEquals("WaveQuestionDisplayEntity(<redacted>)", a.toString())
        val ninth = entries[8].trackRefId.value
        val quiet = requireNotNull(plan(displayed, "three", setOf(ninth)))
        val unshown = requireNotNull(plan(quiet, "four", setOf(ninth), lastShown = a))
        assertEquals(ninth, unshown.refId)
        assertNull(WaveQuestions.displayed(unshown))
        assertNull(plan(unshown, "five", lastShown = a))
        val aliasKeys = keys + (ninth to keys.getValue(eighth)) + (eighth to "s:other")
        assertNull(WaveQuestions.plan(unshown, "p", "five", "running", entries, aliasKeys,
            setOf(ninth), lastShown = a))
        val fifth = requireNotNull(plan(unshown, "five", setOf(ninth), lastShown = a))
        assertEquals(5L, fifth.eligibleQueues)
        assertEquals(1L, fifth.shownCount)
        assertNull(plan(fifth, "six", lastShown = a))
        assertEquals(ninth, requireNotNull(plan(fifth, "six", setOf(eighth, ninth), lastShown = a)).refId)
        val b = requireNotNull(WaveQuestions.displayed(unshown.copy(shownAtMs = 200L, shownCount = 2L)))
        assertEquals(eighth, requireNotNull(plan(fifth, "six", lastShown = b)).refId)
        assertNull(plan(fifth, "six", lastShown = a.copy(profile = "other")))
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

    @Test fun aReboundReferenceAllowsANewQuestionWithoutCarryingOverTheOldAnswer() {
        val old = requireNotNull(WaveQuestions.change(shown(), WaveFit.NO, 110, "old").answer)
        val next = second().copy(snapshot = "later", recordingKey = "s:replacement",
            eligibleQueues = 4, shownCount = 1, answeredCount = 1)
        val pending = requireNotNull(WaveQuestions.promptForSlot(next, old))
        assertNull(pending.answer)
        assertEquals(next, pending.slot)
        val visible = requireNotNull(WaveQuestions.promptForSlot(next.copy(shownAtMs = 200, shownCount = 2), old))
        assertEquals(visible, pending.copy(slot = visible.slot))
        assertNull(visible.answer)
        assertEquals("WavePrompt(<redacted>)", visible.toString())
        assertSame(visible, WaveQuestions.change(visible, null, 201, "no-op"))
        val fresh = WaveQuestions.change(visible, WaveFit.STRONG, 202, "new")
        val answer = requireNotNull(fresh.answer)
        assertEquals("s:replacement", answer.recordingKey)
        assertEquals("new", answer.eventId)
        assertEquals(2L, fresh.slot.answeredCount)
        assertEquals(fresh, WaveQuestions.promptForSlot(fresh.slot, answer))
        val cleared = WaveQuestions.change(fresh, null, 203, "undo")
        assertNull(cleared.answer)
        assertEquals(1L, cleared.slot.answeredCount)
        assertEquals(cleared, WaveQuestions.promptForSlot(cleared.slot, null))
    }

    @Test fun aNewQuestionCannotReuseAnotherDisplayOrOverwriteALegacyDecision() {
        val current = WaveQuestions.change(shown(), WaveFit.PARTIAL, 120, "current")
        val answer = requireNotNull(current.answer)
        assertEquals(current, WaveQuestions.promptForSlot(current.slot, answer))
        assertNull(WaveQuestions.promptForSlot(second(), answer))
        assertNull(WaveQuestions.promptForSlot(second(), answer.copy(shownAtMs = null)))
        assertNull(WaveQuestions.promptForSlot(current.slot.copy(shownAtMs = 300), answer))
        val legacy = WaveSuitabilityEntity("p", eighth, "running", WaveFit.NO)
        assertNull(WaveQuestions.promptForSlot(second(), legacy))
        assertNull(WaveQuestions.promptForSlot(current.slot, legacy))
    }

    @Test fun staleAnswerComparisonIsScopedToTheExactOwnerReferenceAndTheme() {
        val old = requireNotNull(WaveQuestions.change(shown(), WaveFit.NO, 110, "old").answer)
        val slot = shown().slot.copy(recordingKey = "s:replacement", shownAtMs = 200)
        for (different in listOf(old.copy(profile = "other"), old.copy(theme = "workout"), old.copy(refId = "other"))) {
            assertNull(WaveQuestions.promptForSlot(slot, different))
        }
        val expected = requireNotNull(WaveQuestions.promptForSlot(slot, old))
        assertNotEquals(expected, WaveQuestions.promptForSlot(slot, old.copy(eventId = "changed")))
        assertNotEquals(expected, WaveQuestions.promptForSlot(slot, old.copy(choice = WaveFit.PARTIAL)))
        assertNotEquals(expected, WaveQuestions.promptForSlot(slot, null))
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

    @Test fun correctedAnswerAppliesToAllAliasesOnceRegardlessOfRowOrder() {
        val no = WaveSuitabilityEntity("p", "one", "running", WaveFit.NO, "s:1", "a", 100)
        val yes = no.copy(refId = "two", choice = WaveFit.STRONG, eventId = "b", answeredAtMs = 101)
        val paired = no.copy(theme = "workout", choice = WaveFit.PARTIAL, eventId = "c")
        val expected = PlaylistThemes.Index(emptyMap(), listOf(yes, paired)).weights("Тренировка")
        val rows = listOf(no, yes, paired, no.copy(refId = "two"), yes.copy(refId = "one"), yes)
        for (answers in listOf(rows, rows.reversed())) {
            val result = PlaylistWaveWeights.combine(emptyMap(), emptyList(), answers)
            for (ref in listOf("one", "two")) {
                assertFalse(result.rejects(ref, "running"))
                assertEquals(1.25, result.forTheme("running").getValue(ref), 0.0)
            }
            assertEquals(expected, PlaylistThemes.Index(emptyMap(), answers).weights("Тренировка"))
        }
    }

    @Test fun legacyRepliesStayLocalAndProfileMixingIsRejected() {
        val old = WaveSuitabilityEntity("p", "one", "running", WaveFit.NO)
        val decision = old.copy(refId = "two", recordingKey = "s:1", choice = WaveFit.PARTIAL,
            eventId = "event", answeredAtMs = 20)
        val other = decision.copy(refId = "three", recordingKey = "s:2", choice = WaveFit.NO)
        val current = listOf(old, decision, other).currentWaveAnswers().associateBy { it.refId }
        assertEquals(old, current["one"])
        assertEquals(decision, current["two"])
        assertEquals(other, current["three"])
        assertThrows(IllegalArgumentException::class.java) {
            listOf(decision, decision.copy(profile = "another")).currentWaveAnswers()
        }
        val updated = listOf(old, decision, decision.copy(refId = "one")).currentWaveAnswers()
        assertEquals(2, updated.size)
        assertTrue(updated.all { it.choice == WaveFit.PARTIAL })
    }

    @Test fun unsureCorrectionReplacesEarlierSignalWithoutCreatingAnotherVote() {
        val reject = WaveSuitabilityEntity("p", "one", "running", WaveFit.NO, "s:1", "a", 100)
        val unsure = reject.copy(choice = WaveFit.UNSURE, eventId = "b", refId = "two")
        val paired = reject.copy(theme = "workout", choice = WaveFit.STRONG, eventId = "c")
        val lists = mapOf("gym" to mapOf("running" to .6))
        val members = listOf("one", "two").map { PlaylistWaveMember("gym", it) }
        val base = PlaylistThemes.Index(emptyMap()).weights("Тренировка")
        for (answers in listOf(listOf(reject, unsure, paired), listOf(unsure, paired, reject))) {
            val result = PlaylistWaveWeights.combine(lists, members, answers)
            for (ref in listOf("one", "two")) {
                assertTrue(result.answered(ref, "running"))
                assertFalse(result.rejects(ref, "running"))
                assertEquals(.6, result.forTheme("running").getValue(ref), 0.0)
            }
            assertEquals(base, PlaylistThemes.Index(emptyMap(), answers).weights("Тренировка"))
        }
    }
}

package app.autplay.application.recommendation

import app.autplay.data.local.entity.WaveFit
import app.autplay.domain.DeviceId
import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class WaveAnswerSyncTest {
    private val firstId = "00000000-0000-4000-8000-000000000001"
    private val recording = "00000000-0000-4000-8000-000000000002"
    private fun id() = UUID.randomUUID().toString()
    private val owner = WaveAnswerBinding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        DeviceId.random(), identityEpoch = 1, sessionId = id(), sessionGeneration = 0)
    private val otherPhone = owner.copy(profileId = UUID.randomUUID(), bindingId = UUID.randomUUID(),
        deviceId = DeviceId.random(), sessionId = id())
    private val a = WaveAnswerSession(owner, supported = true)
    private val b = WaveAnswerSession(otherPhone, supported = true)
    private val first = WaveAnswerSync(owner, recording, "running")
    private val second = WaveAnswerSync(otherPhone, recording, "running")
    private val sample = WaveAnswerMutation(firstId, recording, "running", 0, WaveFit.STRONG,
        2000, 1000, "playlist-indirect-v1", 8)

    /** Synthetic per-owner, per-track, per-theme service. No application transport involved. */
    private class Service {
        private var head: WaveAnswerState? = null
        private val accepted = mutableMapOf<String, WaveAnswerMutation>()
        fun state() = WaveAnswerWire.encodeState(head)

        fun post(request: WaveAnswerMutation): WaveAnswerStatus {
            val m = WaveAnswerWire.decodeMutation(WaveAnswerWire.encodeMutation(request))
            val known = accepted[m.eventId]
            if (known != null) {
                require(known == m)
                return WaveAnswerStatus.REPLAY
            }
            if ((head?.revision ?: 0L) != m.baseRevision) return WaveAnswerStatus.CONFLICT
            head = WaveAnswerState(m.baseRevision + 1, m)
            accepted[m.eventId] = m
            return WaveAnswerStatus.APPLIED
        }
    }

    private val service = Service()

    private fun start(): WaveAnswerMutation {
        assertTrue(first.edit(owner, firstId, WaveFit.STRONG, 2000, 1000, 8))
        return requireNotNull(first.begin(a)).also { assertEquals(sample, it) }
    }

    private fun send(client: WaveAnswerSync, session: WaveAnswerSession, expected: WaveAnswerStatus) {
        val request = requireNotNull(client.begin(session))
        val status = service.post(request)
        assertEquals(expected, status)
        assertTrue(client.finish(session, request, status, service.state()))
    }

    @Test fun exactWireVectorAndPrivateContext() {
        val request = start()
        val raw = """{"event_id":"$firstId","recording_id":"$recording","theme":"running","base_revision":0,"choice":"STRONG","answered_at_ms":2000,"shown_at_ms":1000,"algorithm_version":"playlist-indirect-v1","position":8}"""
        assertEquals(raw, WaveAnswerWire.encodeMutation(request))
        val state = WaveAnswerState(1, request)
        assertEquals("""{"revision":1,"mutation":$raw}""", WaveAnswerWire.encodeState(state))
        assertEquals(state, WaveAnswerWire.decodeState(WaveAnswerWire.encodeState(state)))
        assertNull(WaveAnswerWire.decodeState("null"))
        for (value in listOf(owner, a, request, state, first)) {
            for (secret in listOf(owner.profileId.toString(), owner.ownerId.toString(), owner.sonaId.toString(),
                owner.bindingId.toString(), owner.deviceId.value, owner.sessionId, firstId, recording, "running", "STRONG")) {
                assertFalse(value.toString().contains(secret))
                if (secret !in setOf(firstId, recording, "running", "STRONG")) assertFalse(raw.contains(secret))
            }
        }
    }

    @Test fun onlyConfirmedRecordingsAndKnownAxesOrBranchesArePortable() {
        val v7 = sample.copy(recordingId = "01941111-1111-7abc-8111-111111111111")
        assertEquals(v7, WaveAnswerWire.decodeMutation(WaveAnswerWire.encodeMutation(v7)))
        for (invalid in listOf("l:$recording", "r:$recording", "s:$recording", "0-0-0-0-0", UUID(0, 0).toString())) {
            assertThrows(IllegalArgumentException::class.java) { WaveAnswerSync(owner, invalid, "running") }
        }
        for (theme in listOf("Running", "mue:unrecognized", "genre_other", "arbitrary playlist title")) {
            assertThrows(IllegalArgumentException::class.java) { WaveAnswerSync(owner, recording, theme) }
        }
        for (theme in listOf("running", "tag:ambient", "mue:aggressive+genre:rock")) {
            for (choice in WaveFit.entries) {
                val m = sample.copy(theme = theme, choice = choice)
                assertEquals(m, WaveAnswerWire.decodeMutation(WaveAnswerWire.encodeMutation(m)))
            }
        }
    }

    @Test fun strictKeysNumbersAndRedactedErrors() {
        val raw = WaveAnswerWire.encodeMutation(sample)
        for (bad in listOf(
            raw.replaceFirst("{", "{\"profile_id\":\"private\","),
            raw.replaceFirst("{", "{\"choice\":\"NO\","),
            raw.replace("event_id", "unrelated"), raw.replace(firstId, "not-a-uuid"),
            raw.replace("STRONG", "LIKE"), raw.replace("STRONG", "strong"),
            raw.replace("playlist-indirect-v1", "unknown"), raw.replace("running", "private"),
            raw.replace("2000", "999"), raw.replace("1000", "0"), raw.replace("2000", "true"),
            raw.replace("2000", "2000.0"), raw.replace("2000", "\"2000\""),
            raw.replace("2000", "9223372036854775808"), raw.replace(":8}", ":4294967304}"),
            raw.replace(":8}", ":7}"), raw.replace(":8}", ":11}"), raw.replace(":0,", ":-1,"),
            raw.replace("\"STRONG\"", "null"), raw.replace("1000", "null"),
        )) {
            val error = assertThrows(IllegalArgumentException::class.java) { WaveAnswerWire.decodeMutation(bad) }
            assertEquals("WAVE_ANSWER_INVALID", error.message)
        }
        val state = WaveAnswerWire.encodeState(WaveAnswerState(1, sample))
        for (bad in listOf(state.replace(":1,", ":0,"), state.replace(":1,", ":2,"),
            state.replaceFirst("{", "{\"extra\":false,"), state.replace("mutation", "missing"))) {
            assertThrows(IllegalArgumentException::class.java) { WaveAnswerWire.decodeState(bad) }
        }
        val last = WaveAnswerState(Long.MAX_VALUE, sample.copy(baseRevision = Long.MAX_VALUE - 1))
        assertEquals(last, WaveAnswerWire.decodeState(WaveAnswerWire.encodeState(last)))
    }

    @Test fun unsupportedServerRevokedSessionAndWrongOwnerDoNotExposeOrApplyChoices() {
        val offline = a.copy(supported = false)
        assertTrue(first.edit(owner, firstId, WaveFit.STRONG, 2000, 1000, 8))
        assertNull(first.begin(offline))
        assertEquals(sample, first.current(owner))
        val request = requireNotNull(first.begin(a))
        val status = service.post(request)
        val state = service.state()
        for (session in listOf(null, offline, b, a.copy(binding = owner.copy(profileId = UUID.randomUUID())),
            a.copy(binding = owner.copy(bindingId = UUID.randomUUID())),
            a.copy(binding = owner.copy(ownerId = UUID.randomUUID())),
            a.copy(binding = owner.copy(deviceId = DeviceId.random())),
            a.copy(binding = owner.copy(identityEpoch = 2)),
            a.copy(binding = owner.copy(sessionId = id())),
            a.copy(binding = owner.copy(sessionGeneration = 1)),
            a.copy(binding = owner.copy(sonaId = UUID.randomUUID())))) {
            assertNull(first.begin(session))
            assertFalse(first.finish(session, request, status, state))
            assertFalse(first.receive(session, a, state))
            assertFalse(first.receive(a, session, state))
            if (session?.binding != owner) {
                assertNull(first.current(session?.binding))
                assertFalse(first.edit(session?.binding, id(), null, 3000))
            }
        }
        assertSame(request, first.begin(a))
        assertTrue(first.finish(a, request, status, state))
        assertNull(first.begin(a))
    }

    @Test fun oldSessionCannotCompleteARequestOnItsSuccessorWithTheSameBindingId() {
        val successor = owner.copy(sessionId = id(), sessionGeneration = 1)
        val live = WaveAnswerSession(successor, supported = true)
        val client = WaveAnswerSync(successor, recording, "running")
        assertTrue(client.edit(successor, firstId, WaveFit.STRONG, 2000, 1000, 8))
        assertNull(client.begin(a))
        val request = requireNotNull(client.begin(live))
        val status = service.post(request)
        assertFalse(client.finish(a, request, status, service.state()))
        assertFalse(client.receive(a, live, service.state()))
        assertFalse(client.receive(live, a, service.state()))
        assertFalse(client.finish(a, request, WaveAnswerStatus.CONFLICT, "null"))
        assertFalse(client.requiresRebind(successor))
        assertSame(request, client.begin(live))
        assertTrue(client.finish(live, request, status, service.state()))
    }

    private fun undoOnOtherPhone(): String {
        val old = service.state()
        assertTrue(second.receive(b, b, old))
        assertTrue(second.edit(otherPhone, id(), null, 500))
        send(second, b, WaveAnswerStatus.APPLIED)
        return old
    }

    @Test fun newerGetBeforeLostPostRetryPreservesTheReceiptAndAcceptsTheRemoteUndo() {
        val request = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(request))
        val old = undoOnOtherPhone()
        assertTrue(first.receive(a, a, service.state()))
        assertSame(request, first.begin(a))
        send(first, a, WaveAnswerStatus.REPLAY)
        assertEquals(WaveAnswerWire.decodeState(service.state())?.mutation, first.current(owner))
        assertNull(first.conflict(owner))
        assertNull(first.begin(a))
        assertFalse(first.receive(a, a, old))
    }

    @Test fun delayedAppliedAfterNewerGetCannotResurrectAnUndoneAnswer() {
        val request = start()
        val applied = service.post(request)
        val old = undoOnOtherPhone()
        assertTrue(first.receive(a, a, service.state()))
        assertTrue(first.finish(a, request, applied, old))
        assertEquals(WaveAnswerWire.decodeState(service.state())?.mutation, first.current(owner))
        assertNull(first.conflict(owner))
        assertNull(first.begin(a))
    }

    @Test fun matchingGetBeforeReplayCannotRebaseALocalCorrectionPastAnotherPhonesUndo() {
        val request = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(request))
        val old = undoOnOtherPhone()
        assertTrue(first.edit(owner, id(), WaveFit.PARTIAL, 2001, 1000, 8))
        assertTrue(first.receive(a, a, old))
        assertSame(request, first.begin(a))
        send(first, a, WaveAnswerStatus.REPLAY)
        assertEquals(WaveFit.PARTIAL, first.current(owner)?.choice)
        assertEquals(WaveAnswerWire.decodeState(service.state()), first.conflict(owner))
        assertNull(first.begin(a))
        assertTrue(first.acceptRemote(owner, 2))
        assertEquals(WaveAnswerWire.decodeState(service.state())?.mutation, first.current(owner))
    }

    @Test fun correctionWhilePostAndNewerGetsOverlapRequiresExplicitResolutionAtLatestRevision() {
        val request = start()
        val applied = service.post(request)
        val old = undoOnOtherPhone()
        val undone = service.state()
        assertTrue(first.receive(a, a, undone))
        assertTrue(first.edit(owner, id(), WaveFit.PARTIAL, 2001, 1000, 8))
        assertTrue(second.edit(otherPhone, id(), WaveFit.NO, 800, 700, 9))
        send(second, b, WaveAnswerStatus.APPLIED)
        assertTrue(first.receive(a, a, service.state()))
        assertFalse(first.receive(a, a, undone))
        assertSame(request, first.begin(a))
        assertTrue(first.finish(a, request, applied, old))
        assertEquals(WaveFit.PARTIAL, first.current(owner)?.choice)
        assertEquals(WaveAnswerWire.decodeState(service.state()), first.conflict(owner))
        assertNull(first.begin(a))
        assertFalse(first.acceptRemote(owner, 2))
        assertTrue(first.acceptRemote(owner, 3))
        assertEquals(WaveFit.NO, first.current(owner)?.choice)
    }

    @Test fun competingGetCannotTurnAGenuinePostConflictIntoAnAcknowledgement() {
        val request = start()
        assertTrue(second.edit(otherPhone, id(), null, 500))
        send(second, b, WaveAnswerStatus.APPLIED)
        assertTrue(first.receive(a, a, service.state()))
        assertSame(request, first.begin(a))
        assertFalse(first.finish(a, request, WaveAnswerStatus.APPLIED,
            WaveAnswerWire.encodeState(WaveAnswerState(1, request))))
        send(first, a, WaveAnswerStatus.CONFLICT)
        assertEquals(request, first.current(owner))
        assertEquals(WaveAnswerWire.decodeState(service.state()), first.conflict(owner))
        assertNull(first.begin(a))
    }

    @Test fun rollbackConflictStopsThisBindingEvenAcrossRetriesAndKeepsTheLocalCorrection() {
        start()
        send(first, a, WaveAnswerStatus.APPLIED)
        val older = service.state()
        assertTrue(first.edit(owner, id(), null, 2200))
        send(first, a, WaveAnswerStatus.APPLIED)
        for (rollback in listOf("null", older)) {
            val client = WaveAnswerSync(owner, recording, "running")
            assertTrue(client.receive(a, a, service.state()))
            assertTrue(client.edit(owner, id(), WaveFit.NO, 2300, 1000, 8))
            val sent = requireNotNull(client.begin(a))
            assertTrue(client.edit(owner, id(), WaveFit.UNSURE, 2400, 1000, 8))
            val local = client.current(owner)
            assertFalse(client.finish(a, sent, WaveAnswerStatus.CONFLICT, older.replace(recording, id())))
            assertFalse(client.requiresRebind(owner))
            assertSame(sent, client.begin(a))
            assertFalse(client.finish(a, sent, WaveAnswerStatus.CONFLICT, rollback))
            assertTrue(client.requiresRebind(owner))
            assertFalse(client.requiresRebind(otherPhone))
            assertNull(client.begin(a))
            assertFalse(client.edit(owner, id(), null, 2500))
            assertFalse(client.acceptRemote(owner, 2))
            assertFalse(client.receive(a, a, service.state()))
            assertFalse(client.finish(a, sent, WaveAnswerStatus.APPLIED,
                WaveAnswerWire.encodeState(WaveAnswerState(3, sent))))
            assertEquals(local, client.current(owner))
            val rebound = owner.copy(bindingId = UUID.randomUUID(), sessionId = id())
            val live = WaveAnswerSession(rebound, supported = true)
            assertNull(client.begin(live))
            val fresh = WaveAnswerSync(rebound, recording, "running")
            assertFalse(fresh.receive(a, live, rollback))
            assertTrue(fresh.receive(live, live, rollback))
            assertNull(fresh.begin(live))
        }
    }

    @Test fun lostAcknowledgementDoesNotOvertakeAnOfflineCorrection() {
        val sent = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(sent))
        val firstState = service.state()
        assertTrue(first.edit(owner, id(), WaveFit.PARTIAL, 2010, 1000, 8))
        assertSame(sent, first.begin(a))
        send(first, a, WaveAnswerStatus.REPLAY)
        assertEquals(1L, requireNotNull(first.current(owner)).baseRevision)
        assertEquals(WaveFit.PARTIAL, first.current(owner)?.choice)
        send(first, a, WaveAnswerStatus.APPLIED)
        assertFalse(first.finish(a, sent, WaveAnswerStatus.REPLAY, firstState))
        assertFalse(first.receive(a, a, firstState))
        assertTrue(second.receive(b, b, service.state()))
        assertEquals(WaveFit.PARTIAL, second.current(otherPhone)?.choice)
        assertThrows(IllegalArgumentException::class.java) { service.post(sent.copy(choice = WaveFit.NO)) }
    }

    @Test fun staleReplayDoesNotResurrectAnAnswerDeletedOnAnotherPhone() {
        val sent = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(sent))
        val old = service.state()
        assertTrue(second.receive(b, b, old))
        assertTrue(second.edit(otherPhone, id(), null, 500))
        assertNull(second.current(otherPhone)?.choice)
        send(second, b, WaveAnswerStatus.APPLIED)
        val cleared = service.state()
        val tombstone = requireNotNull(WaveAnswerWire.decodeState(cleared))
        assertEquals(2L, tombstone.revision)
        assertNull(tombstone.mutation.choice)
        for (k in listOf("choice", "shown_at_ms", "algorithm_version", "position")) {
            assertTrue(cleared.contains("\"$k\":null"))
        }
        send(first, a, WaveAnswerStatus.REPLAY)
        assertEquals(tombstone.mutation, first.current(owner))
        assertFalse(first.receive(a, a, old))
        assertFalse(first.receive(a, a, "null"))
        assertTrue(first.receive(a, a, cleared))
        assertNull(first.begin(a))
    }

    @Test fun concurrentOfflineDecisionsRequireAnExplicitResolutionAtTheObservedRevision() {
        assertTrue(first.receive(a, a, "null"))
        start()
        assertTrue(second.edit(otherPhone, id(), WaveFit.NO, 9999, 9000, 9))
        send(first, a, WaveAnswerStatus.APPLIED)
        send(second, b, WaveAnswerStatus.CONFLICT)
        assertEquals(WaveFit.NO, second.current(otherPhone)?.choice)
        assertEquals(WaveFit.STRONG, second.conflict(otherPhone)?.mutation?.choice)
        assertNull(second.conflict(owner))
        assertNull(second.begin(b))
        assertFalse(second.edit(otherPhone, id(), null, 10000))
        assertFalse(second.acceptRemote(otherPhone, 2))
        assertFalse(second.acceptRemote(owner, 1))
        assertTrue(second.edit(otherPhone, id(), WaveFit.UNSURE, 800, 700, 10, resolveRevision = 1))
        send(second, b, WaveAnswerStatus.APPLIED)
        assertTrue(first.receive(a, a, service.state()))
        assertEquals(WaveFit.UNSURE, first.current(owner)?.choice)
        assertNull(second.conflict(otherPhone))
    }

    @Test fun pullingNewerRevisionsNeverSilentlyDiscardsLocalChanges() {
        start()
        assertTrue(second.edit(otherPhone, id(), WaveFit.NO, 2100, 1000, 8))
        send(first, a, WaveAnswerStatus.APPLIED)
        assertTrue(second.receive(b, b, service.state()))
        assertTrue(first.edit(owner, id(), null, 2001))
        send(first, a, WaveAnswerStatus.APPLIED)
        assertTrue(second.receive(b, b, service.state()))
        assertFalse(second.acceptRemote(otherPhone, 1))
        assertTrue(second.acceptRemote(otherPhone, 2))
        assertNull(second.current(otherPhone)?.choice)
        assertNull(second.begin(b))
    }

    @Test fun reverseClockKeepsLocalDecisionButNeverSendsInvalidTimestamps() {
        assertTrue(first.edit(owner, firstId, WaveFit.NO, 900, 1000, 8))
        val local = requireNotNull(first.current(owner))
        assertEquals(WaveFit.NO, local.choice)
        assertNull(first.begin(a))
        assertThrows(IllegalArgumentException::class.java) { WaveAnswerWire.encodeMutation(local) }
        assertTrue(first.edit(owner, id(), null, -1))
        assertNull(first.begin(a))
        assertTrue(first.edit(owner, id(), WaveFit.PARTIAL, 1000, 1000, 8))
        send(first, a, WaveAnswerStatus.APPLIED)
    }

    @Test fun mismatchedTargetWrongStatusAndChangedEventCannotAcknowledgeARequest() {
        val request = start()
        for (bad in listOf(sample.copy(recordingId = id()), sample.copy(theme = "sleep"),
            sample.copy(choice = WaveFit.NO), sample.copy(eventId = id()))) {
            val raw = WaveAnswerWire.encodeState(WaveAnswerState(1, bad))
            assertFalse(first.finish(a, request, WaveAnswerStatus.APPLIED, raw))
            assertFalse(first.finish(a, request, WaveAnswerStatus.REPLAY, raw))
            assertSame(request, first.begin(a))
        }
        assertFalse(first.finish(a, request, WaveAnswerStatus.CONFLICT,
            WaveAnswerWire.encodeState(WaveAnswerState(1, request))))
        assertFalse(first.finish(a, request, WaveAnswerStatus.APPLIED, "null"))
        assertFalse(first.receive(a, a, "{}"))
        assertSame(request, first.begin(a))
    }
}

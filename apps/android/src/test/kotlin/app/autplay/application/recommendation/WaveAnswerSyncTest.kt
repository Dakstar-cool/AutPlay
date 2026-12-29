package app.autplay.application.recommendation

import app.autplay.data.local.entity.WaveFit
import app.autplay.domain.DeviceId
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class WaveAnswerSyncTest {
    private val firstId = "00000000-0000-4000-8000-000000000001"
    private val recording = "00000000-0000-4000-8000-000000000002"
    private fun id() = UUID.randomUUID().toString()
    private val owner = WaveAnswerBinding(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
        DeviceId.random(), identityEpoch = 1, sessionId = id(), sessionGeneration = 0, sessionFamilyId = id())
    private val otherPhone = owner.copy(profileId = UUID.randomUUID(), bindingId = UUID.randomUUID(),
        deviceId = DeviceId.random(), sessionId = id(), sessionFamilyId = id())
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
        assertTrue(client.finish(session, session, request, status, service.state()))
    }

    @Test fun onlyTheExactAuthorizedConflictCanBeShownOrResolved() {
        val local = start()
        val remote = WaveAnswerState(1, local.copy(eventId = id(), choice = WaveFit.PARTIAL))
        val pair = WaveAnswerConflict(local, remote)
        val raw = WaveAnswerWire.encodeState(remote)
        assertTrue(first.finish(a, a, local, WaveAnswerStatus.CONFLICT, raw))
        for (action in WaveConflictAction.entries) {
            assertFalse(first.review(a, pair, action, "null"))
            assertFalse(first.review(b, pair, action, raw))
            assertFalse(first.review(a.copy(supported = false), pair, action, raw))
            assertFalse(first.review(a, pair.copy(local = local.copy(eventId = id())), action, raw))
            assertFalse(first.review(a, pair, action, raw.replace(remote.mutation.eventId, id())))
            assertEquals(remote, first.conflict(owner))
            assertEquals(local, first.current(owner))
        }
        assertTrue(first.review(a, pair, WaveConflictAction.SHOW, raw))
        val newer = WaveAnswerState(2, sample.copy(eventId = id(), baseRevision = 1, choice = WaveFit.NO))
        val corrected = WaveAnswerWire.encodeState(newer)
        assertFalse(first.review(a, pair, WaveConflictAction.KEEP_LOCAL, corrected))
        assertEquals(newer, first.conflict(owner))
        assertNull(first.begin(a))
        assertTrue(first.review(a, pair.copy(remote = newer), WaveConflictAction.ACCEPT_REMOTE, corrected))
        assertEquals(newer.mutation, first.current(owner))
        assertNull(first.conflict(owner))
        assertNull(first.begin(a))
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
            a.copy(binding = owner.copy(sessionFamilyId = id())),
            a.copy(binding = owner.copy(sessionGeneration = 1)),
            a.copy(binding = owner.copy(sonaId = UUID.randomUUID())))) {
            assertNull(first.begin(session))
            assertFalse(first.finish(session, a, request, status, state))
            assertFalse(first.finish(a, session, request, status, state))
            assertFalse(first.receive(session, a, state))
            assertFalse(first.receive(a, session, state))
            if (session?.binding != owner) {
                assertNull(first.current(session?.binding))
                assertFalse(first.edit(session?.binding, id(), null, 3000))
            }
        }
        assertSame(request, first.begin(a))
        assertTrue(first.finish(a, a, request, status, state))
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
        assertFalse(client.finish(a, a, request, status, service.state()))
        assertFalse(client.receive(a, live, service.state()))
        assertFalse(client.receive(live, a, service.state()))
        assertFalse(client.finish(a, a, request, WaveAnswerStatus.CONFLICT, "null"))
        assertFalse(client.requiresRebind(successor))
        assertSame(request, client.begin(live))
        assertTrue(client.finish(live, live, request, status, service.state()))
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
        assertTrue(first.finish(a, a, request, applied, old))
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
        assertTrue(first.finish(a, a, request, applied, old))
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
        assertFalse(first.finish(a, a, request, WaveAnswerStatus.APPLIED,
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
            assertFalse(client.finish(a, a, sent, WaveAnswerStatus.CONFLICT, older.replace(recording, id())))
            assertFalse(client.requiresRebind(owner))
            assertSame(sent, client.begin(a))
            assertFalse(client.finish(a, a, sent, WaveAnswerStatus.CONFLICT, rollback))
            assertTrue(client.requiresRebind(owner))
            assertFalse(client.requiresRebind(otherPhone))
            assertNull(client.begin(a))
            assertFalse(client.edit(owner, id(), null, 2500))
            assertFalse(client.acceptRemote(owner, 2))
            assertFalse(client.receive(a, a, service.state()))
            assertFalse(client.finish(a, a, sent, WaveAnswerStatus.APPLIED,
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
        assertFalse(first.finish(a, a, sent, WaveAnswerStatus.REPLAY, firstState))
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
            assertFalse(first.finish(a, a, request, WaveAnswerStatus.APPLIED, raw))
            assertFalse(first.finish(a, a, request, WaveAnswerStatus.REPLAY, raw))
            assertSame(request, first.begin(a))
        }
        assertFalse(first.finish(a, a, request, WaveAnswerStatus.CONFLICT,
            WaveAnswerWire.encodeState(WaveAnswerState(1, request))))
        assertFalse(first.finish(a, a, request, WaveAnswerStatus.APPLIED, "null"))
        assertFalse(first.receive(a, a, "{}"))
        assertSame(request, first.begin(a))
    }

    private fun saved(client: WaveAnswerSync, binding: WaveAnswerBinding = owner): ByteArray =
        requireNotNull(client.snapshot(binding))

    private fun restart(client: WaveAnswerSync, binding: WaveAnswerBinding = owner): WaveAnswerSync {
        val bytes = saved(client, binding)
        val restored = requireNotNull(WaveAnswerSync.restore(binding, recording, "running", bytes))
        assertArrayEquals(bytes, saved(restored, binding))
        return restored
    }

    @Test fun localSnapshotBindsEvenEmptyStateToExactlyOneKeyAndIsNeverAProtocolDocument() {
        val empty = saved(first)
        assertNull(restart(first).current(owner))
        assertNull(WaveAnswerSync.restore(owner, id(), "running", empty))
        assertNull(WaveAnswerSync.restore(owner, recording, "sleep", empty))
        val request = start()
        val bytes = saved(first)
        val local = bytes.decodeToString()
        val raw = WaveAnswerWire.encodeMutation(request)
        for (secret in listOf(owner.profileId.toString(), owner.ownerId.toString(), owner.sonaId.toString(),
            owner.bindingId.toString(), owner.deviceId.value, owner.sessionId, owner.sessionFamilyId)) {
            assertFalse(local.contains(secret))
            assertFalse(raw.contains(secret))
        }
        assertThrows(IllegalArgumentException::class.java) { WaveAnswerWire.decodeMutation(local) }
        assertThrows(IllegalArgumentException::class.java) { WaveAnswerWire.decodeState(local) }
        assertNull(WaveAnswerSync.restore(owner, recording, "running", raw.encodeToByteArray()))
        assertEquals(request, restart(first).begin(a))
        for (foreign in listOf(null, otherPhone, owner.copy(profileId = UUID.randomUUID()),
            owner.copy(ownerId = UUID.randomUUID()), owner.copy(sonaId = UUID.randomUUID()),
            owner.copy(bindingId = UUID.randomUUID()), owner.copy(deviceId = DeviceId.random()),
            owner.copy(identityEpoch = 2), owner.copy(sessionId = id()), owner.copy(sessionGeneration = 1),
            owner.copy(sessionFamilyId = id()))) {
            assertNull(first.snapshot(foreign))
            assertNull(WaveAnswerSync.restore(foreign, recording, "running", bytes))
        }
    }

    @Test fun restartRetainsPendingClockRollbackButCannotSendIt() {
        assertTrue(first.edit(owner, firstId, WaveFit.NO, Long.MIN_VALUE, Long.MAX_VALUE, 8))
        val local = restart(first)
        assertEquals(first.current(owner), local.current(owner))
        assertNull(local.begin(a))
        assertThrows(IllegalArgumentException::class.java) {
            WaveAnswerWire.encodeMutation(requireNotNull(local.current(owner)))
        }
        assertTrue(local.edit(owner, id(), null, -1))
        assertNull(restart(local).begin(a))
        assertTrue(local.edit(owner, id(), null, 2001))
        val pendingUndo = restart(local)
        send(pendingUndo, a, WaveAnswerStatus.APPLIED)
        val cleared = restart(pendingUndo)
        assertNull(requireNotNull(cleared.current(owner)).choice)
        assertFalse(cleared.receive(a, a, "null"))
        assertNull(cleared.begin(a))
    }

    @Test fun snapshotParserRejectsMalformedAndUnreachableStatesWithoutLeakingTheRow() {
        start()
        val raw = saved(first).decodeToString()
        val root = Json.parseToJsonElement(raw).jsonObject
        val request = root.getValue("sent").jsonObject
        fun changed(vararg fields: Pair<String, JsonElement>) = JsonObject(root + fields).toString()
        fun edited(name: String, value: JsonElement) = JsonObject(request + (name to value))
        val wrongKey = edited("recording_id", JsonPrimitive(id()))
        val oldClock = edited("answered_at_ms", JsonPrimitive(1))
        val overflow = edited("base_revision", JsonPrimitive(Long.MAX_VALUE))
        for (invalid in listOf(
            raw.dropLast(1), raw + "{}", raw.replaceFirst("{", "{\"version\":1,"),
            raw.replaceFirst("\"event_id\":", "\"event_id\":\"$firstId\",\"event_id\":"),
            JsonObject(root - "sent").toString(), changed("version" to JsonPrimitive("1")),
            changed("version" to JsonPrimitive(2)), changed("scope" to JsonNull),
            changed("unknown" to JsonNull), changed("blocked" to JsonPrimitive("false")),
            changed("pending" to JsonNull), changed("pending" to wrongKey),
            changed("sent" to wrongKey), changed("observed" to wrongKey),
            changed("observed" to overflow), changed("observed" to oldClock),
            changed("pending" to edited("choice", JsonPrimitive("NO"))),
            changed("sent" to oldClock, "pending" to oldClock),
            changed("sent" to JsonNull, "pending" to overflow),
            changed("sent" to JsonNull, "observed" to request),
            changed("sent" to JsonNull, "blocked" to JsonPrimitive(true)),
            changed("confirmed" to request), changed("conflict" to JsonPrimitive(true)),
            changed("replay_required" to JsonPrimitive(true)),
            changed("pending" to edited("extra", JsonPrimitive(1))),
        )) {
            assertNull(WaveAnswerSync.restore(owner, recording, "running", invalid.encodeToByteArray()))
        }
        assertNull(WaveAnswerSync.restore(owner, recording, "running", byteArrayOf(123, -1, 125)))
        assertNull(WaveAnswerSync.restore(owner, recording, "running", ByteArray(8193)))
        assertEquals(sample, restart(first).begin(a))
    }

    @Test fun persistedPostCanFinishInAnotherTransactionUnderTheSameLiveSession() {
        assertFalse(first.hasPending(owner))
        val sent = start()
        assertTrue(first.hasPending(owner))
        assertFalse(first.hasPending(otherPhone))
        assertFalse(first.hasPending(null))
        val status = service.post(sent)
        val restored = restart(first)
        assertTrue(restored.hasPending(owner))
        assertTrue(restored.finish(a, a, sent, status, service.state()))
        assertFalse(restored.hasPending(owner))
        assertNull(restart(restored).begin(a))
        val last = WaveAnswerState(Long.MAX_VALUE, sample.copy(eventId = id(), baseRevision = Long.MAX_VALUE - 1))
        assertTrue(restored.receive(a, a, WaveAnswerWire.encodeState(last)))
        assertTrue(restored.edit(owner, id(), null, 2200))
        val exhausted = restart(restored)
        assertEquals(Long.MAX_VALUE, exhausted.current(owner)?.baseRevision)
        assertNull(exhausted.begin(a))
    }

    @Test fun restartKeepsOutstandingPostDeferredGetAndAnIndependentCorrection() {
        val sent = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(sent))
        val old = undoOnOtherPhone()
        assertTrue(first.receive(a, a, service.state()))
        assertTrue(first.edit(owner, id(), WaveFit.PARTIAL, 2001, 1000, 9))
        val restored = restart(first)
        assertEquals(first.current(owner), restored.current(owner))
        assertEquals(sent, restored.begin(a))
        assertTrue(restored.finish(a, a, sent, WaveAnswerStatus.REPLAY, old))
        val conflict = restart(restored)
        assertFalse(conflict.hasPending(owner))
        assertEquals(WaveFit.PARTIAL, conflict.current(owner)?.choice)
        assertEquals(WaveAnswerWire.decodeState(service.state()), conflict.conflict(owner))
        assertNull(conflict.begin(a))
        assertFalse(conflict.acceptRemote(owner, 1))
        assertTrue(conflict.acceptRemote(owner, 2))
        val cleared = restart(conflict)
        assertNull(requireNotNull(cleared.current(owner)).choice)
        assertFalse(cleared.receive(a, a, old))
        assertNull(cleared.begin(a))
    }

    @Test fun confirmedRotationPreservesLostAcknowledgementAndCannotApplyItsOldCallback() {
        val sent = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(sent))
        assertTrue(first.edit(owner, id(), null, 2100))
        val bytes = saved(first)
        val successor = owner.copy(sessionId = id(), sessionGeneration = 1)
        val live = WaveAnswerSession(successor, supported = true)
        assertNull(WaveAnswerSync.restore(successor, recording, "running", bytes))
        val rotated = requireNotNull(
            WaveAnswerSync.restoreAfterConfirmedRotation(owner, successor, recording, "running", bytes)
        )
        val client = restart(rotated, successor)
        assertNull(client.current(owner))
        assertNull(client.begin(a))
        assertFalse(client.finish(live, live, sent, WaveAnswerStatus.APPLIED, service.state()))
        assertEquals(sent, client.begin(live))
        assertFalse(client.finish(a, live, sent, WaveAnswerStatus.APPLIED, service.state()))
        assertFalse(client.finish(live, a, sent, WaveAnswerStatus.APPLIED, service.state()))
        assertFalse(client.receive(a, live, service.state()))
        assertNull(client.snapshot(owner))
        send(client, live, WaveAnswerStatus.REPLAY)
        val correction = requireNotNull(client.begin(live))
        assertNull(correction.choice)
        assertEquals(1L, correction.baseRevision)
        send(client, live, WaveAnswerStatus.APPLIED)
        assertNull(restart(client, successor).begin(live))
        assertNull(requireNotNull(WaveAnswerWire.decodeState(service.state())).mutation.choice)
    }

    @Test fun lostReplyAcrossTwoConfirmedRotationsAndAFreshInstallation() {
        val request = start()
        assertEquals(WaveAnswerStatus.APPLIED, service.post(request))
        val middle = owner.copy(sessionId = id(), sessionGeneration = 1)
        val current = middle.copy(sessionId = id(), sessionGeneration = 2)
        val live = WaveAnswerSession(current, supported = true)
        val original = saved(first)
        val once = requireNotNull(WaveAnswerSync.restoreAfterConfirmedRotation(
            owner, middle, recording, "running", original,
        ))
        val twice = requireNotNull(WaveAnswerSync.restoreAfterConfirmedRotation(
            middle, current, recording, "running", saved(once, middle),
        ))
        val installation = current.copy(bindingId = UUID.randomUUID(), deviceId = DeviceId.random(),
            sessionFamilyId = id(), sessionId = id(), sessionGeneration = 0)
        assertNull(WaveAnswerSync.restore(installation, recording, "running", saved(twice, current)))
        assertNull(WaveAnswerSync.restoreAfterConfirmedRotation(middle, current, recording, "running", original))
        assertFalse(twice.finish(live, live, request, WaveAnswerStatus.APPLIED, service.state()))
        assertEquals(request, twice.begin(live))
        send(twice, live, WaveAnswerStatus.REPLAY)
        val fresh = WaveAnswerSync(installation, recording, "running")
        val session = WaveAnswerSession(installation, supported = true)
        assertNull(fresh.begin(session))
        assertTrue(fresh.receive(session, session, service.state()))
        assertEquals(request, fresh.current(installation))
        assertFalse(fresh.hasPending(installation))
    }

    @Test fun rotationDoesNotInferAuthorityFromSimilarBindingsOrNewerCounters() {
        start()
        val bytes = saved(first)
        val next = owner.copy(sessionId = id(), sessionGeneration = 1)
        for (foreign in listOf(null, owner, next.copy(sessionId = owner.sessionId),
            next.copy(sessionGeneration = 0), next.copy(sessionGeneration = 2),
            next.copy(sessionFamilyId = id()), next.copy(bindingId = UUID.randomUUID()),
            next.copy(ownerId = UUID.randomUUID()), next.copy(profileId = UUID.randomUUID()),
            next.copy(deviceId = DeviceId.random()), next.copy(identityEpoch = 2),
            next.copy(sonaId = UUID.randomUUID()))) {
            assertNull(WaveAnswerSync.restoreAfterConfirmedRotation(owner, foreign, recording, "running", bytes))
        }
        assertNull(WaveAnswerSync.restoreAfterConfirmedRotation(owner.copy(sessionId = id()), next,
            recording, "running", bytes))
        assertNull(WaveAnswerSync.restoreAfterConfirmedRotation(owner, next, id(), "running", bytes))
    }

    @Test fun restartAndSessionRotationDoNotLiftABindingRollbackBlock() {
        start()
        send(first, a, WaveAnswerStatus.APPLIED)
        assertTrue(first.edit(owner, id(), null, 2100))
        val pending = requireNotNull(first.begin(a))
        assertFalse(first.finish(a, a, pending, WaveAnswerStatus.CONFLICT, "null"))
        val blocked = restart(first)
        assertTrue(blocked.requiresRebind(owner))
        assertFalse(blocked.hasPending(owner))
        assertEquals(pending, blocked.current(owner))
        assertNull(blocked.begin(a))
        val next = owner.copy(sessionId = id(), sessionGeneration = 1)
        val live = WaveAnswerSession(next, supported = true)
        val rotated = requireNotNull(
            WaveAnswerSync.restoreAfterConfirmedRotation(owner, next, recording, "running", saved(blocked))
        )
        assertTrue(rotated.requiresRebind(next))
        assertNull(rotated.begin(live))
        assertFalse(rotated.receive(live, live, service.state()))
        assertFalse(rotated.edit(next, id(), WaveFit.NO, 2200, 1000, 8))
        assertEquals(pending, rotated.current(next))
    }
}

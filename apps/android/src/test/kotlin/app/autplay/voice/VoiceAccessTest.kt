package app.autplay.voice

import app.autplay.application.playback.ActiveQueueContext
import app.autplay.application.sync.ClientEventBinding
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.NonSecretSettingsStore
import app.autplay.data.settings.PlayerControls
import app.autplay.domain.DeviceId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.playback.VoiceTarget
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VoiceAccessTest {
    private val owner = ClientEventBinding(
        UserId("00000000-0000-4000-8000-000000000001"),
        DeviceId("00000000-0000-4000-8000-000000000002"),
        ServerProfileId("00000000-0000-4000-8000-000000000003"),
    )
    private val active = NonSecretSettings(activeUserId = owner.userId,
        activeServerProfileId = owner.serverProfileId, deviceId = owner.deviceId)

    @Test fun localAndBoundSessionsCannotCrossProfiles() {
        assertTrue(NonSecretSettings().allowsVoice(null))
        assertFalse(NonSecretSettings(accountSignedOut = true).allowsVoice(null))
        assertFalse(active.allowsVoice(null))
        assertTrue(active.allowsVoice(owner))
        for (stale in listOf(
            active.copy(activeUserId = null),
            active.copy(activeServerProfileId = null),
            active.copy(activeUserId = UserId(owner.deviceId.value)),
            active.copy(activeServerProfileId = ServerProfileId(owner.userId.value)),
            active.copy(deviceId = DeviceId(owner.userId.value)),
            active.copy(accountSignedOut = true),
        )) assertFalse(stale.allowsVoice(owner))
    }

    @Test fun persistedConsentIsRecheckedForBothKindsOfCapture() = runBlocking {
        val store = object : NonSecretSettingsStore {
            override val settings = MutableStateFlow(active)
            override val playerControls = MutableStateFlow(PlayerControls())
            override suspend fun update(settings: NonSecretSettings) { this.settings.value = settings }
        }
        suspend fun canStart(series: Boolean) = runCatching { store.checkedVoiceControls(owner, series) }.isSuccess
        assertFalse(canStart(false))
        assertFalse(canStart(true))
        store.playerControls.value = PlayerControls(voiceEnabled = true)
        assertTrue(canStart(false))
        assertFalse(canStart(true))
        store.playerControls.value = PlayerControls(voiceEnabled = true, seriesEnabled = true)
        assertTrue(canStart(true))
        store.update(active.copy(accountSignedOut = true))
        assertFalse(canStart(false))
        assertFalse(canStart(true))
        store.update(active)
        store.playerControls.value = PlayerControls(seriesEnabled = true)
        assertFalse(canStart(true))
    }

    private fun session() = VoiceSession(
        VoiceTarget(owner, ActiveQueueContext.Absent, null, 0L, emptyList()),
        PlayerControls(voiceEnabled = true, seriesEnabled = true), "preparing", needsPermission = true,
    )

    @Test fun permissionReplyBelongsToOneTapAndCannotReviveAnOldSession() {
        val old = session()
        val current = session()
        assertFalse(old.takePermissionResult(current))
        old.cancel()
        assertFalse(old.awaitingPermission)
        assertFalse(old.takePermissionResult(old))
        assertTrue(current.awaitingPermission)
        assertTrue(current.takePermissionResult(current))
        assertFalse(current.takePermissionResult(current))
        assertFalse(current.awaitingPermission)
    }

    @Test fun cancellingWhileWaitingClosesTheSeriesAndErasesTheTranscriptImmediately() {
        val current = session()
        val job = Job()
        current.job = job
        val series = requireNotNull(current.series)
        assertTrue(series.startWaiting(0))
        current.transcript = "test"
        current.capturing = true
        current.cancel()
        current.cancel()
        assertTrue(job.isCancelled)
        assertFalse(current.capturing)
        assertNull(current.transcript)
        assertFalse(series.acceptFinal("слушай плеер", listOf(.99, .99), 1))
        assertFalse(series.startWaiting(2))
    }

    @Test fun foregroundAndSeriesConsentAreRequiredThroughTheLastMillisecond() {
        val s = session()
        val controls = s.settings
        fun allowed() = s.activeInPlayer(true, true, owner, controls, 30_099)
        assertFalse(allowed())
        assertTrue(s.takePermissionResult(s))
        assertTrue(requireNotNull(s.series).startWaiting(100))
        assertTrue(allowed())
        assertFalse(s.activeInPlayer(true, false, owner, controls, 101))
        assertFalse(s.activeInPlayer(false, true, owner, controls, 101))
        assertFalse(s.activeInPlayer(true, true, null, controls, 101))
        assertFalse(s.activeInPlayer(true, true, owner, null, 101))
        assertFalse(s.activeInPlayer(true, true, owner, controls.copy(seriesEnabled = false), 101))
        assertFalse(s.activeInPlayer(true, true, owner, controls.copy(voiceEnabled = false), 101))
        assertFalse(s.activeInPlayer(true, true, owner, controls, 30_100))
        s.cancel()
        assertFalse(allowed())
    }

    @Test fun oneShotHasNoWakeRequirementButCannotOutliveItsJob() {
        val controls = PlayerControls(voiceEnabled = true)
        val s = VoiceSession(session().target, controls, "preparing")
        val job = Job()
        s.job = job
        fun allowed() = s.activeInPlayer(true, true, owner, controls, 41_000)
        assertNull(s.series)
        assertTrue(allowed())
        s.done = true
        assertFalse(allowed())
        s.done = false
        job.cancel()
        assertFalse(allowed())
    }
}

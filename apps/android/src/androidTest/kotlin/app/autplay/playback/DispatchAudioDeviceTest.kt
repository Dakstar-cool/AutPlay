package app.autplay.playback

import android.os.SystemClock
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the empty, dedicated QA package, loopback stream and a generated waveform. */
@UnstableApi
class DispatchAudioDeviceTest {
    @Test fun startSeekAndUnderruns(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.autplay.qa.musicshare" &&
            InstrumentationRegistry.getArguments().getString("dispatchAudio") == "true")
        val fixture = PlaybackServiceLifecycleTest.Fixture(2)
        check(applicationNonSecretSettingsStore(context).settings.first().activeServerProfileId == null)
        check(fixture.database.queueDao().activeSnapshotOnce() == null)
        val output = File(context.cacheDir, "dispatch-audio.json")
        check(!output.exists() && AutPlayPlaybackService.qaPlayerObserver == null)
        val clip = File.createTempFile("dispatch-", ".wav", context.cacheDir)
        lateinit var interval: DispatchAudioWindow
        val meter = object : Player.Listener, AnalyticsListener {
            override fun onAudioPositionAdvancing(eventTime: EventTime, playoutStartSystemTimeMs: Long) {
                interval.advancing(eventTime.realtimeMs)
            }

            override fun onPositionDiscontinuity(eventTime: EventTime, oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo, reason: Int) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && newPosition.positionMs == 18_000L) {
                    interval.seekApplied(eventTime.realtimeMs)
                }
            }

            override fun onAudioUnderrun(eventTime: EventTime, bufferSize: Int, bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long) {
                interval.underrun(eventTime.realtimeMs)
            }
        }
        try {
            writeSoftWaveClip(clip, 280, 40)
            val audio = clip.readBytes()
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = audioResponse(request, audio)
            })
            fixture.start(listOf("vault", "readable")) {
                fixture.main {
                    interval = DispatchAudioWindow(SystemClock.elapsedRealtime(), System.currentTimeMillis())
                    AutPlayPlaybackService.qaSilentOutput = true
                    AutPlayPlaybackService.qaPlayerObserver = meter
                }
            }
            fixture.await("audio output started") { fixture.main { interval.playing } }
            fixture.main {
                interval.seekRequested(SystemClock.elapsedRealtime())
                requireNotNull(fixture.controller).seekTo(18_000)
            }
            fixture.await("audio output resumed after seek") { fixture.main { interval.complete } }
            delay(1000)
            val data = fixture.main {
                check(fixture.controller?.isPlaying == true && fixture.controller?.volume == 0f)
                requireNotNull(interval.sample(SystemClock.elapsedRealtime(), System.currentTimeMillis()))
            }
            output.writeText(data.toString())
        } finally {
            fixture.main { AutPlayPlaybackService.qaPlayerObserver = null }
            clip.delete()
            try { fixture.close() } finally { AutPlayPlaybackService.qaSilentOutput = false }
        }
    }
}

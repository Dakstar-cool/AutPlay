package app.autplay.playback

import android.net.TrafficStats
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AutPlayRuntime
import app.autplay.data.settings.StreamQuality
import app.autplay.data.settings.applicationNonSecretSettingsStore
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Separate muted player, no service, global queue, history, downloads or media caches. */
@UnstableApi
class BoundStreamAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val context = instrumentation.targetContext
    @Volatile private var phase = Phase("idle")
    private val grants = AtomicInteger()
    private val releases = AtomicInteger()
    private val legacy = AtomicInteger()
    private val lastConnection = AtomicReference<Connection?>()

    @Test fun measure() {
        assumeTrue(context.packageName == "app.autplay.qa" && args.getString("boundStream") == "true")
        val settings = applicationNonSecretSettingsStore(context)
        val before = runBlocking { settings.settings.first() }
        val profile = requireNotNull(before.activeServerProfileId)
        check(before.activeUserId != null && before.deviceId != null && before.m5Binding != null)
        check(before.serverBaseUrl?.startsWith("https://") == true && before.serverBaseUrl == args.getString("expectedOrigin"))
        check(before.streamBaseUrl?.startsWith("https://") == true && before.streamBaseUrl == args.getString("expectedStreamOrigin"))
        check(before.streamQuality == StreamQuality.ORIGINAL) { "Original quality required for the unbounded GET" }
        fun verify() {
            val current = runBlocking { settings.settings.first() }
            check(current.activeServerProfileId == profile && current.activeUserId == before.activeUserId &&
                current.deviceId == before.deviceId && current.serverBaseUrl == before.serverBaseUrl &&
                current.streamBaseUrl == before.streamBaseUrl && current.streamQuality == before.streamQuality &&
                current.m5Binding?.bindingCommitId == before.m5Binding?.bindingCommitId)
        }
        // Resolve once for all attempts. Only personal entries already in this Vault can play.
        val uris = runBlocking {
            val dao = AutPlayRuntime.database(context).libraryDao()
            val selected = mutableListOf<Uri>()
            val recordings = mutableSetOf<String>()
            for (entry in dao.activeEntriesForProfile(profile.value, 64).first()) {
                if (!entry.personalSave) continue
                val track = dao.trackRef(entry.localUserTrackRefId) ?: continue
                val recording = track.serverRecordingId ?: continue
                val ref = track.serverUserTrackRefId ?: continue
                if (track.serverProfileId != profile.value || track.deletedAtMs != null ||
                    (track.rawDurationMs ?: Long.MAX_VALUE) < 90_000 || recording in recordings) continue
                val variant = AutPlayRuntime.serverPlaybackVariantId(context, profile, ref) ?: continue
                VaultPlaybackAdmission.remember(profile.value, variant, recording)
                check(VaultPlaybackAdmission.hasRecording(profile.value, variant))
                recordings.add(recording)
                selected.add(Uri.parse("autplay-vault://${profile.value}/audio-variants/$variant"))
                if (selected.size == 2) break
            }
            selected
        }
        check(uris.size == 2) { "Two different personal Vault tracks are required" }
        val failures = mutableListOf<String>()
        for ((index, mode) in modes().withIndex()) {
            // The original dedicated admission pool expires after three seconds.
            if (index > 0) SystemClock.sleep(4_000)
            verify()
            try {
                runAttempt(mode, uris, null)
            } catch (failure: DidNotAdvance) {
                failures.add(failure.step)
                // Preserve the rest of the comparison after an isolated stall, never
                // ignore a failure or keep probing the same failed step in a loop.
                if (failures.count { it == failure.step } >= 2) throw failure
            } finally {
                verify()
            }
        }
        check(failures.isEmpty()) { "Playback did not advance: $failures" }
    }

    @Test fun loopback() {
        assumeTrue(context.packageName == "app.autplay.qa" && args.getString("syntheticStream") == "true")
        for (mode in modes()) LoopbackStream(delayMs = 100).use {
            if (compareReopens || (startup && args.getString("streamConnect") != "coldgrant")) it.status = 404
            runAttempt(mode, it.uris, it)
            if (lifecycle) {
                check(it.stream.requestCount >= 4)
                check(it.starts.get() == if (it.status == 404) 1 else it.releases.get())
            } else if (it.status == 404) {
                check(it.starts.get() == if (startup || mode == 'B') 1 else 3)
                check(it.stream.requestCount == 3 && it.releases.get() == 0)
            } else if (startup) {
                // Seek reuses the active resource. The second track has its own admission.
                check(it.starts.get() == 2 && it.releases.get() == it.starts.get() && it.stream.requestCount == 3)
            }
        }
    }

    @Test fun stalledAdmissionReopensSameOperationWithoutSendingAnExtraGet() {
        assumeTrue(context.packageName == "app.autplay.qa" && args.getString("syntheticStream") == "true")
        LoopbackStream().use {
            it.firstGrantDelayMs = 5_300L
            runAttempt(if (startup) 'B' else 'A', it.uris, it, extended = false)
            check(it.replayedFirstGrant && it.stream.requestCount == 3)
        }
    }

    @Test fun stalledTlsRecoversThroughTheLoaderBeforeThePlayerDeadline() {
        assumeTrue(context.packageName == "app.autplay.qa" && args.getString("syntheticStream") == "true")
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { stalled ->
            LoopbackStream().use {
                it.stallFirstTlsPort = stalled.localPort
                runAttempt(if (startup) 'B' else 'A', it.uris, it, extended = false)
                check(it.stallFirstTlsPort == null && it.stream.requestCount == 3)
                // One admission per track even after the initial socket timed out.
                if (startup) check(it.starts.get() == 2 && it.releases.get() == 2 && it.attachments.get() == 2)
            }
        }
    }

    private val compareReopens get() = args.getString("streamConnect") in setOf("reopen", "reverse")
    private val startup get() = args.getString("streamConnect") in setOf("cold", "coldreverse", "coldgrant")
    private val tail get() = args.getString("streamConnect") in setOf("tail", "tailreverse")
    private val window get() = args.getString("streamConnect") in setOf("range", "rangereverse", "rangebase", "rangebasereverse")
    private val lifecycle get() = window || (startup && args.getString("streamLifecycle") == "true")

    private fun modes() = when (args.getString("streamConnect")) {
        "paired", "pools", "reopen", "cold", "coldgrant", "tail", "range", "rangebase" -> "ABBAAB"
        "reverse", "coldreverse", "tailreverse", "rangereverse", "rangebasereverse" -> "BAABBA"
        "early" -> "B"
        else -> "A"
    }

    private fun runAttempt(mode: Char, uris: List<Uri>, test: LoopbackStream?, extended: Boolean = lifecycle) {
        val pools = args.getString("streamConnect") == "pools"
        val early = !pools && !compareReopens && !startup && !tail && !window && mode == 'B'
        val coldStart = startup && mode == 'B'
        val rangeMode = when {
            !window || !extended -> ""
            mode == 'B' -> "48to192"
            args.getString("streamConnect").orEmpty().startsWith("rangebase") -> ""
            else -> "fixed48"
        }
        val playing = java.util.concurrent.atomic.AtomicBoolean()
        lastConnection.set(null)
        val settled = args.getString("transitionWait") == "settled"
        val phases = mutableListOf<Phase>()
        val source = if (test == null) "vault" else "loopback"
        val base = PlaybackMediaSourceFactory.streamClient().newBuilder()
            .eventListenerFactory(events(api = false, simulate = test != null)).build()
        fun mediaFor(client: OkHttpClient): ProgressiveMediaSource.Factory {
            val upstream = test?.factory(test.client(client), early, coldStart) ?: VaultPlaybackDataSource.productionFactory(
                context, PlaybackMediaSourceFactory.streamHttp(early, client, coldStart), playback = true,
            )
            val measured = streamWindowProbe(upstream, rangeMode, playing::get)
            val factory = DataSource.Factory {
                measured.createDataSource().also { it.addTransferListener(Bytes()) }
            }
            return ProgressiveMediaSource.Factory(factory, playbackExtractorsFactory())
                .setContinueLoadingCheckIntervalBytes(16 * 1024)
                .setLoadErrorHandlingPolicy(PlaybackLoadErrorPolicy())
        }
        val media = mediaFor(base)
        // This arm pays for a new TCP/TLS only at switch. Never race two GETs.
        val isolated = if (tail && mode == 'B') base.newBuilder().connectionPool(ConnectionPool()).build() else null
        val switchMedia = isolated?.let(::mediaFor) ?: media
        val seek = VaultSeekBuffer()
        lateinit var player: ExoPlayer
        fun main(block: () -> Unit) = instrumentation.runOnMainSync(block)
        main {
            player = ExoPlayer.Builder(context).setLoadControl(PlaybackTransitions.loadControl(seek)).build()
            player.volume = 0f
            player.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    playing.set(isPlaying)
                    if (isPlaying) phase.mark("playing")
                }
                override fun onPlayerError(error: PlaybackException) {
                    phase.mark("error_" + error.errorCode)
                    phase.failed = true
                    phase.done.countDown()
                }
            })
            player.addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioPositionAdvancing(eventTime: EventTime, playoutStartSystemTimeMs: Long) {
                    val active = phase
                    if (eventTime.realtimeMs < active.start) return
                    active.mark("advancing", eventTime.realtimeMs)
                    active.done.countDown()
                }
                override fun onAudioUnderrun(eventTime: EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    phase.underruns.incrementAndGet()
                }
            })
        }
        val previousGrants = grants.get()
        val previousLegacy = legacy.get()
        check(VaultPlaybackAdmission.qaProbe == null)
        VaultPlaybackAdmission.qaProbe = VaultPlaybackAdmission.Probe(
            events(api = true, simulate = false), separatePool = pools && mode == 'A',
            reuseLegacy = startup || tail || window || (compareReopens && mode == 'B'),
        )
        try {
            fun command(name: String, block: () -> Unit) {
                main {
                    phase = Phase(name).also { phases.add(it) }
                    block()
                }
                val active = phase
                val finished = active.done.await(15, TimeUnit.SECONDS)
                if (!finished) active.mark("deadline")
                SystemClock.sleep(if (settled && name != "switch") 2_000 else 350)
                var running = false
                main { running = player.isPlaying && player.volume == 0f }
                if (!finished || active.failed || !running) {
                    active.mark("failed")
                    throw DidNotAdvance(name)
                }
            }
            fun play(uri: Uri, sourceFactory: ProgressiveMediaSource.Factory = media) {
                PlaybackRangeSeek.clear()
                player.setMediaSource(sourceFactory.createMediaSource(MediaItem.fromUri(uri)))
                player.prepare()
                player.play()
            }
            command("start") { play(uris.first()) }
            if (extended) command("repeat") { play(uris.first()) }
            var position = 0L
            main {
                if (player.isCurrentMediaItemSeekable && player.duration > 75_000) {
                    position = player.duration * 4 / 5
                }
            }
            if (position > 0) command("seek") {
                phase.counter("outside_buffer", if (position > player.bufferedPosition) 1 else 0)
                phase.counter("target_ms", position)
                seek.arm(requireNotNull(player.currentMediaItem), position)
                PlaybackRangeSeek.mark(uris.first())
                player.seekTo(position)
            }
            if (uris.size > 1) command("switch") { play(uris.last(), switchMedia) }
            if (extended) main {
                phase = Phase("cancel").also { phases.add(it) }
                player.stop()
            }
        } finally {
            main { player.release() }
            PlaybackRangeSeek.clear()
            val deadline = SystemClock.elapsedRealtime() + 6_000
            while (releases.get() < grants.get() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(40)
            if (phase.name == "cancel") {
                phase.mark(if (releases.get() == grants.get()) "closed" else "unreleased")
            }
            VaultPlaybackAdmission.qaProbe = null
            base.connectionPool.evictAll()
            isolated?.connectionPool?.evictAll()
            lastConnection.set(null)
            // Report the prior loader's close even if it followed the next command.
            for ((i, completed) in phases.withIndex()) {
                phases.getOrNull(i + 1)?.let { completed.mark("next", it.start) }
                val message = "Stream $source $mode " + completed.name + " " + completed.report()
                instrumentation.sendStatus(0, Bundle().apply { putString("stream", message + "\n") })
            }
            check(releases.get() == grants.get()) { "Unconfirmed release" }
        }
        // A 404 is the supported legacy contract. No lease exists to release in that case.
        check(grants.get() > previousGrants || ((test == null || test.status == 404) && legacy.get() > previousLegacy)) {
            "No admission response"
        }
    }

    private class DidNotAdvance(val step: String) : IllegalStateException("Playback did not advance: $step")

    private class Phase(val name: String) {
        val start = SystemClock.elapsedRealtime()
        val done = CountDownLatch(1)
        val underruns = AtomicInteger()
        val calls = AtomicInteger()
        val admissions = AtomicInteger()
        val received = AtomicInteger()
        val bodyBytes = java.util.concurrent.atomic.AtomicLong()
        @Volatile var failed = false
        private val times = ConcurrentHashMap<String, Long>()
        fun mark(key: String, at: Long = SystemClock.elapsedRealtime()) { times.putIfAbsent(key, at - start) }
        fun counter(key: String, value: Long) { times.putIfAbsent(key, value) }
        fun report() = times.entries.sortedBy { it.value }.joinToString(" ") { "${it.key}=${it.value}" } +
            " calls=${calls.get()} grants=${admissions.get()} bytes=${received.get()}" +
            " body_bytes=${bodyBytes.get()} underruns=${underruns.get()}"
    }

    private inner class Bytes : TransferListener {
        private var active = phase
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            active = phase
        }
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (bytesTransferred <= 0) return
            // A phase may need several short ranges before the first 96 KiB.
            val bytes = active.received.addAndGet(bytesTransferred)
            if (bytes == bytesTransferred) active.mark("byte")
            if (bytes >= 96 * 1024 && bytes - bytesTransferred < 96 * 1024) active.mark("k96")
        }
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = active.mark("transfer_end")
    }

    private fun events(api: Boolean, simulate: Boolean) = EventListener.Factory { original ->
        val active = phase
        val stageName = if (!api) "http" else when (original.request().url.pathSegments.last()) {
            "resource-admissions" -> "grant"
            "attachments" -> "attach"
            "release" -> "release"
            else -> "other"
        }
        val attempt = when (stageName) {
            "http" -> active.calls.incrementAndGet()
            "grant" -> active.admissions.incrementAndGet()
            else -> 1
        }
        val name = if (attempt > 1) stageName + attempt else stageName
        object : EventListener() {
            private var ok = false
            private var rxAtSend = -1L
            private fun received() = TrafficStats.getUidRxBytes(android.os.Process.myUid())
            private fun stage(key: String) = active.mark(name + "_" + key)
            override fun callStart(call: Call) {
                stage("call")
            }
            override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
                stage("tcp")
                if (simulate) SystemClock.sleep(160)
            }
            override fun secureConnectStart(call: Call) = stage("tls")
            override fun secureConnectEnd(call: Call, handshake: Handshake?) = stage("secure")
            override fun connectionAcquired(call: Call, connection: Connection) {
                stage(if (connection.protocol() == Protocol.HTTP_2) "h2" else "h1")
                if (!api) {
                    val reuse = lastConnection.getAndSet(connection) === connection
                    active.counter(name + "_reused", if (reuse) 1L else 0L)
                }
            }
            override fun requestHeadersStart(call: Call) = stage("sending")
            override fun requestHeadersEnd(call: Call, request: Request) {
                stage("sent")
                if (!api && request.header("Range") != null) stage("range")
                if (!api && !simulate) rxAtSend = received()
            }
            override fun responseHeadersEnd(call: Call, response: Response) {
                stage("status_" + response.code)
                // Includes other traffic under this UID. Never attribute all of it to the old body.
                if (rxAtSend >= 0) {
                    val delta = received() - rxAtSend
                    if (delta >= 0) active.counter(name + "_rx", delta)
                }
                if (!api) response.header("Content-Length")?.toLongOrNull()?.let { active.counter(name + "_length", it) }
                if (stageName == "grant" && response.code == 404) legacy.incrementAndGet()
                ok = response.code == 200
            }
            override fun canceled(call: Call) = stage("canceled")
            override fun responseBodyEnd(call: Call, byteCount: Long) {
                if (!api && byteCount >= 0) active.bodyBytes.addAndGet(byteCount)
            }
            override fun callFailed(call: Call, ioe: IOException) = stage("failed")
            override fun callEnd(call: Call) {
                stage("end")
                if (ok && stageName == "grant") grants.incrementAndGet()
                if (ok && name == "release") releases.incrementAndGet()
            }
        }
    }
}

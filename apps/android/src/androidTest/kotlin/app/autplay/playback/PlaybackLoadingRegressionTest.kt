package app.autplay.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.DiscardingTrackOutput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import androidx.work.await
import app.autplay.AutPlayRuntime
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.testing.XingAudioProvider
import app.autplay.work.DeferredWorkKind
import app.autplay.work.DeferredWorkRequest
import app.autplay.work.DeferredWorkSubject
import app.autplay.work.uniqueName
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@UnstableApi
@RunWith(AndroidJUnit4::class)
class PlaybackLoadingRegressionTest {
    @Test fun onlyInitialPausedVaultPreparationLimitsReadAhead() {
        val control = PlaybackTransitions.loadControl()
        val id = PlayerId.UNSET
        fun loading(scheme: String, bufferUs: Long, play: Boolean = false): Boolean {
            val item = MediaItem.fromUri("$scheme://test/track")
            val timeline = SinglePeriodTimeline(40_000_000L, true, false, false, null, item)
            val period = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))
            return control.shouldContinueLoading(LoadControl.Parameters(
                id, timeline, period, 30_000_000L, bufferUs, 1f, play, false, C.TIME_UNSET, C.TIME_UNSET,
            ))
        }

        val vault = AndroidPlaybackSourceResolver.VAULT_SCHEME
        control.onPrepared(id)
        try {
            assertTrue(loading("content", 3_000_000L))
            assertTrue(loading(vault, 1_999_999L))
            assertFalse(loading(vault, 2_000_000L))
            assertTrue(loading(vault, 3_000_000L, play = true))
            assertTrue(loading(vault, 3_000_000L))
            assertFalse(loading(vault, 51_000_000L, play = true))
        } finally {
            control.onReleased(id)
        }
    }

    private class SeekProbe : java.io.Closeable {
        var clockMs = 10_000L
        val seek = VaultSeekBuffer { clockMs }
        val item = MediaItem.Builder().setMediaId("entry")
            .setUri("${AndroidPlaybackSourceResolver.VAULT_SCHEME}://profile/audio-variants/variant").build()
        private val control = PlaybackTransitions.loadControl(seek)
        private val id = PlayerId.UNSET

        init { control.onPrepared(id) }

        fun starts(
            bufferUs: Long,
            media: MediaItem = item,
            positionUs: Long = 30_000_000L,
            speed: Float = 1f,
            play: Boolean = true,
            rebuffer: Boolean = false,
            live: Boolean = false,
            lastRebufferMs: Long = C.TIME_UNSET,
        ): Boolean {
            val timeline = SinglePeriodTimeline(40_000_000L, true, live, live, null, media)
            val period = MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))
            return control.shouldStartPlayback(LoadControl.Parameters(
                id, timeline, period, positionUs, bufferUs, speed, play, rebuffer,
                if (live) 6_000_000L else C.TIME_UNSET, lastRebufferMs,
            ))
        }

        fun prime(bufferUs: Long = 200_000L) {
            seek.arm(item, 30_000L)
            assertFalse(starts(bufferUs))
        }

        override fun close() { control.onReleased(id) }
    }

    @Test fun explicitVaultSeekStartsAtThreeHundredMsOnlyOnce() = SeekProbe().use { probe ->
        with(probe) {
            assertFalse(starts(999_999L))
            assertTrue(starts(1_000_000L))
            prime()
            clockMs += 40
            assertFalse(starts(299_999L))
            clockMs += 10
            assertTrue(starts(300_000L))
            assertFalse(starts(500_000L))
            prime()
            clockMs += 25
            seek.clear()
            assertFalse(starts(350_000L))
        }
    }

    @Test fun vaultSeekRequiresFreshFastBufferGrowth() = SeekProbe().use { probe ->
        with(probe) {
            prime(250_000L)
            clockMs += 25
            assertFalse(starts(349_999L))
            prime()
            clockMs += 51
            assertFalse(starts(300_000L))
            assertTrue(starts(1_000_000L))
            seek.arm(item, 30_000L)
            clockMs += 1_960
            assertFalse(starts(200_000L))
            clockMs += 41
            assertFalse(starts(300_000L))
            seek.arm(item, 30_000L)
            clockMs += 1_960
            assertFalse(starts(200_000L))
            clockMs += 40
            assertTrue(starts(300_000L))
        }
    }

    @Test fun vaultSeekKeepsNormalThresholdOutsideItsTarget() = SeekProbe().use { probe ->
        with(probe) {
            fun rejected(second: () -> Boolean) {
                prime()
                clockMs += 30
                assertFalse(second())
            }
            rejected { starts(350_000L, media = item.buildUpon().setMediaId("next").build()) }
            rejected { starts(350_000L, media = item.buildUpon().setUri("content://local/audio").build()) }
            rejected { starts(350_000L, media = item.buildUpon()
                .setUri("${AndroidPlaybackSourceResolver.VAULT_SCHEME}://profile/audio-variants/other").build()) }
            rejected { starts(350_000L, positionUs = 30_051_000L) }
            rejected { starts(350_000L, positionUs = 29_949_000L) }
            rejected { starts(350_000L, speed = 1.5f) }
            rejected { starts(350_000L, play = false) }
            rejected { starts(350_000L, live = true) }
            rejected { starts(350_000L, rebuffer = true) }
            rejected { starts(350_000L, lastRebufferMs = clockMs - 100) }
            assertFalse(starts(1_999_999L, rebuffer = true))
            assertTrue(starts(2_000_000L, rebuffer = true))
            seek.arm(item, 0L)
            assertFalse(starts(200_000L, positionUs = 0L))
            clockMs += 30
            assertFalse(starts(350_000L, positionUs = 0L))
        }
    }

    private data class CompletedRead(val reset: Int, val count: Int, val descriptor: Int)

    @Test fun xingWithoutTocDurationCorrectionDoesNotReprepareSmoothQueueForever() = runBlocking {
        // Same end-to-end regression on both sides of the short-source eligibility boundary.
        for (audioFrames in listOf(XingAudioProvider.AUDIO_FRAMES, 230)) {
            verifyXingQueue(audioFrames)
        }
    }

    private suspend fun verifyXingQueue(audioFrames: Int) {
        val shortSource = audioFrames == 230
        val expectedHeadMs = 0L
        // First prove this exact decoder fixture produces distinct header/EOF durations
        // through the production extractor, rather than relying on inaccurate file tags.
        val bytes = XingAudioProvider.bytes(audioFrames)
        val extractor = playbackExtractorsFactory().createExtractors().filterIsInstance<Mp3Extractor>().single()
        val durationsUs = mutableListOf<Long>()
        val source = ByteArrayDataSource(bytes)
        try {
            val input = DefaultExtractorInput(source, 0, source.open(DataSpec(Uri.parse("memory://xing.mp3"))))
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) {
                    assertTrue(seekMap.isSeekable)
                    durationsUs += seekMap.durationUs // Snapshot: IndexSeeker is mutable.
                }
            })
            var result = Extractor.RESULT_CONTINUE
            val seekPosition = PositionHolder()
            // DiscardingTrackOutput can consume only the peek-buffered header, then
            // finish the frame on the next read. Bound by bytes, not frame count:
            // each continuing read must consume at least one byte, plus one for EOF.
            val maxReads = bytes.size + 1
            var readCalls = 0
            while (result != Extractor.RESULT_END_OF_INPUT && readCalls < maxReads) {
                val previousPosition = input.position
                result = extractor.read(input, seekPosition)
                readCalls++
                assertTrue("Unexpected sequential MP3 read result: $result at ${input.position}",
                    result == Extractor.RESULT_CONTINUE || result == Extractor.RESULT_END_OF_INPUT)
                if (result == Extractor.RESULT_CONTINUE) {
                    assertTrue("MP3 extraction stalled at $previousPosition after $readCalls reads",
                        input.position > previousPosition)
                }
            }
            assertEquals("MP3 EOF after $readCalls reads at ${input.position}/${bytes.size}",
                Extractor.RESULT_END_OF_INPUT, result)
            assertEquals(bytes.size.toLong(), input.position)
        } finally { source.close(); extractor.release() }
        val exactDurationMs = audioFrames * 1_152_000L / 44_100
        assertEquals(exactDurationMs, durationsUs.last() / 1_000)
        assertTrue("Fixture must exercise EOF correction", durationsUs.last() - durationsUs.first() in 26_000L..27_000L)
        if (shortSource) {
            assertTrue(durationsUs.first() / 1_000 <= 6_000)
            assertTrue(exactDurationMs > 6_000)
        }
        val expectedEndMs = C.TIME_END_OF_SOURCE

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val provider = Uri.parse("content://${instrumentation.context.packageName}.xing")
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val reset = checkNotNull(instrumentation.targetContext.contentResolver.call(provider, "reset", null,
            Bundle().apply { putStringArrayList("fixtureIds", ArrayList(fixture.audioIds)) })).getInt("resetGeneration")
        fun providerStatus(index: Int? = null): Bundle = checkNotNull(instrumentation.targetContext.contentResolver
            .call(provider, "status", index?.let { fixture.audioIds[it] }, null))
        fun status(key: String): Int = providerStatus().let {
            assertFalse("Bounded Xing evidence overflow", it.getBoolean("evidenceOverflow"))
            assertEquals("Fixture reset must not change", reset, it.getInt("resetGeneration"))
            it.getInt(key)
        }
        fun completedRead(index: Int): CompletedRead? = providerStatus(index).let {
            // ContentDataSource knows the byte length and can close without requesting
            // a read beyond EOF. Tail delivery plus release proves this actual load ended.
            if (it.getInt("resetGeneration") != reset || it.getInt("sourceReads") == 0 ||
                !it.getBoolean("tailDelivered") || !it.getBoolean("released")) null
            else CompletedRead(it.getInt("resetGeneration"), it.getInt("sourceReads"), it.getInt("latestDescriptor"))
        }
        val frozenReads = mutableMapOf<Int, CompletedRead>()
        val preparationFailures = mutableListOf<String>()
        fun preparationFailure(message: String) {
            if (preparationFailures.size < 32) preparationFailures += message
        }
        // Called only on main: provider descriptor IDs identify actual source reads;
        // MediaController's remote timeline does not expose source/period UIDs.
        fun observeFrozenReads(player: Player) {
            for ((index, completed) in frozenReads) {
                val reads = providerStatus(index)
                if (reads.getBoolean("evidenceOverflow") || reads.getInt("resetGeneration") != completed.reset ||
                    completed.count != reads.getInt("sourceReads") || completed.descriptor != reads.getInt("latestDescriptor")) {
                    preparationFailure("Source ${index + 1} reopened/reset: expected count=${completed.count} descriptor=${completed.descriptor}, " +
                        "actual count=${reads.getInt("sourceReads")} descriptor=${reads.getInt("latestDescriptor")}")
                }
                // Keep read counts fixed even after the item has departed.
                if (index < player.currentMediaItemIndex) continue
                if (player.currentTimeline.windowCount != 3) {
                    preparationFailure("Prepared queue lost its windows")
                    continue
                }
                val item = player.getMediaItemAt(index)
                val window = player.currentTimeline.getWindow(index, Timeline.Window())
                val start = if (index == 0) 0L else expectedHeadMs
                val end = if (index == 2) C.TIME_END_OF_SOURCE else expectedEndMs
                if (window.isPlaceholder || item.clippingConfiguration.startPositionMs != start ||
                    item.clippingConfiguration.endPositionMs != end ||
                    window.durationMs !in (durationsUs.first() / 1_000)..exactDurationMs) {
                    preparationFailure("Source ${index + 1} changed final timeline: placeholder=${window.isPlaceholder} " +
                        "start=${item.clippingConfiguration.startPositionMs} end=${item.clippingConfiguration.endPositionMs} " +
                        "duration=${window.durationMs} currentSource=${player.currentMediaItemIndex + 1}")
                }
            }
        }
        fun assertFrozenReads(player: Player) {
            observeFrozenReads(player)
            assertTrue("Prepared sources must remain stable: $preparationFailures", preparationFailures.isEmpty())
        }
        var observeFinalSource: ((Player) -> Unit)? = null
        val preparationListener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                observeFrozenReads(player)
                observeFinalSource?.invoke(player)
            }
        }
        try {
            // Real service-owned ExoPlayer, source factory, resolver, settings and queue.
            val sourceName = if (shortSource) "xing-short" else "xing"
            fixture.start(listOf(sourceName, sourceName, sourceName), smooth = true)
            fixture.main { fixture.controller!!.addListener(preparationListener) }
            fixture.await("first MP3 ready with stable eligibility ($audioFrames frames)") { fixture.main {
                val player = checkNotNull(fixture.controller)
                assertEquals(null, player.playerError)
                assertTrue("Repeated source preparation", status("readOpens") <= 18)
                player.isPlaying && player.currentMediaItemIndex == 0 &&
                    player.currentMediaItem?.clippingConfiguration?.endPositionMs == expectedEndMs
            } }
            fixture.main { fixture.controller!!.pause(); fixture.controller!!.volume = 0.35f }
            assertEquals(0L, fixture.main { fixture.controller!!.currentMediaItem!!.clippingConfiguration.startPositionMs })
            val expectedMiddleDurationMs = exactDurationMs
            fixture.await("preloaded middle MP3 has its final bounds before it starts") { fixture.main {
                val player = checkNotNull(fixture.controller)
                val timeline = player.currentTimeline
                val middle = player.getMediaItemAt(1)
                status("tailReads") >= 2 && timeline.windowCount == 3 &&
                    player.getMediaItemAt(2).localConfiguration?.uri?.scheme == "content" &&
                    middle.clippingConfiguration.startPositionMs == expectedHeadMs &&
                    middle.clippingConfiguration.endPositionMs == expectedEndMs &&
                    timeline.getWindow(1, Timeline.Window()).durationMs == expectedMiddleDurationMs &&
                    timeline.getWindow(1, Timeline.Window()).defaultPositionMs == 0L &&
                    (!shortSource || fixture.controller!!.duration == exactDurationMs) &&
                    fixture.controller!!.playbackState == Player.STATE_READY
            } }
            // A visible clipping bound is not a completed load. Freeze only the
            // first/middle descriptors that actually delivered their tail and closed.
            // The third source may begin its first preparation on a later Media3 tick.
            fixture.await("first and middle final read generations complete") { fixture.main {
                assertTrue("Repeated source preparation", status("readOpens") <= 18)
                val player = checkNotNull(fixture.controller)
                val first = completedRead(0)
                val middle = completedRead(1)
                if (first != null && middle != null && player.currentTimeline.windowCount == 3 &&
                    !(0..1).any { player.currentTimeline.getWindow(it, Timeline.Window()).isPlaceholder } &&
                    player.getMediaItemAt(0).clippingConfiguration.endPositionMs == expectedEndMs &&
                    player.getMediaItemAt(1).clippingConfiguration.startPositionMs == expectedHeadMs &&
                    player.getMediaItemAt(1).clippingConfiguration.endPositionMs == expectedEndMs &&
                    player.playbackState == Player.STATE_READY) {
                    frozenReads[0] = first
                    frozenReads[1] = middle
                    assertFrozenReads(player)
                    true
                } else false
            } }
            // Freeze the third source independently as soon as its final load exists.
            // It receives the same exact no-reopen assertion, never a blanket extra open.
            fun freezeFinalSource(player: Player): Boolean {
                observeFrozenReads(player)
                if (2 in frozenReads) return true
                val completed = completedRead(2) ?: return false
                if (player.currentTimeline.windowCount != 3) return false
                val finalWindow = player.currentTimeline.getWindow(2, Timeline.Window())
                val finalItem = player.getMediaItemAt(2)
                if (finalWindow.isPlaceholder || finalWindow.durationMs != exactDurationMs - expectedHeadMs ||
                    finalItem.clippingConfiguration.startPositionMs != expectedHeadMs ||
                    finalItem.clippingConfiguration.endPositionMs != C.TIME_END_OF_SOURCE) return false
                frozenReads[2] = completed
                observeFrozenReads(player)
                return true
            }
            fixture.main {
                observeFinalSource = { freezeFinalSource(it) }
                freezeFinalSource(fixture.controller!!)
            }
            val installedEnd = fixture.main { fixture.controller!!.currentMediaItem!!.clippingConfiguration.endPositionMs }
            // Several possible header/EOF cycles fit in this interval. A paused player
            // must remain prepared, with the same bounds and no new source reads.
            repeat(20) {
                delay(50)
                fixture.main {
                    freezeFinalSource(fixture.controller!!)
                    assertFrozenReads(fixture.controller!!)
                    assertEquals(Player.STATE_READY, fixture.controller!!.playbackState)
                    assertEquals(installedEnd, fixture.controller!!.currentMediaItem!!.clippingConfiguration.endPositionMs)
                    assertEquals(0L, fixture.controller!!.currentMediaItem!!.clippingConfiguration.startPositionMs)
                }
            }
            fixture.main { assertFrozenReads(fixture.controller!!) }
            fixture.await("initial listening event") {
                fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId != null
            }
            val listen = checkNotNull(fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
            // Observe callbacks, not polling alone: a short reprepare can fit entirely
            // between await samples. All reads/writes of these observations use main.
            val middleFailures = mutableListOf<String>()
            var middleAutoTransitions = 0
            fixture.main {
                val player = checkNotNull(fixture.controller)
                player.addListener(object : Player.Listener {
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                        if (mediaItem?.mediaId != fixture.entries[1].value) return
                        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) middleAutoTransitions++
                        else middleFailures += "Unexpected middle transition: $reason"
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (player.currentMediaItem?.mediaId == fixture.entries[1].value &&
                            playbackState == Player.STATE_BUFFERING) middleFailures += "Middle entry rebuffered"
                    }

                    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo,
                        newPosition: Player.PositionInfo, reason: Int) {
                        if (newPosition.mediaItem?.mediaId == fixture.entries[1].value &&
                            reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION) {
                            middleFailures += "Middle entry repositioned: $reason"
                        }
                    }

                    override fun onEvents(player: Player, events: Player.Events) {
                        if (player.mediaItemCount < 2) return
                        val middle = player.getMediaItemAt(1)
                        if (middle.clippingConfiguration.startPositionMs != expectedHeadMs ||
                            middle.clippingConfiguration.endPositionMs != expectedEndMs) {
                            middleFailures += "Prepared middle clip changed"
                        }
                    }
                })
                player.play()
            }
            // No seek/next command: advancing proves the complete original period ends.
            fixture.await("natural transition to second MP3", timeoutMs = exactDurationMs + 5_000) { fixture.main {
                val player = checkNotNull(fixture.controller)
                assertEquals(null, player.playerError)
                assertTrue("Repeated source preparation", status("readOpens") <= 18)
                player.currentMediaItem?.mediaId == fixture.entries[1].value && player.isPlaying
            } }
            fixture.main { fixture.controller!!.pause() }
            fixture.await("middle entry keeps its prepared head and tail") { fixture.main {
                fixture.controller!!.currentMediaItem!!.clippingConfiguration.startPositionMs == expectedHeadMs &&
                    fixture.controller!!.duration == expectedMiddleDurationMs
            } }
            fixture.main {
                assertEquals(expectedEndMs, fixture.controller!!.currentMediaItem!!.clippingConfiguration.endPositionMs)
                assertEquals(0.35f, fixture.controller!!.volume, 0.001f)
            }
            fixture.await("source coordinates persisted") {
                fixture.database.queueDao().activeSnapshotOnce()?.let {
                    it.currentEntryId == fixture.entries[1].value &&
                        it.currentPositionMs in expectedHeadMs..(expectedHeadMs + 2_000)
                } == true
            }
            val expectedSessionEnd = exactDurationMs
            fixture.await("first listen finalized") {
                fixture.database.historyDao().event(listen)?.sessionEndPositionMs == expectedSessionEnd
            }
            assertEquals(exactDurationMs, checkNotNull(fixture.database.historyDao().event(listen)).trackDurationMs)
            fixture.main { fixture.controller!!.play() }
            fixture.await("natural transition through the middle MP3", timeoutMs = exactDurationMs + 5_000) { fixture.main {
                assertEquals(null, fixture.controller!!.playerError)
                fixture.controller!!.currentMediaItem?.mediaId == fixture.entries[2].value &&
                    fixture.controller!!.isPlaying
            } }
            fixture.main {
                fixture.controller!!.pause()
                assertEquals("Exactly one natural middle transition", 1, middleAutoTransitions)
                assertTrue("No reprepare after preloading: $middleFailures", middleFailures.isEmpty())
            }
            fixture.await("final entry keeps original tail") { fixture.main {
                fixture.controller!!.currentMediaItem!!.clippingConfiguration.startPositionMs == expectedHeadMs &&
                    fixture.controller!!.duration == exactDurationMs - expectedHeadMs &&
                    freezeFinalSource(fixture.controller!!)
            } }
            fixture.main {
                assertEquals(C.TIME_END_OF_SOURCE, fixture.controller!!.currentMediaItem!!.clippingConfiguration.endPositionMs)
                assertEquals(0.35f, fixture.controller!!.volume, 0.001f)
                fixture.controller!!.play()
            }
            fixture.await("final MP3 finishes without buffering loop", timeoutMs = exactDurationMs + 5_000) { fixture.main {
                assertEquals(null, fixture.controller!!.playerError)
                fixture.controller!!.playbackState == Player.STATE_ENDED
            } }
            assertTrue("Bounded source reads for the whole queue", status("readOpens") <= 18)
            fixture.main { assertFrozenReads(fixture.controller!!) }
        } catch (failure: AssertionError) {
            val evidence = checkNotNull(instrumentation.targetContext.contentResolver.call(provider, "status", null, null))
            throw AssertionError("Xing frames=$audioFrames: ${failure.message}; events=${evidence.getStringArrayList("events")}", failure)
        } finally {
            fixture.main { fixture.controller?.removeListener(preparationListener) }
            fixture.close()
        }
    }

    @Test fun playbackMissWritesOnlyStreamCacheAndReplaysWithoutUpstream() = runBlocking {
        val root = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "playback-cache-test-${UUID.randomUUID()}")
        val downloads = SimpleCache(File(root, "downloads"), NoOpCacheEvictor())
        val streams = SimpleCache(File(root, "streams"), LeastRecentlyUsedCacheEvictor(1_048_576))
        val payload = ByteArray(417 * 1_000)
        for (offset in payload.indices step 417) ByteBuffer.wrap(payload, offset, 4).putInt(0xfffb9000.toInt())
        val upstreamOffsets = mutableListOf<Long>()
        var headRequests = 0
        var offline = false
        val upstream = DataSource.Factory {
            val bytes = ByteArrayDataSource(payload)
            object : DataSource by bytes {
                private var range: String? = null
                override fun open(dataSpec: DataSpec): Long {
                    if (dataSpec.httpMethod == DataSpec.HTTP_METHOD_HEAD) headRequests++ else upstreamOffsets.add(dataSpec.position)
                    if (offline) throw java.io.IOException("Offline")
                    if (dataSpec.length > 0) {
                        range = "bytes ${dataSpec.position}-${dataSpec.position + dataSpec.length - 1}/${payload.size}"
                    }
                    return bytes.open(dataSpec)
                }
                override fun getResponseHeaders(): Map<String, List<String>> =
                    range?.let { mapOf("content-range" to listOf(it)) } ?: emptyMap()
            }
        }
        val factory = cachedVaultDataSourceFactory(downloads, streams, upstream)
        val uri = Uri.parse("autplay-vault://test-profile/audio-variants/test-variant")
        try {
            warmStreamPrefix(factory, uri)
            assertEquals(256L * 1024, streams.cacheSpace)
            assertEquals(0L, downloads.cacheSpace)
            assertEquals(listOf(0L), upstreamOffsets)
            val extractor = playbackExtractorsFactory().createExtractors().filterIsInstance<Mp3Extractor>().single()
            val map = readSeekMap(factory.createDataSource(), uri, extractor).first
            assertTrue(map.durationUs in 25_000_000L..27_000_000L && map.isSeekable)
            assertEquals(0, headRequests)

            // A prefix cached by the previous APK has no total. Offline playback can still
            // start from those bytes, then an online open repairs the length without a body read.
            streams.applyContentMetadataMutations(uri.toString(), ContentMetadataMutations().remove(ContentMetadata.KEY_CONTENT_LENGTH))
            val legacy = factory.createDataSource()
            offline = true
            try {
                assertEquals(C.LENGTH_UNSET.toLong(), legacy.open(DataSpec(uri)))
                assertEquals(4, legacy.read(ByteArray(4), 0, 4))
            } finally { legacy.close(); offline = false }
            repeat(2) {
                val source = factory.createDataSource()
                try {
                    assertEquals(payload.size.toLong(), source.open(DataSpec(uri)))
                    val actual = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4_096)
                    while (true) {
                        val count = source.read(buffer, 0, buffer.size)
                        if (count == C.RESULT_END_OF_INPUT) break
                        actual.write(buffer, 0, count)
                    }
                    assertTrue(payload.contentEquals(actual.toByteArray()))
                } finally { source.close() }
            }
            assertEquals(listOf(0L, 256L * 1024), upstreamOffsets)
            assertEquals(2, headRequests)
            assertEquals(0L, downloads.cacheSpace)
            assertEquals(payload.size.toLong(), streams.cacheSpace)
        } finally {
            streams.release()
            downloads.release()
            root.deleteRecursively()
        }
    }

    @Test fun xingDurationWithoutSeekTableSupportsSeekBeforeDownloadingTheWholeFile() {
        // MPEG1 Layer III, 128 kbps, 44.1 kHz stereo. Xing gives duration but no TOC.
        // The payload exercises extraction/seek-map selection, not an audio decoder.
        val frameSize = 417
        val audioFrames = 1_532
        val bytes = ByteArray(frameSize * (audioFrames + 1))
        for (offset in bytes.indices step frameSize) {
            ByteBuffer.wrap(bytes, offset, 4).putInt(0xfffb9000.toInt())
        }
        ByteBuffer.wrap(bytes, 36, 12).putInt(0x58696e67).putInt(1).putInt(audioFrames)
        fun readSeekMap(extractor: Mp3Extractor) =
            readSeekMap(ByteArrayDataSource(bytes), Uri.parse("memory://fixture.mp3"), extractor)
        assertFalse(readSeekMap(Mp3Extractor()).first.isSeekable)
        val (map, consumed) = readSeekMap(playbackExtractorsFactory().createExtractors()
            .filterIsInstance<Mp3Extractor>().single())
        assertTrue(map.isSeekable)
        assertTrue(map.durationUs in 39_000_000L..41_000_000L)
        assertTrue("Preparation must not scan the full file", consumed < bytes.size / 10)
        // Headerless, known-length CBR already works in Media3; do not regress it or
        // incorrectly diagnose all MP3 files without Xing/VBRI as unseekable.
        bytes.fill(0, 36, 48)
        assertTrue(readSeekMap(Mp3Extractor()).first.isSeekable)
    }

    private fun adtsRecording(): ByteArray {
        // One 1024-sample AAC-LC stereo silence frame at 44.1 kHz, including its ADTS header.
        val frame = byteArrayOf(0xff.toByte(), 0xf1.toByte(), 0x50, 0x80.toByte(), 0x01,
            0xbf.toByte(), 0xfc.toByte(), 0x21, 0x10, 0x04, 0x60, 0x8c.toByte(), 0x1c)
        return ByteArray(frame.size * 2_000) { frame[it % frame.size] }
    }

    @Test fun vaultAudioBuffersBeforeOptionalArtworkIsRequested() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val bytes = adtsRecording()
        val ref = UUID.randomUUID().toString()
        val sha = "a".repeat(64)
        val path = "/api/v1/music/user-tracks/$ref/artwork/$sha"
        val coverRequested = CountDownLatch(1)
        val resolving = CountDownLatch(1)
        val resolve = CountDownLatch(1)
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == path) {
                        coverRequested.countDown()
                        return MockResponse().setBody("cover")
                    }
                    if (request.path.orEmpty().endsWith("/playback-variant")) {
                        resolving.countDown()
                        if (!resolve.await(6, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                        return MockResponse().setBody("""{"audio_variant_id":"${fixture.audioIds.first()}"}""")
                    }
                    fixture.remoteEntered.countDown()
                    if (!fixture.remoteRelease.await(10, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    return audioResponse(request, bytes).setHeader("Content-Type", "audio/aac")
                }
            }, setOf(path))
            fixture.start(listOf("remote"))
            assertTrue("Vault variant lookup started", resolving.await(5, TimeUnit.SECONDS))
            fixture.await("play requested during variant lookup") { fixture.main {
                fixture.controller?.playWhenReady == true
            } }
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val repository = AutPlayRuntime.serverFeatures(context, fixture.binding())
            val cover = async(start = CoroutineStart.UNDISPATCHED) { repository.metadataArtwork(ref, sha) }
            assertFalse("artwork overtook variant lookup", coverRequested.await(300, TimeUnit.MILLISECONDS))
            resolve.countDown()
            assertTrue("Vault stream opened", fixture.remoteEntered.await(5, TimeUnit.SECONDS))
            fixture.await("playing requested while the server holds the first audio bytes") { fixture.main {
                fixture.controller?.let { it.playWhenReady && it.playbackState == Player.STATE_BUFFERING } == true
            } }
            assertFalse("artwork overtook blocked audio", coverRequested.await(300, TimeUnit.MILLISECONDS))
            fixture.remoteRelease.countDown()
            fixture.await("audio starts") { fixture.main { fixture.controller?.isPlaying == true } }
            assertEquals("cover", withTimeout(5_000) { cover.await() }.decodeToString())
        } finally {
            resolve.countDown()
            fixture.remoteRelease.countDown()
            fixture.close()
        }
    }

    private suspend fun PlaybackServiceLifecycleTest.Fixture.startVaultTracks(refs: List<String>) {
        val profile = binding().serverProfileId.value
        start(List(refs.size) { "vault" }) {
            // Fixture.start creates an unscoped queue. The service takes the listening
            // owner from that snapshot, so bind it together with its tracks before playback.
            database.withWriteTransaction {
                val queue = database.queueDao()
                val snapshot = requireNotNull(queue.activeSnapshotOnce())
                check(snapshot.currentEntryId == entries.first().value)
                queue.upsertSnapshot(snapshot.copy(serverProfileId = profile))
                val dao = database.libraryDao()
                tracks.forEachIndexed { index, id ->
                    val ref = requireNotNull(dao.trackRef(id))
                    dao.upsertTrackRef(ref.copy(serverUserTrackRefId = refs[index], serverProfileId = profile))
                }
            }
        }
    }

    private suspend fun PlaybackServiceLifecycleTest.Fixture.awaitVaultListen(index: Int): String {
        val owner = binding()
        var eventId: String? = null
        await("profile-bound listening session for entry ${index + 1}") {
            eventId = database.queueDao().activeSnapshotOnce()?.takeIf {
                it.currentEntryId == entries[index].value && it.activeSessionUserId == owner.userId.value &&
                    it.activeSessionDeviceId == owner.deviceId.value && it.activeSessionServerProfileId == owner.serverProfileId.value
            }?.activeListeningEventId
            eventId != null
        }
        return requireNotNull(eventId)
    }

    private suspend fun PlaybackServiceLifecycleTest.Fixture.closeVaultTracks() {
        val owner = binding()
        try {
            close()
        } finally {
            // Profile-bound listens also write the journal and enqueue device sync.
            val sync = DeferredWorkRequest(
                DeferredWorkKind.SYNC, DeferredWorkSubject.Device(owner.deviceId), owner.serverProfileId,
            )
            WorkManager.getInstance(InstrumentationRegistry.getInstrumentation().targetContext)
                .cancelUniqueWork(sync.uniqueName()).await()
            database.useWriterConnection { connection ->
                for (table in listOf("offline_journal_event", "sync_runtime_status", "sync_bootstrap_state", "sync_cursor")) {
                    connection.usePrepared("DELETE FROM $table WHERE server_profile_id = ?") {
                        it.bindText(1, owner.serverProfileId.value)
                        it.step()
                    }
                }
                connection.usePrepared("DELETE FROM journal_lineage WHERE device_id = ? AND user_id = ?") {
                    it.bindText(1, owner.deviceId.value)
                    it.bindText(2, owner.userId.value)
                    it.step()
                }
            }
        }
    }

    // A cold Vault item asks for its playback window and gain on the same endpoint
    // as the optional description. Fail the measurement promptly, leaving Room cold.
    // Resolution runs in parallel, so compare the order per entry, never across entries.
    private class VaultMetadataProbe(private val paths: List<String>, audioIds: List<String>) {
        private val streams = audioIds.map { "/api/v1/stream/audio-variants/$it" }
        private val events = paths.map { mutableListOf<String>() }

        @Synchronized
        fun intercept(request: RecordedRequest): MockResponse? {
            val path = request.requestUrl?.encodedPath ?: return null
            val index = paths.indexOf(path)
            if (index < 0) {
                val audio = streams.indexOf(path)
                // HEAD and subsequent range reads are not the first audio GET.
                if (audio >= 0 && request.method == "GET" && "audio" !in events[audio]) {
                    events[audio].add("audio")
                }
                return null
            }
            val trace = events[index]
            if (request.method != "GET" || request.path != path) {
                trace.add("unexpected request")
                return MockResponse().setResponseCode(400)
            }
            if ("measurement" !in trace) {
                trace.add("measurement")
                return MockResponse().setResponseCode(404)
            }
            trace.add("description")
            return null
        }

        @Synchronized
        fun assertOrder(index: Int, descriptions: Int) {
            val expected = listOf("measurement", "audio") + List(descriptions) { "description" }
            assertEquals("Vault GET order at index $index", expected, events[index].toList())
        }
    }

    @Test fun metadataRestartsForTheSameTrackOnlyAfterItsProfileReturns() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val store = applicationNonSecretSettingsStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val ref = UUID.randomUUID().toString()
        val path = "/api/v1/music/user-tracks/$ref/metadata"
        val probe = VaultMetadataProbe(listOf(path), fixture.audioIds)
        val oldReply = CountDownLatch(1)
        val requests = AtomicInteger()
        val bytes = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    probe.intercept(request)?.let { return it }
                    if (request.path != path) return audioResponse(request, bytes)
                    if (requests.incrementAndGet() == 1) {
                        fixture.remoteEntered.countDown()
                        if (!fixture.remoteRelease.await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                        oldReply.countDown()
                        // Higher revision would overwrite the new title if the old request survived sign-out.
                        return MockResponse().setBody("""{"revision":3,"state":"READY","fields":{"title":"Old session"}}""")
                    }
                    return MockResponse().setBody("""{"revision":2,"state":"READY","fields":{"title":"New session"}}""")
                }
            }, setOf(path))
            fixture.startVaultTracks(listOf(ref))
            assertTrue("first metadata request", fixture.remoteEntered.await(8, TimeUnit.SECONDS))
            fixture.awaitVaultListen(0)
            probe.assertOrder(0, descriptions = 1)
            val owner = store.settings.first()
            val before = fixture.main { fixture.controller!!.currentPosition }
            fixture.disconnectProfile()
            fixture.await("cached audio keeps playing without a profile") { fixture.main {
                fixture.controller!!.let { it.isPlaying && it.currentPosition > before + 350 }
            } }
            assertEquals(1, requests.get())
            probe.assertOrder(0, descriptions = 1)
            store.update(owner)
            fixture.await("metadata reloaded for the restored owner") { fixture.main {
                fixture.controller!!.mediaMetadata.title?.toString() == "New session"
            } }
            val position = fixture.main { fixture.controller!!.currentPosition }
            fixture.remoteRelease.countDown()
            assertTrue("old response released", oldReply.await(3, TimeUnit.SECONDS))
            fixture.await("old response cannot replace the restored title") { fixture.main {
                fixture.controller!!.let {
                    it.isPlaying && it.currentPosition > position + 350 && it.mediaMetadata.title?.toString() == "New session"
                }
            } }
            val profile = fixture.binding().serverProfileId.value
            assertEquals(2L, fixture.database.trackMetadataDao().get(profile, fixture.tracks.single())?.revision)
            probe.assertOrder(0, descriptions = 2)
            assertEquals(2, requests.get())
        } finally {
            fixture.remoteRelease.countDown()
            fixture.closeVaultTracks()
        }
    }

    @Test fun skippedAndDelayedVaultMetadataCannotReplaceTheNextPlayingEntry() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(3)
        val profile = fixture.binding().serverProfileId.value
        val refs = List(3) { UUID.randomUUID().toString() }
        val metadata = refs.map { "/api/v1/music/user-tracks/$it/metadata" }
        val probe = VaultMetadataProbe(metadata, fixture.audioIds)
        val requests = CopyOnWriteArrayList<String>()
        val releaseMetadata = CountDownLatch(1)
        val replied = CountDownLatch(1)
        val bytes = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    probe.intercept(request)?.let { return it }
                    val path = request.requestUrl?.encodedPath.orEmpty()
                    if (path in metadata) {
                        requests += path
                        if (path == metadata[1]) {
                            if (!releaseMetadata.await(15, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                            replied.countDown()
                        }
                        val title = if (path == metadata[2]) "Current audio" else "Stale title"
                        return MockResponse().setBody("""{"revision":2,"state":"READY","fields":{"title":"$title"}}""")
                    }
                    if (path.endsWith(fixture.audioIds.first()) && request.method == "GET") {
                        fixture.remoteEntered.countDown()
                        if (!fixture.remoteRelease.await(12, TimeUnit.SECONDS)) return MockResponse().setResponseCode(504)
                    }
                    return audioResponse(request, bytes)
                }
            }, metadata.toSet())
            fixture.startVaultTracks(refs)
            assertTrue("first stream blocked", fixture.remoteEntered.await(5, TimeUnit.SECONDS))
            fixture.await("waiting for first audio bytes") { fixture.main {
                fixture.controller!!.let { it.playWhenReady && it.playbackState == Player.STATE_BUFFERING }
            } }
            probe.assertOrder(0, descriptions = 0)
            assertTrue(requests.isEmpty())
            fixture.main { fixture.controller!!.seekToNextMediaItem() }
            fixture.await("manual skip while buffering") { fixture.main { fixture.controller!!.currentMediaItemIndex == 1 } }
            fixture.remoteRelease.countDown()
            val platform = fixture.platformController()
            fixture.await("second track progresses while its description is pending") { fixture.main {
                metadata[1] in requests && fixture.controller!!.let {
                    it.currentMediaItemIndex == 1 && it.isPlaying && it.currentPosition > 250
                }
            } }
            probe.assertOrder(1, descriptions = 1)
            val listen = fixture.awaitVaultListen(1)
            platform.transportControls.seekTo(39_300)
            fixture.await("automatic transition and current description before the late response") { fixture.main {
                fixture.controller!!.let {
                    it.currentMediaItem?.mediaId == fixture.entries[2].value && it.isPlaying &&
                        it.mediaMetadata.title?.toString() == "Current audio"
                }
            } }
            val position = fixture.main { fixture.controller!!.currentPosition }
            releaseMetadata.countDown()
            assertTrue(replied.await(3, TimeUnit.SECONDS))
            fixture.await("current title and moving position after the late response") { fixture.main {
                val title = platform.metadata?.getString(android.media.MediaMetadata.METADATA_KEY_TITLE)
                fixture.controller!!.let {
                    it.isPlaying && it.currentPosition > position + 300 && it.currentMediaItemIndex == 2 &&
                        it.mediaMetadata.title?.toString() == "Current audio" && title == "Current audio"
                }
            } }
            probe.assertOrder(0, descriptions = 0)
            probe.assertOrder(1, descriptions = 1)
            probe.assertOrder(2, descriptions = 1)
            assertEquals(listOf(metadata[1], metadata[2]), requests.toList())
            assertEquals(null, fixture.database.trackMetadataDao().get(profile, fixture.tracks[0]))
            fixture.await("second track finalized for its own profile") {
                fixture.database.historyDao().event(profile, listen)?.localUserTrackRefId == fixture.tracks[1]
            }
        } finally {
            releaseMetadata.countDown()
            fixture.remoteRelease.countDown()
            fixture.closeVaultTracks()
        }
    }

    @Test fun knownLengthVaultAdtsSupportsSeekingFromTheSystemSession() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val bytes = adtsRecording()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path.orEmpty().endsWith("/playback-variant")) {
                        MockResponse().setBody("""{"audio_variant_id":"${fixture.audioIds.first()}"}""")
                    } else audioResponse(request, bytes).setHeader("Content-Type", "audio/aac")
            })
            fixture.start(listOf("remote"))
            val platform = fixture.platformController()
            fixture.await("system session can seek the playing ADTS recording") {
                val actions = platform.playbackState?.actions ?: 0L
                actions and android.media.session.PlaybackState.ACTION_SEEK_TO != 0L && fixture.main {
                    val player = requireNotNull(fixture.controller)
                    player.isPlaying && player.duration in 46_300L..46_600L
                }
            }
            assertTrue(fixture.main { requireNotNull(fixture.controller).currentPosition < 10_000L })
            platform.transportControls.seekTo(23_000L)
            fixture.await("playback advances beyond the requested midpoint") { fixture.main {
                val player = requireNotNull(fixture.controller)
                player.isPlaying && player.currentPosition in 23_250L..26_000L
            } }
        } finally { fixture.close() }
    }

    /** A supplied QA original never enters the APK. Exercise the service with a range-capable Vault. */
    @Test fun originalVaultAudioSeeksAndContinuesAcrossTheReportedInterval(): Unit = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val codec = args.getString("originalCodec")
        org.junit.Assume.assumeTrue(context.packageName == "app.autplay.qa.musicshare" && codec in setOf("aac", "mp3"))
        val expected = requireNotNull(args.getString("originalDurationMs")).toLong()
        require(expected in 145_000L..600_000L)
        val input = File(context.cacheDir, "qa-original.audio")
        require(input.length() in 1..32L * 1024 * 1024)
        val bytes = input.readBytes()
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        assertEquals(args.getString("originalSha256"), sha)
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse =
                    if (request.path.orEmpty().endsWith("/playback-variant")) {
                        MockResponse().setBody("""{"audio_variant_id":"${fixture.audioIds.first()}"}""")
                    } else audioResponse(request, bytes).setHeader("Content-Type", if (codec == "aac") "audio/aac" else "audio/mpeg")
            })
            fixture.start(listOf("remote"))
            val platform = fixture.platformController()
            fixture.await("original is playing and exposes a seek action") {
                val actions = platform.playbackState?.actions ?: 0L
                actions and android.media.session.PlaybackState.ACTION_SEEK_TO != 0L && fixture.main {
                    val player = requireNotNull(fixture.controller)
                    player.isPlaying && player.duration > 0
                }
            }
            val duration = fixture.main { requireNotNull(fixture.controller).duration }
            val id = requireNotNull(PlaybackRuntimeState.state.value.queueEntryId)
            platform.transportControls.seekTo(128_000L)
            fixture.await("original seek to 2:08") { fixture.main {
                val player = requireNotNull(fixture.controller)
                player.isPlaying && player.currentPosition in 128_000L..131_000L
            } }
            fixture.await("original advances beyond 2:17", 15_000) {
                val state = PlaybackRuntimeState.state.value
                state.isPlaying && state.positionMs >= 137_000L && state.queueEntryId == id && fixture.main {
                    val player = requireNotNull(fixture.controller)
                    player.isPlaying && player.currentMediaItem?.mediaId == id && player.currentPosition >= 137_000L
                }
            }
            val position = fixture.main { requireNotNull(fixture.controller).currentPosition }
            android.util.Log.i("OriginalAudioQA", "codec=$codec duration=$duration position=$position")
            assertTrue("Estimated duration $duration, expected $expected", kotlin.math.abs(duration - expected) <= expected / 20)
        } finally {
            fixture.close()
        }
    }

    @Test fun adtsDurationAndSeekRangeRequireKnownInputLength() {
        val bytes = adtsRecording()
        val uri = Uri.parse("memory://fixture.aac")
        val baseline = readSeekMap(ByteArrayDataSource(bytes), uri, AdtsExtractor()).first
        assertFalse(baseline.isSeekable)
        assertEquals(C.TIME_UNSET, baseline.durationUs)
        for (factory in listOf(playbackExtractorsFactory(), MeasuredAudioExtractors(ServerLoudness(-3.0, .8)))) {
            fun extractor() = factory.createExtractors(uri, emptyMap()).single { it.underlyingImplementation is AdtsExtractor }
            val map = readSeekMap(ByteArrayDataSource(bytes), uri, extractor()).first
            assertTrue(map.isSeekable)
            assertTrue(map.durationUs in 46_300_000L..46_600_000L)
            val midpoint = map.getSeekPoints(map.durationUs / 2).first
            assertEquals(0.5, midpoint.position.toDouble() / bytes.size, 0.001)
            val data = ByteArrayDataSource(bytes)
            val unknownLength = object : DataSource by data {
                override fun open(dataSpec: DataSpec): Long {
                    data.open(dataSpec)
                    return C.LENGTH_UNSET.toLong()
                }
            }
            val unknown = readSeekMap(unknownLength, uri, extractor()).first
            assertFalse(unknown.isSeekable)
            assertEquals(C.TIME_UNSET, unknown.durationUs)
        }
    }

    private fun readSeekMap(source: DataSource, uri: Uri, extractor: Extractor): Pair<SeekMap, Long> {
        var map: SeekMap? = null
        try {
            val input = DefaultExtractorInput(source, 0, source.open(DataSpec(uri)))
            extractor.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput = DiscardingTrackOutput()
                override fun endTracks() = Unit
                override fun seekMap(seekMap: SeekMap) { map = seekMap }
            })
            repeat(16) {
                if (map == null) assertTrue(extractor.read(input, PositionHolder()) != Extractor.RESULT_END_OF_INPUT)
            }
            return checkNotNull(map) to input.position
        } finally { source.close(); extractor.release() }
    }
}

package app.autplay.playback

import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.WritableDownloadIndex
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.playback.ActiveQueueContextRepository
import app.autplay.data.local.entity.DownloadIntentEntity
import app.autplay.data.settings.StreamQuality
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.LocalId
import app.autplay.download.MediaDownloadComponents
import app.autplay.playback.presentation.PlaybackControlGate
import app.autplay.playback.presentation.PlaybackPresentationAdapter
import app.autplay.playback.presentation.PlaybackSourcePresentation
import app.autplay.playback.presentation.canNavigateQueue
import app.autplay.playback.presentation.canSeek
import app.autplay.playback.presentation.canTogglePlayPause
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

@UnstableApi
class PlaybackNetworkRecoveryTest {
    @org.junit.Before fun silenceTestPlayer() { AutPlayPlaybackService.qaSilentOutput = true }
    @org.junit.After fun restoreTestPlayer() { AutPlayPlaybackService.qaSilentOutput = false }

    @Test fun completedOriginalReplacesPausedEconomyStream() = resumeDownload(StreamQuality.ECONOMY)
    @Test fun completedOriginalReplacesPausedOriginalStream() = resumeDownload(StreamQuality.ORIGINAL)
    @Test fun systemPlayWithDelayedDownloadObserver() = resumeDownload(StreamQuality.ECONOMY, ResumeOrigin.SYSTEM)
    @Test fun idleSystemPlayWithDelayedDownloadObserver() =
        resumeDownload(StreamQuality.ECONOMY, ResumeOrigin.SYSTEM, stopBeforePlay = true)
    @Test fun actionResumeWithDelayedDownloadObserver() = resumeDownload(StreamQuality.ECONOMY, ResumeOrigin.ACTION_RESUME)

    private fun resumeDownload(quality: StreamQuality, early: ResumeOrigin? = null, stopBeforePlay: Boolean = false) = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val components = MediaDownloadComponents.get(context)
        val index = components.downloadManager.downloadIndex as WritableDownloadIndex
        val profile = fixture.binding().serverProfileId.value
        val variant = fixture.audioIds.first()
        val id = LocalId.random().value
        val uri = Uri.Builder().scheme(AndroidPlaybackSourceResolver.VAULT_SCHEME)
            .authority(profile).appendPath("audio-variants").appendPath(variant).build()
        val audio = fixtureBytes()
        val streamRequests = AtomicInteger()
        val opusOpened = AtomicBoolean()
        val observerEntered = CompletableDeferred<Unit>()
        val observerRelease = CompletableDeferred<Unit>()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath != "/api/v1/stream/audio-variants/$variant") {
                        return MockResponse().setResponseCode(404)
                    }
                    streamRequests.incrementAndGet()
                    val start = request.getHeader("AutPlay-Start-Ms")?.toLong()
                    if (start != null) opusOpened.set(true)
                    return if (start == null) audioResponse(request, audio) else opusResponse(start)
                }
            })
            applicationNonSecretSettingsStore(context).mutate { it.copy(streamQuality = quality) }
            suspend fun bindProfile() {
                val library = fixture.database.libraryDao()
                val track = requireNotNull(library.trackRef(fixture.tracks.first()))
                library.upsertTrackRef(track.copy(serverProfileId = profile))
                val dao = fixture.database.queueDao()
                dao.upsertSnapshot(requireNotNull(dao.activeSnapshotOnce()).copy(serverProfileId = profile))
            }
            fixture.start(listOf("vault"), startPositionMs = 7_000, beforePlayback = { bindProfile() })
            fixture.await("playing Vault source") {
                fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition >= 7_000 }
            }
            assertTrue(streamRequests.get() > 0)
            fixture.main { fixture.controller!!.pause() }
            fixture.await("paused") { !PlaybackRuntimeState.state.value.playWhenReady }
            if (stopBeforePlay) {
                fixture.main { fixture.controller!!.stop() }
                fixture.await("stopped Opus source") {
                    fixture.main { fixture.controller!!.playbackState == Player.STATE_IDLE }
                }
            }
            val position = fixture.main { fixture.controller!!.currentPosition }
            val entry = fixture.entries.first().value
            if (early != null) {
                assertTrue("fixture must actually play Opus", opusOpened.get())
                AutPlayPlaybackService.qaBeforeDownloadedAudio = { current ->
                    if (current == entry) {
                        observerEntered.complete(Unit)
                        observerRelease.await()
                    }
                }
            }

            val writer = CacheDataSource.Factory().setCache(components.downloadCache)
                .setUpstreamDataSourceFactory { ByteArrayDataSource(audio) }.createDataSource()
            CacheWriter(writer, DataSpec(uri), null, null).cache()
            index.putDownload(Download(DownloadRequest.Builder(id, uri).build(), Download.STATE_COMPLETED,
                1L, 2L, audio.size.toLong(), 0, Download.FAILURE_REASON_NONE))
            val before = streamRequests.get()
            fixture.database.localAudioDao().upsertDownloadIntent(DownloadIntentEntity(
                id, fixture.tracks.first(), variant, id, "USER_DOWNLOAD", "DIRECT_ORIGINAL", "VAULT_ONLY",
                "COMPLETED", null, 1, 2, 2, profile, null,
            ))
            if (early == null) {
                fixture.await("completed download in paused queue") {
                    PlaybackRuntimeState.state.value.source == SelectedAudioSource.MEDIA3_DOWNLOAD.name &&
                        fixture.main { fixture.controller!!.playbackState == Player.STATE_READY }
                }
            } else {
                fixture.await("observer blocked before replacement") { observerEntered.isCompleted }
                assertEquals(SelectedAudioSource.VAULT_STREAM.name, PlaybackRuntimeState.state.value.source)
            }
            assertEquals(entry, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
            assertFalse(fixture.main { fixture.controller!!.playWhenReady })
            assertTrue(kotlin.math.abs(fixture.main { fixture.controller!!.currentPosition } - position) < 100)
            if (early == ResumeOrigin.ACTION_RESUME) fixture.owner.dispatch(PlaybackCommand.Resume)
            else fixture.main { fixture.controller!!.play() }
            fixture.await("resume from paused position") {
                PlaybackRuntimeState.state.value.source == SelectedAudioSource.MEDIA3_DOWNLOAD.name &&
                    fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition >= position + 500 }
            }
            assertEquals(entry, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
            observerRelease.complete(Unit)
            assertEquals(before, streamRequests.get())
            val fresh = fixture.activate(listOf(0))
            bindProfile()
            fixture.owner.dispatch(PlaybackCommand.StartQueue(fresh))
            fixture.await("fresh selection") {
                PlaybackRuntimeState.state.value.let { it.queueSnapshotId == fresh.value &&
                    it.source == SelectedAudioSource.MEDIA3_DOWNLOAD.name && it.isPlaying }
            }
            verifyDownloadedSeek(fixture)
            assertEquals(before, streamRequests.get())
        } finally {
            observerRelease.complete(Unit)
            AutPlayPlaybackService.qaBeforeDownloadedAudio = null
            try { fixture.close() } finally {
                index.removeDownload(id)
                components.downloadCache.removeResource(uri.toString())
                components.streamCache.removeResource(uri.toString())
            }
        }
    }

    private suspend fun verifyDownloadedSeek(fixture: PlaybackServiceLifecycleTest.Fixture) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val screen = fixture.main {
            object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
            }
        }
        val entry = fixture.entries.first().value
        try {
            val adapter = fixture.main {
                PlaybackPresentationAdapter(
                    InstrumentationRegistry.getInstrumentation().targetContext, screen.lifecycle,
                    ActiveQueueContextRepository.fromDatabase(fixture.database, scope),
                ).also {
                    it.setSurfaceObserving("full", true)
                    screen.lifecycle.currentState = Lifecycle.State.STARTED
                }
            }
            fixture.await("downloaded entry is seekable in the player") {
                val state = adapter.state.value
                state.mediaId == entry && state.source == PlaybackSourcePresentation.Download && state.canSeek && state.isPlaying
            }
            val target = fixture.main {
                val state = adapter.state.value
                val position = fixture.controller!!.currentPosition + 7_000L
                adapter.beginSeek(state, position - 2_000)
                adapter.updateSeek(position)
                adapter.commitSeek()
                assertEquals(position, adapter.state.value.seekPreviewPositionMs)
                // Cancel a second touch before the main thread delivers the first service reply.
                adapter.beginSeek(adapter.state.value, 1_000)
                adapter.cancelSeek()
                assertEquals(position, adapter.state.value.seekPreviewPositionMs)
                position
            }
            fixture.await("seek within the downloaded original without requesting a stream", timeoutMs = 3_000) {
                val state = adapter.state.value
                state.mediaId == entry && state.source == PlaybackSourcePresentation.Download &&
                    state.seekPreviewPositionMs == null && state.positionMs in target..(target + 3_000) &&
                    PlaybackRuntimeState.state.value.source == SelectedAudioSource.MEDIA3_DOWNLOAD.name &&
                    fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition in target..(target + 3_000) }
            }
        } finally {
            fixture.main { screen.lifecycle.currentState = Lifecycle.State.DESTROYED }
            scope.cancel()
        }
    }

    @Test fun changingQualityDuringPlaybackKeepsTheEntryAndPosition() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val starts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val original = fixtureBytes()
        val settings = applicationNonSecretSettingsStore(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("AutPlay-Audio") == null) return audioResponse(request, original)
                    val start = request.getHeader("AutPlay-Start-Ms")!!.toLong()
                    starts.add(start)
                    return opusResponse(start)
                }
            })
            fixture.start(listOf("vault"), startPositionMs = 7_000)
            fixture.await("original") { fixture.main { fixture.controller!!.isPlaying } }
            settings.mutate { it.copy(streamQuality = StreamQuality.ECONOMY) }
            fixture.await("manual economy") {
                starts.any { it >= 7_000 } && fixture.main { fixture.controller!!.isPlaying }
            }
            val position = fixture.main { fixture.controller!!.currentPosition }
            assertTrue(position >= 7_000)
            settings.mutate { it.copy(streamQuality = StreamQuality.ORIGINAL) }
            fixture.await("return to original") {
                fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition >= position + 500 }
            }
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
        } finally { fixture.close() }
    }

    private fun opusResponse(start: Long): MockResponse {
        val packets = ((40_000 - start) / 20).toInt().coerceAtLeast(1)
        val audio = VaultOpusExtractorTest().recording(
            pages = (packets - 1) / 100, packets = 100, lastPackets = (packets - 1) % 100 + 1,
        )
        return MockResponse().setHeader("Content-Type", "audio/ogg")
            .setHeader("AutPlay-Audio", "opus-128").setHeader("AutPlay-Duration-Ms", "40000")
            .setChunkedBody(Buffer().write(audio), 4096)
    }

    @Test fun delayedOriginalSwitchesToSeekableOpusWithoutChangingTheNextTrack() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val starts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val original = fixtureBytes()
        val settings = applicationNonSecretSettingsStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val secondOriginal = AtomicBoolean()
        val invalidRequest = AtomicBoolean()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path.orEmpty().endsWith(fixture.audioIds[1])) {
                        secondOriginal.set(request.getHeader("AutPlay-Audio") == null)
                        return audioResponse(request, original)
                    }
                    if (request.getHeader("AutPlay-Audio") != "opus-128") {
                        return audioResponse(request, original).throttleBody(8, 5, TimeUnit.SECONDS)
                    }
                    val start = request.getHeader("AutPlay-Start-Ms")?.toLongOrNull() ?: -1L
                    if (start !in 0L..39_999L || request.getHeader("Range") != null ||
                        request.getHeader("Authorization") == null) invalidRequest.set(true)
                    starts.add(start)
                    return opusResponse(start)
                }
            })
            fixture.start(listOf("vault", "vault"), startPositionMs = 12_340)
            try {
                fixture.await("Opus resumes the same entry", 25_000) {
                    starts.any { it in 12_300..12_400 } && fixture.main {
                        fixture.controller!!.isPlaying && fixture.controller!!.currentPosition in 12_340..17_000
                    }
                }
            } catch (failure: AssertionError) {
                throw AssertionError("Opus request start positions in ms: $starts", failure)
            }
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
            assertEquals(StreamQuality.ORIGINAL, settings.settings.first().streamQuality)
            fixture.main { fixture.controller!!.seekTo(4_000) }
            fixture.await("backward seek in Opus") {
                starts.contains(4_000L) && fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition in 4_000..8_000 }
            }
            assertFalse(invalidRequest.get())
            fixture.main { fixture.controller!!.seekToNextMediaItem() }
            fixture.await("next entry in original quality") {
                secondOriginal.get() && fixture.main { fixture.controller!!.currentMediaItemIndex == 1 && fixture.controller!!.isPlaying }
            }
        } finally { fixture.close() }
    }

    @Test fun manualEconomyOnLegacyServerRetriesOriginalOnceWithoutChangingPreference() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val attempts = AtomicInteger()
        val settings = applicationNonSecretSettingsStore(InstrumentationRegistry.getInstrumentation().targetContext)
        val original = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("AutPlay-Audio") != null) attempts.incrementAndGet()
                    return audioResponse(request, original)
                }
            })
            fixture.start(listOf("vault")) {
                settings.mutate { it.copy(streamQuality = StreamQuality.ECONOMY) }
            }
            fixture.await("legacy original playback", 20_000) { fixture.main { fixture.controller!!.isPlaying } }
            assertEquals(1, attempts.get())
            assertEquals(StreamQuality.ECONOMY, settings.settings.first().streamQuality)
        } finally { fixture.close() }
    }

    @Test fun stalledOriginalAndExplicit406ResumeOriginalAtTheRequestedTimeOnce() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val attempts = AtomicInteger()
        val starts = java.util.concurrent.CopyOnWriteArrayList<Long>()
        val invalid = AtomicBoolean()
        val bytes = fixtureBytes()
        val settings = applicationNonSecretSettingsStore(InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("AutPlay-Audio") == "opus-128") {
                        starts.add(request.getHeader("AutPlay-Start-Ms")?.toLongOrNull() ?: -1)
                        if (request.getHeader("Range") != null) invalid.set(true)
                        return MockResponse().setResponseCode(406)
                    }
                    if (request.getHeader("AutPlay-Start-Ms") != null) invalid.set(true)
                    if (attempts.incrementAndGet() == 1) {
                        return audioResponse(request, bytes).throttleBody(8, 5, TimeUnit.SECONDS)
                    }
                    return audioResponse(request, bytes)
                }
            })
            fixture.start(listOf("vault"), startPositionMs = 12_340)
            fixture.await("original resumes after Opus refusal", 25_000) {
                starts.isNotEmpty() && fixture.main {
                    fixture.controller!!.isPlaying && fixture.controller!!.currentPosition in 12_340..17_000
                }
            }
            assertEquals(fixture.entries.first().value, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
            assertEquals(StreamQuality.ORIGINAL, settings.settings.first().streamQuality)
            assertTrue(starts.single() in 12_300..12_400)
            assertTrue(attempts.get() >= 2)
            assertFalse(invalid.get())
        } finally { fixture.close() }
    }

    @Test fun currentVariantLookupSurvivesShortServerOutageWithoutAnotherPlayCommand() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val requests = AtomicInteger()
        val bytes = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path.orEmpty().endsWith("/playback-variant")) {
                        if (requests.incrementAndGet() <= 3) return MockResponse().setResponseCode(503)
                        return MockResponse().setBody("""{"audio_variant_id":"${fixture.audioIds.first()}"}""")
                    }
                    return audioResponse(request, bytes)
                }
            })
            fixture.start(listOf("remote"))
            fixture.await("the original entry resumes after the server returns") { fixture.main { fixture.controller!!.isPlaying } }
            assertEquals(fixture.entries.first().value, fixture.main { fixture.controller!!.currentMediaItem?.mediaId })
            assertEquals(4, requests.get())
        } finally { fixture.close() }
    }

    @Test fun systemPlayAfterVariantOutageResolvesTheSameEntryAtItsSavedPosition() =
        resumeAfterVariantOutage(fromPlayer = false)

    @Test fun playerButtonResumesTheSameEntryAfterVariantOutage() =
        resumeAfterVariantOutage(fromPlayer = true)

    private fun resumeAfterVariantOutage(fromPlayer: Boolean) = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture(1)
        val requests = AtomicInteger()
        val available = AtomicBoolean(false)
        val bytes = fixtureBytes()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var adapter: PlaybackPresentationAdapter? = null
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path.orEmpty().endsWith("/playback-variant")) {
                        requests.incrementAndGet()
                        if (!available.get()) return MockResponse().setResponseCode(503)
                        return MockResponse().setBody("""{"audio_variant_id":"${fixture.audioIds.single()}"}""")
                    }
                    return audioResponse(request, bytes)
                }
            })
            fixture.start(listOf("remote"), startPositionMs = 7_000)
            val entry = fixture.entries.single().value
            fixture.await("variant lookup stopped after the outage", timeoutMs = 30_000) {
                fixture.main {
                    val player = requireNotNull(fixture.controller)
                    !player.playWhenReady && player.currentMediaItem?.mediaId == entry &&
                        player.currentMediaItem?.mediaMetadata?.extras?.getString("unavailable_reason") ==
                            PlaybackUnavailableReason.VAULT_NETWORK_UNAVAILABLE.name
                }
            }
            val presentation = if (fromPlayer) fixture.main {
                val owner = object : LifecycleOwner { override val lifecycle = LifecycleRegistry(this) }
                PlaybackPresentationAdapter(
                    InstrumentationRegistry.getInstrumentation().targetContext, owner.lifecycle,
                    ActiveQueueContextRepository.fromDatabase(fixture.database, scope),
                ).also {
                    adapter = it
                    owner.lifecycle.currentState = Lifecycle.State.STARTED
                }
            } else null
            if (presentation != null) {
                fixture.await("Play enabled for the current failed lookup") {
                    val state = presentation.state.value
                    state.mediaId == entry && state.vaultNetworkUnavailable && !state.playWhenReady && state.canTogglePlayPause
                }
                val state = presentation.state.value
                assertTrue(state.vaultRetryEnabled)
                assertFalse(state.canNavigateQueue)
                assertFalse(state.controls is PlaybackControlGate.Allowed)
                assertFalse(state.seekEnabled || state.shuffleEnabled || state.repeatEnabled)
            }
            val before = requests.get()
            available.set(true)
            fixture.main {
                if (presentation != null) presentation.togglePlayPause() else fixture.controller!!.play()
            }
            fixture.await("play resumes the failed entry") {
                fixture.main {
                    val player = requireNotNull(fixture.controller)
                    player.isPlaying && player.currentMediaItem?.mediaId == entry && player.currentPosition in 7_000L..10_000L
                }
            }
            if (presentation != null) {
                fixture.await("ordinary controls return when the source becomes playable") {
                    val state = presentation.state.value
                    state.isPlaying && !state.vaultRetryEnabled && state.controls is PlaybackControlGate.Allowed
                }
            }
            assertEquals(before + 1, requests.get())
        } finally {
            fixture.main { adapter?.close() }
            scope.cancel()
            fixture.close()
        }
    }

    @Test fun preparedPersonalWavePlaysFromCachedHeadAndFetchesSuccessorDuringPlayback() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val bytes = fixtureBytes()
        val audioReads = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        var startedAt = 0L
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "GET") {
                        audioReads.add(request.path.orEmpty() to request.getHeader("Range"))
                    }
                    return audioResponse(request, bytes).setHeadersDelay(350, TimeUnit.MILLISECONDS)
                }
            })
            val wave = app.autplay.application.recommendation.PersonalWaveSession.start(null)
            fixture.start(listOf("vault", "vault"), sourceContextId = wave.queueContext(null)) {
                val settings = app.autplay.data.settings.applicationNonSecretSettingsStore(context).settings.first()
                app.autplay.warmPersonalWaveTracks(context, settings.copy(downloadOnMeteredNetwork = true),
                    requireNotNull(settings.activeServerProfileId), fixture.tracks.take(2).map { app.autplay.domain.LocalId(it) })
                assertTrue(audioReads.size in 1..2)
                assertTrue(audioReads.all { it.second == "bytes=0-262143" })
                startedAt = android.os.SystemClock.elapsedRealtime()
            }
            fixture.await("prepared first track playing") {
                fixture.main { fixture.controller!!.isPlaying && fixture.controller!!.currentPosition > 0 }
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
            android.util.Log.i("AutPlayWaveTiming", "serviceToPlayingMs=$elapsed simulatedHeadersDelayMs=350")
            fixture.await("successor audio requested before the first track ends") {
                audioReads.any { (path, _) -> fixture.audioIds[1] in path }
            }
            assertEquals(0, fixture.main { fixture.controller!!.currentMediaItemIndex })
            assertEquals(1, audioReads.count { (path, range) ->
                fixture.audioIds[0] in path && (range == null || range.startsWith("bytes=0-"))
            })
            fixture.main { fixture.controller!!.seekTo(39_000) }
            fixture.await("playing the tail") { fixture.main {
                fixture.controller!!.isPlaying && fixture.controller!!.currentMediaItemIndex == 0 &&
                    fixture.controller!!.currentPosition >= 39_000
            } }
            val rebuffers = AtomicInteger()
            fixture.main {
                fixture.controller!!.addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (playbackState == Player.STATE_BUFFERING) rebuffers.incrementAndGet()
                    }
                })
            }
            fixture.await("continuous play through the next head") {
                fixture.main { fixture.controller!!.currentMediaItemIndex == 1 && fixture.controller!!.isPlaying }
            }
            assertTrue(fixture.main { fixture.controller!!.currentPosition < 2_000 })
            assertEquals(0, rebuffers.get())
        } finally { fixture.close() }
    }

    @Test fun failedSuccessorDoesNotInterruptTheCurrentTailAndRecoversAtItsOwnHead() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val requests = AtomicInteger()
        val failing = AtomicBoolean(true)
        val bytes = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.incrementAndGet()
                    return if (failing.get()) MockResponse().setResponseCode(503) else audioResponse(request, bytes)
                }
            })
            fixture.start(listOf("readable", "vault"), smooth = true)
            fixture.await("successor preload fails while current plays") { requests.get() >= 3 }
            assertTrue(fixture.main { fixture.controller!!.isPlaying })
            assertNull(fixture.main { fixture.controller!!.playerError })
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller!!.currentMediaItem!!.mediaId })
            fixture.await("first session") { fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId != null }
            val firstListen = requireNotNull(fixture.database.queueDao().activeSnapshotOnce()?.activeListeningEventId)
            fixture.main { fixture.controller!!.seekTo(39_500) }
            fixture.await("error belongs to successor") {
                fixture.main { fixture.controller!!.currentMediaItem?.mediaId == fixture.entries[1].value && fixture.controller!!.playerError != null }
            }
            failing.set(false)
            fixture.await("successor recovers", timeoutMs = 20_000) { fixture.main { fixture.controller!!.isPlaying } }
            assertEquals(fixture.entries[1].value, fixture.main { fixture.controller!!.currentMediaItem!!.mediaId })
            assertTrue(fixture.main { fixture.controller!!.currentPosition in 0..3_000 })
            fixture.await("complete departing tail") { fixture.database.historyDao().event(firstListen)?.sessionEndPositionMs == 40_000L }
        } finally { fixture.close() }
    }

    @Test fun tricklingStreamIsReopenedAfterStarvationWithoutWaitingForReadTimeout() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val requests = AtomicInteger()
        val bytes = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val response = audioResponse(request, bytes)
                    // Bytes keep arriving within the 15s read timeout, but cannot feed the decoder.
                    return if (requests.incrementAndGet() == 1) response.throttleBody(8, 5, TimeUnit.SECONDS) else response
                }
            })
            fixture.start(listOf("vault"))
            fixture.await("starvation recovery", timeoutMs = 40_000) { fixture.main { fixture.controller?.isPlaying == true } }
            assertTrue(requests.get() in 2..3)
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
        } finally { fixture.close() }
    }

    @Test fun interruptedBodyResumesAtTheMissingRangeBeforeArtworkAndAdvances() = runBlocking {
        for (withArtwork in listOf(false, true)) interruptedBody(withArtwork)
    }

    private suspend fun interruptedBody(withArtwork: Boolean) = kotlinx.coroutines.coroutineScope {
        val fixture = PlaybackServiceLifecycleTest.Fixture(2)
        val bytes = fixtureBytes()
        val cut = 64_044 // Four seconds of mono PCM, including the WAV header.
        val ranges = java.util.concurrent.CopyOnWriteArrayList<String>()
        val ref = java.util.UUID.randomUUID().toString()
        val sha = "b".repeat(64)
        val artwork = "/api/v1/music/user-tracks/$ref/artwork/$sha"
        val coverRequested = java.util.concurrent.CountDownLatch(1)
        fun now() = android.os.SystemClock.elapsedRealtime()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.path == artwork) {
                        coverRequested.countDown()
                        return MockResponse().setBody("cover")
                    }
                    if (request.method == "HEAD") return audioResponse(request, bytes)
                    ranges += request.getHeader("Range") ?: "full"
                    if (ranges.size == 1) {
                        // Announce the full file, then close the TCP connection mid-recording.
                        return audioResponse(request, bytes, cut)
                            .throttleBody(16_384, 500, TimeUnit.MILLISECONDS)
                            .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_END)
                    }
                    fixture.remoteEntered.countDown()
                    if (!fixture.remoteRelease.await(12, TimeUnit.SECONDS)) return MockResponse().setResponseCode(503)
                    return audioResponse(request, bytes)
                }
            }, setOf(artwork))
            val start = now()
            fixture.start(listOf("vault", "readable"))
            val platform = fixture.platformController()
            fixture.await("first decoder progress before the interruption") { fixture.main {
                fixture.controller!!.let { it.isPlaying && it.currentPosition > 0 && it.currentMediaItemIndex == 0 }
            } }
            val first = now() - start
            val repository = app.autplay.AutPlayRuntime.serverFeatures(
                InstrumentationRegistry.getInstrumentation().targetContext, fixture.binding())
            val cover = if (withArtwork) async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                repository.metadataArtwork(ref, sha)
            } else null
            fixture.await("the player drains its prefix and buffers on the same entry") { fixture.main {
                fixture.controller!!.let {
                    it.currentMediaItem?.mediaId == fixture.entries.first().value &&
                        it.playbackState == Player.STATE_BUFFERING && it.currentPosition in 3_000L..4_100L
                }
            } }
            val pausedAt = now()
            val position = fixture.main { fixture.controller!!.currentPosition }
            assertTrue("missing range not requested: $ranges", fixture.remoteEntered.await(5, TimeUnit.SECONDS))
            assertTrue("expected range starting at $cut: $ranges", ranges.any { it.startsWith("bytes=$cut-") })
            assertFalse("cover overtook the missing range", coverRequested.await(300, TimeUnit.MILLISECONDS))
            fixture.remoteRelease.countDown()
            fixture.await("progress beyond the break without a second play command") { fixture.main {
                fixture.controller!!.let {
                    it.currentMediaItem?.mediaId == fixture.entries.first().value &&
                        it.isPlaying && it.currentPosition in (position + 100)..5_500L && it.playerError == null
                }
            } }
            val resume = now() - pausedAt
            if (cover != null) assertEquals("cover", kotlinx.coroutines.withTimeout(5_000) { cover.await() }.decodeToString())
            assertEquals(2, ranges.size)
            android.util.Log.i("AutPlayWaveTiming", "artwork=$withArtwork firstProgressMs=$first " +
                "recoveryMs=$resume stoppedAtMs=$position ranges=$ranges")
            platform.transportControls.seekTo(39_350)
            fixture.await("automatic transition after recovery") { fixture.main {
                fixture.controller!!.let {
                    it.currentMediaItem?.mediaId == fixture.entries[1].value && it.isPlaying && it.currentPosition > 100
                }
            } }
        } finally {
            fixture.remoteRelease.countDown()
            fixture.close()
        }
    }

    @Test fun repeatedFailuresExhaustTheServiceBudgetAndStopOpeningTheSource() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        val formats = java.util.concurrent.CopyOnWriteArrayList<String>()
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - started
                    formats += request.getHeader("AutPlay-Audio") ?: "original"
                    requests += "$elapsed ${request.method} ${request.getHeader("Range")} connectionIndex=${request.sequenceNumber}"
                    return MockResponse().setResponseCode(503)
                }
            })
            fixture.start(listOf("vault"))
            fixture.await("bounded recovery exhaustion", timeoutMs = 60_000) {
                PlaybackRuntimeState.state.value.unavailableReason == "NETWORK_RECOVERY_EXHAUSTED" &&
                    fixture.main { fixture.controller?.playWhenReady == false }
            }
            // The 3 s stall timer may win the race with the final original byte retry.
            // Each subsequent service retry opens exactly one Opus stream, never a byte retry.
            val originals = formats.takeWhile { it == "original" }.size
            assertTrue("initial opens: $requests", originals in 2..3)
            val economyOpens = 1 + PlaybackRecoveryPolicy.MAX_ATTEMPTS
            assertEquals(List(economyOpens) { "opus-128" }, formats.drop(originals))
            val limit = originals + economyOpens
            assertEquals("opens: $requests", limit, requests.size)
            delay(2_000)
            assertEquals("opens after exhaustion: $requests", limit, requests.size)
        } finally { fixture.close() }
    }

    @Test fun terminalLoaderFailureRecoversTheSameEntryThroughFreshAuthorizedOpen() = runBlocking {
        val fixture = PlaybackServiceLifecycleTest.Fixture()
        val requests = AtomicInteger()
        val economyRequests = AtomicInteger()
        val rangedRequests = AtomicInteger()
        val audioAvailable = AtomicBoolean(false)
        val invalidAuthorization = AtomicBoolean(false)
        val bytes = fixtureBytes()
        try {
            fixture.vaultServer(object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.getHeader("Authorization") != "Bearer " + "a".repeat(64)) {
                        invalidAuthorization.set(true)
                        return MockResponse().setResponseCode(401)
                    }
                    if (request.method == "GET") {
                        if (request.getHeader("AutPlay-Audio") == "opus-128") economyRequests.incrementAndGet()
                        else requests.incrementAndGet()
                        if (request.getHeader("Range") != null) rangedRequests.incrementAndGet()
                    }
                    return if (audioAvailable.get()) audioResponse(request, bytes) else MockResponse().setResponseCode(503)
                }
            })
            fixture.start(listOf("vault"), startPositionMs = 12_345)
            fixture.await("terminal loader failure") { fixture.main { fixture.controller?.playerError != null } }
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
            assertTrue("Loader did not exhaust its HTTP attempts", requests.get() + economyRequests.get() >= 3)
            audioAvailable.set(true)
            fixture.await("service recovery") { fixture.main { fixture.controller?.isPlaying == true } }
            // This legacy fixture ignores the Opus header after recovery. Keep the
            // original request bound and verify negotiation stops after the first success.
            assertTrue("original requests: $requests", requests.get() in 4..6)
            assertTrue("Opus requests: $economyRequests", economyRequests.get() in 1..2)
            assertFalse("Audio opened without the fixture credential", invalidAuthorization.get())
            assertEquals(fixture.entries[0].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
            assertNull(fixture.main { fixture.controller?.playerError })
            assertTrue(fixture.main { fixture.controller!!.currentPosition } >= 12_345)
            assertTrue(rangedRequests.get() > 0)
        } finally { fixture.close() }
    }

    @Test fun pauseStopProfileSwitchAndQueueReplacementCancelPendingRecovery() = runBlocking {
        for (cancel in listOf("pause", "stop", "profile", "queue", "replacement")) {
            val fixture = PlaybackServiceLifecycleTest.Fixture()
            val requests = AtomicInteger()
            try {
                fixture.vaultServer(object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        requests.incrementAndGet()
                        return MockResponse().setResponseCode(503)
                    }
                })
                fixture.start(listOf("vault", "readable"))
                fixture.await("error before $cancel") { fixture.main { fixture.controller?.playerError != null } }
                when (cancel) {
                    "pause" -> fixture.main { fixture.controller?.pause() }
                    "stop" -> fixture.main { fixture.controller?.stop() }
                    "profile" -> fixture.disconnectProfile()
                    "queue" -> fixture.main { fixture.controller?.seekToNextMediaItem() }
                    "replacement" -> fixture.owner.dispatch(PlaybackCommand.StartQueue(fixture.activate(listOf(1))))
                }
                val count = requests.get()
                delay(2_500)
                assertEquals("No stale opens after $cancel", count, requests.get())
                if (cancel == "pause" || cancel == "stop") assertFalse(fixture.main { fixture.controller!!.isPlaying })
                if (cancel == "queue" || cancel == "replacement") {
                    assertEquals(fixture.entries[1].value, fixture.main { fixture.controller?.currentMediaItem?.mediaId })
                    fixture.await("local successor plays after $cancel") { fixture.main { fixture.controller!!.isPlaying } }
                }
            } finally { fixture.close() }
        }
    }

    @Test fun forbiddenAndMissingAudioFailOnceWithoutServiceRetry() = runBlocking {
        for (status in listOf(401, 403, 404)) {
            val fixture = PlaybackServiceLifecycleTest.Fixture()
            val requests = AtomicInteger()
            try {
                fixture.vaultServer(object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method == "GET") requests.incrementAndGet()
                        return MockResponse().setResponseCode(status)
                    }
                })
                fixture.start(listOf("vault"))
                fixture.await("HTTP $status failure") { fixture.main { fixture.controller?.playerError != null } }
                delay(2_000)
                assertEquals("HTTP $status opens", 1, requests.get())
            } finally { fixture.close() }
        }
    }
}

internal fun fixtureBytes(sampleName: String = "tone"): ByteArray {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    return instrumentation.targetContext.contentResolver.openInputStream(
        Uri.parse("content://${instrumentation.context.packageName}.readable/audio/$sampleName"),
    )!!.use { it.readBytes() }
}

internal fun audioResponse(request: RecordedRequest, bytes: ByteArray, maxBodyBytes: Int = Int.MAX_VALUE): MockResponse {
    val response = MockResponse().setHeader("Content-Type", "audio/wav").setHeader("Accept-Ranges", "bytes")
    if (request.method == "HEAD") return response.setHeader("Content-Length", bytes.size)
    val range = request.getHeader("Range")?.removePrefix("bytes=")
    val start = range?.substringBefore('-')?.toIntOrNull() ?: 0
    val end = (range?.substringAfter('-')?.toIntOrNull() ?: bytes.lastIndex).coerceAtMost(bytes.lastIndex)
    if (start !in 0..end) return response.setResponseCode(416).setHeader("Content-Range", "bytes */${bytes.size}")
    if (range != null) {
        response.setResponseCode(206).setHeader("Content-Range", "bytes $start-$end/${bytes.size}")
    }
    val promised = end - start + 1
    return response.setBody(Buffer().write(bytes, start, minOf(promised, maxBodyBytes))).setHeader("Content-Length", promised)
}

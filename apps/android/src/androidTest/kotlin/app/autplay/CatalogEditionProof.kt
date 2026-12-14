package app.autplay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.PixelMap
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.offline.Download
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.application.server.decodeAlbumTracklist
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.domain.LocalId
import app.autplay.download.MediaDownloadComponents
import app.autplay.playback.PlaybackServiceLifecycleTest
import app.autplay.playback.audioResponse
import app.autplay.playback.fixtureBytes
import app.autplay.ui.AppLanguage
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.delay
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.*
import org.junit.Assume.assumeTrue

/** Optional acceptance inputs live only in the isolated QA package's private cache. */
internal fun Context.albumInput(name: String): ByteArray {
    val args = InstrumentationRegistry.getArguments()
    assumeTrue(args.getString("albumAcceptance") == "true")
    check(packageName == "app.autplay.qa.musicshare" && args.getString("privateSamples") == "true")
    val file = File(cacheDir, name)
    check(file.length() in 1..2_097_152L)
    return file.readBytes().also { check(file.delete()) }
}

internal suspend fun installAlbumCover(context: Context, db: AutPlayDatabase, track: String, data: ByteArray): Bitmap {
    val profile = "legacy-unscoped"
    val hash = TrackMetadataRepository(context, db).storeArtwork(profile, data)
    val payload = """{"revision":2,"state":"READY","fields":{},"artwork_sha256":"$hash"}"""
    db.trackMetadataDao().upsert(TrackMetadataEntity(profile, track, 2, payload, hash, 2))
    return requireNotNull(BitmapFactory.decodeByteArray(data, 0, data.size))
}

// ContentScale.Crop centers the source. Compare channel means over inset cells
// to avoid treating different sampling of high-contrast edges as a wrong cover.
internal fun coverError(original: Bitmap, shown: PixelMap): Double {
    val width = shown.width
    val height = shown.height
    check(width > 100 && kotlin.math.abs(width - height) <= 2)
    val scale = maxOf(width.toFloat() / original.width, height.toFloat() / original.height)
    val left = (original.width * scale - width) / 2
    val top = (original.height * scale - height) / 2
    var error = 0.0
    for (i in 1..16) for (j in 1..16) {
        var red = 0.0
        var green = 0.0
        var blue = 0.0
        for (u in 0..7) for (v in 0..7) {
            val x = ((i + (u + .5f) / 8) * width / 18).toInt()
            val y = ((j + (v + .5f) / 8) * height / 18).toInt()
            val expected = original.getPixel(((x + .5f + left) / scale).toInt(), ((y + .5f + top) / scale).toInt())
            val actual = shown[x, y]
            red += android.graphics.Color.red(expected) - actual.red * 255
            green += android.graphics.Color.green(expected) - actual.green * 255
            blue += android.graphics.Color.blue(expected) - actual.blue * 255
        }
        error += kotlin.math.abs(red) + kotlin.math.abs(green) + kotlin.math.abs(blue)
    }
    return error / (16 * 16 * 64 * 3)
}

/** Reuse the public edition order. Only two positions have audio, both test WAVs. */
internal class CatalogEditionProof(data: ByteArray) : Dispatcher() {
    private val source = Json.parseToJsonElement(data.decodeToString()).jsonObject
    val edition = decodeAlbumTracklist(source)
    val mbid = requireNotNull(edition.edition).id
    val positions = listOf(9, 19)
    val tracks = positions.map { LocalId.random().value }
    private val refs = positions.map { LocalId.random().value }
    private val recordings = positions.associateWith { LocalId.random().value }
    private val paths = refs.map { "/api/v1/vault/user-tracks/$it/playback-variant" }
    private val document = JsonObject(source + ("tracks" to JsonArray(source.getValue("tracks").jsonArray.mapIndexed { i, row ->
        JsonObject(row.jsonObject + mapOf("recording" to JsonPrimitive(recordings[i]), "in_vault" to JsonPrimitive(i in positions)))
    })))
    private val tracklistPath = "/api/v1/music/discovery/album-tracklist"
    private val bytes = listOf(fixtureBytes("tone"), fixtureBytes("pulsed-tone"))
    val fixture = PlaybackServiceLifecycleTest.Fixture(2)
    private val variants = fixture.audioIds
    val reads = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

    suspend fun start(context: Context) {
        val db = fixture.database
        assertEquals(listOf(10, 10, 6), edition.tracks.groupBy { it.disc }.values.map { it.size })
        assertEquals(listOf(392000L, 392066L), positions.map { edition.tracks[it].durationMs })
        for ((i, index) in positions.withIndex()) {
            val track = requireNotNull(db.libraryDao().trackRef(tracks[i]))
            db.libraryDao().upsertTrackRef(track.copy(serverRecordingId = recordings[index],
                serverUserTrackRefId = refs[i], resolutionStatus = "RESOLVED", syncState = "CLEAN"))
            val audio = db.localAudioDao().statesForPlayback(tracks[i], 1).single()
            db.localAudioDao().upsertState(audio.copy(serverAudioVariantId = variants[i], status = "MISSING",
                contentUri = "content://${context.packageName}.test.missing/audio/${variants[i]}",
                persistedUriPermission = false, byteSize = bytes[i].size.toLong()))
        }
        fixture.vaultServer(this, paths.toSet() + tracklistPath)
        applicationNonSecretSettingsStore(context).mutate { it.copy(
            appLanguage = AppLanguage.Russian.storedValue, onboardingRevision = CURRENT_ONBOARDING_REVISION,
            pendingPublicId = "activity_fixture",
            // Only the loopback server is used in the disposable QA profile.
            downloadOnMeteredNetwork = true,
        ) }
    }

    override fun dispatch(request: RecordedRequest): MockResponse {
        if (request.getHeader("Authorization") != "Bearer " + "a".repeat(64)) return MockResponse().setResponseCode(401)
        val url = requireNotNull(request.requestUrl)
        val path = url.encodedPath
        if (path == tracklistPath && url.queryParameter("mbid") == mbid) return MockResponse().setBody(document.toString())
        val ref = paths.indexOf(path)
        if (ref >= 0) return MockResponse().setBody("""{"audio_variant_id":"${variants[ref]}"}""")
        val audio = variants.indexOf(url.pathSegments.last())
        if (audio < 0) return MockResponse().setResponseCode(404)
        if (request.method == "GET") reads.add(audio)
        return audioResponse(request, bytes[audio])
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    suspend fun verifyOffline(context: Context, store: app.autplay.download.CollectionDownloadStore, operation: String) {
        val audio = fixture.database.localAudioDao()
        val runtime = MediaDownloadComponents.get(context)
        val completed = kotlinx.coroutines.withTimeoutOrNull(45_000) {
            var download: Download? = null
            while (download?.state != Download.STATE_COMPLETED) {
                delay(250)
                val intent = audio.downloadIntentsForTrack(tracks[1], 10).singleOrNull { it.desiredStorageClass == "USER_DOWNLOAD" }
                check(intent?.state != "FAILED") { "Download failure ${intent?.failureCode}" }
                download = intent?.media3DownloadId?.let { runtime.downloadManager.downloadIndex.getDownload(it) }
                assertNotEquals(Download.STATE_FAILED, download?.state)
            }
            requireNotNull(download)
        } ?: run {
            val intents = audio.downloadIntentsForTrack(tracks[1], 10)
            val states = intents.map { row ->
                row.state to row.media3DownloadId?.let { runtime.downloadManager.downloadIndex.getDownload(it)?.state }
            }
            error("Vault=${store.result(operation)?.saved}, phone=${store.result(store.phoneOperation(operation))?.unavailable}, " +
                "intents=$states, unmet=${runtime.downloadManager.notMetRequirements}, reads=$reads")
        }
        assertEquals(1, store.result(operation)?.saved)
        val offline = CacheDataSource.Factory().setCache(runtime.downloadCache).setUpstreamDataSourceFactory(null).createDataSource()
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            offline.open(DataSpec.Builder().setUri(completed.request.uri).setKey(completed.request.customCacheKey).build())
            val buffer = ByteArray(65536)
            while (true) {
                val n = offline.read(buffer, 0, buffer.size)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        } finally { offline.close() }
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes[1]), digest.digest())
        assertTrue(audio.downloadIntentsForTrack(tracks[0], 10).none { it.desiredStorageClass == "USER_DOWNLOAD" })
    }
}

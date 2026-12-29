package app.autplay

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.room3.useWriterConnection
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.application.library.TrackMetadataRepository
import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.entity.PlaylistEntity
import app.autplay.data.local.entity.PlaylistEntryEntity
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.UserTrackRefEntity
import app.autplay.data.settings.CURRENT_ONBOARDING_REVISION
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.applicationNonSecretSettingsStore
import app.autplay.domain.DeviceId
import app.autplay.domain.LocalId
import app.autplay.domain.ServerProfileId
import app.autplay.domain.UserId
import app.autplay.ui.AppLanguage
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PlaylistArtworkTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val profile = LocalId.random().value
    private val playlist = LocalId.random().value
    private val entries = List(18) { LocalId.random().value }
    private val missing = 8
    private val late = 5
    private val albumOnly = 13
    private val edition = LocalId.random().value
    private val editionFile = File(context.cacheDir, "catalog-art/$edition")
    private var delayedArtwork: TrackMetadataEntity? = null
    private val images = mutableListOf<String>()

    @Test fun coversStayWithTheirRowsAfterScrollingAndReopening(): Unit = runBlocking {
        assumeTrue(context.packageName in setOf("app.autplay.qa", "app.autplay.qa.musicshare"))
        val settings = applicationNonSecretSettingsStore(context)
        val original = settings.settings.first()
        val db = AutPlayRuntime.database(context)
        try {
            settings.update(NonSecretSettings(
                activeServerProfileId = ServerProfileId(profile),
                activeUserId = UserId(LocalId.random().value),
                deviceId = DeviceId(LocalId.random().value),
                serverBaseUrl = "https://offline.test",
                onboardingRevision = CURRENT_ONBOARDING_REVISION,
                pendingPublicId = "activity_fixture",
                appLanguage = "EN",
            ))
            val colors = seed(db)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                val strings = localizedAppContext(context, AppLanguage.English)
                val library = compose.onNodeWithContentDescription(strings.getString(R.string.nav_library))
                compose.waitUntil(15_000) { library.isDisplayed() }
                library.performClick()
                compose.onNodeWithTag("library-overview-list").performScrollToKey("sections")
                compose.onNodeWithTag("library-overview-Playlists").performTouchInput { click() }
                inspect(colors, entries.indices)
                Espresso.pressBack()
                compose.waitUntil(10_000) { compose.onNodeWithTag("library-playlist:$playlist").isDisplayed() }
                scenario.recreate()
                inspect(colors, entries.indices.reversed())
                compose.onNodeWithTag("collection-details").performScrollToIndex(0).performTouchInput { swipeDown() }
                compose.waitUntil(10_000) { compose.onNodeWithTag("library-playlist:$playlist").isDisplayed() }
            }
        } finally {
            settings.update(original)
            editionFile.delete()
            for (sha in images) {
                db.trackMetadataDao().artwork(profile, sha)?.filePath?.let { File(it).delete() }
            }
            db.useWriterConnection { connection ->
                for (table in listOf("playlist_entry", "playlist", "track_metadata_projection",
                    "metadata_artwork_cache", "user_track_ref")) {
                    connection.usePrepared("DELETE FROM $table WHERE server_profile_id = ?") {
                        it.bindText(1, profile)
                        it.step()
                    }
                }
            }
        }
    }

    private suspend fun seed(db: AutPlayDatabase): List<Color?> {
        db.playlistDao().upsertPlaylist(PlaylistEntity(playlist, null, "Cover samples", null, "PRIVATE", "MANUAL",
            null, null, "LOCAL_ONLY", null, 0, 1, 1, null, profile))
        val repository = TrackMetadataRepository(context, db)
        return entries.mapIndexed { index, entry ->
            val track = LocalId.random().value
            db.libraryDao().upsertTrackRef(UserTrackRefEntity(track, null, null, null, "UNRESOLVED",
                "Sample ${index + 1}", "Test artist", null, 40_000L, null, "LOCAL_ONLY", null, 0, 1, 1, null, profile))
            val position = index.toString().padStart(3, '0')
            db.playlistDao().upsertEntry(PlaylistEntryEntity(entry, null, playlist, track, position, position,
                null, 1, "LOCAL_ONLY", null, 0, null, profile))
            if (index == missing) return@mapIndexed null
            val rgb = android.graphics.Color.HSVToColor(floatArrayOf(index * 137.5f % 360f, .8f, .9f))
            val image = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            val bytes = ByteArrayOutputStream().use { output ->
                try {
                    image.eraseColor(rgb)
                    check(image.compress(Bitmap.CompressFormat.JPEG, 95, output))
                    output.toByteArray()
                } finally { image.recycle() }
            }
            if (index == albumOnly) {
                // A verified album_group_v1 can be the only edition reference on this track.
                editionFile.parentFile!!.mkdirs()
                editionFile.writeBytes(bytes)
                val payload = """{"revision":1,"state":"READY","fields":{},"album_group_v1":{
                    "schema_version":1,"provider":"MUSICBRAINZ","release_id":"$edition",
                    "key":"musicbrainz:release:$edition","title":"Test album","album_artist":null,
                    "release_date":null,"disc_number":null,"track_number":null,"evidence":{
                    "source":"MUSICBRAINZ","source_id":"musicbrainz:release:$edition","locked":false,
                    "normalization_version":"v1","observed_at":"2026-10-06T10:00:00Z"}}}"""
                db.trackMetadataDao().upsert(TrackMetadataEntity(profile, track, 1, payload, null, 1))
                return@mapIndexed Color(rgb)
            }
            val sha = repository.storeArtwork(profile, bytes)
            images += sha
            val payload = """{"revision":1,"state":"READY","fields":{},"artwork_sha256":"$sha"}"""
            val metadata = TrackMetadataEntity(profile, track, 1, payload, sha, 1)
            if (index == late) delayedArtwork = metadata else db.trackMetadataDao().upsert(metadata)
            Color(rgb)
        }
    }

    private suspend fun inspect(colors: List<Color?>, order: IntProgression) {
        val tile = compose.onNodeWithTag("library-playlist:$playlist")
        compose.waitUntil(15_000) { tile.isDisplayed() }
        tile.performClick()
        val list = compose.onNodeWithTag("collection-details")
        // The header can be composed before Room emits the entries, especially on cold start.
        compose.waitUntil("Playlist entries did not load", 20_000) {
            list.isDisplayed() && list.fetchSemanticsNode().config[SemanticsProperties.IndexForKey](entries.last()) >= 0
        }
        for (index in order) {
            val row = hasTestTag("playlist-entry-${entries[index]}")
            val cover = hasTestTag("playlist-cover-${entries[index]}") and hasAnyAncestor(row)
            val disc = hasTestTag("artwork-placeholder") and hasAnyAncestor(row)
            val color = colors[index]
            list.performScrollToKey(entries[index])
            if (index == late) delayedArtwork?.let { metadata ->
                // Publish artwork only after this row is already on screen with its placeholder.
                val placeholder = compose.onNode(disc, useUnmergedTree = true)
                compose.waitUntil("Missing initial placeholder", 10_000) { placeholder.isDisplayed() }
                AutPlayRuntime.database(context).trackMetadataDao().upsert(metadata)
                delayedArtwork = null
            }
            val artwork = compose.onNode(if (color == null) disc else cover, useUnmergedTree = true)
            compose.waitUntil("Wrong artwork for playlist row $index", 10_000) {
                if (!artwork.isDisplayed()) return@waitUntil false
                val pixels = artwork.captureToImage().toPixelMap()
                val center = pixels[pixels.width / 2, pixels.height / 2]
                if (color == null) {
                    val record = pixels[pixels.width / 4, pixels.height / 2]
                    abs(center.luminance() - record.luminance()) > .03f
                } else {
                    abs(center.red - color.red) < .04f && abs(center.green - color.green) < .04f &&
                        abs(center.blue - color.blue) < .04f
                }
            }
            compose.onNode(if (color == null) cover else disc, useUnmergedTree = true).assertDoesNotExist()
            if (index == missing - 1) saveUiScreenshot("playlist-covers-${order.first}")
        }
    }
}

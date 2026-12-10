package app.autplay.ui.settings

import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.foundation.layout.Column
import android.graphics.BitmapFactory
import app.autplay.R
import app.autplay.WaveRoomPhotosState
import app.autplay.WaveRoomPhotoPanel
import app.autplay.application.wave.WaveRoomProfilePhoto
import app.autplay.application.wave.WaveRoomProfilePhotos
import org.junit.Rule
import org.junit.Assert.assertTrue
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.ProfilePhotoStore
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProfilePhotoStoreTest {
    @get:Rule val compose = createComposeRule()

    @Test fun roomSharesOnlyOnTapAndTracksPhotoChangesUntilHidden() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = NonSecretSettings(portableAccountId = UUID.randomUUID().toString())
        val store = ProfilePhotoStore(context, owner)
        val file = File.createTempFile("room-photo", ".png", File(context.cacheDir, "autoplay-update").apply { mkdirs() })
        fun setPhoto(color: Int) = runBlocking {
            val bitmap = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(color)
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            store.save(FileProvider.getUriForFile(context, "${context.packageName}.updates", file))
        }
        var remote: ByteArray? = null
        var revision = 0
        val state = WaveRoomPhotosState(
            fetch = { current ->
                if (current == revision.toString()) null else WaveRoomProfilePhotos(revision.toString(),
                    listOfNotNull(remote?.let { WaveRoomProfilePhoto("own", "Mira", it) }))
            },
            publish = { remote = it; revision++ }, deviceId = "own",
        )
        try {
            setPhoto(android.graphics.Color.RED)
            runBlocking { state.refresh(store, true) }
            assertNull(remote)
            compose.setContent { Column { WaveRoomPhotoPanel(state) } }
            compose.onNodeWithText(context.getString(R.string.wave_photo_share)).performClick()
            compose.onNodeWithText("Mira").assertExists()
            val first = requireNotNull(remote)
            assertTrue(first.size <= 32768)
            val bitmap = BitmapFactory.decodeByteArray(first, 0, first.size)
            assertEquals(160, bitmap.width)
            assertEquals(120, bitmap.height)
            setPhoto(android.graphics.Color.BLUE)
            runBlocking { state.refresh(store, true) }
            assertTrue(!first.contentEquals(remote))
            compose.onNodeWithText(context.getString(R.string.wave_photo_hide)).performClick()
            compose.onNodeWithText("Mira").assertDoesNotExist()
            assertNull(remote)
            runBlocking { state.refresh(store, true) }
            assertNull(remote)
            compose.onNodeWithText(context.getString(R.string.wave_photo_share)).performClick()
            runBlocking { store.remove(); state.refresh(store, true) }
            compose.onNodeWithText("Mira").assertDoesNotExist()
            assertNull(remote)
        } finally {
            runBlocking { store.remove() }
            file.delete()
        }
    }

    @Test
    fun photoPersistsAtBoundedSizeAndIsOnlyVisibleToItsOwner() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val owner = NonSecretSettings(portableAccountId = UUID.randomUUID().toString())
        val other = NonSecretSettings(portableAccountId = UUID.randomUUID().toString())
        val store = ProfilePhotoStore(context, owner)
        val directory = File(context.cacheDir, "autoplay-update").apply { mkdirs() }
        val file = File.createTempFile("photo-fixture", ".png", directory)
        try {
            file.outputStream().use { output ->
                val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            store.save(uri)
            val persisted = requireNotNull(ProfilePhotoStore(context, owner).read())
            assertEquals(320, persisted.width)
            assertEquals(240, persisted.height)
            assertNull(ProfilePhotoStore(context, other).read())
            store.remove()
            assertNull(ProfilePhotoStore(context, owner).read())
        } finally {
            store.remove()
            file.delete()
        }
    }
}

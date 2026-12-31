package app.autplay.ui.settings

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.R
import app.autplay.data.settings.NonSecretSettings
import app.autplay.data.settings.ProfilePhotoStore
import app.autplay.localizedAppContext
import app.autplay.ui.AppLanguage
import app.autplay.ui.AutPlayTheme
import app.autplay.ui.UiDestination
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class ProfileAvatarPageTest {
    @get:Rule val compose = createComposeRule()

    @Test fun russianAvatarPageAtDoubleFontScale() = checkAvatarPage(AppLanguage.Russian, false)
    @Test fun englishAvatarPageAtDoubleFontScale() = checkAvatarPage(AppLanguage.English, true)

    private fun checkAvatarPage(language: AppLanguage, animations: Boolean) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val strings = localizedAppContext(context, language)
        val owner = NonSecretSettings(portableAccountId = UUID.randomUUID().toString())
        val store = ProfilePhotoStore(context, owner)
        val page = mutableStateOf<UiDestination>(UiDestination.Settings)
        val file = File.createTempFile("avatar", ".png", File(context.cacheDir, "autoplay-update").apply { mkdirs() })
        val picker = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry get() = this
            var launches = 0
            override fun <I, O> onLaunch(
                requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
            ) {
                launches++
                if (launches == 1) {
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
                } else {
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }
        fun waitEnabled(matcher: SemanticsMatcher) {
            compose.waitUntil(5_000) {
                compose.onAllNodes(matcher and isEnabled()).fetchSemanticsNodes().size == 1
            }
        }
        try {
            file.outputStream().use {
                val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            compose.setContent {
                CompositionLocalProvider(
                    LocalActivityResultRegistryOwner provides picker,
                    LocalContext provides strings,
                    LocalResources provides strings.resources,
                    LocalDensity provides Density(LocalDensity.current.density, 2f),
                ) {
                    AutPlayTheme(interfaceAnimationsEnabled = animations) {
                        Column(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                            SettingsProductScreen(owner, {}, {}, {}, {}, {}, {},
                                onNavigate = { page.value = it }, page = page.value)
                        }
                    }
                }
            }
            val avatar = hasTestTag("settings-avatar-actions")
            waitEnabled(avatar and hasContentDescription(strings.getString(R.string.settings_avatar_choose)))
            compose.onNode(avatar).performClick()
            waitEnabled(avatar and hasContentDescription(strings.getString(R.string.settings_avatar_actions)))
            compose.runOnIdle {
                assertEquals(1, picker.launches)
                assertEquals(UiDestination.Settings, page.value)
            }
            compose.onNode(avatar).performClick()
            compose.runOnIdle { assertEquals(UiDestination.SettingsAvatar, page.value) }
            compose.onNode(avatar).assertDoesNotExist()
            val remove = hasTestTag("settings-avatar-remove") and hasAnyAncestor(hasTestTag("settings-avatar-page"))
            waitEnabled(remove)
            compose.onNodeWithTag("settings-avatar-choose").assertHeightIsAtLeast(48.dp)
                .performScrollTo().assertIsDisplayed().performClick()
            compose.runOnIdle { assertEquals(2, picker.launches) }
            assertNotNull(runBlocking { store.read() })
            compose.onNode(remove).assertHeightIsAtLeast(48.dp).performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(remove).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("settings-avatar-choose").assertIsEnabled()
            assertNull(runBlocking { store.read() })
        } finally {
            runBlocking { store.remove() }
            file.delete()
        }
    }
}

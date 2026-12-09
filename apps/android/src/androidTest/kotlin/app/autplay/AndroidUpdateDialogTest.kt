package app.autplay

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AndroidUpdateDialogTest {
    @get:Rule val compose = createComposeRule()

    @Test fun currentVersionStaysQuietAndNewVersionOffersBothActions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apkUrl = "https://github.com/Dakstar-cool/AutPlay/releases/download/v1.0.20/autplay-1.0.20-production.apk"
        val document = Json.parseToJsonElement(
            """
                {"tag_name":"v1.0.20","draft":false,"prerelease":false,
                 "body":"## Что нового\n- Improved album playback.\n- Added shuffle.",
                 "assets":[{"name":"autplay-1.0.20-production.apk","state":"uploaded","size":1000,
                            "digest":"sha256:${"a".repeat(64)}","browser_download_url":"$apkUrl"}]}
            """.trimIndent(),
        ).jsonObject
        val offer = mutableStateOf(androidUpdateFromLatestRelease(document, "1.0.20"))
        val title = context.getString(R.string.android_update_title)
        var requestedDownload: String? = null
        compose.setContent {
            AndroidUpdateOfferDialog(offer.value, { offer.value = null }) {
                requestedDownload = it
                offer.value = null
            }
        }
        compose.onNodeWithText(title).assertDoesNotExist()

        compose.runOnIdle { offer.value = androidUpdateFromLatestRelease(document, "1.0.19") }
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.android_update_message, "1.0.20")).assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.android_update_highlights)).assertIsDisplayed()
        compose.onNodeWithText("• Improved album playback.").assertIsDisplayed()
        compose.onNodeWithText("• Added shuffle.").assertIsDisplayed()
        compose.onNodeWithText(context.getString(R.string.android_update_stay)).performClick()
        compose.onNodeWithText(title).assertDoesNotExist()

        compose.runOnIdle { offer.value = androidUpdateFromLatestRelease(document, "1.0.19") }
        compose.onNodeWithText(context.getString(R.string.android_update_download)).performClick()
        compose.runOnIdle { assertEquals(apkUrl, requestedDownload) }
        compose.onNodeWithText(title).assertDoesNotExist()
    }
}

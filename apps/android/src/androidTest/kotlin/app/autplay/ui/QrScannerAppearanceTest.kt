package app.autplay.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import app.autplay.AppLanguageProvider
import app.autplay.QrScannerOverlay
import app.autplay.QrScanPurpose
import app.autplay.R
import app.autplay.localizedAppContext
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

class QrScannerAppearanceTest {
    @get:Rule val compose = createComposeRule()
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun viewfinderExplainsEachQrSourceAndReplacesTheFrameOnError() {
        val purpose = mutableStateOf(QrScanPurpose.Phone)
        val hint = mutableStateOf(R.string.qr_scan_hint)
        var permissionSettings = 0
        val language = AppLanguage.Russian
        val strings = localizedAppContext(context, language)
        compose.setContent {
            AppLanguageProvider(language.storedValue) {
                AutPlayTheme(interfaceAnimationsEnabled = false) {
                    CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                        QrScannerOverlay(hint.value, purpose.value, { permissionSettings++ }, {})
                    }
                }
            }
        }
        for (choice in QrScanPurpose.entries) {
            compose.runOnIdle { purpose.value = choice }
            compose.onNodeWithTag("qr-scan-frame").assertIsDisplayed()
            compose.onNodeWithText(strings.getString(choice.title)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(strings.getString(choice.help)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(strings.getString(R.string.qr_scan_cancel)).performScrollTo().assertHeightIsAtLeast(48.dp)
        }
        compose.runOnIdle { hint.value = R.string.qr_scan_camera_permission_required }
        compose.onNodeWithTag("qr-scan-frame").assertDoesNotExist()
        val settings = compose.onNodeWithText(strings.getString(R.string.qr_settings))
        settings.performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, permissionSettings)
            hint.value = R.string.qr_scan_camera_unavailable
        }
        settings.assertDoesNotExist()
        compose.onNodeWithText(strings.getString(R.string.qr_scan_camera_unavailable)).performScrollTo().assertIsDisplayed()
    }

    @Test fun scannerControlsUseSelectedLanguageInBothThemes() {
        val language = mutableStateOf(AppLanguage.English)
        val theme = mutableStateOf(AutPlayThemeMode.Light)
        var cancellations = 0
        compose.setContent {
            AppLanguageProvider(language.value.storedValue) {
                AutPlayTheme(AutPlayAppearance(theme.value)) {
                    Box(Modifier.fillMaxSize().background(Color.Black)) {
                        QrScannerOverlay(R.string.qr_scan_camera_permission_required) { cancellations++ }
                    }
                }
            }
        }
        for (selected in AppLanguage.entries) for (mode in AutPlayThemeMode.entries) {
            compose.runOnIdle { language.value = selected; theme.value = mode }
            val resources = localizedAppContext(context, selected).resources
            val opposite = if (selected == AppLanguage.Russian) AppLanguage.English else AppLanguage.Russian
            compose.onNodeWithText(resources.getString(R.string.qr_scan_camera_permission_required)).assertIsDisplayed()
            compose.onNodeWithText(localizedAppContext(context, opposite).getString(R.string.qr_scan_camera_permission_required)).assertDoesNotExist()
            File(context.getExternalFilesDir(null), "qr-overlay-${selected.storedValue}-${mode.name}.png").outputStream().use {
                compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
            compose.onNodeWithText(resources.getString(R.string.qr_scan_cancel)).assertIsDisplayed().performClick()
        }
        compose.runOnIdle { assertEquals(4, cancellations) }
    }
}

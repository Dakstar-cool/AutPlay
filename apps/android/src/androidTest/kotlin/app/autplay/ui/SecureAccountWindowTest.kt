package app.autplay.ui

import android.graphics.Color
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.window.DialogWindowProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecureAccountWindowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun secretDialogProtectsBothWindowsAndClosingItRestoresCapture() {
        val dialog = mutableStateOf<Boolean?>(null)
        val secondSecret = mutableStateOf(false)
        var dialogWindow: Window? = null
        compose.setContent {
            AutPlayTheme {
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Magenta))
                SecureAccountWindow(secondSecret.value)
                dialog.value?.let { secure ->
                    AutPlayDialog(
                        secure = secure,
                        onDismissRequest = { dialog.value = null },
                        confirmButton = {},
                        text = {
                            val window = (LocalView.current.parent as DialogWindowProvider).window
                            SideEffect { dialogWindow = window }
                            Text("Fixture")
                        },
                    )
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle {
            assertFalse(secure(compose.activity.window))
            dialog.value = true
        }
        compose.runOnIdle {
            assertTrue(secure(compose.activity.window))
            assertTrue(secure(requireNotNull(dialogWindow)))
            secondSecret.value = true
        }
        compose.runOnIdle { dialog.value = null }
        compose.runOnIdle {
            assertTrue(secure(compose.activity.window))
            secondSecret.value = false
        }
        compose.runOnIdle {
            assertFalse(secure(compose.activity.window))
            dialog.value = false
        }
        compose.runOnIdle {
            assertFalse(secure(compose.activity.window))
            assertFalse(secure(requireNotNull(dialogWindow)))
            dialog.value = null
        }
        compose.waitForIdle()
        // Check a public, synthetic frame only. Never save a screenshot or capture secret content.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        compose.waitUntil(5_000) {
            val image = automation.takeScreenshot() ?: return@waitUntil false
            try {
                val pixel = image.getPixel(image.width / 2, image.height / 2)
                Color.red(pixel) > 200 && Color.blue(pixel) > 200 && Color.green(pixel) < 70
            } finally {
                image.recycle()
            }
        }
    }

    @Test fun leavingProtectedContentKeepsAnExistingActivityOwnersFlag() {
        val visible = mutableStateOf(true)
        val window = compose.activity.window
        compose.runOnUiThread { window.addFlags(FLAG_SECURE) }
        try {
            compose.setContent { if (visible.value) SecureAccountWindow(true) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { assertTrue(secure(window)) }
        } finally {
            compose.runOnUiThread { window.clearFlags(FLAG_SECURE) }
        }
    }

    private fun secure(window: Window) = window.attributes.flags and FLAG_SECURE != 0
}

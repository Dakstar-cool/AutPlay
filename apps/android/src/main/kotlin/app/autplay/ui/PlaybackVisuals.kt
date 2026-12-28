package app.autplay.ui

import android.animation.ValueAnimator
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext

internal val LocalInterfaceAnimationsEnabled = staticCompositionLocalOf { true }
internal val LocalSystemAnimationsEnabled = staticCompositionLocalOf<Boolean?> { null }

internal object PlaybackMotion {
    const val PressMs = 80
    const val CoverSlideMs = 180
    const val MiniSlideMs = 140
    const val MistMs = 870
}

/** Leave layout, touch bounds and the Material ripple on the stationary button. */
@Composable
internal fun Modifier.playbackPress(source: InteractionSource): Modifier {
    if (!rememberInterfaceAnimationsEnabled()) return this
    val pressed by source.collectIsPressedAsState()
    val scale = animateFloatAsState(if (pressed) .92f else 1f, tween(PlaybackMotion.PressMs), label = "playback-press")
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}

@Composable
internal fun rememberInterfaceAnimationsEnabled(): Boolean {
    if (!LocalInterfaceAnimationsEnabled.current) return false
    return LocalSystemAnimationsEnabled.current ?: rememberSystemAnimationsEnabled()
}

@Composable
internal fun rememberSystemAnimationsEnabled(): Boolean {
    val context = LocalContext.current
    var enabled by remember(context) { mutableStateOf(ValueAnimator.areAnimatorsEnabled()) }
    DisposableEffect(context) {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                enabled = ValueAnimator.areAnimatorsEnabled()
            }
        }
        val resolver = context.contentResolver
        resolver.registerContentObserver(
            Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE),
            false,
            observer,
        )
        enabled = ValueAnimator.areAnimatorsEnabled()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return enabled
}

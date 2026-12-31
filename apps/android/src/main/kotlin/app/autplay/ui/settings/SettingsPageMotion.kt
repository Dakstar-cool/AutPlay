package app.autplay.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.autplay.ui.UiDestination
import app.autplay.ui.rememberInterfaceAnimationsEnabled

/** Enter with a single live page. Previous forms and their effects leave immediately. */
@Composable
internal fun settingsPageMotion(
    page: UiDestination,
    direction: Int = if (page == UiDestination.Settings) -1 else 1,
): Modifier {
    if (!rememberInterfaceAnimationsEnabled()) return Modifier
    val progress = remember(page) { Animatable(0f) }
    LaunchedEffect(progress) { progress.animateTo(1f, tween(200)) }
    val sign = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -direction else direction
    return Modifier.graphicsLayer {
        translationX = sign * 28.dp.toPx() * (1f - progress.value)
        alpha = .65f + .35f * progress.value
    }
}

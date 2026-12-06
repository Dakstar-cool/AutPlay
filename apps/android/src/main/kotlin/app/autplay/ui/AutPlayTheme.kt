package app.autplay.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import app.autplay.ui.theme.autPlayColorScheme

/** User-selectable appearance values that can be persisted by the settings layer. */
public enum class AutPlayThemeMode {
    Light,
    Dark,
}

public typealias AutPlayAccent = app.autplay.ui.theme.AutPlayAccent

public data class AutPlayAppearance(
    public val mode: AutPlayThemeMode = AutPlayThemeMode.Dark,
    public val accent: AutPlayAccent = AutPlayAccent.Coral,
)

@Immutable
public data class AutPlaySemanticColors(
    public val raisedSurface: Color,
    public val border: Color,
    public val mutedText: Color,
    public val softAccent: Color,
    public val glassSurface: Color,
    public val glassBorder: Color,
    public val miniPlayerScheme: ColorScheme,
    public val timerAccent: Color,
    public val success: Color,
    public val info: Color,
)

@Immutable
public data class AutPlayDimensions(
    public val screenPadding: androidx.compose.ui.unit.Dp = 20.dp,
    public val sectionSpacing: androidx.compose.ui.unit.Dp = 20.dp,
    public val cardRadius: androidx.compose.ui.unit.Dp = 18.dp,
    public val compactRadius: androidx.compose.ui.unit.Dp = 14.dp,
    public val minimumTouchTarget: androidx.compose.ui.unit.Dp = 48.dp,
)

public object AutPlayTokens {
    public val colors: AutPlaySemanticColors
        @Composable get() = LocalAutPlaySemanticColors.current
    public val dimensions: AutPlayDimensions
        @Composable get() = LocalAutPlayDimensions.current
}

private val LocalAutPlaySemanticColors = staticCompositionLocalOf {
    val scheme = autPlayAndroidColorScheme(true, AutPlayAccent.Coral)
    semanticColors(scheme, true, AutPlayAccent.Coral)
}
private val LocalAutPlayDimensions = staticCompositionLocalOf { AutPlayDimensions() }

/**
 * Material 3-only theme for AutPlay surfaces. Parent state owns persistence and provides [appearance].
 */
@Composable
public fun AutPlayTheme(
    appearance: AutPlayAppearance = AutPlayAppearance(),
    artworkSettings: app.autplay.data.settings.NonSecretSettings? = null,
    interfaceAnimationsEnabled: Boolean = artworkSettings?.interfaceAnimationsEnabled ?: true,
    content: @Composable () -> Unit,
) {
    val dark = when (appearance.mode) {
        AutPlayThemeMode.Light -> false
        AutPlayThemeMode.Dark -> true
    }
    val scheme = remember(dark, appearance.accent) { autPlayAndroidColorScheme(dark, appearance.accent) }
    val semantic = remember(scheme) { semanticColors(scheme, dark, appearance.accent) }
    AutPlaySystemBarIconAppearance(
        useDarkStatusBarIcons = !dark,
        useDarkNavigationBarIcons = !dark,
    )
    androidx.compose.runtime.CompositionLocalProvider(
        LocalArtworkSettings provides artworkSettings,
        LocalInterfaceAnimationsEnabled provides interfaceAnimationsEnabled,
        LocalAutPlaySemanticColors provides semantic,
        LocalAutPlayDimensions provides AutPlayDimensions(),
    ) {
        MaterialTheme(
            colorScheme = scheme,
            typography = AutPlayTypography,
            shapes = AutPlayShapes,
            content = content,
        )
    }
}

/** Route surfaces may override the theme default when edge-to-edge content is intentionally dark. */
@Composable
internal fun AutPlaySystemBarIconAppearance(
    useDarkStatusBarIcons: Boolean,
    useDarkNavigationBarIcons: Boolean,
) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = view.context.findActivity()?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = useDarkStatusBarIcons
                isAppearanceLightNavigationBars = useDarkNavigationBarIcons
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun autPlayAndroidColorScheme(dark: Boolean, accent: AutPlayAccent): ColorScheme {
    val scheme = autPlayColorScheme(dark, accent)
    return if (dark) scheme.copy(
        background = Color(0xFF19191D),
        onBackground = Color(0xFFF8EFDF),
        surface = Color(0xFF222226),
        onSurface = Color(0xFFF8EFDF),
        onSurfaceVariant = Color(0xFFBDB1A5),
        surfaceVariant = Color(0xFF322D30),
        surfaceDim = Color(0xFF19191D),
        surfaceBright = Color(0xFF393438),
        surfaceContainerLowest = Color(0xFF151418),
        surfaceContainerLow = Color(0xFF201F23),
        surfaceContainer = Color(0xFF272529),
        surfaceContainerHigh = Color(0xFF2C2A2D),
        surfaceContainerHighest = Color(0xFF393438),
        outline = Color(0xFF9D9086),
        outlineVariant = Color(0xFF4A4243),
    ) else scheme.copy(
        background = Color(0xFFF5F0E9),
        onBackground = Color(0xFF231C1B),
        surface = Color(0xFFFFFAF4),
        onSurface = Color(0xFF231C1B),
        onSurfaceVariant = Color(0xFF695D58),
        surfaceVariant = Color(0xFFE9DFD6),
        surfaceDim = Color(0xFFE5D9CC),
        surfaceBright = Color(0xFFFFFAF4),
        surfaceContainerLowest = Color(0xFFFFFCF8),
        surfaceContainerLow = Color(0xFFF8F2EA),
        surfaceContainer = Color(0xFFF1E9E0),
        surfaceContainerHigh = Color(0xFFEEE6DC),
        surfaceContainerHighest = Color(0xFFE8DED4),
        outline = Color(0xFF81736B),
        outlineVariant = Color(0xFFDED3C7),
    )
}

private fun semanticColors(scheme: ColorScheme, dark: Boolean, accent: AutPlayAccent) = AutPlaySemanticColors(
    raisedSurface = scheme.surfaceContainer,
    border = scheme.outlineVariant,
    mutedText = scheme.onSurfaceVariant,
    softAccent = scheme.primaryContainer,
    glassSurface = scheme.surfaceContainerHigh,
    glassBorder = scheme.outlineVariant,
    miniPlayerScheme = if (dark) scheme else autPlayAndroidColorScheme(true, accent),
    timerAccent = if (dark) AutPlayAccent.Violet.darkPrimary else AutPlayAccent.Violet.lightPrimary,
    success = scheme.tertiary,
    info = scheme.secondary,
)

internal fun trackPreferenceTint(background: Color): Color =
    if (background.luminance() > .5f) Color(0xFF9B3E45) else Color(0xFFFFA3A3)

private val AutPlayShapes = Shapes(
    extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
    small = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
    medium = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
    large = androidx.compose.foundation.shape.RoundedCornerShape(20.dp),
    extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(28.dp),
)

private val AutPlayTypography = Typography(
    displaySmall = TextStyle(fontSize = 38.sp, lineHeight = 42.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp),
    headlineLarge = TextStyle(fontSize = 32.sp, lineHeight = 37.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.8).sp),
    headlineMedium = TextStyle(fontSize = 27.sp, lineHeight = 33.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp),
    headlineSmall = TextStyle(fontSize = 23.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold),
    titleLarge = TextStyle(fontSize = 20.sp, lineHeight = 26.sp, fontWeight = FontWeight.SemiBold),
    titleMedium = TextStyle(fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.Medium),
    bodyLarge = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Normal),
    bodyMedium = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Normal),
    labelLarge = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
    labelMedium = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium),
)

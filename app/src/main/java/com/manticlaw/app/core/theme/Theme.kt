package com.manticlaw.app.core.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

// Pure black & white color schemes — no accent color, no gradients.
private val LightScheme = lightColorScheme(
    primary = Black,
    onPrimary = White,
    primaryContainer = PrimaryContainerLight,
    onPrimaryContainer = Black,
    secondary = Black,
    onSecondary = White,
    secondaryContainer = PrimaryContainerLight,
    onSecondaryContainer = Black,
    tertiary = Black,
    onTertiary = White,
    background = White,
    onBackground = Black,
    surface = White,
    onSurface = Black,
    surfaceVariant = SurfaceVariantLight,
    onSurfaceVariant = MutedOnLight,
    surfaceTint = Black,
    inverseSurface = Black,
    inverseOnSurface = White,
    outline = Black,
    outlineVariant = DividerOnLight,
    scrim = Black,
    error = Color(0xFFB00020),
    onError = White,
    errorContainer = ErrorContainerLight,
    onErrorContainer = Color(0xFF990000),
)

private val DarkScheme = darkColorScheme(
    primary = White,
    onPrimary = Black,
    primaryContainer = PrimaryContainerDark,
    onPrimaryContainer = White,
    secondary = White,
    onSecondary = Black,
    secondaryContainer = PrimaryContainerDark,
    onSecondaryContainer = White,
    tertiary = White,
    onTertiary = Black,
    background = Black,
    onBackground = White,
    surface = Black,
    onSurface = White,
    surfaceVariant = SurfaceVariantDark,
    onSurfaceVariant = MutedOnDark,
    surfaceTint = White,
    inverseSurface = White,
    inverseOnSurface = Black,
    outline = White,
    outlineVariant = DividerOnDark,
    scrim = Black,
    error = Color(0xFFCF6679),
    onError = Black,
    errorContainer = ErrorContainerDark,
    onErrorContainer = Color(0xFFFF8888),
)

@Composable
fun ManticlawTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    useMonoLabels: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) DarkScheme else LightScheme
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val activity = view.context.findActivity()
            activity?.window?.let { window ->
                WindowCompat.setDecorFitsSystemWindows(window, false)
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !darkTheme
                controller.isAppearanceLightNavigationBars = !darkTheme
            }
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(
        LocalManticlawMono provides useMonoLabels
    ) {
        MaterialTheme(
            colorScheme = colors,
            typography = ManticlawTypography,
            content = content,
        )
    }
}

private fun android.content.Context.findActivity(): Activity? {
    var ctx = this
    while (ctx is android.content.ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

package com.manticlaw.app.core.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

// System sans / mono families — keeps the APK small and matches the
// "true black & white minimalistic" aesthetic without bundling custom TTFs.
val ManticlawSans = FontFamily.SansSerif
val ManticlawMono = FontFamily.Monospace

val LocalManticlawMono = androidx.compose.runtime.compositionLocalOf { true }

@androidx.compose.runtime.Composable
fun manticlawLabelFontFamily(): FontFamily {
    return if (LocalManticlawMono.current) ManticlawMono else ManticlawSans
}

/**
 * Enhanced typography — tighter display sizes, wider letter-spacing on
 * captions, and mono labels for telemetry/code-like data.
 */
val ManticlawTypography = Typography(
    // Display — for hero numbers, splash title
    displayLarge = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Black,
        fontSize = 36.sp,
        lineHeight = 40.sp,
        letterSpacing = (-1.0).sp,
    ),
    displayMedium = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.5).sp,
    ),
    displaySmall = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.25).sp,
    ),
    // Headlines — for screen titles
    headlineLarge = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 24.sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 18.sp,
        lineHeight = 22.sp,
    ),
    // Titles — for card headers, section headers
    titleLarge = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 17.sp,
        lineHeight = 22.sp,
    ),
    titleMedium = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
    ),
    titleSmall = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Medium,
        fontSize = 13.sp,
        lineHeight = 18.sp,
    ),
    // Body — for main content
    bodyLarge = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Normal,
        fontSize = 15.sp,
        lineHeight = 22.sp,
    ),
    bodyMedium = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
    ),
    bodySmall = TextStyle(
        fontFamily = ManticlawSans,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
    ),
    // Labels — for buttons, badges, chips (mono for tech feel)
    labelLarge = TextStyle(
        fontFamily = ManticlawMono,
        fontWeight = FontWeight.Bold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.8.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = ManticlawMono,
        fontWeight = FontWeight.SemiBold,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.6.sp,
    ),
    labelSmall = TextStyle(
        fontFamily = ManticlawMono,
        fontWeight = FontWeight.Normal,
        fontSize = 10.sp,
        lineHeight = 13.sp,
        letterSpacing = 0.5.sp,
    ),
)

package com.manticlaw.app.core.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Single source of truth for design system tokens in Manticlaw.
 * Strictly maintains the pure black & white minimal aesthetic across all screens.
 */
object ManticlawSpacing {
    val Xs = 4.dp
    val Sm = 8.dp
    val Md = 16.dp
    val Lg = 24.dp
    val Xl = 32.dp
}

object ManticlawShape {
    val None = RoundedCornerShape(0.dp)
    val Chip = RoundedCornerShape(2.dp)
    val Card = RoundedCornerShape(8.dp)
    val Pill = RoundedCornerShape(24.dp)
}

object ManticlawBorder {
    val Thin = 0.5.dp
    val Med = 1.0.dp
    val Thick = 2.0.dp
}

object ManticlawState {
    const val PressAlpha = 0.65f
    const val DisabledAlpha = 0.4f
    const val LivePulseMinAlpha = 0.35f
}

// Tightened muted contrast text tokens (achieves >= 4.5:1 contrast ratio)
val MutedTextLight = Color(0xB3000000)
val MutedTextDark = Color(0xB3FFFFFF)

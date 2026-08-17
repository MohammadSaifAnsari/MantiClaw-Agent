package com.manticlaw.app.core.theme

import androidx.compose.ui.graphics.Color

// Pure black & white minimalistic palette.
// The theme schemes in Theme.kt reference Black, White, Muted*, Divider*.
// Additional opacity tokens below give the UI more depth while staying mono.
val Black = Color(0xFF000000)
val White = Color(0xFFFFFFFF)

// Muted text — for subtitles, captions, telemetry (0xB3 = ~70% opacity for >=4.5:1 contrast)
val MutedOnLight = Color(0xB3000000)
val MutedOnDark = Color(0xB3FFFFFF)

// Dividers — hairline 0.5dp borders
val DividerOnLight = Color(0x1F000000)
val DividerOnDark = Color(0x1FFFFFFF)

// Surface & container variants for contrast in cards, pills, and dialogs
val SurfaceVariantLight = Color(0xFFF4F4F4)
val PrimaryContainerLight = Color(0xFFE5E5E5)
val ErrorContainerLight = Color(0xFFFCE8E8)

val SurfaceVariantDark = Color(0xFF141414)
val PrimaryContainerDark = Color(0xFF1E1E1E)
val ErrorContainerDark = Color(0xFF2C1515)

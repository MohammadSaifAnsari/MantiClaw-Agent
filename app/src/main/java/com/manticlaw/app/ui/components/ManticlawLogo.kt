package com.manticlaw.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.manticlaw.app.core.theme.ManticlawShape

/**
 * Reusable minimal claw mark motif logo component for Manticlaw.
 * Renders three angled claw bars representing the agent perception, reasoning, and execution spine.
 */
@Composable
fun ManticlawLogo(
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    color: Color = MaterialTheme.colorScheme.onBackground,
) {
    val barWidth = size / 6f
    val barHeight = size
    val gap = size / 8f

    Row(
        modifier = modifier.semantics {
            contentDescription = "Manticlaw logo"
        },
        horizontalArrangement = Arrangement.spacedBy(gap),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(width = barWidth, height = barHeight * 0.85f)
                .rotate(-8f)
                .background(color, shape = ManticlawShape.Chip)
        )
        Box(
            modifier = Modifier
                .size(width = barWidth, height = barHeight)
                .background(color, shape = ManticlawShape.Chip)
        )
        Box(
            modifier = Modifier
                .size(width = barWidth, height = barHeight * 0.85f)
                .rotate(8f)
                .background(color, shape = ManticlawShape.Chip)
        )
    }
}

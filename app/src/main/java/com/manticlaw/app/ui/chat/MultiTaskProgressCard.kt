package com.manticlaw.app.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.manticlaw.app.agent.MultiTaskPlan
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawDivider

/**
 * Visual card displaying the progress of a Multi-Task Cross-App Workflow plan.
 * Inspired by MobiAgent's multi-task progress demo.
 */
@Composable
fun MultiTaskProgressCard(
    plan: MultiTaskPlan,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "MULTI-TASK WORKFLOW",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                ManticlawBadge(
                    text = "${plan.completedCount()} / ${plan.tasks.size} TASKS",
                    filled = plan.isComplete()
                )
            }

            Spacer(Modifier.height(8.dp))
            ManticlawDivider()
            Spacer(Modifier.height(8.dp))

            plan.tasks.forEachIndexed { index, task ->
                val isCurrent = !task.isDone && plan.tasks.take(index).all { it.isDone }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    Icon(
                        imageVector = when {
                            task.isDone -> Icons.Default.CheckCircle
                            isCurrent -> Icons.Default.PlayArrow
                            else -> Icons.Outlined.Circle
                        },
                        contentDescription = null,
                        tint = when {
                            task.isDone -> MaterialTheme.colorScheme.primary
                            isCurrent -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                        },
                        modifier = Modifier
                            .size(16.dp)
                            .padding(top = 2.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = task.goal,
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                            color = if (task.isDone || isCurrent) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (task.targetApp != null) {
                            Text(
                                text = "App: ${task.targetApp}",
                                fontFamily = ManticlawMono,
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (task.extractedData.isNotEmpty()) {
                            Text(
                                text = "Extracted: ${task.extractedData.entries.joinToString { "${it.key}=${it.value}" }}",
                                fontFamily = ManticlawMono,
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                }
            }
        }
    }
}

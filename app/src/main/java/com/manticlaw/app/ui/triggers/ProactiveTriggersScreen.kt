package com.manticlaw.app.ui.triggers

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.data.model.TriggerCondition
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawTopBar
import java.text.SimpleDateFormat
import java.util.Date

@Composable
fun ProactiveTriggersScreen(
    onOpenDrawer: (() -> Unit)? = null,
    vm: ProactiveTriggersViewModel = hiltViewModel(),
) {
    val triggers by vm.triggers.collectAsStateWithLifecycle()
    var showAddDialog by rememberSaveable { mutableStateOf(false) }

    if (showAddDialog) {
        var name by remember { mutableStateOf("") }
        var description by remember { mutableStateOf("") }
        var goalTemplate by remember { mutableStateOf("") }
        var condition by remember { mutableStateOf(TriggerCondition.TIME_SCHEDULE) }

        AlertDialog(
            onDismissRequest = { showAddDialog = false },
            title = {
                Text(
                    "New Proactive Trigger (ClawMate)",
                    fontFamily = ManticlawMono,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("Trigger Name", fontFamily = ManticlawMono, fontSize = 12.sp) },
                        placeholder = { Text("Daily Morning Commute", fontFamily = ManticlawMono, fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = { Text("Description", fontFamily = ManticlawMono, fontSize = 12.sp) },
                        placeholder = {
                            Text(
                                "Check calendar and open ride-hailing app",
                                fontFamily = ManticlawMono,
                                fontSize = 11.sp
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = goalTemplate,
                        onValueChange = { goalTemplate = it },
                        label = { Text("Agent Goal Template", fontFamily = ManticlawMono, fontSize = 12.sp) },
                        placeholder = {
                            Text(
                                "Check my calendar for first meeting and book a ride if before 9 AM",
                                fontFamily = ManticlawMono,
                                fontSize = 11.sp
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 4
                    )
                }
            },
            confirmButton = {
                ManticlawButton(text = "CREATE", onClick = {
                    if (name.isNotBlank() && goalTemplate.isNotBlank()) {
                        vm.addTrigger(name, description, condition, goalTemplate)
                        showAddDialog = false
                    }
                })
            },
            dismissButton = {
                ManticlawButton(text = "CANCEL", primary = false, onClick = { showAddDialog = false })
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        ManticlawTopBar(
            title = "PROACTIVE TRIGGERS",
            subtitle = "AUTONOMOUS BACKGROUND AGENTS (CLAWMATE)",
            onOpenDrawer = onOpenDrawer,
            actions = {
                IconButton(onClick = { showAddDialog = true }) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = "Add Trigger",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        )

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (triggers.isEmpty()) {
                item {
                    Text(
                        "No proactive triggers configured. Tap '+' to create an autonomous trigger that fires on schedules or system events.",
                        fontFamily = ManticlawMono,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }

            items(triggers) { trigger ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = trigger.name.uppercase(),
                                    fontFamily = ManticlawMono,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = trigger.description.ifBlank { trigger.condition.name },
                                    fontFamily = ManticlawMono,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ManticlawBadge(
                                    text = trigger.condition.name,
                                    filled = trigger.enabled
                                )
                                Spacer(Modifier.width(8.dp))
                                Switch(
                                    checked = trigger.enabled,
                                    onCheckedChange = { vm.toggleTrigger(trigger.id, it) },
                                    colors = SwitchDefaults.colors(
                                        checkedThumbColor = MaterialTheme.colorScheme.background,
                                        checkedTrackColor = MaterialTheme.colorScheme.onBackground
                                    )
                                )
                                IconButton(onClick = { vm.deleteTrigger(trigger.id) }) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = "Delete",
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        ManticlawDivider()
                        Spacer(Modifier.height(6.dp))

                        Text(
                            text = "Goal: ${trigger.goalTemplate}",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurface
                        )

                        trigger.lastFiredAt?.let { lastTime ->
                            val dateStr = SimpleDateFormat(
                                "MMM dd HH:mm",
                                LocalLocale.current.platformLocale
                            ).format(Date(lastTime))
                            Text(
                                text = "Last fired: $dateStr",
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

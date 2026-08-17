package com.manticlaw.app.ui.diagnostics

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.accessibility.AccessibilityDiagnostics
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawTopBar
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date

@Composable
fun DiagnosticsScreen(
    onOpenDrawer: (() -> Unit)? = null,
    vm: DiagnosticsViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    var showUnloadConfirm by rememberSaveable { mutableStateOf(false) }
    var showClearCacheConfirm by rememberSaveable { mutableStateOf(false) }
    var showDeleteTrajConfirm by rememberSaveable { mutableStateOf<String?>(null) }
    var benchmarkGoal by rememberSaveable { mutableStateOf("") }
    var benchmarkText by rememberSaveable { mutableStateOf("") }
    var benchmarkElement by rememberSaveable { mutableStateOf("") }
    val metrics by vm.metricsSnapshot.collectAsStateWithLifecycle()
    val serviceState by vm.serviceState.collectAsStateWithLifecycle()
    val schedulerStats by vm.schedulerStats.collectAsStateWithLifecycle()
    val failoverEvents by vm.failoverEvents.collectAsStateWithLifecycle()
    val downloadedModels by vm.downloadedModels.collectAsStateWithLifecycle()
    val auditEvents by vm.auditEvents.collectAsStateWithLifecycle()
    val trajectories by vm.trajectories.collectAsStateWithLifecycle()

    // Back inside the confirmation dialogs dismisses just the dialog instead
    // of popping the whole Diagnostics destination.
    BackHandler(enabled = showUnloadConfirm || showClearCacheConfirm || showDeleteTrajConfirm != null) {
        showUnloadConfirm = false
        showClearCacheConfirm = false
        showDeleteTrajConfirm = null
    }

    if (showUnloadConfirm) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showUnloadConfirm = false },
            title = { Text("Unload All Models?", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This will release all currently loaded LiteRT model instances from memory.",
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                ManticlawButton(
                    text = "UNLOAD",
                    onClick = {
                        vm.unloadAllModels()
                        showUnloadConfirm = false
                    }
                )
            },
            dismissButton = {
                ManticlawButton(
                    text = "CANCEL",
                    primary = false,
                    onClick = { showUnloadConfirm = false }
                )
            }
        )
    }

    if (showClearCacheConfirm) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showClearCacheConfirm = false },
            title = { Text("Clear Model Cache?", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This will remove downloaded model files from local cache. They will need to be re-downloaded if required.",
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                ManticlawButton(
                    text = "CLEAR CACHE",
                    onClick = {
                        vm.clearModelCache()
                        showClearCacheConfirm = false
                    }
                )
            },
            dismissButton = {
                ManticlawButton(
                    text = "CANCEL",
                    primary = false,
                    onClick = { showClearCacheConfirm = false }
                )
            }
        )
    }

    showDeleteTrajConfirm?.let { sessionId ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showDeleteTrajConfirm = null },
            title = { Text("Delete Trajectory?", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "This will permanently delete the recorded trajectory file for session ${sessionId.take(12)}...",
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                ManticlawButton(
                    text = "DELETE",
                    onClick = {
                        vm.deleteTrajectory(sessionId)
                        showDeleteTrajConfirm = null
                    }
                )
            },
            dismissButton = {
                ManticlawButton(
                    text = "CANCEL",
                    primary = false,
                    onClick = { showDeleteTrajConfirm = null }
                )
            }
        )
    }

    // Rolling history of total automation actions, sampled with the refresh
    // loop, rendered as a live sparkline (subtitle promises LIVE SPARKLINE
    // METRICS — the graph was previously dead code).
    var actionHistory by remember { mutableStateOf(listOf(0f)) }
    LaunchedEffect(Unit) {
        while (true) {
            vm.refresh()
            val m = metrics
            val total = (m.tapCount + m.swipeCount + m.launchCount + m.typeCount).toFloat()
            actionHistory = (actionHistory + total).takeLast(24)
            delay(2500)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        ManticlawTopBar(
            title = "AGENT DIAGNOSTICS",
            subtitle = "LIVE SPARKLINE METRICS & MODEL MANAGER",
            onOpenDrawer = onOpenDrawer,
            actions = {
                IconButton(onClick = { vm.refresh() }) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Refresh",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        )

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Section 1: Accessibility Status & Metrics
            item {
                DiagnosticsCard(title = "ACCESSIBILITY & AUTOMATION STATS") {
                    val isConnected = serviceState == AccessibilityDiagnostics.ServiceState.CONNECTED
                    val isPending = serviceState == AccessibilityDiagnostics.ServiceState.CONNECTING ||
                        serviceState == AccessibilityDiagnostics.ServiceState.RESTARTING
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Service Status:",
                            fontFamily = ManticlawMono,
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ManticlawBadge(
                            text = serviceState.name,
                            filled = isConnected,
                            critical = !isConnected && !isPending
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        StatBox("TAPS", metrics.tapCount.toString())
                        StatBox("SWIPES", metrics.swipeCount.toString())
                        StatBox("LAUNCHES", metrics.launchCount.toString())
                        StatBox("TYPES", metrics.typeCount.toString())
                    }
                }
            }

            // Section 1b: Live sparkline of total automation actions
            item {
                DiagnosticsCard(title = "LIVE ACTION SPARKLINE") {
                    Text(
                        text = "Total automation actions — sampled every 2.5s",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    SparklineGraph(
                        values = actionHistory,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(64.dp),
                    )
                }
            }

            // Section 2: LiteRT On-Device Model Manager
            item {
                DiagnosticsCard(title = "ON-DEVICE LITERT MODELS") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "LiteRT Engine Hardware Availability:",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        ManticlawBadge(
                            text = if (vm.isLiteRtAvailable) "AVAILABLE" else "UNAVAILABLE",
                            filled = vm.isLiteRtAvailable
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    Text(
                        text = "Downloaded Models in filesDir/litert_models/:",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))

                    if (downloadedModels.isEmpty()) {
                        Text(
                            text = "(No model files found in local storage)",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    } else {
                        downloadedModels.forEach { modelName ->
                            Text(
                                text = "• $modelName",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ManticlawButton(
                            text = "UNLOAD ALL",
                            primary = false,
                            onClick = { showUnloadConfirm = true }
                        )
                        ManticlawButton(
                            text = "CLEAR CACHE",
                            onClick = { showClearCacheConfirm = true }
                        )
                    }
                }
            }

            // Section 3: LLM Failover Event Log
            item {
                DiagnosticsCard(title = "LLM FAILOVER EVENT LOG") {
                    if (failoverEvents.isEmpty()) {
                        Text(
                            text = "No failover events recorded. All LLM calls operating normally.",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    } else {
                        failoverEvents.take(10).forEach { event ->
                            Text(
                                text = event,
                                fontFamily = ManticlawMono,
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                }
            }

            // Section 4: Security Audit Log Viewer
            item {
                DiagnosticsCard(title = "SECURITY AUDIT LOGS (${auditEvents.size})") {
                    if (auditEvents.isEmpty()) {
                        Text(
                            text = "Security audit log is empty.",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    } else {
                        auditEvents.take(8).forEach { event ->
                            Text(
                                text = "[${event.timestamp}] ${event.actionType} (${event.target})",
                                fontFamily = ManticlawMono,
                                fontSize = 9.sp,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Spacer(Modifier.height(2.dp))
                        }
                    }
                }
            }

            // Section 5: Execution Trajectory Logs
            item {
                DiagnosticsCard(title = "SESSION TRAJECTORIES (${trajectories.size})") {
                    if (trajectories.isEmpty()) {
                        Text(
                            text = "No trajectories recorded yet. Run an agent session to generate trajectory logs.",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        Text(
                            text = "${trajectories.size} trajectory file(s) — share or delete JSONL session logs.",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(8.dp))
                        trajectories.forEach { meta ->
                            val dateStr = SimpleDateFormat("MMM dd HH:mm", LocalLocale.current.platformLocale)
                                .format(Date(meta.lastModifiedMs))
                            val sizeKb = (meta.sizeBytes / 1024).coerceAtLeast(1)
                            Surface(
                                shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = meta.sessionId.take(20) + (if (meta.sessionId.length > 20) "..." else ""),
                                            fontFamily = ManticlawMono,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                        Text(
                                            text = "$dateStr · ${meta.stepCount} steps · $sizeKb KB",
                                            fontFamily = ManticlawMono,
                                            fontSize = 10.sp,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        IconButton(
                                            onClick = {
                                                val file = File(meta.filePath)
                                                if (file.exists()) {
                                                    runCatching {
                                                        val uri = FileProvider.getUriForFile(
                                                            context,
                                                            "${context.packageName}.fileprovider",
                                                            file
                                                        )
                                                        val intent = Intent(Intent.ACTION_SEND).apply {
                                                            type = "application/json"
                                                            putExtra(Intent.EXTRA_STREAM, uri)
                                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                                        }
                                                        context.startActivity(
                                                            Intent.createChooser(intent, "Share Trajectory")
                                                        )
                                                    }
                                                }
                                            },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Share,
                                                contentDescription = "Share",
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                        Spacer(Modifier.padding(horizontal = 2.dp))
                                        IconButton(
                                            onClick = { showDeleteTrajConfirm = meta.sessionId },
                                            modifier = Modifier.size(32.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.Delete,
                                                contentDescription = "Delete",
                                                tint = MaterialTheme.colorScheme.error,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            item {
                val benchmarkResult by vm.benchmarkResult.collectAsStateWithLifecycle()
                val isBenchmarkRunning by vm.isBenchmarkRunning.collectAsStateWithLifecycle()

                DiagnosticsCard(title = "BENCHMARK EVALUATION (MOBIFLOW)") {
                    Text(
                        text = "Milestone-DAG benchmark evaluator for automated task and screen verification.",
                        fontFamily = ManticlawMono,
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = benchmarkGoal,
                        onValueChange = { benchmarkGoal = it },
                        label = { Text("Task Goal", fontFamily = ManticlawMono, fontSize = 11.sp) },
                        placeholder = { Text(
                            "Search for product in store",
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp
                        ) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = benchmarkText,
                        onValueChange = { benchmarkText = it },
                        label = { Text(
                            "Expected OCR Screen Text (Milestone 1)",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp
                        ) },
                        placeholder = { Text("Results / In Stock", fontFamily = ManticlawMono, fontSize = 10.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = benchmarkElement,
                        onValueChange = { benchmarkElement = it },
                        label = { Text(
                            "Expected A11y Element (Milestone 2)",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp
                        ) },
                        placeholder = { Text("Buy Now / Add to Cart", fontFamily = ManticlawMono, fontSize = 10.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ManticlawButton(
                            text = if (isBenchmarkRunning) "EVALUATING..." else "RUN BENCHMARK",
                            onClick = {
                                if (benchmarkGoal.isNotBlank()) {
                                    vm.runBenchmarkTask(benchmarkGoal, benchmarkText, benchmarkElement)
                                }
                            }
                        )
                        if (benchmarkResult != null) {
                            ManticlawBadge(
                                text = if (benchmarkResult?.passed == true) "PASSED" else "FAILED",
                                filled = benchmarkResult?.passed == true
                            )
                        }
                    }

                    benchmarkResult?.let { res ->
                        Spacer(Modifier.height(8.dp))
                        ManticlawDivider()
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "RESULTS (${res.milestoneResults.size} milestones):",
                            fontFamily = ManticlawMono,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        res.milestoneResults.forEach { (milestone, passed) ->
                            Text(
                                text = "${if (passed) "✓" else "✗"} ${milestone.description}",
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                color = if (passed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DiagnosticsCard(
    title: String,
    content: @Composable () -> Unit,
) {
    Surface(
        shape = com.manticlaw.app.core.theme.ManticlawShape.None,
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(
            com.manticlaw.app.core.theme.ManticlawBorder.Thin,
            MaterialTheme.colorScheme.outlineVariant
        ),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp)) {
            Text(
                text = title,
                fontFamily = ManticlawMono,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun StatBox(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            fontFamily = ManticlawMono,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(
            text = label,
            fontFamily = ManticlawMono,
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SparklineGraph(values: List<Float>, modifier: Modifier = Modifier) {
    val strokeColor = MaterialTheme.colorScheme.onBackground
    Canvas(modifier = modifier) {
        if (values.size < 2) return@Canvas
        val maxVal = values.maxOrNull()?.coerceAtLeast(1f) ?: 1f
        val minVal = values.minOrNull() ?: 0f
        val range = (maxVal - minVal).coerceAtLeast(1f)
        val stepX = size.width / (values.size - 1)
        val path = Path()
        values.forEachIndexed { index, value ->
            val x = index * stepX
            val y = size.height - ((value - minVal) / range * size.height)
            if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = strokeColor, style = Stroke(width = 2.dp.toPx()))
    }
}

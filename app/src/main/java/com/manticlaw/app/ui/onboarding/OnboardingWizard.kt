package com.manticlaw.app.ui.onboarding

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.service.ManticlawAccessibilityService
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Step-by-step first-run onboarding wizard to guide users through required permissions:
 * 1. System Alert Window (Overlay Bubble)
 * 2. Accessibility Service (Screen Automation)
 * 3. Microphone (Voice Dictation)
 * 4. Notifications (Foreground Service)
 */
@Composable
fun OnboardingWizard(
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var currentStep by rememberSaveable { mutableIntStateOf(1) }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) currentStep = 4
    }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) onDismiss()
    }

    // Permission booleans live in state and refresh off-main: canDrawOverlays
    // and the accessibility-enabled lookup are cross-process binder reads
    // that must not run during composition or in the ON_RESUME observer.
    var hasOverlay by remember { mutableStateOf(false) }
    var hasA11y by remember { mutableStateOf(false) }
    var hasMic by remember { mutableStateOf(false) }
    var hasNotif by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    fun refreshPermissionState() {
        scope.launch {
            hasOverlay = withContext(Dispatchers.IO) { Settings.canDrawOverlays(ctx) }
            hasA11y = withContext(Dispatchers.IO) { ManticlawAccessibilityService.isEnabled(ctx) }
            hasMic = withContext(Dispatchers.IO) {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    ctx, Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            }
            hasNotif = withContext(Dispatchers.IO) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        ctx, android.Manifest.permission.POST_NOTIFICATIONS
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                } else {
                    true
                }
            }
        }
    }

    LaunchedEffect(Unit) { refreshPermissionState() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshPermissionState()
                if (currentStep == 1 && Settings.canDrawOverlays(ctx)) {
                    currentStep = 2
                }
                if (currentStep == 2 && ManticlawAccessibilityService.isEnabled(ctx)) {
                    currentStep = 3
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    AlertDialog(
        onDismissRequest = { /* Prevent accidental background dismiss */ },
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        shape = RoundedCornerShape(0.dp),
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "SETUP WIZARD",
                    fontFamily = ManticlawMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
                Spacer(Modifier.weight(1f))
                ManticlawBadge("STEP $currentStep/4", filled = true)
            }
        },
        text = {
            Column {
                when (currentStep) {
                    1 -> {
                        Text(
                            "1. System Overlay Permission",
                            fontFamily = ManticlawMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Allows Manticlaw to display the floating Halo PTT bubble over other apps.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    2 -> {
                        Text(
                            "2. Accessibility Service",
                            fontFamily = ManticlawMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Allows the agent to observe screen elements and perform automated UI actions on your behalf.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    3 -> {
                        Text(
                            "3. Microphone Permission",
                            fontFamily = ManticlawMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Enables push-to-talk voice dictation for agent commands.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    4 -> {
                        Text(
                            "4. Notification Permission",
                            fontFamily = ManticlawMono,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Keeps the agent foreground service active and provides live status updates.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {
            ManticlawButton(
                text = if (currentStep < 4) "GRANT & NEXT" else "FINISH",
                onClick = {
                    when (currentStep) {
                        1 -> {
                            if (!hasOverlay) {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${ctx.packageName}")
                                ).apply { flags = Intent.FLAG_ACTIVITY_NEW_TASK }
                                ctx.startActivity(intent)
                            } else {
                                currentStep = 2
                            }
                        }
                        2 -> {
                            if (!hasA11y) {
                                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                                }
                                ctx.startActivity(intent)
                            } else {
                                currentStep = 3
                            }
                        }
                        3 -> {
                            if (!hasMic) {
                                micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            } else {
                                currentStep = 4
                            }
                        }
                        4 -> {
                            if (!hasNotif && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            } else {
                                onDismiss()
                            }
                        }
                    }
                }
            )
        },
        dismissButton = {
            ManticlawButton(
                text = "SKIP",
                primary = false,
                onClick = {
                    if (currentStep < 4) currentStep++ else onDismiss()
                }
            )
        }
    )
}

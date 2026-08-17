package com.manticlaw.app.ui.skills

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.Download
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.data.model.Skill
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawTopBar
import kotlinx.coroutines.launch

private data class MarketplaceSkill(
    val id: String,
    val name: String,
    val version: String,
    val rating: String,
    val category: String,
    val description: String,
    val author: String
)

private val MarketplaceSkillsList = listOf(
    MarketplaceSkill(
        "web_search_v2",
        "Web News & Searcher",
        "v2.1.0",
        "★ 4.9",
        "WEB",
        "Searches live web content and summarizes news articles.",
        "Community"
    ),
    MarketplaceSkill(
        "vision_ocr_pro",
        "Vision OCR & Layout Reader",
        "v1.4.2",
        "★ 4.8",
        "VISION",
        "Perceives complex app UIs via VLM vision bounding boxes.",
        "Manticlaw Core"
    ),
    MarketplaceSkill(
        "media_controller",
        "Media Player Automation",
        "v1.0.0",
        "★ 4.7",
        "MEDIA",
        "Automates playback, volume, and track switching in media apps.",
        "Community"
    ),
    MarketplaceSkill(
        "battery_optimizer",
        "Smart Thermal Pacing",
        "v3.0.1",
        "★ 5.0",
        "SYSTEM",
        "Dynamic step delay scaling based on thermal and battery levels.",
        "System"
    ),
    MarketplaceSkill(
        "code_interpreter",
        "Lite Python Code Sandbox",
        "v1.1.0",
        "★ 4.9",
        "DEV",
        "Executes safe Python code snippets locally.",
        "Manticlaw Core"
    )
)

@Composable
fun SkillsScreen(
    onOpenDrawer: (() -> Unit)? = null,
    vm: SkillsViewModel = hiltViewModel(),
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val skills by vm.skills.collectAsStateWithLifecycle()
    val statusMessage by vm.statusMessage.collectAsStateWithLifecycle()

    var showInstallDialog by rememberSaveable { mutableStateOf(false) }
    var installUrl by rememberSaveable { mutableStateOf("") }
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var pendingUninstallSkillId by rememberSaveable { mutableStateOf<String?>(null) }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    var isSnackbarError by remember { mutableStateOf(false) }

    LaunchedEffect(statusMessage) {
        statusMessage?.let {
            snackbarMessage = it
            vm.clearStatusMessage()
        }
    }

    var activeTab by rememberSaveable { mutableStateOf("INSTALLED") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        ManticlawTopBar(
            title = "Skills Manager",
            subtitle = "${skills.size} installed · marketplace ready",
            onOpenDrawer = onOpenDrawer,
            actions = {
                ManticlawButton(
                    text = "CREATE SKILL",
                    onClick = { showCreateDialog = true },
                    primary = false,
                )
                Spacer(Modifier.width(6.dp))
                ManticlawButton(
                    text = "INSTALL URL",
                    onClick = { showInstallDialog = true },
                    leadingIcon = Icons.Default.Add,
                )
            }
        )
        ManticlawDivider()

        com.manticlaw.app.ui.components.ManticlawTabs(
            tabs = listOf("INSTALLED", "MARKETPLACE"),
            selectedTab = activeTab,
            onTabSelected = { activeTab = it },
            getLabel = { it }
        )
        ManticlawDivider()

        if (activeTab == "INSTALLED") {
            if (skills.isEmpty()) {
                com.manticlaw.app.ui.components.ManticlawEmptyHero(
                    title = "No skills installed yet",
                    subtitle = "Tap INSTALL SKILL URL or switch to MARKETPLACE tab to install.",
                    ctaText = "BROWSE MARKETPLACE",
                    onCtaClick = { activeTab = "MARKETPLACE" },
                    modifier = Modifier.padding(top = 40.dp),
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    items(skills, key = { it.id }) { skill ->
                        SkillCard(
                            skill = skill,
                            onToggle = { enabled -> vm.toggleSkill(skill.id, enabled) },
                            onUninstall = { pendingUninstallSkillId = skill.id },
                            onExport = {
                                scope.launch {
                                    val path = vm.exportSkillMd(skill.id)
                                    snackbarMessage = if (path != null) "Exported: $path" else "Export failed"
                                    isSnackbarError = path == null
                                }
                            }
                        )
                    }
                }
            }
        } else {
            // Marketplace tab
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    Text(
                        "FEATURED MARKETPLACE SKILLS",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                items(MarketplaceSkillsList, key = { it.id }) { mSkill ->
                    val isInstalled = skills.any { it.id == mSkill.id }
                    Surface(
                        shape = com.manticlaw.app.core.theme.ManticlawShape.Card,
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = mSkill.name,
                                            fontFamily = ManticlawMono,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onBackground
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        ManticlawBadge(mSkill.version, filled = false)
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = "${mSkill.category} · By ${mSkill.author} · ${mSkill.rating}",
                                        fontFamily = ManticlawMono,
                                        fontSize = 9.sp,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                ManticlawButton(
                                    text = if (isInstalled) "INSTALLED" else "INSTALL",
                                    enabled = !isInstalled,
                                    onClick = {
                                        vm.installMarketplaceSkill(mSkill.name, mSkill.description)
                                    }
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                text = mSkill.description,
                                fontFamily = ManticlawMono,
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    // Install Dialog
    if (showInstallDialog) {
        var installUrlError by rememberSaveable { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = {
                showInstallDialog = false
                installUrlError = false
            },
            shape = RoundedCornerShape(0.dp),
            containerColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            title = {
                Text(
                    "Install Skill from URL",
                    fontFamily = ManticlawMono,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    Text(
                        "Enter the URL of a SKILL.md document or zip package to install:",
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                    )
                    Spacer(Modifier.height(8.dp))
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = installUrl,
                        onValueChange = {
                            installUrl = it
                            installUrlError = false
                        },
                        label = "Skill URL",
                        placeholder = "https://example.com/SKILL.md",
                        singleLine = true,
                        isError = installUrlError,
                        supportingText = if (installUrlError) "URL cannot be blank" else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                com.manticlaw.app.ui.components.ManticlawButton(
                    text = "INSTALL",
                    onClick = {
                        val url = installUrl.trim()
                        if (url.isBlank()) {
                            installUrlError = true
                            snackbarMessage = "Enter a skill URL first"
                            isSnackbarError = true
                            return@ManticlawButton
                        }
                        showInstallDialog = false
                        installUrlError = false
                        val activity = (ctx as? FragmentActivity) ?: (ctx as? android.content.ContextWrapper)?.baseContext as? FragmentActivity
                        if (activity != null) {
                            scope.launch { vm.installFromUrl(activity, url) }
                        } else {
                            snackbarMessage = "Activity context required for biometric skill install"
                            isSnackbarError = true
                        }
                    }
                )
            },
            dismissButton = {
                com.manticlaw.app.ui.components.ManticlawButton(
                    text = "CANCEL",
                    primary = false,
                    onClick = {
                        showInstallDialog = false
                        installUrlError = false
                    }
                )
            }
        )
    }

    // Create Skill (Builder Wizard) Dialog
    if (showCreateDialog) {
        var skillName by rememberSaveable { mutableStateOf("") }
        var skillTrigger by rememberSaveable { mutableStateOf("") }
        var skillNameError by rememberSaveable { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = {
                showCreateDialog = false
                skillNameError = false
            },
            shape = RoundedCornerShape(0.dp),
            containerColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            title = {
                Text(
                    "Skill Builder Wizard",
                    fontFamily = ManticlawMono,
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
            },
            text = {
                Column {
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = skillName,
                        onValueChange = {
                            skillName = it
                            skillNameError = false
                        },
                        label = "Skill Name",
                        placeholder = "e.g. Open Weather",
                        isError = skillNameError,
                        supportingText = if (skillNameError) "Skill name cannot be blank" else null,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(8.dp))
                    com.manticlaw.app.ui.components.ManticlawTextField(
                        value = skillTrigger,
                        onValueChange = { skillTrigger = it },
                        label = "Trigger Phrase",
                        placeholder = "e.g. check weather forecast",
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                ManticlawButton(
                    text = "SAVE SKILL",
                    onClick = {
                        if (skillName.isBlank()) {
                            skillNameError = true
                            snackbarMessage = "Enter a skill name first"
                            isSnackbarError = true
                            return@ManticlawButton
                        }
                        showCreateDialog = false
                        skillNameError = false
                        scope.launch { vm.createSkill(skillName.trim(), skillTrigger.trim()) }
                    }
                )
            },
            dismissButton = {
                ManticlawButton(
                    text = "CANCEL",
                    primary = false,
                    onClick = {
                        showCreateDialog = false
                        skillNameError = false
                    }
                )
            }
        )
    }

    // Uninstall Confirmation Dialog
    pendingUninstallSkillId?.let { skillId ->
        val skill = skills.firstOrNull { it.id == skillId }
        AlertDialog(
            onDismissRequest = { pendingUninstallSkillId = null },
            shape = RoundedCornerShape(0.dp),
            containerColor = MaterialTheme.colorScheme.background,
            modifier = Modifier.border(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            title = {
                Text("Uninstall Skill", fontFamily = ManticlawMono, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            },
            text = {
                Text(
                    "Are you sure you want to uninstall '${skill?.name ?: skillId}' ($skillId)?",
                    fontFamily = ManticlawMono,
                    fontSize = 11.sp,
                )
            },
            confirmButton = {
                com.manticlaw.app.ui.components.ManticlawButton(
                    text = "UNINSTALL",
                    onClick = {
                        pendingUninstallSkillId = null
                        val activity = (ctx as? FragmentActivity) ?: (ctx as? android.content.ContextWrapper)?.baseContext as? FragmentActivity
                        if (activity != null) {
                            scope.launch { vm.uninstallSkill(activity, skillId) }
                        } else {
                            snackbarMessage = "Activity context required for biometric skill uninstall"
                            isSnackbarError = true
                        }
                    }
                )
            },
            dismissButton = {
                com.manticlaw.app.ui.components.ManticlawButton(
                    text = "CANCEL",
                    primary = false,
                    onClick = { pendingUninstallSkillId = null }
                )
            }
        )
    }

    com.manticlaw.app.ui.components.ManticlawSnackbarHost(
        message = snackbarMessage,
        onDismiss = { snackbarMessage = null },
        isError = isSnackbarError
    )
}

@Composable
private fun SkillCard(
    skill: Skill,
    onToggle: (Boolean) -> Unit,
    onUninstall: () -> Unit,
    onExport: () -> Unit,
) {
    Surface(
        shape = com.manticlaw.app.core.theme.ManticlawShape.Card,
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = skill.name,
                            fontFamily = ManticlawMono,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        Spacer(Modifier.width(6.dp))
                        Surface(
                            shape = com.manticlaw.app.core.theme.ManticlawShape.Chip,
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Text(
                                text = skill.category.name.uppercase(),
                                fontFamily = ManticlawMono,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Text(
                        text = "ID: ${skill.id}",
                        fontFamily = ManticlawMono,
                        fontSize = 9.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onExport) {
                        Icon(
                            imageVector = Icons.Default.Download,
                            contentDescription = "Export MD",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(onClick = onUninstall) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Uninstall",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                    Switch(
                        checked = skill.enabled,
                        onCheckedChange = onToggle,
                    )
                }
            }

            if (skill.description.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = skill.description,
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (skill.examples.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Examples: ${skill.examples.joinToString(", ")}",
                    fontFamily = ManticlawMono,
                    fontSize = 9.sp,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

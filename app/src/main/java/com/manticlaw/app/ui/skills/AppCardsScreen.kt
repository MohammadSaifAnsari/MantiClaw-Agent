package com.manticlaw.app.ui.skills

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
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.ui.components.ManticlawBadge
import com.manticlaw.app.ui.components.ManticlawButton
import com.manticlaw.app.ui.components.ManticlawDivider
import com.manticlaw.app.ui.components.ManticlawTopBar

@Composable
fun AppCardsScreen(
    onOpenDrawer: (() -> Unit)? = null,
    vm: AppCardsViewModel = hiltViewModel(),
) {
    val cards by vm.cards.collectAsStateWithLifecycle()
    val isLoading by vm.isLoading.collectAsStateWithLifecycle()
    val statusMessage by vm.statusMessage.collectAsStateWithLifecycle()

    var showInstallDialog by rememberSaveable { mutableStateOf(false) }
    var editCard by rememberSaveable { mutableStateOf<String?>(null) }
    var editContent by remember { mutableStateOf("") }
    var showDeleteConfirm by rememberSaveable { mutableStateOf<String?>(null) }

    LaunchedEffect(statusMessage) {
        if (statusMessage != null) {
            kotlinx.coroutines.delay(2500)
            vm.clearStatus()
        }
    }

    if (showInstallDialog) {
        var installPkg by remember { mutableStateOf("") }
        var installUrl by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showInstallDialog = false },
            title = { Text("Install App Card from URL", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    OutlinedTextField(
                        value = installPkg,
                        onValueChange = { installPkg = it },
                        label = { Text("Package Name", fontFamily = ManticlawMono, fontSize = 12.sp) },
                        placeholder = { Text("com.example.app", fontFamily = ManticlawMono, fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = installUrl,
                        onValueChange = { installUrl = it },
                        label = { Text("Markdown URL", fontFamily = ManticlawMono, fontSize = 12.sp) },
                        placeholder = { Text("https://...", fontFamily = ManticlawMono, fontSize = 11.sp) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                ManticlawButton(
                    text = "INSTALL",
                    onClick = {
                        if (installPkg.isNotBlank() && installUrl.isNotBlank()) {
                            vm.installFromUrl(installPkg.trim(), installUrl.trim())
                            showInstallDialog = false
                        }
                    }
                )
            },
            dismissButton = {
                ManticlawButton(text = "CANCEL", primary = false, onClick = { showInstallDialog = false })
            }
        )
    }

    if (editCard != null) {
        AlertDialog(
            onDismissRequest = { editCard = null },
            title = {
                Text(
                    "Edit Card: ${editCard?.substringAfterLast('.')}",
                    fontFamily = ManticlawMono,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                OutlinedTextField(
                    value = editContent,
                    onValueChange = { editContent = it },
                    label = { Text("Markdown content", fontFamily = ManticlawMono, fontSize = 12.sp) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp),
                    maxLines = 20
                )
            },
            confirmButton = {
                ManticlawButton(
                    text = "SAVE",
                    onClick = {
                        editCard?.let { pkg -> vm.saveCard(pkg, editContent) }
                        editCard = null
                    }
                )
            },
            dismissButton = {
                ManticlawButton(text = "CANCEL", primary = false, onClick = { editCard = null })
            }
        )
    }

    showDeleteConfirm?.let { pkg ->
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = null },
            title = { Text("Delete User Card?", fontFamily = ManticlawMono, fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "The user override card for $pkg will be deleted. The bundled card will be restored if available.",
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                ManticlawButton(
                    text = "DELETE",
                    onClick = {
                        vm.deleteUserCard(pkg)
                        showDeleteConfirm = null
                    }
                )
            },
            dismissButton = {
                ManticlawButton(text = "CANCEL", primary = false, onClick = { showDeleteConfirm = null })
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        ManticlawTopBar(
            title = "APP CARDS",
            subtitle = "PER-APP AGENT CONTEXT GUIDES",
            onOpenDrawer = onOpenDrawer,
            actions = {
                IconButton(onClick = { vm.refresh() }) {
                    Icon(
                        Icons.Default.Refresh,
                        contentDescription = "Refresh",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                IconButton(onClick = { showInstallDialog = true }) {
                    Icon(
                        Icons.Default.Add,
                        contentDescription = "Install from URL",
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
            }
        )

        if (statusMessage != null) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            ) {
                Text(
                    text = statusMessage ?: "",
                    fontFamily = ManticlawMono,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onPrimaryContainer
                )
            }
        }

        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (cards.isEmpty() && !isLoading) {
                item {
                    Text(
                        "No app cards found.",
                        fontFamily = ManticlawMono,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }

            items(cards) { card ->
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
                                    text = card.displayName.uppercase(),
                                    fontFamily = ManticlawMono,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = card.packageName,
                                    fontFamily = ManticlawMono,
                                    fontSize = 10.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ManticlawBadge(
                                    text = if (card.isUserCard) "USER" else "BUNDLED",
                                    filled = card.isUserCard
                                )
                                Spacer(Modifier.width(4.dp))
                                IconButton(
                                    onClick = {
                                        editCard = card.packageName
                                        editContent = card.previewText
                                    }
                                ) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = "Edit",
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                if (card.isUserCard) {
                                    IconButton(onClick = { showDeleteConfirm = card.packageName }) {
                                        Icon(
                                            Icons.Default.Delete,
                                            contentDescription = "Delete user card",
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(6.dp))
                        ManticlawDivider()
                        Spacer(Modifier.height(6.dp))
                        Text(
                            text = card.previewText.trim(),
                            fontFamily = ManticlawMono,
                            fontSize = 10.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 3
                        )
                    }
                }
            }
        }
    }
}

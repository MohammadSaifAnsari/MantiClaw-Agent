package com.manticlaw.app.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.manticlaw.app.core.theme.ManticlawBorder
import com.manticlaw.app.core.theme.ManticlawMono
import com.manticlaw.app.core.theme.ManticlawShape
import com.manticlaw.app.core.theme.ManticlawSpacing
import com.manticlaw.app.core.theme.ManticlawState
import com.manticlaw.app.core.theme.animatedUnderline
import com.manticlaw.app.core.theme.manticlawLabelFontFamily
import com.manticlaw.app.core.theme.pulseAlpha

/**
 * Pure black & white minimalistic shared components.
 * Single source of truth for UI elements across all screens.
 */

@Composable
fun ManticlawSectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title.uppercase(),
        fontFamily = manticlawLabelFontFamily(),
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.5.sp,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(horizontal = ManticlawSpacing.Md, vertical = ManticlawSpacing.Sm),
    )
}

@Composable
fun ManticlawDivider(modifier: Modifier = Modifier) {
    HorizontalDivider(
        modifier = modifier.fillMaxWidth(),
        thickness = ManticlawBorder.Thin,
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

@Composable
fun ManticlawTopBar(
    title: String,
    subtitle: String? = null,
    onOpenDrawer: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    actions: @Composable RowScope.() -> Unit = {}
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ManticlawSpacing.Md, vertical = ManticlawSpacing.Sm),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (onOpenDrawer != null) {
                IconButton(onClick = onOpenDrawer) {
                    Icon(
                        imageVector = Icons.Filled.Menu,
                        contentDescription = "Open Side Menu",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                Spacer(Modifier.width(ManticlawSpacing.Sm))
            }
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    title,
                    style = MaterialTheme.typography.headlineLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Spacer(Modifier.size(2.dp))
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.width(ManticlawSpacing.Sm))
        Row(
            modifier = Modifier.weight(1f, fill = false),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.End
        ) {
            actions()
        }
    }
}

@Composable
fun ManticlawButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    primary: Boolean = true,
    enabled: Boolean = true,
    loading: Boolean = false,
    leadingIcon: ImageVector? = null,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressModifier = if (enabled && !loading) {
        Modifier.alpha(if (pressed) ManticlawState.PressAlpha else 1.0f)
    } else {
        Modifier.alpha(ManticlawState.DisabledAlpha)
    }
    val minHeightModifier = Modifier.heightIn(min = 48.dp)

    if (primary) {
        Button(
            onClick = onClick,
            enabled = enabled && !loading,
            interactionSource = interaction,
            modifier = modifier.then(pressModifier).then(minHeightModifier),
            shape = ManticlawShape.None,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.onBackground,
                contentColor = MaterialTheme.colorScheme.background,
                disabledContainerColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledContentColor = MaterialTheme.colorScheme.background,
            ),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            border = BorderStroke(ManticlawBorder.Med, MaterialTheme.colorScheme.onBackground),
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.background,
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(ManticlawSpacing.Sm))
            } else if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(ManticlawSpacing.Sm))
            }
            Text(text, fontFamily = ManticlawMono, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
        }
    } else {
        OutlinedButton(
            onClick = onClick,
            enabled = enabled && !loading,
            interactionSource = interaction,
            modifier = modifier.then(pressModifier).then(minHeightModifier),
            shape = ManticlawShape.None,
            colors = ButtonDefaults.outlinedButtonColors(
                contentColor = MaterialTheme.colorScheme.onBackground,
                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 14.dp),
            border = BorderStroke(
                ManticlawBorder.Med,
                if (enabled) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
            ),
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.onBackground,
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(ManticlawSpacing.Sm))
            } else if (leadingIcon != null) {
                Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(ManticlawSpacing.Sm))
            }
            Text(text, fontFamily = ManticlawMono, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.8.sp)
        }
    }
}

/**
 * Shared minimalistic Underline Input field with label, animated focus line, error state, and supporting text.
 */
@Composable
fun ManticlawTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    isError: Boolean = false,
    supportingText: String? = null,
    singleLine: Boolean = true,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailingIcon: (@Composable () -> Unit)? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()

    Column(modifier = modifier.fillMaxWidth()) {
        Text(
            text = label.uppercase(),
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(ManticlawSpacing.Xs))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .border(
                    BorderStroke(
                        ManticlawBorder.Thin,
                        if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant
                    )
                )
                .animatedUnderline(
                    focused = focused,
                    color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
                )
                .padding(horizontal = ManticlawSpacing.Sm, vertical = 12.dp),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.weight(1f)) {
                    if (value.isEmpty() && placeholder.isNotEmpty()) {
                        Text(
                            text = placeholder,
                            fontFamily = ManticlawMono,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                        )
                    }
                    BasicTextField(
                        value = value,
                        onValueChange = onValueChange,
                        modifier = Modifier.fillMaxWidth(),
                        textStyle = TextStyle(
                            fontFamily = ManticlawMono,
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onBackground
                        ),
                        singleLine = singleLine,
                        keyboardOptions = keyboardOptions,
                        keyboardActions = keyboardActions,
                        interactionSource = interactionSource,
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.onBackground)
                    )
                }
                if (trailingIcon != null) {
                    Spacer(Modifier.width(ManticlawSpacing.Xs))
                    trailingIcon()
                }
            }
        }
        if (supportingText != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                text = supportingText,
                fontFamily = ManticlawMono,
                fontSize = 10.sp,
                color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

enum class ManticlawBadgeSize { Small, Medium }

@Composable
fun ManticlawBadge(
    text: String,
    modifier: Modifier = Modifier,
    filled: Boolean = true,
    pulsing: Boolean = false,
    critical: Boolean = false,
    size: ManticlawBadgeSize = ManticlawBadgeSize.Medium,
) {
    val baseModifier = if (pulsing) modifier.pulseAlpha(minAlpha = ManticlawState.LivePulseMinAlpha) else modifier
    val (bgColor, textColor, borderColor) = when {
        critical -> Triple(
            MaterialTheme.colorScheme.error,
            MaterialTheme.colorScheme.onError,
            MaterialTheme.colorScheme.error
        )
        filled -> Triple(
            MaterialTheme.colorScheme.onBackground,
            MaterialTheme.colorScheme.background,
            MaterialTheme.colorScheme.outlineVariant
        )
        else -> Triple(
            Color.Transparent,
            MaterialTheme.colorScheme.onBackground,
            MaterialTheme.colorScheme.onBackground
        )
    }
    val fontSize = if (size == ManticlawBadgeSize.Small) 9.sp else 10.sp
    val padding = if (size == ManticlawBadgeSize.Small) {
        PaddingValues(
            horizontal = 6.dp,
            vertical = 2.dp
        )
    } else {
        PaddingValues(horizontal = 8.dp, vertical = 4.dp)
    }

    Surface(
        modifier = baseModifier,
        shape = ManticlawShape.None,
        color = bgColor,
        contentColor = textColor,
        border = BorderStroke(ManticlawBorder.Thin, borderColor),
    ) {
        Text(
            text = text.uppercase(),
            fontFamily = ManticlawMono,
            fontSize = fontSize,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.0.sp,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
fun ManticlawStat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(horizontal = ManticlawSpacing.Md, vertical = 12.dp)) {
        Text(
            label.uppercase(),
            fontFamily = ManticlawMono,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 1.0.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.size(2.dp))
        Text(
            value,
            fontFamily = ManticlawMono,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
        )
    }
}

@Composable
fun ManticlawRow(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
    isDanger: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    val titleColor = if (isDanger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
    val row: @Composable () -> Unit = {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ManticlawSpacing.Md, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (leading != null) {
                leading()
                Spacer(Modifier.width(ManticlawSpacing.Md))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    color = titleColor,
                )
                if (subtitle != null) {
                    Spacer(Modifier.size(4.dp))
                    Text(
                        subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            if (trailing != null) {
                Spacer(Modifier.width(ManticlawSpacing.Sm))
                trailing()
            }
        }
    }
    if (onClick == null) {
        Column(modifier = modifier) { row() }
    } else {
        Surface(
            onClick = onClick,
            modifier = modifier.semantics {
                role = Role.Button
            },
            color = MaterialTheme.colorScheme.background
        ) { row() }
    }
}

@Composable
fun ManticlawEmptyState(
    title: String,
    subtitle: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(ManticlawSpacing.Xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ManticlawLogo(size = 28.dp)
        Spacer(Modifier.height(ManticlawSpacing.Md))
        Text(
            title.uppercase(),
            fontFamily = ManticlawMono,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 2.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (subtitle != null) {
            Spacer(Modifier.size(ManticlawSpacing.Sm))
            Text(
                subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * Hero Empty State variant â€” includes CTA button.
 */
@Composable
fun ManticlawEmptyHero(
    title: String,
    subtitle: String,
    ctaText: String,
    onCtaClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(ManticlawSpacing.Xl),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        ManticlawLogo(size = 36.dp)
        Spacer(Modifier.height(ManticlawSpacing.Lg))
        Text(
            title.uppercase(),
            fontFamily = ManticlawMono,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 2.sp,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(ManticlawSpacing.Sm))
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(ManticlawSpacing.Lg))
        ManticlawButton(
            text = ctaText,
            onClick = onCtaClick
        )
    }
}

@Composable
fun <T> ManticlawTabs(
    tabs: List<T>,
    selectedTab: T,
    onTabSelected: (T) -> Unit,
    getLabel: (T) -> String,
    modifier: Modifier = Modifier,
) {
    if (tabs.size > 3) {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.Start
        ) {
            tabs.forEach { tab ->
                val selected = selectedTab == tab
                Column(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { onTabSelected(tab) }
                        )
                        .animatedUnderline(
                            focused = selected,
                            color = MaterialTheme.colorScheme.onBackground,
                            thickness = ManticlawBorder.Thick
                        )
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = getLabel(tab).uppercase(),
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                        letterSpacing = 1.0.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    } else {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surface),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            tabs.forEach { tab ->
                val selected = selectedTab == tab
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .selectable(
                            selected = selected,
                            role = Role.Tab,
                            onClick = { onTabSelected(tab) }
                        )
                        .animatedUnderline(
                            focused = selected,
                            color = MaterialTheme.colorScheme.onBackground,
                            thickness = ManticlawBorder.Thick
                        )
                        .padding(vertical = 14.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = getLabel(tab).uppercase(),
                        fontFamily = ManticlawMono,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) MaterialTheme.colorScheme.onBackground else MaterialTheme.colorScheme.onSurfaceVariant,
                        letterSpacing = 1.0.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * Shared confirmation dialog â€” supports isDanger for destructive actions.
 */
@Composable
fun ManticlawConfirmDialog(
    title: String,
    message: String,
    confirmText: String = "CONFIRM",
    dismissText: String = "CANCEL",
    isDanger: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        shape = ManticlawShape.None,
        containerColor = MaterialTheme.colorScheme.background,
        modifier = Modifier.border(
            if (isDanger) ManticlawBorder.Thick else ManticlawBorder.Thin,
            if (isDanger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outlineVariant
        ),
        title = {
            Text(
                text = title,
                fontFamily = ManticlawMono,
                fontWeight = FontWeight.Bold,
                color = if (isDanger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onBackground
            )
        },
        text = {
            Text(
                text = message,
                fontFamily = ManticlawMono,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        },
        confirmButton = {
            ManticlawButton(
                text = confirmText,
                onClick = onConfirm,
                primary = !isDanger,
            )
        },
        dismissButton = {
            ManticlawButton(
                text = dismissText,
                primary = false,
                onClick = onDismiss
            )
        }
    )
}

/**
 * Inline notification banner component replacing raw toasts.
 */
@Composable
fun ManticlawSnackbarHost(
    message: String?,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    isError: Boolean = false,
) {
    if (message.isNullOrBlank()) return
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(ManticlawSpacing.Md),
        shape = ManticlawShape.None,
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.onBackground,
        contentColor = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.background,
        border = BorderStroke(ManticlawBorder.Thin, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ManticlawSpacing.Md, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = message,
                fontFamily = ManticlawMono,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f)
            )
            Spacer(Modifier.width(ManticlawSpacing.Sm))
            IconButton(onClick = onDismiss) {
                Text(
                    "âœ•",
                    fontFamily = ManticlawMono,
                    fontSize = 12.sp,
                    color = if (isError) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.background
                )
            }
        }
    }
}

/**
 * Inline readiness banner for missing required permissions.
 */
@Composable
fun ManticlawPermissionBanner(
    missingText: String,
    onFixClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = ManticlawSpacing.Md, vertical = 6.dp),
        shape = ManticlawShape.None,
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        border = BorderStroke(ManticlawBorder.Thin, MaterialTheme.colorScheme.error)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ManticlawSpacing.Md, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "PERMISSIONS REQUIRED",
                    fontFamily = ManticlawMono,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = missingText,
                    fontFamily = ManticlawMono,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f)
                )
            }
            Spacer(Modifier.width(ManticlawSpacing.Sm))
            Row(verticalAlignment = Alignment.CenterVertically) {
                ManticlawButton(
                    text = "FIX",
                    onClick = onFixClick,
                    primary = true,
                    modifier = Modifier.heightIn(min = 48.dp)
                )
                Spacer(Modifier.width(ManticlawSpacing.Xs))
                IconButton(onClick = onDismiss) {
                    Text(
                        "âœ•",
                        fontFamily = manticlawLabelFontFamily(),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onErrorContainer
                    )
                }
            }
        }
    }
}

/**
 * Top persistent banner displayed when offline.
 */
@Composable
fun ManticlawOfflineBanner(
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = ManticlawShape.None,
        color = MaterialTheme.colorScheme.onBackground,
        contentColor = MaterialTheme.colorScheme.background
    ) {
        Row(
            modifier = Modifier.padding(horizontal = ManticlawSpacing.Md, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Text(
                text = "âš¡ OFFLINE MODE â€” ON-DEVICE LITERT MODELS ACTIVE",
                fontFamily = manticlawLabelFontFamily(),
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.sp,
                color = MaterialTheme.colorScheme.background
            )
        }
    }
}

/**
 * Collapsible section accordion component.
 */
@Composable
fun ManticlawAccordion(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    initiallyExpanded: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by remember { mutableStateOf(initiallyExpanded) }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .border(ManticlawBorder.Thin, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = !expanded }
                .padding(horizontal = ManticlawSpacing.Md, vertical = ManticlawSpacing.Md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title.uppercase(),
                    fontFamily = manticlawLabelFontFamily(),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp,
                    color = MaterialTheme.colorScheme.onBackground
                )
                if (subtitle != null) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        fontFamily = manticlawLabelFontFamily(),
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.width(ManticlawSpacing.Sm))
            Text(
                text = if (expanded) "â–²" else "â–¼",
                fontFamily = manticlawLabelFontFamily(),
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (expanded) {
            ManticlawDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(ManticlawSpacing.Md)
            ) {
                content()
            }
        }
    }
}

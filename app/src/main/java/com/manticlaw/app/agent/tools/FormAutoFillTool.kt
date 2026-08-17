package com.manticlaw.app.agent.tools

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.manticlaw.app.service.ManticlawAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class FormAutoFillTool @Inject constructor(
    private val settings: com.manticlaw.app.data.prefs.SettingsRepository,
) {
    suspend fun autoFillForm(): String = withContext(Dispatchers.Main) {
        val filledFields = mutableListOf<String>()
        try {
            val root: AccessibilityNodeInfo? = ManticlawAccessibilityService.instance?.rootInActiveWindow
            if (root == null) {
                return@withContext "Auto-fill: Accessibility service not connected or active window unavailable."
            }
            val profile = settings.uiPrefs.first()
            try {
                scanAndFill(root, filledFields, profile)
            } finally {
                runCatching { root.recycle() }
            }
            if (filledFields.isEmpty()) {
                "Auto-fill: No empty editable form fields detected on current screen."
            } else {
                "Auto-fill complete. Populated fields:\n" + filledFields.joinToString("\n")
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w("FormAutoFillTool", "Auto-fill failed: ${e.message}")
            "Auto-fill error: ${e.message}"
        }
    }

    private fun scanAndFill(node: AccessibilityNodeInfo?, out: MutableList<String>, profile: com.manticlaw.app.data.prefs.UiPrefs, depth: Int = 0) {
        if (node == null || depth > 50) return
        val existingText = node.text?.toString()
        if (node.isEditable && !node.isPassword && existingText.isNullOrBlank()) {
            val hint = node.hintText?.toString() ?: node.contentDescription?.toString() ?: ""
            val fillValue = when {
                hint.contains("email", ignoreCase = true) -> profile.userEmail.takeIf { it.isNotBlank() }
                hint.contains("phone", ignoreCase = true) -> profile.userPhone.takeIf { it.isNotBlank() }
                hint.contains("name", ignoreCase = true) -> profile.userName.takeIf { it.isNotBlank() }
                else -> null
            }
            if (fillValue != null) {
                val args = android.os.Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, fillValue)
                }
                val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (ok) {
                    out.add("• Field '$hint': filled with '$fillValue'")
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                try {
                    scanAndFill(child, out, profile, depth + 1)
                } finally {
                    runCatching { child.recycle() }
                }
            }
        }
    }
}

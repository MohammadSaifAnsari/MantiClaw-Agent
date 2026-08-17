package com.manticlaw.app.agent.tools

import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import com.manticlaw.app.service.ManticlawAccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class OcrTool @Inject constructor(
    private val vlm: com.manticlaw.app.vision.VlmClient,
) {
    suspend fun readScreenText(): String = withContext(Dispatchers.Default) {
        try {
            val textList = withContext(Dispatchers.Main) {
                val root: AccessibilityNodeInfo? = ManticlawAccessibilityService.instance?.rootInActiveWindow
                if (root != null) {
                    val list = mutableListOf<String>()
                    extractNodeText(root, list)
                    runCatching { root.recycle() }
                    list
                } else {
                    emptyList()
                }
            }
            if (textList.isNotEmpty()) {
                return@withContext "Extracted Accessibility Screen Text:\n" + textList.joinToString("\n")
            }
            // Fallback: ask VLM vision engine to transcribe screen text
            val screenShot = com.manticlaw.app.service.ScreenCaptureService.latestFrameBytes()
            if (screenShot != null) {
                val vlmText = withContext(Dispatchers.IO) {
                    vlm.describe(screenShot, "Transcribe all visible text on this screen verbatim.")
                }
                if (!vlmText.isNullOrBlank()) {
                    return@withContext "Extracted Vision OCR Screen Text:\n$vlmText"
                }
            }
            "Screen Reader: No text detected on current screen via accessibility tree or vision OCR."
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.w("OcrTool", "OCR reading failed: ${e.message}")
            "Screen Reader error: ${e.message}"
        }
    }

    private fun extractNodeText(node: AccessibilityNodeInfo?, out: MutableList<String>, depth: Int = 0) {
        if (node == null || depth > 50) return
        val text = node.text?.toString()?.trim()
        val desc = node.contentDescription?.toString()?.trim()
        if (!text.isNullOrBlank()) {
            out.add(text)
        } else if (!desc.isNullOrBlank()) out.add(desc)

        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) {
                try {
                    extractNodeText(child, out, depth + 1)
                } finally {
                    runCatching { child.recycle() }
                }
            }
        }
    }
}

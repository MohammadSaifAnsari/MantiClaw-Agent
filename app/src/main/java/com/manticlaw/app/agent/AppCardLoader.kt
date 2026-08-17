package com.manticlaw.app.agent

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Loads per-app context cards to inject into the agent's system prompt.
 * Modeled after MobileRun's AppCardProvider and config/app_cards.
 *
 * Cards provide domain-specific UI patterns, element names, and navigation quirks
 * for popular apps (Gmail, Maps, WhatsApp, Settings, YouTube, Chrome, etc.).
 *
 * Loading priority:
 *  1. User custom cards: `filesDir/app_cards/{packageName}.md` (allows custom overrides)
 *  2. Bundled asset cards: `assets/app_cards/{packageName}.md`
 */
@Singleton
class AppCardLoader @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {
    data class AppCardMeta(
        val packageName: String,
        val displayName: String,
        val isCustom: Boolean,
        val sizeBytes: Long,
        val lastModifiedMs: Long,
    )

    private val memoryCache = ConcurrentHashMap<String, String>()
    private val missingCards = ConcurrentHashMap.newKeySet<String>()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    private fun userCardsDir(): File =
        File(ctx.filesDir, "app_cards").apply { if (!exists()) mkdirs() }

    /**
     * Retrieve the app card for [packageName], or null if no card exists.
     */
    fun loadCard(packageName: String): String? {
        if (packageName.isBlank()) return null
        val cleanPkg = packageName.trim().lowercase()
        if (missingCards.contains(cleanPkg)) return null
        memoryCache[cleanPkg]?.let { return it }

        // 1. Check user custom directory first
        val userFile = File(userCardsDir(), "$cleanPkg.md")
        if (userFile.exists() && userFile.length() > 0) {
            val text = runCatching { userFile.readText() }.getOrNull()
            if (text != null) {
                memoryCache[cleanPkg] = text
                return text
            }
        }

        // 2. Check bundled asset cards
        val assetContent = runCatching {
            ctx.assets.open("app_cards/$cleanPkg.md").bufferedReader().use { it.readText() }
        }.getOrNull()

        if (assetContent != null) {
            memoryCache[cleanPkg] = assetContent
            return assetContent
        } else {
            missingCards.add(cleanPkg)
            return null
        }
    }

    /** Save or update a custom app card for [packageName]. */
    fun saveCard(packageName: String, content: String) {
        val cleanPkg = packageName.trim().lowercase()
        val file = File(userCardsDir(), "$cleanPkg.md")
        file.writeText(content)
        missingCards.remove(cleanPkg)
        memoryCache[cleanPkg] = content
    }

    /** Delete a custom app card for [packageName] (reverts to bundled if available). */
    fun deleteCard(packageName: String): Boolean {
        val cleanPkg = packageName.trim().lowercase()
        val file = File(userCardsDir(), "$cleanPkg.md")
        val deleted = file.delete()
        memoryCache.remove(cleanPkg)
        missingCards.remove(cleanPkg)
        return deleted
    }

    /** Download and install an app card from a public URL. */
    suspend fun installFromUrl(packageName: String, url: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder().url(url).build()
            val response = httpClient.newCall(request).execute()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${response.message}")
            }
            val content = response.body?.string().orEmpty()
            if (content.isBlank()) {
                throw IllegalStateException("Downloaded content was empty")
            }
            saveCard(packageName, content)
        }
    }

    /** List all available app cards (both custom and bundled). */
    fun listCards(): List<AppCardMeta> {
        val result = mutableMapOf<String, AppCardMeta>()

        // 1. Bundled asset cards
        runCatching {
            val assetList = ctx.assets.list("app_cards") ?: emptyArray()
            for (filename in assetList) {
                if (filename.endsWith(".md")) {
                    val pkg = filename.removeSuffix(".md")
                    result[pkg] = AppCardMeta(
                        packageName = pkg,
                        displayName = formatDisplayName(pkg),
                        isCustom = false,
                        sizeBytes = 0L,
                        lastModifiedMs = 0L,
                    )
                }
            }
        }

        // 2. User custom cards (override bundled)
        val userFiles = userCardsDir().listFiles { f -> f.extension == "md" } ?: emptyArray()
        for (file in userFiles) {
            val pkg = file.nameWithoutExtension
            result[pkg] = AppCardMeta(
                packageName = pkg,
                displayName = formatDisplayName(pkg),
                isCustom = true,
                sizeBytes = file.length(),
                lastModifiedMs = file.lastModified(),
            )
        }

        return result.values.sortedBy { it.displayName }
    }

    private fun formatDisplayName(pkg: String): String {
        return when (pkg) {
            "com.google.android.gm" -> "Gmail"
            "com.google.android.apps.maps" -> "Google Maps"
            "com.whatsapp" -> "WhatsApp"
            "com.android.settings", "com.google.android.settings" -> "Settings"
            "com.google.android.youtube" -> "YouTube"
            "com.android.chrome" -> "Chrome"
            else -> pkg.split(".").lastOrNull()?.replaceFirstChar { it.uppercase() } ?: pkg
        }
    }
}

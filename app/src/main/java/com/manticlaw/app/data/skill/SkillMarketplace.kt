package com.manticlaw.app.data.skill

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Custom skill marketplace — lets users download community-created SKILL.md
 * files from a URL and install them as skills.
 *
 * The downloaded SKILL.md is saved to filesDir/skills/<id>/SKILL.md, where
 * [SkillRepositoryImpl.loadFromFilesDir] picks it up on the next reload.
 *
 * URL format: any HTTPS URL pointing to a raw SKILL.md file (e.g. a GitHub
 * raw URL, a Gist, or a self-hosted skill registry).
 */
@Singleton
class SkillMarketplace @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val http: OkHttpClient,
    private val skillRepository: SkillRepository,
) {

    /**
     * Download a SKILL.md from the given URL and install it.
     *
     * @param url the HTTPS URL to the raw SKILL.md content
     * @param skillId the ID to use for the skill (derived from the URL or
     *        provided by the caller). If null, a hash of the URL is used.
     * @return the installed skill ID on success, or null on failure
     */
    suspend fun installFromUrl(url: String, skillId: String? = null): String? = withContext(Dispatchers.IO) {
        if (url.isBlank() || !url.startsWith("https://", ignoreCase = true)) {
            Log.w("SkillMarketplace", "installFromUrl rejected: URL must use HTTPS scheme")
            return@withContext null
        }
        val rawId = skillId?.takeIf { it.isNotBlank() } ?: deriveIdFromUrl(url)
        val id = rawId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        try {
            val req = Request.Builder().url(url).build()
            val body = http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                val len = resp.body?.contentLength() ?: -1L
                if (len > 5 * 1024 * 1024) return@withContext null // 5MB limit
                val stream = resp.body?.byteStream() ?: return@withContext null
                val buffer = ByteArray(8192)
                val out = java.io.ByteArrayOutputStream()
                var total = 0
                var read: Int
                while (stream.read(buffer).also { read = it } != -1) {
                    total += read
                    if (total > 5 * 1024 * 1024) return@withContext null
                    out.write(buffer, 0, read)
                }
                out.toString("UTF-8")
            }
            if (body.isBlank() || !body.contains("# ")) {
                return@withContext null
            }
            // GUARDRAIL: Block installation of finance/health skills
            if (com.manticlaw.app.guardrail.AppGuardrail.isSkillBlocked(id, body)) {
                android.util.Log.w("SkillMarketplace", "installFromUrl('$url') BLOCKED by AppGuardrail.")
                return@withContext null
            }
            val skillsBaseDir = File(ctx.filesDir, "skills").canonicalFile
            val dir = File(skillsBaseDir, id).canonicalFile
            if (!dir.path.startsWith(skillsBaseDir.path)) return@withContext null
            dir.mkdirs()
            val target = File(dir, "SKILL.md")
            val tmp = File(dir, "SKILL.md.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(target)) {
                target.writeText(body)
                tmp.delete()
            }
            return@withContext id
        } catch (e: Exception) {
            return@withContext null
        }
    }

    private fun deriveIdFromUrl(url: String): String {
        val pathSegment = url.trimEnd('/').substringAfterLast('/').substringBeforeLast('.')
        if (pathSegment.isNotBlank() && pathSegment.matches(Regex("[a-z0-9\\-]+"))) {
            return "marketplace-$pathSegment"
        }
        return "marketplace-${url.hashCode().toString().replace("-", "n")}"
    }

    suspend fun uninstall(skillId: String): Boolean = withContext(Dispatchers.IO) {
        val safeId = skillId.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        val skillsBaseDir = File(ctx.filesDir, "skills").canonicalFile
        val dir = File(skillsBaseDir, safeId).canonicalFile
        if (!dir.path.startsWith(skillsBaseDir.path) || !dir.exists()) return@withContext false
        val deleted = dir.deleteRecursively()
        if (deleted) {
            runCatching { skillRepository.reload() }
        }
        return@withContext deleted
    }

    /**
     * List all installed marketplace skills (those in filesDir/skills/ that
     * are NOT bundled in assets).
     */
    fun listInstalled(): List<String> {
        val dir = File(ctx.filesDir, "skills")
        if (!dir.exists()) return emptyList()
        return dir.listFiles { f -> f.isDirectory }?.map { it.name } ?: emptyList()
    }
}

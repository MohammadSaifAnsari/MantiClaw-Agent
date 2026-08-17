package com.manticlaw.app.litert

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages LiteRT model file lifecycle: resolves asset paths, extracts bundled
 * models to a seekable file (LiteRT requires a File — AssetManager fds break
 * mmap on some devices), and caches extracted models by content hash.
 *
 * Extraction is idempotent: if the extracted file already exists with the
 * expected size, it's reused. A SHA-256 of the full file is used to detect
 * APK updates that change the bundled model (in which case the extracted
 * file is overwritten).
 *
 * Thread safety: the internal cache map is guarded by a synchronized block.
 * Safe to call from any thread.
 */
@Singleton
class ModelManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {

    private val cache = mutableMapOf<String, File>()
    private val lock = Any()

    /**
     * Resolve [modelPath] to a seekable [File] on disk.
     *
     * Accepts:
     *   - Absolute paths (e.g. "/data/.../model.tflite") — returned as-is.
     *   - "assets://path" — extracted from assets to filesDir.
     *   - "models/name.tflite" — resolved from assets/models/.
     *   - Bare filenames — resolved from assets/models/.
     */
    fun resolveToFile(modelPath: String): File {
        synchronized(lock) {
            cache[modelPath]?.let { if (it.exists() && it.length() > 0) return it }
        }

        val absolute = File(modelPath)
        if (absolute.isAbsolute && absolute.exists()) {
            synchronized(lock) { cache[modelPath] = absolute }
            return absolute
        }

        val assetPath = when {
            modelPath.startsWith("assets://") -> modelPath.removePrefix("assets://")
            modelPath.startsWith("models/") -> modelPath
            modelPath.contains('/') -> modelPath
            else -> "models/$modelPath"
        }
        val outDir = File(ctx.filesDir, "litert_models").apply { mkdirs() }
        val outFile = File(outDir, assetPath.replace('/', '_'))

        synchronized(lock) {
            // Check if another thread extracted it while we were waiting for the lock
            cache[modelPath]?.let { if (it.exists() && it.length() > 0) return it }
            if (outFile.exists() && outFile.length() > 0 && !assetChanged(assetPath, outFile)) {
                cache[modelPath] = outFile
                return outFile
            }

            // Extract the asset atomically: write to a unique temp file, then rename.
            val tmpFile = File(outFile.absolutePath + "." + java.util.UUID.randomUUID().toString() + ".tmp")
            runCatching {
                ctx.assets.open(assetPath).use { input ->
                    FileOutputStream(tmpFile).use { output -> input.copyTo(output) }
                }
                // Verify the extracted file is non-empty before renaming.
                if (tmpFile.length() == 0L) {
                    tmpFile.delete()
                    throw LiteRtModelException("Asset '$assetPath' extracted as empty file — model not found in APK")
                }
                // V-M14: pinned-hash verification. If EXPECTED_HASHES pins this
                // asset, the extracted bytes must match the pinned SHA-256 — this
                // catches APK tampering, asset corruption, and MITM-injected
                // models (if models were ever downloaded, which they're not today
                // but the pin survives as defense-in-depth). Unpinned assets skip
                // verification (return true) so dev/CI builds without hashes work.
                if (!verifyChecksum(tmpFile, assetPath)) {
                    throw LiteRtModelException(
                        "Model checksum mismatch for '$assetPath' — refusing to load tampered/corrupt model"
                    )
                }
                // Atomic rename — prevents partial files from being used after a crash.
                if (outFile.exists() && !outFile.delete()) {
                    Log.w(
                        TAG,
                        "Could not delete existing destination file '${outFile.absolutePath}' before atomic rename"
                    )
                }
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.delete()
                    throw LiteRtModelException("Failed to rename temp file to '${outFile.absolutePath}'")
                }
            }.onFailure {
                runCatching { tmpFile.delete() }
                if (it is LiteRtModelException) throw it
                throw LiteRtModelException("Could not extract model '$assetPath': ${it.message}")
            }

            Log.i(TAG, "Extracted LiteRT model '$assetPath' -> ${outFile.absolutePath} (${outFile.length()} bytes)")
            cache[modelPath] = outFile
            return outFile
        }
    }

    /**
     * V-M14: SHA-256 of [file] vs the pinned hash in [EXPECTED_HASHES].
     *
     * Returns true if the asset is unpinned (no hash recorded) — verification
     * is opt-in per asset so dev builds without filled-in hashes still work.
     *
     * BUILD-TIME TODO: fill in [EXPECTED_HASHES] with real SHA-256 hex digests
     * of each bundled model before release. Compute with:
     *   `sha256sum app/src/main/assets/models/<name>.tflite`
     * Without pinned hashes, this check is a no-op and provides no tamper
     * resistance — it exists primarily as scaffolding so the verification
     * path is wired end-to-end.
     */
    private fun verifyChecksum(file: File, assetPath: String): Boolean {
        val expected = EXPECTED_HASHES[assetPath] ?: return true // no pin = skip
        val actual = sha256(file)
        if (!actual.equals(expected, ignoreCase = true)) {
            Log.e(TAG, "Model checksum mismatch for $assetPath: expected=$expected actual=$actual")
            return false
        }
        return true
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            var n = input.read(buf)
            while (n > 0) {
                digest.update(buf, 0, n)
                n = input.read(buf)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Check if the bundled asset differs from the extracted file.
     * Compares file length first (cheap), then hashes the full file content
     * to detect any corruption or truncation.
     */
    private fun assetChanged(assetPath: String, extracted: File): Boolean {
        // Get asset size for length comparison.
        val assetSize = runCatching {
            ctx.assets.openFd(assetPath).use { it.length }
        }.getOrNull()

        // If we can determine the asset size, check length first (cheap check).
        if (assetSize != null && extracted.length() != assetSize) {
            return true
        }

        // Hash the full asset content.
        val assetHash = runCatching {
            ctx.assets.open(assetPath).use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(8192)
                var n = input.read(buf)
                while (n > 0) {
                    digest.update(buf, 0, n)
                    n = input.read(buf)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }.getOrNull() ?: return false // can't read asset — don't trigger re-extract

        // Hash the full extracted file content.
        val fileHash = runCatching {
            extracted.inputStream().use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buf = ByteArray(8192)
                var n = input.read(buf)
                while (n > 0) {
                    digest.update(buf, 0, n)
                    n = input.read(buf)
                }
                digest.digest().joinToString("") { "%02x".format(it) }
            }
        }.getOrNull() ?: return true // can't read extracted — re-extract

        return assetHash != fileHash
    }

    /** Clear the resolved-file cache (does NOT delete files on disk). */
    fun clearCache() {
        synchronized(lock) { cache.clear() }
    }

    companion object {
        private const val TAG = "ModelManager"

        // EXPECTED_HASHES pins SHA-256 digests for release builds. Empty by default so dev/CI builds work.
        private val EXPECTED_HASHES: Map<String, String> = emptyMap()
    }
}

class LiteRtModelException(message: String) : RuntimeException(message)

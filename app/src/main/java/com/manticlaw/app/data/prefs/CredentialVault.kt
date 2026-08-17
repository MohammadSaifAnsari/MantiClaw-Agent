package com.manticlaw.app.data.prefs

import android.content.Context
import android.util.Log
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Biometric-gated per-app credential store, backed by SecureStorage (EncryptedSharedPreferences).
 * Inspired by MobileRun's FileCredentialManager.
 *
 * Key format: "cred__{packageName}__{field}"
 * Example: get("gmail", "password") -> reads "cred__gmail__password"
 *
 * The agent can call get_credential(app, field) as a first-class tool.
 * This vault is ONLY readable in-process — no disk plaintext exposure.
 */
@Singleton
class CredentialVault @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val secureStorage: SecureStorage,
) {
    companion object {
        private const val TAG = "CredentialVault"
        private const val PREFIX = "cred__"
        private const val SEP = "__"
    }

    private fun key(packageName: String, field: String): String =
        "$PREFIX${packageName.lowercase().trim()}$SEP${field.lowercase().trim()}"

    /**
     * Store a credential securely. Value is AES-256 encrypted via EncryptedSharedPreferences.
     */
    fun save(packageName: String, field: String, value: String) {
        runCatching {
            secureStorage.setSecret(key(packageName, field), value)
            Log.i(TAG, "Saved credential for $packageName/$field")
        }.onFailure { e ->
            Log.e(TAG, "Failed to save credential for $packageName/$field: ${e.message}")
        }
    }

    /**
     * Retrieve a credential. Returns null if not set or empty.
     */
    fun get(packageName: String, field: String): String? {
        val secret = secureStorage.getSecret(key(packageName, field))
        return if (secret.isBlank()) null else secret
    }

    /**
     * Delete a stored credential.
     */
    fun delete(packageName: String, field: String) {
        runCatching {
            secureStorage.removeSecret(key(packageName, field))
            Log.i(TAG, "Deleted credential for $packageName/$field")
        }.onFailure { e ->
            Log.e(TAG, "Failed to delete credential for $packageName/$field: ${e.message}")
        }
    }

    /**
     * List all apps that have at least one saved credential.
     */
    fun listApps(): List<String> {
        return runCatching {
            secureStorage.getAllKeys()
                .filter { it.startsWith(PREFIX) }
                .map { k -> k.removePrefix(PREFIX).substringBefore(SEP) }
                .distinct()
                .sorted()
        }.getOrDefault(emptyList())
    }

    /**
     * List all fields saved for a specific app.
     */
    fun listFields(packageName: String): List<String> {
        val appPrefix = "$PREFIX${packageName.lowercase().trim()}$SEP"
        return runCatching {
            secureStorage.getAllKeys()
                .filter { it.startsWith(appPrefix) }
                .map { k -> k.removePrefix(appPrefix) }
        }.getOrDefault(emptyList())
    }

    /**
     * Delete all credentials for a specific app.
     */
    fun deleteAll(packageName: String) {
        runCatching {
            val fields = listFields(packageName)
            fields.forEach { field -> delete(packageName, field) }
        }
    }
}

package com.manticlaw.app.ui.skills

import android.content.Context
import android.util.Log
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.core.security.BiometricAuthManager
import com.manticlaw.app.data.model.Skill
import com.manticlaw.app.data.prefs.SettingsRepository
import com.manticlaw.app.data.skill.SkillMarketplace
import com.manticlaw.app.data.skill.SkillRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class SkillsViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val skillRepo: SkillRepository,
    private val marketplace: SkillMarketplace,
    private val settingsRepo: SettingsRepository,
    private val biometricAuthManager: BiometricAuthManager,
) : ViewModel() {

    companion object {
        private const val TAG = "SkillsViewModel"
    }

    val skills: StateFlow<List<Skill>> = skillRepo.skills
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    init {
        viewModelScope.launch { runCatching { skillRepo.reload() } }
    }

    fun toggleSkill(id: String, enabled: Boolean) {
        viewModelScope.launch {
            runCatching {
                Log.i(TAG, "Toggling skill $id enabled state to $enabled")
                skillRepo.setEnabled(id, enabled)
            }.onFailure { Log.e(TAG, "Failed to toggle skill: ${it.message}", it) }
        }
    }

    suspend fun installFromUrl(activity: FragmentActivity, url: String): Boolean {
        val ui = settingsRepo.uiPrefs.first()
        if (ui.requireBiometricForSkillInstall) {
            val authenticated = biometricAuthManager.authenticate(
                activity,
                title = "Install Skill",
                subtitle = "Biometric authentication required to install skills"
            )
            if (!authenticated) {
                _statusMessage.value = "Biometric authentication failed or cancelled"
                return false
            }
        }

        val installedId = marketplace.installFromUrl(url)
        if (installedId != null) {
            _statusMessage.value = "Installed skill: $installedId"
            skillRepo.reload()
            return true
        } else {
            _statusMessage.value = "Failed to install skill (invalid content or blocked by guardrail)"
            return false
        }
    }

    suspend fun uninstallSkill(activity: FragmentActivity, id: String): Boolean {
        val ui = settingsRepo.uiPrefs.first()
        if (ui.requireBiometricForSkillInstall) {
            val authenticated = biometricAuthManager.authenticate(
                activity,
                title = "Uninstall Skill",
                subtitle = "Biometric authentication required to uninstall skills"
            )
            if (!authenticated) {
                _statusMessage.value = "Biometric authentication failed or cancelled"
                return false
            }
        }

        val success = marketplace.uninstall(id)
        if (success) {
            _statusMessage.value = "Uninstalled skill: $id"
            skillRepo.reload()
        } else {
            _statusMessage.value = "Failed to uninstall skill $id (built-in asset skill?)"
        }
        return success
    }

    fun installMarketplaceSkill(name: String, description: String) {
        viewModelScope.launch {
            runCatching {
                skillRepo.installSkill(
                    name = name,
                    description = description,
                    examples = emptyList()
                )
                skillRepo.reload()
                _statusMessage.value = "Installed skill: $name"
            }.onFailure {
                Log.e(TAG, "Failed to install skill: ${it.message}", it)
                _statusMessage.value = "Failed to install skill: ${it.message}"
            }
        }
    }

    /** Create a local custom skill from the builder wizard (name + trigger phrase). */
    fun createSkill(name: String, trigger: String) {
        viewModelScope.launch {
            runCatching {
                val safeId = "custom-${name.lowercase().replace(Regex("[^a-z0-9]"), "-")}"
                val dir = File(ctx.filesDir, "skills/$safeId").apply { mkdirs() }
                val content = "# $name\n\nWhen $trigger, execute this automated skill."
                File(dir, "SKILL.md").writeText(content)
                skillRepo.reload()
                _statusMessage.value = "Created skill: $name"
            }.onFailure {
                Log.e(TAG, "Failed to create skill: ${it.message}", it)
                _statusMessage.value = "Failed to create skill: ${it.message}"
            }
        }
    }

    fun clearStatusMessage() {
        _statusMessage.value = null
    }

    suspend fun exportSkillMd(skillId: String): String? = kotlinx.coroutines.withContext(
        kotlinx.coroutines.Dispatchers.IO
    ) {
        val skill = skillRepo.getById(skillId) ?: return@withContext null
        val exportsDir = File(ctx.filesDir, "exports").apply { mkdirs() }
        val file = File(exportsDir, "${skill.id}_SKILL.md")
        try {
            val content = "# ${skill.name}\n\n${skill.description}\n\n## Examples\n" +
                skill.examples.joinToString("\n") { "- $it" }
            file.writeText(content)
            file.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "Failed to export skill MD: ${e.message}", e)
            null
        }
    }
}

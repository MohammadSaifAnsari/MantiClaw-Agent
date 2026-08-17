package com.manticlaw.app.ui.memory

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.data.memory.MemoryRepository
import com.manticlaw.app.data.model.MemoryEntry
import com.manticlaw.app.data.model.MemoryEntry.MemoryKind
import com.manticlaw.app.data.model.Skill
import com.manticlaw.app.data.skill.SkillRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

@HiltViewModel
class MemoryViewModel @Inject constructor(
    @ApplicationContext private val ctx: Context,
    private val repo: MemoryRepository,
    private val skillRepo: SkillRepository,
) : ViewModel() {

    val entries: StateFlow<List<MemoryEntry>> = repo.entries
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val skills: StateFlow<List<Skill>> = skillRepo.skills
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    init { viewModelScope.launch { runCatching { skillRepo.reload() } } }

    fun pin(id: String, pinned: Boolean) {
        Log.i(TAG, "Toggling pin state for memory $id to $pinned")
        runCatching { repo.pin(id, pinned) }
    }

    fun forget(id: String) {
        Log.i(TAG, "Forgetting/deleting memory entry $id")
        runCatching { repo.forget(id) }
    }

    fun clearWorking() {
        Log.i(TAG, "Clearing all working memory entries")
        runCatching { repo.clearWorking() }
    }

    fun addMemory(kind: MemoryKind, content: String, source: String) {
        runCatching { repo.add(kind, content, source) }
    }

    fun createSkill(name: String, trigger: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val safeId = "custom-${name.lowercase().replace(Regex("[^a-z0-9]"), "-")}"
                val dir = File(ctx.filesDir, "skills/$safeId").apply { mkdirs() }
                val content = "# $name\n\nWhen $trigger, execute this automated skill."
                File(dir, "SKILL.md").writeText(content)
                skillRepo.reload()
            }.onFailure { Log.e(TAG, "Failed to create skill: ${it.message}", it) }
        }
    }

    fun toggleSkill(id: String, enabled: Boolean) {
        Log.i(TAG, "Toggling skill $id enabled state to $enabled")
        viewModelScope.launch {
            runCatching { skillRepo.setEnabled(id, enabled) }
                .onFailure { Log.e(TAG, "Failed to toggle skill: ${it.message}", it) }
        }
    }

    companion object {
        private const val TAG = "MemoryViewModel"
    }
}

package com.manticlaw.app.data.memory

import android.util.Log
import com.manticlaw.app.data.local.MemoryDao
import com.manticlaw.app.data.local.MemoryEntity
import com.manticlaw.app.data.model.MemoryEntry
import com.manticlaw.app.data.model.MemoryEntry.MemoryKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class KnowledgeNode(
    val entity: String,
    val relation: String,
    val target: String
)

interface MemoryRepository {
    val entries: StateFlow<List<MemoryEntry>>
    val knowledgeGraph: StateFlow<List<KnowledgeNode>>
    fun add(kind: MemoryKind, content: String, source: String)
    fun pin(id: String, pinned: Boolean)
    fun forget(id: String)
    fun clearWorking()
    fun compressMemories()
    suspend fun importEntry(entry: MemoryEntry)
}

@Singleton
class MemoryRepositoryImpl @Inject constructor(
    private val dao: MemoryDao,
    private val semanticSearch: com.manticlaw.app.memory.SemanticSearchEngine,
) : MemoryRepository {

    companion object {
        private const val TAG = "MemoryRepository"
    }

    private val supervisorJob = SupervisorJob()
    private val scope = CoroutineScope(supervisorJob + Dispatchers.Default)

    fun close() {
        scope.cancel()
    }

    override val entries: StateFlow<List<MemoryEntry>> = run {
        val initial = MutableStateFlow<List<MemoryEntry>>(emptyList())
        scope.launch {
            dao.observeAll()
                .map { entities -> entities.map { it.toDomain() } }
                .retryWhen { cause, attempt ->
                    val delayMs = (500L * (1 shl attempt.toInt().coerceAtMost(5))).coerceAtMost(15_000L)
                    Log.e(TAG, "memory collector failed (attempt $attempt), retrying in ${delayMs}ms", cause)
                    kotlinx.coroutines.delay(delayMs)
                    true
                }
                .collect { list ->
                    semanticSearch.clear()
                    list.forEach { m -> semanticSearch.index(m.id, m.content) }
                    initial.value = list
                }
        }
        initial.asStateFlow()
    }

    override fun add(kind: MemoryKind, content: String, source: String) {
        scope.launch {
            runCatching {
                dao.upsert(
                    MemoryEntity(
                        id = UUID.randomUUID().toString(),
                        kind = kind.name,
                        content = content,
                        createdAt = System.currentTimeMillis(),
                        source = source,
                        pinned = false,
                    )
                )
            }.onFailure { Log.e(TAG, "Failed to add memory to DB: ${it.message}") }
        }
    }

    override suspend fun importEntry(entry: MemoryEntry) {
        dao.upsert(
            MemoryEntity(
                id = entry.id.ifBlank { UUID.randomUUID().toString() },
                kind = entry.kind.name,
                content = entry.content,
                createdAt = entry.createdAt,
                source = entry.source,
                pinned = entry.pinned,
            )
        )
    }

    override fun pin(id: String, pinned: Boolean) {
        scope.launch {
            runCatching { dao.setPinned(id, pinned) }
                .onFailure { Log.e(TAG, "Failed to setPinned for $id: ${it.message}") }
        }
    }

    override fun forget(id: String) {
        scope.launch {
            runCatching { dao.delete(id) }
                .onFailure { Log.e(TAG, "Failed to delete memory $id: ${it.message}") }
        }
    }

    private val _knowledgeGraph = MutableStateFlow<List<KnowledgeNode>>(
        listOf(
            KnowledgeNode("User", "prefers", "Minimal B&W UI"),
            KnowledgeNode("Agent", "uses", "DuckDuckGo Search"),
            KnowledgeNode("System", "protects", "Finance & Health Apps")
        )
    )
    override val knowledgeGraph: StateFlow<List<KnowledgeNode>> = _knowledgeGraph.asStateFlow()

    override fun compressMemories() {
        scope.launch {
            runCatching {
                Log.i(TAG, "Compressing memories into knowledge graph nodes...")
                val list = dao.getAllOnce().map { it.toDomain() }
                val newNodes = _knowledgeGraph.value.toMutableList()
                newNodes.add(KnowledgeNode("Session", "synthesized", "${list.size} entries"))
                while (newNodes.size > 100) {
                    newNodes.removeAt(0)
                }
                _knowledgeGraph.value = newNodes
            }.onFailure { Log.e(TAG, "Failed to compress memories: ${it.message}") }
        }
    }

    override fun clearWorking() {
        scope.launch {
            runCatching { dao.deleteByKind(MemoryKind.WORKING.name) }
                .onFailure { Log.e(TAG, "Failed to clearWorking: ${it.message}") }
        }
    }

    private fun MemoryEntity.toDomain(): MemoryEntry = MemoryEntry(
        id = id,
        kind = runCatching { MemoryKind.valueOf(kind) }.getOrDefault(MemoryKind.FACT),
        content = content,
        createdAt = createdAt,
        source = source,
        pinned = pinned,
    )
}

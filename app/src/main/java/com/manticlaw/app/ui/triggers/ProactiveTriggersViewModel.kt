package com.manticlaw.app.ui.triggers

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.manticlaw.app.data.local.AppDatabase
import com.manticlaw.app.data.local.ProactiveTriggerEntity
import com.manticlaw.app.data.model.ProactiveTrigger
import com.manticlaw.app.data.model.TriggerCondition
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.UUID
import javax.inject.Inject

@HiltViewModel
class ProactiveTriggersViewModel @Inject constructor(
    private val db: AppDatabase,
) : ViewModel() {

    val triggers: StateFlow<List<ProactiveTrigger>> = db.proactiveTriggerDao()
        .observeAll()
        .map { entities ->
            entities.map { entity ->
                val condition = runCatching { TriggerCondition.valueOf(entity.condition) }
                    .getOrDefault(TriggerCondition.TIME_SCHEDULE)
                val params = runCatching {
                    Json.decodeFromString<Map<String, String>>(entity.conditionParamsJson)
                }.getOrDefault(emptyMap())

                ProactiveTrigger(
                    id = entity.id,
                    name = entity.name,
                    description = entity.description,
                    condition = condition,
                    conditionParams = params,
                    goalTemplate = entity.goalTemplate,
                    enabled = entity.enabled,
                    requiresConfirmation = entity.requiresConfirmation,
                    autoExecute = entity.autoExecute,
                    createdAt = entity.createdAt,
                    lastFiredAt = entity.lastFiredAt
                )
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun toggleTrigger(id: String, enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            db.proactiveTriggerDao().setEnabled(id, enabled)
        }
    }

    fun deleteTrigger(id: String) {
        viewModelScope.launch(Dispatchers.IO) {
            db.proactiveTriggerDao().deleteById(id)
        }
    }

    fun addTrigger(
        name: String,
        description: String,
        condition: TriggerCondition,
        goalTemplate: String,
        cronExpr: String = "0 8 * * *",
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            val params = if (condition == TriggerCondition.TIME_SCHEDULE) {
                mapOf("cron" to cronExpr)
            } else {
                emptyMap()
            }
            val entity = ProactiveTriggerEntity(
                id = UUID.randomUUID().toString(),
                name = name.trim(),
                description = description.trim(),
                condition = condition.name,
                conditionParamsJson = Json.encodeToString(params),
                goalTemplate = goalTemplate.trim(),
                enabled = true,
                requiresConfirmation = true,
                autoExecute = false,
                createdAt = System.currentTimeMillis()
            )
            db.proactiveTriggerDao().upsert(entity)
        }
    }
}

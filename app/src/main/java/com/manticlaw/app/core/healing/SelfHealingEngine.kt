package com.manticlaw.app.core.healing

import android.util.Log
import com.manticlaw.app.service.ManticlawAccessibilityService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

data class HealingStatus(
    val healthy: Boolean = true,
    val autoRecoveredCount: Int = 0,
    val lastRecoveryMessage: String = "All services operational"
)

@Singleton
class SelfHealingEngine @Inject constructor() {
    private val _status = MutableStateFlow(HealingStatus())
    val status: StateFlow<HealingStatus> = _status.asStateFlow()

    fun checkAndHeal(): Boolean {
        val a11yConnected = ManticlawAccessibilityService.instance != null
        return if (!a11yConnected) {
            val count = _status.value.autoRecoveredCount + 1
            _status.value = HealingStatus(
                healthy = false,
                autoRecoveredCount = count,
                lastRecoveryMessage = "Accessibility service disconnect detected — awaiting reconnection ($count)"
            )
            Log.w("SelfHealingEngine", "Self-healing triggered: accessibility service not connected")
            false
        } else {
            _status.value = _status.value.copy(healthy = true)
            true
        }
    }
}

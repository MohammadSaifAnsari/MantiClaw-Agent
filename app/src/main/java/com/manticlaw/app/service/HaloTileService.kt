package com.manticlaw.app.service

import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Android Quick Settings (QS) Tile for toggling Manticlaw Halo from the notification shade.
 */
@RequiresApi(Build.VERSION_CODES.N)
class HaloTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
        // Collect the service's StateFlow: reading the service instance right
        // after a toggle races its asynchronous onCreate/onDestroy, so the
        // tile used to show the pre-toggle state until the shade reopened.
        stateJob?.cancel()
        stateJob = scope.launch {
            HaloOverlayService.isRunningState.collect { updateTileState() }
        }
    }

    override fun onStopListening() {
        stateJob?.cancel()
        stateJob = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val isRunning = HaloOverlayService.isRunningState.value
        if (isRunning) {
            HaloOverlayService.stop(this)
        } else {
            HaloOverlayService.start(this)
        }
        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val running = HaloOverlayService.isRunningState.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Manticlaw Halo"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) "Active" else "Off"
        }
        tile.updateTile()
    }
}

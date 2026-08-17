package com.manticlaw.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.manticlaw.app.MainActivity
import com.manticlaw.app.ManticlawApplication
import com.manticlaw.app.R
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Foreground service that keeps the agent loop alive across long-running tasks
 * and scheduled automation. Started when a session moves into RUNNING state,
 * stopped when no sessions are running.
 */
@AndroidEntryPoint
class AgentForegroundService : Service() {

    @Inject
    lateinit var agent: com.manticlaw.app.agent.AgentLoop

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Ensure the notification channel exists before promoting to foreground.
        ensureNotificationChannel()
        val notif = buildNotification()

        val started = tryStartForeground(notif)

        if (!started) {
            android.util.Log.w(
                "AgentForegroundService",
                "AgentForegroundService failed to promote to foreground onCreate; stopping to avoid the start-foreground timeout crash."
            )
            // A service that stays alive without calling startForeground() makes
            // ActivityManager crash the whole app with
            // ForegroundServiceDidNotStartInTimeException when the start timeout
            // fires (~5s after startForegroundService()). stopSelf() removes the
            // pending-foreground record, so the timeout never fires.
            stopSelf()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(ManticlawApplication.CHANNEL_AGENT)
        if (existing != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                ManticlawApplication.CHANNEL_AGENT,
                getString(R.string.fg_service_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.fg_service_channel_desc)
                setShowBadge(false)
            }
        )
    }

    private fun tryStartForeground(notif: Notification): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return try {
                startForeground(NOTIF_ID, notif, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                true
            } catch (e: Throwable) {
                android.util.Log.e(
                    "AgentForegroundService",
                    "Typed startForeground failed: ${e.message}",
                    e
                )
                false
            }
        }
        return try {
            startForeground(NOTIF_ID, notif)
            true
        } catch (e: Throwable) {
            android.util.Log.w(
                "AgentForegroundService",
                "startForeground failed: ${e.message}"
            )
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            android.util.Log.i(
                "AgentForegroundService",
                "STOP action received — stopping foreground service"
            )
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        // PHANTOM-FGS FIX: a null intent means the system restarted this
        // service after the process was killed (START_STICKY). The agent run
        // died with the process — AgentLoop re-starts the service when it
        // actually needs it — so stop immediately instead of lingering as a
        // phantom foreground service with no run to protect.
        if (intent == null) {
            android.util.Log.w(
                "AgentForegroundService",
                "Restarted with null intent (process death) — stopping phantom foreground service."
            )
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(
                this,
                MainActivity::class.java
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = Intent(this, AgentForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, ManticlawApplication.CHANNEL_AGENT)
            .setContentTitle(getString(R.string.fg_service_notification_title))
            .setContentText(getString(R.string.fg_service_notification_text))
            .setSmallIcon(R.drawable.ic_manticlaw_mono)
            .setContentIntent(openIntent)
            .addAction(0, "STOP", stopPendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val NOTIF_ID = 0xC1A
        const val ACTION_START = "com.manticlaw.app.service.ACTION_START"
        const val ACTION_STOP = "com.manticlaw.app.service.ACTION_STOP"

        fun start(ctx: Context): Boolean {
            val i = Intent(ctx, AgentForegroundService::class.java).apply {
                action = ACTION_START
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
                true
            } catch (e: Throwable) {
                android.util.Log.w("AgentForegroundService", "Cannot start foreground service: ${e.message}")
                false
            }
        }

        fun stop(ctx: Context) {
            // Guard against IllegalStateException when the context/activity is
            // already destroyed (e.g. user rotated screen while a task finished).
            // Without this, stopService() can throw on some OEM ROMs.
            runCatching {
                ctx.stopService(Intent(ctx, AgentForegroundService::class.java))
            }.onFailure { e ->
                android.util.Log.w("AgentForegroundService", "Failed to stop AgentForegroundService: ${e.message}")
            }
        }
    }
}

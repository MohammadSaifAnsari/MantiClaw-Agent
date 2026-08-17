package com.manticlaw.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.manticlaw.app.MainActivity
import com.manticlaw.app.ManticlawApplication
import com.manticlaw.app.R
import com.manticlaw.app.agent.AgentLoop
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.math.sin

/**
 * Dynamic Island / Android Halo — a floating pill overlay that shows live
 * agent status with interactive controls, color-coded status badging, and
 * edge-snapping magnetism.
 *
 * States:
 *   - IDLE     : compact pill with three claw marks — "▌▌▌"
 *   - RUNNING  : expands to show "AGENT · step 3/24 · 1.2k tok" + pulsing amber/cyan dot
 *   - EXPANDED : full view with thought + action + in-overlay [STOP] & [APP] buttons
 *   - DONE     : emerald green dot with "✓ DONE" then collapses back to idle
 *   - FAILED   : red dot with "✗ ERR" then collapses back to idle
 *
 * Behavior:
 *   - Tap to expand/collapse
 *   - In-overlay [■ STOP] button to instantly cancel agent loop without opening app
 *   - In-overlay [↗ APP] button or double-tap to open app
 *   - Drag to reposition with edge-snapping / center-notch magnetism
 *   - Auto-starts when the first agent session becomes active
 */
@AndroidEntryPoint
class HaloOverlayService : Service() {

    @Inject lateinit var agentLoop: AgentLoop

    private var windowManager: WindowManager? = null
    private var halo: HaloView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        _isRunning.value = true
        windowManager = getSystemService(WINDOW_SERVICE) as? WindowManager

        ensureNotificationChannel()
        val notif = buildNotification()
        var fgStarted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                startForeground(
                    NOTIF_ID,
                    notif,
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
                fgStarted = true
            }.onFailure { e ->
                Log.w(TAG, "Typed startForeground (specialUse) failed for HaloOverlayService: ${e.message}")
            }
        }
        if (!fgStarted) {
            runCatching {
                startForeground(NOTIF_ID, notif)
                fgStarted = true
            }.onFailure { e ->
                Log.e(TAG, "Failed to promote HaloOverlayService to foreground: ${e.message}", e)
                stopSelf()
                return
            }
        }
        halo = HaloView(this).also { it.attach() }
        scope.launch {
            agentLoop.events.collect { e ->
                halo?.onAgentEvent(e)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        runCatching { halo?.detach() }
        halo = null
        if (instance === this) {
            instance = null
            _isRunning.value = false
        }
        super.onDestroy()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null) {
            val status = intent.getStringExtra(EXTRA_STATUS)
            if (!status.isNullOrEmpty()) {
                halo?.showStatus(status)
            }
        }
        return START_NOT_STICKY
    }

    /**
     * The Halo view — a pill-shaped overlay with interactive controls.
     */
    private inner class HaloView(private val ctx: Context) {
        private var rootView: View? = null
        private var titleText: TextView? = null
        private var subtitleText: TextView? = null
        private var dotView: View? = null
        private var actionsRow: LinearLayout? = null
        private var stopBtn: TextView? = null
        private var appBtn: TextView? = null
        private var hideBtn: TextView? = null
        private var expanded = false
        private var currentState: HaloState = HaloState.IDLE

        private val prefs = ctx.getSharedPreferences("halo_prefs", Context.MODE_PRIVATE)
        private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        private val userMoved = prefs.getBoolean("key_halo_moved", false)

        private val layoutParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            val savedX = prefs.getInt("key_halo_x", -1)
            val savedY = prefs.getInt("key_halo_y", -1)
            gravity = Gravity.TOP or Gravity.START
            x = if (savedX != -1) savedX else 0
            y = if (savedY != -1) savedY else (getStatusBarHeight(ctx) + dp(8))
        }

        fun attach() {
            if (rootView != null) return
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(8), dp(14), dp(8))
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundResource(R.drawable.halo_bg)
            }

            // Top Content Row: Dot + Title + Subtitle
            val contentRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            // Color-coded pulsing dot
            val dot = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                    marginEnd = dp(8)
                }
                background = createDotDrawable(Color.WHITE)
            }

            // Title
            val title = TextView(ctx).apply {
                text = "▌▌▌"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.15f
            }

            // Subtitle
            val subtitle = TextView(ctx).apply {
                text = ""
                setTextColor(0xCCFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                letterSpacing = 0.08f
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(10) }
            }

            contentRow.addView(dot)
            contentRow.addView(title)
            contentRow.addView(subtitle)
            root.addView(contentRow)

            // Actions Row (Shown when expanded): [■ STOP] [↗ APP] [✕]
            val actions = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = View.GONE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

            // [■ STOP] Button
            val stopButton = TextView(ctx).apply {
                text = "■ STOP"
                setTextColor(0xFFFF5252.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = createButtonDrawable(0x33FF5252.toInt(), 0xFFFF5252.toInt())
                setOnClickListener {
                    triggerHaptic()
                    scope.launch {
                        agentLoop.stopAll()
                    }
                    setState(HaloState.IDLE, "STOPPED", null)
                }
            }

            // [↗ APP] Button
            val appButton = TextView(ctx).apply {
                text = "↗ APP"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = createButtonDrawable(0x22FFFFFF.toInt(), 0x66FFFFFF.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                setOnClickListener {
                    triggerHaptic()
                    val intent = Intent(ctx, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    runCatching { ctx.startActivity(intent) }
                }
            }

            // [✕ HIDE] Button
            val hideButton = TextView(ctx).apply {
                text = "✕"
                setTextColor(0xAAFFFFFF.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(7), dp(4), dp(7), dp(4))
                background = createButtonDrawable(0x11FFFFFF.toInt(), 0x44FFFFFF.toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = dp(8) }
                setOnClickListener {
                    triggerHaptic()
                    stopSelf()
                }
            }

            actions.addView(stopButton)
            actions.addView(appButton)
            actions.addView(hideButton)
            root.addView(actions)

            rootView = root
            titleText = title
            subtitleText = subtitle
            dotView = dot
            actionsRow = actions
            stopBtn = stopButton
            appBtn = appButton
            hideBtn = hideButton

            root.addOnLayoutChangeListener(object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int,
                ) {
                    val w = right - left
                    if (w > 0) {
                        if (!userMoved) {
                            val dm = ctx.resources.displayMetrics
                            layoutParams.x = ((dm.widthPixels - w) / 2).coerceAtLeast(0)
                            runCatching { windowManager?.updateViewLayout(root, layoutParams) }
                        }
                        root.removeOnLayoutChangeListener(this)
                    }
                }
            })

            root.visibility = View.VISIBLE

            // Touch handling: tap = expand/collapse, drag = move with magnetism snapping
            root.setOnTouchListener(object : View.OnTouchListener {
                private var downTime = 0L
                private var initialX = 0
                private var initialY = 0
                private var initialTouchX = 0f
                private var initialTouchY = 0f
                private var isDragging = false

                override fun onTouch(v: View, e: MotionEvent): Boolean {
                    when (e.action) {
                        MotionEvent.ACTION_DOWN -> {
                            downTime = System.currentTimeMillis()
                            initialX = layoutParams.x
                            initialY = layoutParams.y
                            initialTouchX = e.rawX
                            initialTouchY = e.rawY
                            isDragging = false
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = (e.rawX - initialTouchX).toInt()
                            val dy = (e.rawY - initialTouchY).toInt()
                            if (dx * dx + dy * dy > 12 * 12) {
                                isDragging = true
                                layoutParams.x = initialX + dx
                                layoutParams.y = initialY + dy
                                runCatching { windowManager?.updateViewLayout(root, layoutParams) }
                            }
                        }
                        MotionEvent.ACTION_UP -> {
                            if (isDragging) {
                                applyMagnetismAndClamp(animate = true)
                            } else if (System.currentTimeMillis() - downTime < 300) {
                                v.performClick()
                                scheduleToggle()
                            }
                            isDragging = false
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            if (isDragging) {
                                applyMagnetismAndClamp(animate = false)
                            }
                            isDragging = false
                        }
                    }
                    return true
                }
            })

            val addResult = runCatching { windowManager?.addView(root, layoutParams) }
            if (addResult.isFailure) {
                Log.e(TAG, "WindowManager.addView failed: ${addResult.exceptionOrNull()?.message}")
                rootView = null
                stopSelf()
            }
        }

        private var pendingStateReset: Runnable? = null

        private fun scheduleStateReset(targetState: HaloState, delayMs: Long) {
            pendingStateReset?.let { handler.removeCallbacks(it) }
            val resetRunnable = Runnable {
                if (currentState == targetState) {
                    setState(HaloState.IDLE, "▌▌▌", null)
                }
            }
            pendingStateReset = resetRunnable
            handler.postDelayed(resetRunnable, delayMs)
        }

        fun detach() {
            springAnimator?.cancel()
            springAnimator = null
            stopPulse()
            pendingStateReset?.let { handler.removeCallbacks(it) }
            pendingStateReset = null
            pendingToggle?.let { handler.removeCallbacks(it) }
            pendingToggle = null
            runCatching { rootView?.let { windowManager?.removeView(it) } }
            rootView = null
        }

        fun onAgentEvent(e: AgentLoop.Event) {
            handler.post {
                when (e) {
                    is AgentLoop.Event.StepStarted -> {
                        pendingStateReset?.let { handler.removeCallbacks(it) }
                        pendingStateReset = null
                        setState(HaloState.RUNNING, "AGENT", "step ${e.step}/${e.maxSteps}")
                        startPulse()
                    }
                    is AgentLoop.Event.Thought -> {
                        subtitleText?.text = "step ${e.step} · ${e.text.take(50)}"
                        if (expanded) subtitleText?.visibility = View.VISIBLE
                    }
                    is AgentLoop.Event.ToolCall -> {
                        subtitleText?.text = "→ ${e.call.name.take(35)}"
                        if (expanded) subtitleText?.visibility = View.VISIBLE
                    }
                    is AgentLoop.Event.StepFinished -> {
                        subtitleText?.text = "step ${e.step} · ${e.usage.totalTokens} tok"
                    }
                    is AgentLoop.Event.LessonsApplied -> {
                        subtitleText?.text = "applied ${e.lessonCount} lessons"
                        if (expanded) subtitleText?.visibility = View.VISIBLE
                    }
                    is AgentLoop.Event.Completed -> {
                        setState(HaloState.DONE, "DONE", "task complete")
                        stopPulse()
                        scheduleStateReset(HaloState.DONE, 2500)
                    }
                    is AgentLoop.Event.Failed -> {
                        setState(HaloState.FAILED, "ERR", e.error.take(40))
                        stopPulse()
                        scheduleStateReset(HaloState.FAILED, 3500)
                    }
                    is AgentLoop.Event.LoopDetected -> {
                        setState(HaloState.FAILED, "LOOP", "stuck — retrying")
                        stopPulse()
                        scheduleStateReset(HaloState.FAILED, 3500)
                    }
                    is AgentLoop.Event.Stopped -> {
                        pendingStateReset?.let { handler.removeCallbacks(it) }
                        pendingStateReset = null
                        setState(HaloState.IDLE, "▌▌▌", null)
                        stopPulse()
                    }
                    is AgentLoop.Event.SkillComplete -> {
                        subtitleText?.text = "${e.skillId}: done"
                        if (expanded) subtitleText?.visibility = View.VISIBLE
                    }
                    is AgentLoop.Event.PhaseChanged -> {
                        if (currentState == HaloState.RUNNING) {
                            subtitleText?.text = e.phase
                            if (expanded) subtitleText?.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }

        fun showStatus(text: String) {
            setState(HaloState.RUNNING, "AGENT", text)
            subtitleText?.text = text
            subtitleText?.visibility = View.VISIBLE
            startPulse()
        }

        private fun setState(state: HaloState, title: String, subtitle: String?) {
            currentState = state
            titleText?.text = title
            updateDotForState(state)
            if (subtitle != null) {
                subtitleText?.text = subtitle
                if (expanded) subtitleText?.visibility = View.VISIBLE
            } else {
                subtitleText?.text = ""
                if (!expanded) subtitleText?.visibility = View.GONE
            }
            updateActionsVisibility()
        }

        private fun updateDotForState(state: HaloState) {
            val color = when (state) {
                HaloState.RUNNING -> 0xFFFFD54F.toInt() // Vibrant Amber
                HaloState.DONE -> 0xFF4CAF50.toInt() // Emerald Green
                HaloState.FAILED -> 0xFFF44336.toInt() // Signal Red
                HaloState.IDLE -> Color.WHITE
            }
            dotView?.background = createDotDrawable(color)
        }

        private fun updateActionsVisibility() {
            if (expanded) {
                actionsRow?.visibility = View.VISIBLE
                stopBtn?.visibility = if (currentState == HaloState.RUNNING) View.VISIBLE else View.GONE
            } else {
                actionsRow?.visibility = View.GONE
            }
        }

        private var springAnimator: android.animation.ValueAnimator? = null

        private fun animateToPosition(targetX: Int, targetY: Int) {
            springAnimator?.cancel()
            val startX = layoutParams.x
            val startY = layoutParams.y
            if (startX == targetX && startY == targetY) return

            val animator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 280L
                interpolator = android.view.animation.OvershootInterpolator(1.12f)
                addUpdateListener { animation ->
                    val fraction = animation.animatedFraction
                    layoutParams.x = (startX + (targetX - startX) * fraction).toInt()
                    layoutParams.y = (startY + (targetY - startY) * fraction).toInt()
                    runCatching { rootView?.let { windowManager?.updateViewLayout(it, layoutParams) } }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        prefs.edit()
                            .putInt("key_halo_x", layoutParams.x)
                            .putInt("key_halo_y", layoutParams.y)
                            .putBoolean("key_halo_moved", true)
                            .apply()
                    }
                })
            }
            springAnimator = animator
            animator.start()
        }

        /** Applies edge-snapping and center-notch magnetism physics */
        private fun applyMagnetismAndClamp(animate: Boolean = true) {
            val root = rootView ?: return
            val dm = ctx.resources.displayMetrics
            val centerX = ((dm.widthPixels - root.width) / 2).coerceAtLeast(0)
            var targetX = layoutParams.x
            var targetY = layoutParams.y

            // Magnetism to center notch area (within 22% of screen center)
            if (kotlin.math.abs(layoutParams.x - centerX) < dm.widthPixels * 0.22f) {
                targetX = centerX
                triggerHaptic()
            } else if (layoutParams.x < dm.widthPixels * 0.25f) {
                // Snap to left edge
                targetX = dp(12)
                triggerHaptic()
            } else if (layoutParams.x > dm.widthPixels * 0.55f) {
                // Snap to right edge
                targetX = (dm.widthPixels - root.width - dp(12)).coerceAtLeast(0)
                triggerHaptic()
            }

            val maxX = dm.widthPixels - root.width
            val maxY = dm.heightPixels - root.height
            targetX = targetX.coerceIn(0, maxX.coerceAtLeast(0))
            targetY = targetY.coerceIn(getStatusBarHeight(ctx), maxY.coerceAtLeast(0))

            if (animate) {
                animateToPosition(targetX, targetY)
            } else {
                layoutParams.x = targetX
                layoutParams.y = targetY
                runCatching { windowManager?.updateViewLayout(root, layoutParams) }
            }
        }

        private var lastClickTime = 0L
        private var pendingToggle: Runnable? = null

        private fun scheduleToggle() {
            val now = System.currentTimeMillis()
            val isDoubleTap = (now - lastClickTime) < 300L
            lastClickTime = now
            if (isDoubleTap) {
                pendingToggle?.let { handler.removeCallbacks(it) }
                pendingToggle = null
                triggerHaptic()
                val intent = Intent(ctx, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                runCatching { ctx.startActivity(intent) }
            } else {
                val runnable = Runnable {
                    pendingToggle = null
                    toggleExpanded()
                }
                pendingToggle = runnable
                handler.postDelayed(runnable, 300L)
            }
        }

        private fun toggleExpanded() {
            triggerHaptic()
            expanded = !expanded
            subtitleText?.visibility = if (expanded) View.VISIBLE else View.GONE
            if (expanded && subtitleText?.text.isNullOrEmpty()) {
                subtitleText?.text = "agent idle · double tap for app"
            }
            updateActionsVisibility()
            rootView?.let { root ->
                root.requestLayout()
                runCatching { windowManager?.updateViewLayout(root, layoutParams) }
                applyMagnetismAndClamp()
                runCatching { windowManager?.updateViewLayout(root, layoutParams) }
            }
        }

        private var pulseRunnable: Runnable? = null
        private fun startPulse() {
            stopPulse()
            val r = object : Runnable {
                override fun run() {
                    val dot = dotView ?: return
                    val phase = ((System.currentTimeMillis() % 1600) / 200).toInt()
                    val t = (sin(phase * Math.PI / 4.0) * 0.5 + 0.5).toFloat()
                    dot.alpha = 0.35f + 0.65f * t
                    handler.postDelayed(this, 180)
                }
            }
            pulseRunnable = r
            handler.post(r)
        }

        private fun stopPulse() {
            pulseRunnable?.let { handler.removeCallbacks(it) }
            pulseRunnable = null
            dotView?.alpha = 1.0f
        }

        private fun triggerHaptic() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(VibrationEffect.createOneShot(30, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(30)
            }
        }

        private fun createDotDrawable(color: Int): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
        }

        private fun createButtonDrawable(bgColor: Int, strokeColor: Int): GradientDrawable {
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(bgColor)
                setStroke(dp(1), strokeColor)
            }
        }

        private fun getStatusBarHeight(ctx: Context): Int {
            val resourceId = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
            return if (resourceId > 0) {
                ctx.resources.getDimensionPixelSize(resourceId)
            } else {
                dp(36)
            }
        }

        private fun dp(value: Int): Int = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            ctx.resources.displayMetrics
        ).toInt()
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, ManticlawApplication.CHANNEL_AGENT)
            .setContentTitle("Manticlaw Halo")
            .setContentText("Agent status overlay is active.")
            .setSmallIcon(R.drawable.ic_manticlaw_mono)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(ManticlawApplication.CHANNEL_AGENT) != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                ManticlawApplication.CHANNEL_AGENT,
                "Manticlaw agent",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "On-device agent services (overlay, capture, automation)."
                setShowBadge(false)
            }
        )
    }

    private enum class HaloState { IDLE, RUNNING, DONE, FAILED }

    companion object {
        @Volatile private var instance: HaloOverlayService? = null
        private val _isRunning = MutableStateFlow(false)
        val isRunningState: StateFlow<Boolean> = _isRunning.asStateFlow()
        fun isRunning(): Boolean = instance != null
        const val EXTRA_STATUS = "com.manticlaw.app.service.HaloOverlayService.EXTRA_STATUS"
        private const val TAG = "HaloOverlayService"
        private const val NOTIF_ID = 0x0B52

        fun start(ctx: Context, statusText: String? = null) {
            if (!android.provider.Settings.canDrawOverlays(ctx)) {
                android.widget.Toast.makeText(
                    ctx,
                    "Please grant 'Display over other apps' permission in Settings first.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                val intent = Intent(
                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:${ctx.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { ctx.startActivity(intent) }
                return
            }
            val i = Intent(ctx, HaloOverlayService::class.java)
            if (statusText != null) i.putExtra(EXTRA_STATUS, statusText)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                ctx.stopService(Intent(ctx, HaloOverlayService::class.java))
            }.onFailure { e ->
                Log.w(TAG, "Failed to stop HaloOverlayService: ${e.message}")
            }
        }
    }
}

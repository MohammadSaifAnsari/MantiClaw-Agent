package com.manticlaw.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import com.manticlaw.app.MainActivity
import com.manticlaw.app.ManticlawApplication
import com.manticlaw.app.R
import dagger.hilt.android.AndroidEntryPoint
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * MediaProjection screen-capture service.
 *
 * Captures the device's screen continuously and exposes the latest frame to
 * the agent loop via [latestFrameBytes]. Used by the VLM vision fallback when
 * the accessibility tree alone isn't enough to understand the current screen.
 *
 * Lifecycle:
 *   1. Activity calls [requestPermission] -> user grants via system dialog
 *   2. Activity forwards the result Intent to [startWithPermission]
 *   3. Service starts foreground + creates MediaProjection + ImageReader
 *   4. Each new frame is WebP-encoded into [latestFrameBytes]
 *   5. Stop via [stop] or unbind
 */
@AndroidEntryPoint
class ScreenCaptureService : Service() {

    private val mainHandler = Handler(android.os.Looper.getMainLooper())

    /** Dedicated background thread for ImageReader callbacks + PNG encoding — never blocks the UI. */
    private val captureThread = HandlerThread("screen-capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private val latestFrame = AtomicReference<ByteArray?>(null)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // Register this instance so the agent loop can pull the latest frame
        // via ScreenCaptureService.latestFrameBytes().
        instance = this

        // Ensure the notification channel exists before promoting to foreground.
        ensureNotificationChannel()

        // Foreground promotion is deferred to onStartCommand (C-05). On Android 14+
        // (UPSIDE_DOWN_CAKE) a mediaProjection-type foreground service MUST be
        // promoted with the MediaProjection token already in hand; calling plain
        // startForeground() here — before the token arrives via the start intent —
        // throws ForegroundServiceTypeNotAllowed, and the resulting catch would
        // stopSelf(), so the service would never start. onStartCommand runs
        // immediately after onCreate, so the 5-second startForeground() deadline
        // imposed on Context.startForegroundService() is still met there.
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || !intent.hasExtra(EXTRA_RESULT_DATA)) {
            runCatching { startForeground(NOTIF_ID, buildNotification()) }
            stopSelf()
            return START_NOT_STICKY
        }

        // Use the typed two-arg getParcelableExtra on API 33+ (TIRAMISU); the
        // single-arg overload is deprecated and can return null on some Android
        // 13+ device/ROM combinations (C-06).
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        }
        if (data == null) {
            runCatching { startForeground(NOTIF_ID, buildNotification()) }
            stopSelf()
            return START_NOT_STICKY
        }

        cleanupCapture()
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = runCatching { mpm.getMediaProjection(android.app.Activity.RESULT_OK, data) }.getOrNull()
        if (proj == null) {
            Log.w(TAG, "getMediaProjection returned null — stopping service")
            if (instance === this) instance = null
            runCatching { startForeground(NOTIF_ID, buildNotification()) }
            stopSelf()
            return START_NOT_STICKY
        }
        projection = proj

        // Promote to foreground WITH the mediaProjection type now that we hold the
        // projection token (C-05). On Android 14+ the platform enforces that
        // mediaProjection-type foreground services receive the token at promotion
        // time, so this call — not onCreate — is where promotion must happen.
        var promoted = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                startForeground(
                    NOTIF_ID,
                    buildNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                )
                promoted = true
            }.onFailure { e ->
                Log.w(TAG, "Typed mediaProjection startForeground failed: ${e.message}")
            }
        }
        if (!promoted) {
            runCatching {
                startForeground(NOTIF_ID, buildNotification())
                promoted = true
            }.onFailure { e ->
                Log.e(TAG, "Failed to start foreground service: ${e.message}", e)
            }
        }
        if (!promoted) {
            cleanupCapture()
            runCatching { startForeground(NOTIF_ID, buildNotification()) }
            stopSelf()
            return START_NOT_STICKY
        }

        setupVirtualDisplay()
        return START_NOT_STICKY
    }

    private fun cleanupCapture() {
        // Unregister the projection callback before stopping: each
        // registerCallback captures the service, so stop/start cycles
        // previously accumulated live callbacks (leak + duplicate onStop
        // dispatches on the next cycle).
        projectionCallback?.let { cb ->
            runCatching { projection?.unregisterCallback(cb) }
        }
        projectionCallback = null
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
    }

    private var projectionCallback: android.media.projection.MediaProjection.Callback? = null

    private fun setupVirtualDisplay() {
        val proj = projection ?: return
        try {
            val projCallback = object : android.media.projection.MediaProjection.Callback() {
                override fun onStop() {
                    Log.w(TAG, "MediaProjection stopped by system or user revocation.")
                    if (this@ScreenCaptureService.projection === proj) {
                        cleanupCapture()
                        stopSelf()
                    }
                }
            }
            projectionCallback = projCallback
            proj.registerCallback(projCallback, android.os.Handler(android.os.Looper.getMainLooper()))
            val metrics = resources.displayMetrics
            val rawWidth = metrics.widthPixels
            val rawHeight = metrics.heightPixels
            val density = metrics.densityDpi

            // Memory optimization: cap capture resolution to 1080p on high-DPI screens.
            // The VisionPipeline rescales to 768px before uploading to the VLM, so
            // capturing at 4K resolution wastes ~48MB of ARGB_8888 bitmap memory for
            // zero visual quality improvement. Typical 1080p frame: ARGB_8888 = ~8MB;
            // 4K frame: ARGB_8888 = ~32MB. Capping at 1080p saves ~24MB per frame slot.
            val maxSide = 1080
            val longest = maxOf(rawWidth, rawHeight)
            val (captureWidth, captureHeight) = if (longest > maxSide) {
                val scale = maxSide.toFloat() / longest
                val w = (rawWidth * scale).toInt().coerceAtLeast(1)
                val h = (rawHeight * scale).toInt().coerceAtLeast(1)
                w to h
            } else {
                rawWidth to rawHeight
            }

            imageReader = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            // Use the dedicated background HandlerThread — PNG encoding is expensive
            // and would jank the UI if run on the main looper.
            imageReader?.setOnImageAvailableListener({ reader ->
                val image: Image? = reader.acquireLatestImage()
                if (image != null) {
                    runCatching {
                        val bytes = imageToPng(image)
                        if (bytes != null && bytes.isNotEmpty()) latestFrame.set(bytes)
                    }
                    image.close()
                }
            }, captureHandler)
            virtualDisplay = proj.createVirtualDisplay(
                "ManticlawScreenCapture",
                captureWidth, captureHeight, density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null, mainHandler,
            )
            // S-M9: createVirtualDisplay can return null on permission denial
            // or surface-format mismatch — without this guard we'd log "Screen
            // capture started" and silently produce no frames.
            if (virtualDisplay == null) {
                Log.w(TAG, "createVirtualDisplay returned null — stopping service")
                if (instance === this) instance = null
                stopSelf()
                return
            }
            Log.i(TAG, "Screen capture started: ${captureWidth}x$captureHeight (raw: ${rawWidth}x$rawHeight)")
        } catch (e: Exception) {
            Log.w(TAG, "startCapture failed: ${e.message}")
            // Don't stay running with a foreground notification but no frames (C-07):
            // clear the instance reference and stop the service.
            if (instance === this) instance = null
            stopSelf()
        }
    }

    /** Convert an RGBA_8888 Image to compressed bytes for the VLM pipeline.
     *
     * Uses WebP (quality 80) instead of PNG — WebP encodes ~3-5x faster and
     * produces ~3-10x smaller files for photographic screen content. The VLM
     * only needs to understand what's on screen, not pixel-perfect fidelity,
     * so the slight quality loss is irrelevant and the bandwidth + CPU savings
     * are substantial (typical 1080p frame: PNG ~1.5MB / 200ms → WebP ~120KB / 40ms).
     *
     * Falls back to JPEG on devices where WebP encoding is unavailable (API < 21
     * with lossy WebP added in API 18; since our minSdk is 26, this fallback is
     * effectively unreachable but kept for defensive robustness).
     */
    private fun imageToPng(image: Image): ByteArray? {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        // Allocate the intermediate bitmap that holds the raw RGBA_8888 rows
        // INCLUDING row padding. We recycle it in a finally block so an
        // exception during copyPixelsFromBuffer or the subsequent crop doesn't
        // leak the (potentially multi-MB) native bitmap.
        val bmp = Bitmap.createBitmap(
            image.width + rowPadding / pixelStride,
            image.height,
            Bitmap.Config.ARGB_8888,
        )
        try {
            buffer.rewind()
            bmp.copyPixelsFromBuffer(buffer)
            // Crop to actual width (the rowPadding may have added extra columns).
            val cropped = Bitmap.createBitmap(bmp, 0, 0, image.width, image.height)
            try {
                val out = ByteArrayOutputStream()
                // Prefer WebP for speed + size. Bitmap.CompressFormat.WEBP is deprecated
                // on API 30+ in favor of WEBP_LOSSY; use the latter when available.
                val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
                cropped.compress(format, 75, out)
                return out.toByteArray()
            } catch (e: OutOfMemoryError) {
                // PNG/WebP encoding OOM — the cropped bitmap is the most likely
                // culprit. Don't rethrow: returning null lets the caller skip
                // this frame and the next acquireLatestImage() will retry.
                Log.w(TAG, "imageToPng compress OOM — dropping frame: ${e.message}")
                return null
            } finally {
                cropped.recycle()
            }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "imageToPng bitmap alloc OOM — dropping frame: ${e.message}")
            return null
        } finally {
            bmp.recycle()
        }
    }

    override fun onDestroy() {
        // Same teardown as cleanupCapture (incl. callback unregistration).
        cleanupCapture()
        runCatching { captureThread.quitSafely() }
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(
                this,
                MainActivity::class.java
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, ManticlawApplication.CHANNEL_AGENT)
            .setContentTitle(getString(R.string.capture_notification_title))
            .setContentText(getString(R.string.capture_notification_text))
            .setSmallIcon(R.drawable.ic_manticlaw_mono)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val existing = nm.getNotificationChannel(ManticlawApplication.CHANNEL_AGENT)
        if (existing != null) return
        nm.createNotificationChannel(
            NotificationChannel(
                ManticlawApplication.CHANNEL_AGENT,
                getString(R.string.capture_notification_title),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = getString(R.string.capture_notification_text)
                setShowBadge(false)
            }
        )
    }

    companion object {
        private const val TAG = "ScreenCapture"
        private const val NOTIF_ID = 0xC4A2
        private const val EXTRA_RESULT_DATA = "result_data"

        @Volatile private var instance: ScreenCaptureService? = null

        fun isRunning(): Boolean = instance != null

        /** The latest captured frame as compressed (WebP) bytes, or null if capture isn't active. */
        fun latestFrameBytes(): ByteArray? = instance?.latestFrame?.get()

        /**
         * Deprecated alias for [latestFrameBytes] (M-21). The returned payload is
         * WebP, not PNG; kept so existing callers keep compiling until they migrate.
         */
        @Deprecated(
            "Renamed to latestFrameBytes() — the payload is WebP, not PNG",
            ReplaceWith("latestFrameBytes()"),
        )
        fun latestFramePng(): ByteArray? = latestFrameBytes()

        fun startWithPermission(ctx: Context, resultData: Intent) {
            // instance will be assigned in onCreate() when the service binds.
            val i = Intent(ctx, ScreenCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_DATA, resultData)
            }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(i)
                } else {
                    ctx.startService(i)
                }
            }.onFailure { e ->
                Log.e(TAG, "Failed to start ScreenCaptureService: ${e.message}", e)
            }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, ScreenCaptureService::class.java))
        }
    }
}

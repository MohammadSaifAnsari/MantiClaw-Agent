package com.manticlaw.app.accessibility

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Collects performance metrics from the accessibility subsystem.
 *
 * Every accessibility operation (snapshot, tap, swipe, type, launch, back,
 * home, screenshot) is timed and counted. The metrics are aggregated into
 * a [Snapshot] exposed via [snapshot] for the diagnostics UI.
 *
 * Thread safety: all counters use [AtomicLong] for individual atomic
 * increments. The [publishSnapshot] and [reset] methods are synchronized
 * so the published [Snapshot] always reflects a consistent point-in-time
 * read of all counters — previously, concurrent increments could cause a
 * snapshot to mix values from different points in time (e.g. tapCount
 * from T1 but tapTotalMs from T2).
 */
@Singleton
class AccessibilityMetrics @Inject constructor() {

    private val lock = Any()

    private val snapshotCount = AtomicLong(0)
    private val snapshotTotalMs = AtomicLong(0)
    private val snapshotMaxMs = AtomicLong(0)

    private val tapCount = AtomicLong(0)
    private val tapSuccessCount = AtomicLong(0)
    private val tapTotalMs = AtomicLong(0)

    private val swipeCount = AtomicLong(0)
    private val swipeSuccessCount = AtomicLong(0)
    private val swipeTotalMs = AtomicLong(0)

    private val typeCount = AtomicLong(0)
    private val typeSuccessCount = AtomicLong(0)

    private val launchCount = AtomicLong(0)
    private val launchSuccessCount = AtomicLong(0)

    private val backCount = AtomicLong(0)
    private val homeCount = AtomicLong(0)

    private val screenshotCount = AtomicLong(0)
    private val screenshotTotalMs = AtomicLong(0)

    private val _lastSnapshot = MutableStateFlow(Snapshot())
    val lastSnapshot: StateFlow<Snapshot> = _lastSnapshot.asStateFlow()

    data class Snapshot(
        val snapshotCount: Long = 0,
        val snapshotAvgMs: Long = 0,
        val snapshotMaxMs: Long = 0,
        val tapCount: Long = 0,
        val tapSuccessRate: Float = 0f,
        val tapAvgMs: Long = 0,
        val swipeCount: Long = 0,
        val swipeSuccessRate: Float = 0f,
        val swipeAvgMs: Long = 0,
        val typeCount: Long = 0,
        val typeSuccessRate: Float = 0f,
        val launchCount: Long = 0,
        val launchSuccessRate: Float = 0f,
        val backCount: Long = 0,
        val homeCount: Long = 0,
        val screenshotCount: Long = 0,
        val screenshotAvgMs: Long = 0,
    )

    fun recordSnapshot(durationMs: Long) = synchronized(lock) {
        snapshotCount.incrementAndGet()
        snapshotTotalMs.addAndGet(durationMs)
        snapshotMaxMs.accumulateAndGet(durationMs) { a, b -> maxOf(a, b) }
        publishSnapshotLocked()
    }

    fun recordTap(durationMs: Long, success: Boolean) = synchronized(lock) {
        tapCount.incrementAndGet()
        if (success) tapSuccessCount.incrementAndGet()
        tapTotalMs.addAndGet(durationMs)
        publishSnapshotLocked()
    }

    fun recordSwipe(durationMs: Long, success: Boolean) = synchronized(lock) {
        swipeCount.incrementAndGet()
        if (success) swipeSuccessCount.incrementAndGet()
        swipeTotalMs.addAndGet(durationMs)
        publishSnapshotLocked()
    }

    fun recordType(success: Boolean) = synchronized(lock) {
        typeCount.incrementAndGet()
        if (success) typeSuccessCount.incrementAndGet()
        publishSnapshotLocked()
    }

    fun recordLaunch(success: Boolean) = synchronized(lock) {
        launchCount.incrementAndGet()
        if (success) launchSuccessCount.incrementAndGet()
        publishSnapshotLocked()
    }

    fun recordBack() = synchronized(lock) {
        backCount.incrementAndGet()
        publishSnapshotLocked()
    }
    fun recordHome() = synchronized(lock) {
        homeCount.incrementAndGet()
        publishSnapshotLocked()
    }

    fun recordScreenshot(durationMs: Long) = synchronized(lock) {
        screenshotCount.incrementAndGet()
        screenshotTotalMs.addAndGet(durationMs)
        publishSnapshotLocked()
    }

    /** Caller must hold [lock]. Reads all counters atomically under the lock. */
    private fun publishSnapshotLocked() {
        // Snapshot all counters once under the lock so the published values
        // are consistent — no mix of pre- and post-increment states.
        val sc = snapshotCount.get()
        val stm = snapshotTotalMs.get()
        val smm = snapshotMaxMs.get()
        val tc = tapCount.get()
        val tsc = tapSuccessCount.get()
        val ttm = tapTotalMs.get()
        val swc = swipeCount.get()
        val swsc = swipeSuccessCount.get()
        val swtm = swipeTotalMs.get()
        val tyc = typeCount.get()
        val tysc = typeSuccessCount.get()
        val lc = launchCount.get()
        val lsc = launchSuccessCount.get()
        val bc = backCount.get()
        val hc = homeCount.get()
        val ssc = screenshotCount.get()
        val sstm = screenshotTotalMs.get()

        _lastSnapshot.value = Snapshot(
            snapshotCount = sc,
            snapshotAvgMs = if (sc == 0L) 0 else stm / sc,
            snapshotMaxMs = smm,
            tapCount = tc,
            tapSuccessRate = if (tc == 0L) 0f else tsc.toFloat() / tc,
            tapAvgMs = if (tc == 0L) 0 else ttm / tc,
            swipeCount = swc,
            swipeSuccessRate = if (swc == 0L) 0f else swsc.toFloat() / swc,
            swipeAvgMs = if (swc == 0L) 0 else swtm / swc,
            typeCount = tyc,
            typeSuccessRate = if (tyc == 0L) 0f else tysc.toFloat() / tyc,
            launchCount = lc,
            launchSuccessRate = if (lc == 0L) 0f else lsc.toFloat() / lc,
            backCount = bc,
            homeCount = hc,
            screenshotCount = ssc,
            screenshotAvgMs = if (ssc == 0L) 0 else sstm / ssc,
        )
    }

    fun reset() = synchronized(lock) {
        snapshotCount.set(0)
        snapshotTotalMs.set(0)
        snapshotMaxMs.set(0)
        tapCount.set(0)
        tapSuccessCount.set(0)
        tapTotalMs.set(0)
        swipeCount.set(0)
        swipeSuccessCount.set(0)
        swipeTotalMs.set(0)
        typeCount.set(0)
        typeSuccessCount.set(0)
        launchCount.set(0)
        launchSuccessCount.set(0)
        backCount.set(0)
        homeCount.set(0)
        screenshotCount.set(0)
        screenshotTotalMs.set(0)
        _lastSnapshot.value = Snapshot()
    }
}

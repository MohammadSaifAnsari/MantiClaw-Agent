package com.manticlaw.app.core

import android.content.ComponentCallbacks2
import android.content.res.Configuration
import android.util.Log
import com.manticlaw.app.data.search.DuckDuckGoSearchClient
import com.manticlaw.app.litert.TensorCache
import com.manticlaw.app.memory.EmbeddingCache
import com.manticlaw.app.vision.BitmapPool
import com.manticlaw.app.vision.VisionCache
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Global lifecycle hook attached to Application that listens to system memory pressure
 * events and trims memory across all pools and caches.
 */
@Singleton
class GlobalMemoryTrimmer @Inject constructor(
    private val embeddingCache: EmbeddingCache,
    private val duckDuckGoSearchClient: DuckDuckGoSearchClient,
    private val tensorCache: TensorCache,
    private val visionCache: VisionCache,
) : ComponentCallbacks2 {

    companion object {
        private const val TAG = "GlobalMemoryTrimmer"
    }

    override fun onTrimMemory(level: Int) {
        Log.i(TAG, "onTrimMemory level: $level")
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            BitmapPool.globalClear()
            visionCache.clear()
            tensorCache.clearAll()
            embeddingCache.clear()
            duckDuckGoSearchClient.clearCache()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {}

    override fun onLowMemory() {
        onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }
}

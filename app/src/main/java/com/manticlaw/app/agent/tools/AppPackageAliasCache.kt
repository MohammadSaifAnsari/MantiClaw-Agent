package com.manticlaw.app.agent.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import com.manticlaw.app.guardrail.AppGuardrail
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * High-performance resolver and persistent cache for Android app launches.
 *
 * Provides:
 * 1. Pre-indexing of all installed launcher apps into memory (~0ms lookup).
 * 2. Extensive built-in known map (social, media, productivity, delivery, OEM camera/gallery).
 * 3. Deep-link URI scheme fallback for instant launches.
 * 4. Typo-tolerant Levenshtein fuzzy matching.
 * 5. Guardrail protection against restricted finance/health applications.
 * 6. Disk persistence to `filesDir/app_package_cache.json`.
 */
object AppPackageAliasCache {

    private const val TAG = "AppPackageAliasCache"
    private const val CACHE_FILE_NAME = "app_package_cache.json"

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = false
    }
    private val memoryCache = ConcurrentHashMap<String, String>()
    private val installedAppsCache = ConcurrentHashMap<String, String>()

    @Volatile private var isInitialized = false

    val knownMap: Map<String, String> = mapOf(
        // Social / messaging
        "whatsapp" to "com.whatsapp",
        "whatsapp business" to "com.whatsapp.w4b",
        "instagram" to "com.instagram.android",
        "instagram lite" to "com.instagram.lite",
        "facebook" to "com.facebook.katana",
        "facebook lite" to "com.facebook.lite",
        "messenger" to "com.facebook.orca",
        "messenger lite" to "com.facebook.mlite",
        "twitter" to "com.twitter.android",
        "x" to "com.twitter.android",
        "telegram" to "org.telegram.messenger",
        "telegram x" to "org.thunderdog.challegram",
        "snapchat" to "com.snapchat.android",
        "tiktok" to "com.zhiliaoapp.musically",
        "tiktok lite" to "com.zhiliaoapp.musically.go",
        "linkedin" to "com.linkedin.android",
        "pinterest" to "com.pinterest",
        "reddit" to "com.reddit.frontpage",
        "discord" to "com.discord",
        "signal" to "org.thoughtcrime.securesms",
        "viber" to "com.viber.voip",
        "line" to "jp.naver.line.android",
        "wechat" to "com.tencent.mm",
        "threads" to "com.instagram.barcelona",
        "mastodon" to "org.joinmastodon.android",

        // Media / entertainment
        "youtube" to "com.google.android.youtube",
        "youtube music" to "com.google.android.apps.youtube.music",
        "youtube kids" to "com.google.android.apps.youtube.kids",
        "spotify" to "com.spotify.music",
        "netflix" to "com.netflix.mediaclient",
        "prime video" to "com.amazon.avod.thirdpartyclient",
        "amazon prime" to "com.amazon.avod.thirdpartyclient",
        "disney plus" to "com.disney.disneyplus",
        "disney+" to "com.disney.disneyplus",
        "hotstar" to "in.startv.hotstar",
        "jio cinema" to "com.jio.media.ondemand",
        "jiocinema" to "com.jio.media.ondemand",
        "hbo max" to "com.hbo.hbonow",
        "max" to "com.hbo.hbonow",
        "twitch" to "tv.twitch.android.app",
        "soundcloud" to "com.soundcloud.android",

        // Google / productivity
        "chrome" to "com.android.chrome",
        "google chrome" to "com.android.chrome",
        "browser" to "com.android.chrome",
        "firefox" to "org.mozilla.firefox",
        "brave" to "com.brave.browser",
        "edge" to "com.microsoft.emmx",
        "samsung internet" to "com.sec.android.app.sbrowser",
        "gmail" to "com.google.android.gm",
        "maps" to "com.google.android.apps.maps",
        "google maps" to "com.google.android.apps.maps",
        "drive" to "com.google.android.apps.docs",
        "google drive" to "com.google.android.apps.docs",
        "google docs" to "com.google.android.apps.docs.editors.docs",
        "google sheets" to "com.google.android.apps.docs.editors.sheets",
        "google slides" to "com.google.android.apps.docs.editors.slides",
        "google meet" to "com.google.android.apps.meetings",
        "meet" to "com.google.android.apps.meetings",
        "zoom" to "us.zoom.videomeetings",
        "teams" to "com.microsoft.teams",
        "microsoft teams" to "com.microsoft.teams",
        "slack" to "com.Slack",
        "keep" to "com.google.android.keep",
        "google keep" to "com.google.android.keep",
        "translate" to "com.google.android.apps.translate",
        "google translate" to "com.google.android.apps.translate",
        "calendar" to "com.google.android.calendar",
        "google calendar" to "com.google.android.calendar",

        // Shopping / delivery / rides
        "amazon" to "com.amazon.mShop.android.shopping",
        "flipkart" to "com.flipkart.android",
        "ebay" to "com.ebay.mobile",
        "uber" to "com.ubercab",
        "uber eats" to "com.ubercab.eats",
        "ola" to "com.olacabs.customer",
        "rapido" to "com.rapido.passenger",
        "lyft" to "me.lyft.android",
        "doordash" to "com.doordash.driverapp",
        "zomato" to "com.application.zomato",
        "swiggy" to "in.swiggy.android",
        "blinkit" to "com.grofers.customerapp",
        "zepto" to "com.zeptonow.android",
        "instamart" to "in.swiggy.android",

        // System / utilities
        "settings" to "com.android.settings",
        "calculator" to "com.google.android.calculator",
        "clock" to "com.google.android.deskclock",
        "photos" to "com.google.android.apps.photos",
        "gallery" to "com.google.android.apps.photos",
        "files" to "com.google.android.apps.nbu.files",
        "google files" to "com.google.android.apps.nbu.files",
        "play store" to "com.android.vending",
        "google play" to "com.android.vending",
        "contacts" to "com.google.android.contacts",
        "phone" to "com.google.android.dialer",
        "dialer" to "com.google.android.dialer",
        "messages" to "com.google.android.apps.messaging",
        "camera" to "com.android.camera",
        "google camera" to "com.google.android.GoogleCamera",
        "gcam" to "com.google.android.GoogleCamera",
    )

    val deepLinkUriMap: Map<String, String> = mapOf(
        "instagram" to "instagram://",
        "instagram lite" to "instagram://",
        "facebook" to "fb://",
        "facebook lite" to "fb://",
        "messenger" to "fb-messenger://",
        "twitter" to "twitter://",
        "x" to "twitter://",
        "whatsapp" to "whatsapp://",
        "telegram" to "tg://",
        "snapchat" to "snapchat://",
        "tiktok" to "snssdk1180://",
        "linkedin" to "linkedin://",
        "pinterest" to "pinterest://",
        "reddit" to "reddit://",
        "discord" to "discord://",
        "signal" to "sgnl://",
        "youtube" to "vnd.youtube://",
        "spotify" to "spotify://",
        "netflix" to "nflx://",
        "twitch" to "twitch://",
        "chrome" to "googlechrome://",
        "gmail" to "googlegmail://",
        "maps" to "geo://",
        "amazon" to "amazon://",
        "uber" to "uber://",
        "zoom" to "zoomus://",
        "teams" to "msteams://",
        "slack" to "slack://",
    )

    private val cameraPackages = listOf(
        "com.android.camera",
        "com.google.android.GoogleCamera",
        "com.sec.android.app.camera",
        "com.miui.camera",
        "com.xiaomi.camera",
        "org.lineageos.camera",
        "com.android.camera2",
        "com.oppo.camera",
        "com.coloros.camera",
        "com.realme.camera",
        "com.oneplus.camera",
        "com.oplus.camera",
        "com.vivo.camera",
        "com.bbk.camera",
        "com.huawei.camera",
        "com.hihonor.camera",
        "com.motorola.cameraone",
        "com.motorola.camera2",
        "com.motorola.camera3",
        "com.sonyericsson.android.camera",
        "com.asus.camera",
        "com.nothing.camera",
        "com.lge.camera",
        "com.htc.camera",
        "com.lenovo.camera",
        "net.sourceforge.opencamera",
        "org.codeaurora.snapcam",
        "com.google.android.apps.cameralite",
    )

    private val galleryPackages = listOf(
        "com.google.android.apps.photos",
        "com.miui.gallery",
        "com.sec.android.gallery3d",
        "com.coloros.gallery3d",
        "com.oppo.gallery3d",
        "com.vivo.gallery",
        "com.oneplus.gallery",
        "com.huawei.photos",
        "com.motorola.genie",
        "com.android.gallery3d",
    )

    private val calculatorPackages = listOf(
        "com.google.android.calculator",
        "com.miui.calculator",
        "com.sec.android.app.popupcalculator",
        "com.coloros.calculator",
        "com.oppo.calculator",
        "com.vivo.calculator",
        "com.oneplus.calculator",
        "com.huawei.calculator",
        "com.android.calculator2",
    )

    private val clockPackages = listOf(
        "com.google.android.deskclock",
        "com.android.deskclock",
        "com.sec.android.app.clockpackage",
        "com.coloros.alarmclock",
        "com.oppo.alarmclock",
        "com.vivo.alarmclock",
        "com.oneplus.deskclock",
        "com.huawei.deskclock",
    )

    private val amazonPackages = listOf(
        "com.amazon.mShop.android.shopping",
        "in.amazon.mShop.android.shopping",
        "com.amazon.windowshop",
        "com.amazon.venezia"
    )

    private val flipkartPackages = listOf(
        "com.flipkart.android"
    )

    /**
     * Initialize cache and pre-index installed launcher applications.
     */
    fun init(context: Context) {
        if (isInitialized) return
        synchronized(this) {
            if (isInitialized) return
            try {
                val file = File(context.filesDir, CACHE_FILE_NAME)
                if (file.exists()) {
                    val text = file.readText()
                    if (text.isNotBlank()) {
                        val loaded: Map<String, String> = json.decodeFromString(text)
                        memoryCache.putAll(loaded)
                    }
                }
                scanInstalledApps(context)
                isInitialized = true
            } catch (e: Exception) {
                Log.w(TAG, "Failed to load package alias cache: ${e.message}")
            }
        }
    }

    /**
     * Scan installed launcher activities via PackageManager and populate in-memory lookup.
     */
    fun scanInstalledApps(context: Context) {
        runCatching {
            val pm = context.packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolveInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
            for (info in resolveInfos) {
                val pkgName = info.activityInfo?.packageName ?: continue
                val rawLabel = runCatching { info.loadLabel(pm).toString().trim() }.getOrNull() ?: continue
                val label = rawLabel.lowercase()
                installedAppsCache[label] = pkgName
                installedAppsCache[pkgName.lowercase()] = pkgName

                // Generate common prefixes/suffixes
                if (label.startsWith("google ") && label.length > 7) {
                    installedAppsCache[label.removePrefix("google ").trim()] = pkgName
                }
                if (label.startsWith("mi ") && label.length > 3) {
                    installedAppsCache[label.removePrefix("mi ").trim()] = pkgName
                }
                if (label.endsWith(" app") && label.length > 4) {
                    installedAppsCache[label.removeSuffix(" app").trim()] = pkgName
                }
            }
            Log.d(TAG, "Indexed ${installedAppsCache.size} installed app names.")
        }.onFailure {
            Log.w(TAG, "scanInstalledApps failed: ${it.message}")
        }
    }

    /**
     * Look up a package name by app label. Supports exact & fuzzy Levenshtein distance matching.
     */
    fun get(context: Context, appLabel: String): String? {
        init(context)
        val key = appLabel.trim().lowercase()
        if (key.isBlank()) return null

        // 1. Direct match in persistent memory cache
        memoryCache[key]?.let { return it }

        // 2. Direct match in scanned installed apps
        installedAppsCache[key]?.let { return it }

        // 3. Known map lookup
        knownMap[key]?.let { return it }

        // 4. Substring search in installed apps. Gated on key.length >= 3: a 1-2
        // char query (e.g. "x", "go") previously matched the FIRST installed
        // app whose label merely CONTAINED that substring — launching a random
        // app for a near-empty query. Short queries still resolve via the
        // exact-match steps above (knownMap has "x" -> Twitter).
        if (key.length >= 3) {
            val subMatch = installedAppsCache.entries.firstOrNull { (k, _) ->
                k.contains(key) || key.contains(k)
            }?.value
            if (subMatch != null) return subMatch
        }

        // 5. Fuzzy match (Levenshtein distance <= 2 for queries >= 4 chars)
        if (key.length >= 4) {
            val allKeys = memoryCache.keys + installedAppsCache.keys + knownMap.keys
            val bestMatch = allKeys.minByOrNull { levenshteinDistance(key, it) }
            if (bestMatch != null && levenshteinDistance(key, bestMatch) <= 2) {
                val matchedPkg = memoryCache[bestMatch] ?: installedAppsCache[bestMatch] ?: knownMap[bestMatch]
                if (matchedPkg != null) {
                    Log.i(TAG, "Fuzzy match: '$appLabel' resolved to '$bestMatch' ($matchedPkg)")
                    return matchedPkg
                }
            }
        }

        return null
    }

    /**
     * Resolve an executable Intent for launching the specified app name or package.
     */
    fun resolveAppIntent(context: Context, appNameOrPackage: String): Pair<Intent, String>? {
        init(context)
        val cleaned = appNameOrPackage.trim().trim('"', '\'').lowercase()
        if (cleaned.isBlank()) return null

        // GUARDRAIL: Block finance and health-related app launches
        if (AppGuardrail.isBlocked(cleaned)) {
            Log.w(TAG, "resolveAppIntent('$appNameOrPackage') BLOCKED by AppGuardrail.")
            AppGuardrail.notifyBlockedAndLog(context, appNameOrPackage, "Launch App")
            return null
        }

        val pm = context.packageManager

        // 1. Try if direct package name provided
        if (cleaned.contains('.')) {
            val intent = pm.getLaunchIntentForPackage(cleaned)
            if (intent != null) return Pair(intent, cleaned)
        }

        // 2. Check cached/mapped package name
        val resolvedPkg = get(context, cleaned)
        if (resolvedPkg != null) {
            val intent = pm.getLaunchIntentForPackage(resolvedPkg)
            if (intent != null) {
                put(context, cleaned, resolvedPkg)
                return Pair(intent, resolvedPkg)
            }
        }

        // 3. OEM Fallback lists for common system tools
        val fallbackList = when {
            cleaned == "camera" || cleaned.contains("camera") -> cameraPackages
            cleaned == "gallery" || cleaned == "photos" || cleaned.contains("photo") -> galleryPackages
            cleaned == "calculator" || cleaned.contains("calculator") -> calculatorPackages
            cleaned == "clock" || cleaned == "alarm" || cleaned.contains("clock") -> clockPackages
            cleaned == "amazon" || cleaned.contains("amazon") -> amazonPackages
            cleaned == "flipkart" || cleaned.contains("flipkart") -> flipkartPackages
            else -> emptyList()
        }

        for (pkg in fallbackList) {
            val intent = pm.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                put(context, cleaned, pkg)
                return Pair(intent, pkg)
            }
        }

        // 4. Special cases for Settings
        if (cleaned == "settings" || cleaned == "system settings") {
            val intent = pm.getLaunchIntentForPackage("com.android.settings")
                ?: Intent(android.provider.Settings.ACTION_SETTINGS)
            return Pair(intent, "com.android.settings")
        }

        // 5. Deep-link URI scheme fallback
        val deepLinkUri = deepLinkUriMap[cleaned]
        if (deepLinkUri != null) {
            val deepLinkIntent = Intent(Intent.ACTION_VIEW, Uri.parse(deepLinkUri)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            if (deepLinkIntent.resolveActivity(pm) != null) {
                return Pair(deepLinkIntent, cleaned)
            }
        }

        return null
    }

    /**
     * Launch an app by package name or common app name.
     * Returns true if the app was successfully launched.
     */
    fun launchApp(context: Context, appNameOrPackage: String): Boolean {
        return try {
            val resolved = resolveAppIntent(context, appNameOrPackage)
            if (resolved == null) {
                Log.w(TAG, "launchApp('$appNameOrPackage') failed: no launch intent or deep link found.")
                return false
            }
            val (intent, pkg) = resolved
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            put(context, appNameOrPackage.trim().lowercase(), pkg)
            Log.i(TAG, "launchApp('$appNameOrPackage') launched successfully (pkg='$pkg').")
            true
        } catch (e: Exception) {
            Log.w(TAG, "launchApp('$appNameOrPackage') failed with exception: ${e.message}")
            false
        }
    }

    /**
     * Store a verified app label -> package mapping and persist to disk.
     */
    fun put(context: Context, appLabel: String, packageName: String) {
        init(context)
        val key = appLabel.trim().lowercase()
        val pkg = packageName.trim()
        if (key.isBlank() || pkg.isBlank()) return

        if (memoryCache[key] == pkg) return

        memoryCache[key] = pkg
        persist(context)
    }

    private fun levenshteinDistance(s1: String, s2: String): Int {
        val dp = IntArray(s2.length + 1) { it }
        for (i in 1..s1.length) {
            var prev = i - 1
            dp[0] = i
            for (j in 1..s2.length) {
                val temp = dp[j]
                val cost = if (s1[i - 1] == s2[j - 1]) 0 else 1
                dp[j] = minOf(dp[j] + 1, dp[j - 1] + 1, prev + cost)
                prev = temp
            }
        }
        return dp[s2.length]
    }

    private val persistLock = Any()

    // Dedicated daemon thread: put() is called from the agent's Default
    // dispatcher, and the synchronized disk write must not stall it.
    private val persistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "ManticlawPkgAliasPersist").apply { isDaemon = true }
    }

    private fun persist(context: Context) {
        persistExecutor.execute {
            synchronized(persistLock) {
                try {
                    val file = File(context.filesDir, CACHE_FILE_NAME)
                    val tmp = File(context.filesDir, "${CACHE_FILE_NAME}_${java.util.UUID.randomUUID()}.tmp")
                    val data = memoryCache.toMap()
                    val text = json.encodeToString(data)
                    tmp.writeText(text)
                    if (!tmp.renameTo(file)) {
                        // renameTo(2) overwrites atomically on Android, so this
                        // fallback is nearly dead code — but if it ever fires,
                        // delete-then-rename avoids the non-atomic truncate+write
                        // that could corrupt the cache on a mid-write crash.
                        file.delete()
                        if (!tmp.renameTo(file)) {
                            file.writeText(text)
                        }
                        tmp.delete()
                    }
                    Log.d(TAG, "Persisted ${data.size} package aliases to disk.")
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to persist package alias cache: ${e.message}")
                }
            }
        }
    }
}

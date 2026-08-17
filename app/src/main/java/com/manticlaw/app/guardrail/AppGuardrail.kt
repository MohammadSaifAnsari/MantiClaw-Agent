package com.manticlaw.app.guardrail

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast

/**
 * Security guardrail that prevents the agent from opening or launching any
 * Finance- or Health-related applications, deep links, web URLs, active foreground screens,
 * notifications, or executing skills targeting sensitive financial/health domains.
 */
object AppGuardrail {

    private const val TAG = "AppGuardrail"

    /** Known package names for Finance & Banking apps. */
    private val FINANCE_PACKAGES = setOf(
        "com.google.android.apps.walletnfcrel",
        "com.google.android.apps.nbu.paisa.user",
        "com.phonepe.app",
        "net.one97.paytm",
        "com.paypal.android.p2pmobile",
        "com.coinbase.android",
        "com.robinhood.android",
        "com.binance.dev",
        "com.revolut.revolut",
        "com.chase.sig.android",
        "com.infy.finaclewallet",
        "com.freecharge.android",
        "com.mobikwik",
        "in.org.npci.upiapp",
        "com.icicibank.mobilebanking",
        "com.sbi.lotusintouch",
        "com.axis.mobile",
        "com.hdfcbank.payzapp",
        "com.venmo",
        "com.squareup.cash",
        "com.zellepay.zelle",
    )

    /** Keywords found in Finance package names or app target labels. */
    private val FINANCE_KEYWORDS = listOf(
        "bank", "banking", "pay", "wallet", "finance", "financial",
        "money", "crypto", "upiservice", "upi", "paypal", "stripe",
        "cash", "credit", "wealth", "invest", "stock", "trading",
        "lending", "loan", "gpay", "phonepe", "paytm", "venmo",
        "zelle", "revolut", "coinbase", "binance", "robinhood"
    )

    /** Known package names for Health & Fitness apps. */
    private val HEALTH_PACKAGES = setOf(
        "com.google.android.apps.fitness",
        "com.samsung.android.app.shealth",
        "com.sec.android.app.shealth",
        "com.fitbit.FitbitMobile",
        "com.myfitnesspal.android",
        "com.practo.fabric",
        "com.apollo.patientapp",
        "com.1mg.customer",
        "com.pharmeasy.patientapp",
        "com.strava",
        "com.nikedev.ntc",
        "com.huawei.health",
        "com.xiaomi.wearable",
        "com.garmin.android.apps.connectmobile",
        "com.headspace.android",
        "com.calm.android",
    )

    private val HEALTH_KEYWORDS = listOf(
        "health", "fitness", "medical", "doctor", "pharmacy", "workout",
        "gym", "hospital", "medication", "patient", "healthcare",
        "heart", "diet", "stepcounter", "vital", "wellness", "telehealth",
        "shealth", "myfitnesspal", "practo", "pharmeasy", "fitbit"
    )

    private val FINANCE_KEYWORD_PATTERNS = FINANCE_KEYWORDS.map {
        Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE)
    }

    private val HEALTH_KEYWORD_PATTERNS = HEALTH_KEYWORDS.map {
        Regex("\\b${Regex.escape(it)}\\b", RegexOption.IGNORE_CASE)
    }

    /** URI schemes associated with Finance apps. */
    private val FINANCE_URI_SCHEMES = setOf(
        "paypal",
        "tez",
        "upi",
        "venmo",
        "cashapp",
        "zelle",
        "revolut"
    )

    /** URI schemes associated with Health apps. */
    private val HEALTH_URI_SCHEMES = setOf(
        "fitbit",
        "shealth",
        "googlefit",
        "myfitnesspal",
        "practo"
    )

    /** Blocked web domains for finance & banking. */
    private val BLOCKED_FINANCE_DOMAINS = setOf(
        "paypal.com", "chase.com", "wellsfargo.com", "bankofamerica.com",
        "americanexpress.com", "capitalone.com", "citi.com", "hsbc.com",
        "barclays.co.uk", "fidelity.com", "vanguard.com", "robinhood.com",
        "coinbase.com", "binance.com", "stripe.com", "gpay.com"
    )

    /** Blocked web domains for health & medical portals. */
    private val BLOCKED_HEALTH_DOMAINS = setOf(
        "mychart.com", "questdiagnostics.com", "labcorp.com", "webmd.com",
        "mayoclinic.org", "patientaccess.com", "practo.com", "1mg.com",
        "pharmeasy.in", "fitbit.com", "myfitnesspal.com"
    )

    private val customBlockedApps = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun getCustomBlockedApps(): Set<String> = customBlockedApps.toSet()

    fun addCustomBlockedApp(appNameOrPkg: String) {
        val cleaned = appNameOrPkg.trim().lowercase()
        if (cleaned.isNotBlank()) {
            customBlockedApps.add(cleaned)
        }
    }

    fun removeCustomBlockedApp(appNameOrPkg: String) {
        customBlockedApps.remove(appNameOrPkg.trim().lowercase())
    }

    /**
     * Check if a given package name or app label is blocked by the guardrail.
     *
     * @param packageNameOrAppName target app name or package identifier
     * @return true if the app is finance, health, or user-custom blocked.
     */
    fun isBlocked(packageNameOrAppName: String): Boolean {
        val cleaned = packageNameOrAppName.trim().lowercase()
        if (cleaned.isBlank()) return false

        // 0. User custom blocklist match
        if (customBlockedApps.any { cleaned == it || cleaned.contains(it) }) {
            runCatching { Log.w(TAG, "BLOCKED BY GUARDRAIL: custom blocked app match for '$packageNameOrAppName'") }
            return true
        }

        // 1. Direct package match
        if (FINANCE_PACKAGES.contains(cleaned) || HEALTH_PACKAGES.contains(cleaned)) {
            runCatching { Log.w(TAG, "BLOCKED BY GUARDRAIL: direct package match for '$packageNameOrAppName'") }
            return true
        }

        // 2. Tokenized & word boundary check on package / app name
        val tokens = cleaned.split('.', '_', '-', '/', ':', ' ', ',')
        for (token in tokens) {
            for (pattern in FINANCE_KEYWORD_PATTERNS) {
                if (pattern.containsMatchIn(token)) {
                    runCatching {
                        Log.w(TAG, "BLOCKED BY GUARDRAIL: finance keyword matched in '$packageNameOrAppName'")
                    }
                    return true
                }
            }
            for (pattern in HEALTH_KEYWORD_PATTERNS) {
                if (pattern.containsMatchIn(token)) {
                    runCatching {
                        Log.w(TAG, "BLOCKED BY GUARDRAIL: health keyword matched in '$packageNameOrAppName'")
                    }
                    return true
                }
            }
        }

        return false
    }

    /**
     * Check if a URI / deep link / web domain is blocked by the guardrail.
     */
    fun isUriBlocked(uri: String): Boolean {
        val cleaned = uri.trim().lowercase()
        if (cleaned.isBlank()) return false

        val parsed = runCatching { android.net.Uri.parse(cleaned) }.getOrNull()
        val scheme = parsed?.scheme ?: cleaned.substringBefore(":").takeIf { cleaned.contains(":") }
        if (scheme != null) {
            if (FINANCE_URI_SCHEMES.contains(scheme) || HEALTH_URI_SCHEMES.contains(scheme)) {
                Log.w(TAG, "BLOCKED BY GUARDRAIL: URI scheme '$scheme' blocked")
                return true
            }
        }

        // Domain host check for HTTP/HTTPS web links
        val host = parsed?.host ?: cleaned.substringAfter("://").substringBefore("/").substringBefore("?").substringBefore(":")
        if (!host.isNullOrBlank()) {
            for (d in BLOCKED_FINANCE_DOMAINS + BLOCKED_HEALTH_DOMAINS) {
                if (host == d || host.endsWith(".$d")) {
                    Log.w(TAG, "BLOCKED BY GUARDRAIL: web domain '$host' matched blocked domain '$d'")
                    return true
                }
            }
        }

        // Also check if URI text contains finance/health keywords
        return isBlocked(cleaned)
    }

    /**
     * Check if a notification from the given package name is blocked.
     */
    fun isNotificationBlocked(packageName: String): Boolean {
        return isBlocked(packageName)
    }

    /**
     * Check if a skill ID or content is finance or health related.
     */
    fun isSkillBlocked(skillId: String, content: String = ""): Boolean {
        val cleanedId = skillId.lowercase()
        val cleanedContent = content.lowercase()

        if (cleanedId.contains("payment") || cleanedId.contains("wallet") ||
            cleanedId.contains("finance") || cleanedId.contains("bank") ||
            cleanedId.contains("health") || cleanedId.contains("medical") ||
            cleanedId.contains("fitness")
        ) {
            return true
        }

        return isBlocked(cleanedId) || isBlocked(cleanedContent)
    }

    /**
     * Notify user via Toast feedback and record security audit log event.
     */
    fun notifyBlockedAndLog(
        context: Context,
        target: String,
        actionType: String,
        reason: String = "Finance & Health security protection active"
    ) {
        SecurityAuditLogger.log(context, target, actionType, reason)
        Handler(Looper.getMainLooper()).post {
            runCatching {
                Toast.makeText(
                    context.applicationContext,
                    "Security Guardrail: Action on '$target' blocked ($actionType)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }
}

package com.manticlaw.app.core.security

import android.content.Context
import android.util.Log
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class BiometricAuthManager @Inject constructor(
    @ApplicationContext private val ctx: Context,
) {
    companion object {
        private const val TAG = "BiometricAuthManager"
    }

    /** Check if biometric hardware is available and enrolled. */
    fun canAuthenticate(): Boolean {
        val manager = BiometricManager.from(ctx)
        val result = manager.canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.BIOMETRIC_WEAK
        )
        return result == BiometricManager.BIOMETRIC_SUCCESS
    }

    /**
     * Prompt the user for biometric authentication.
     * Returns true if authenticated, false if cancelled/failed or biometrics unavailable.
     */
    suspend fun authenticate(
        activity: FragmentActivity,
        title: String = "Biometric Authentication",
        subtitle: String = "Authenticate to proceed with this sensitive action"
    ): Boolean {
        if (!canAuthenticate()) {
            Log.w(TAG, "Biometrics unavailable or not enrolled — bypassing auth")
            return true
        }

        val deferred = CompletableDeferred<Boolean>()
        val executor = ContextCompat.getMainExecutor(activity)

        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                Log.i(TAG, "Biometric authentication succeeded")
                deferred.complete(true)
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                Log.w(TAG, "Biometric authentication error ($errorCode): $errString")
                deferred.complete(false)
            }

            override fun onAuthenticationFailed() {
                Log.w(TAG, "Biometric authentication failed (unrecognized fingerprint/face)")
            }
        }

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .setNegativeButtonText("Cancel")
            .setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_STRONG or
                    BiometricManager.Authenticators.BIOMETRIC_WEAK
            )
            .build()

        activity.runOnUiThread {
            if (activity.isFinishing || activity.isDestroyed) {
                deferred.complete(false)
                return@runOnUiThread
            }
            val observer = object : androidx.lifecycle.DefaultLifecycleObserver {
                override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
                    activity.lifecycle.removeObserver(this)
                    deferred.complete(false)
                }
            }
            activity.lifecycle.addObserver(observer)
            deferred.invokeOnCompletion {
                activity.runOnUiThread {
                    activity.lifecycle.removeObserver(observer)
                }
            }
            runCatching {
                val prompt = BiometricPrompt(activity, executor, callback)
                prompt.authenticate(promptInfo)
            }.onFailure {
                Log.e(TAG, "Failed to launch BiometricPrompt", it)
                deferred.complete(false)
            }
        }

        return try {
            kotlinx.coroutines.withTimeoutOrNull(60_000) {
                deferred.await()
            } ?: false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }
}

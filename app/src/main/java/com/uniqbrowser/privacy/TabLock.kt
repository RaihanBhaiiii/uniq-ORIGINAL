package com.uniqbrowser.privacy

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.widget.Toast
import org.json.JSONArray

/**
 * Biometric lock for individual tabs (v1.4, workstream B).
 *
 * Locked tabs are identified by URL (the tab's current URL) in a persisted
 * set in SharedPreferences ("uniq14_tab_lock"). When the user opens a locked
 * tab, the caller prompts with [promptUnlock]; only on success is the tab's
 * content shown.
 *
 * Auth uses the framework [BiometricPrompt] on API 28+ (no biometric
 * library — per the approved-dependency list). On API 28–29 the prompt has
 * no device-credential fallback, so when no biometric is enrolled — or on
 * any API where BiometricPrompt is unavailable — this falls back to the
 * system device-credential screen via [KeyguardManager] exactly like the
 * existing AppLock.requestUnlock. Below API 28 only the KeyguardManager
 * fallback is used.
 *
 * Wiring (see INTEGRATION_B.md): mark a tab locked from the tab switcher /
 * tab menu with [setLocked]; in the tab-switch path, call [isLocked] for
 * the target tab's URL and [promptUnlock] before rendering it; new request
 * codes go in the companion (REQ_TAB_UNLOCK = 47 — the next free code after
 * REQ_UNLOCK = 46). The KeyguardManager fallback needs an onActivityResult
 * branch; the BiometricPrompt path reports through [promptUnlock]'s
 * callbacks and needs no request code.
 */
object TabLock {

    const val PREFS_NAME = "uniq14_tab_lock"
    const val KEY_LOCKED_URLS = "uniq14_tab_locked_urls_json"

    /** Request code for the KeyguardManager fallback (next free after 46). */
    const val REQ_TAB_UNLOCK = 47

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** URLs (exact tab URLs) currently locked. */
    fun lockedUrls(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_LOCKED_URLS, null) ?: return emptySet()
        return try {
            val array = JSONArray(raw)
            val out = mutableSetOf<String>()
            for (i in 0 until array.length()) {
                val url = array.optString(i).trim()
                if (url.isNotBlank()) out.add(url)
            }
            out
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun isLocked(context: Context, url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return lockedUrls(context).contains(url)
    }

    /** Locks ([locked] = true) or unlocks the tab at [url]. */
    fun setLocked(context: Context, url: String, locked: Boolean): Boolean {
        if (url.isBlank()) return false
        val current = lockedUrls(context).toMutableSet()
        val changed = if (locked) current.add(url) else current.remove(url)
        if (!changed) return false
        val array = JSONArray()
        current.sorted().forEach { array.put(it) }
        prefs(context).edit().putString(KEY_LOCKED_URLS, array.toString()).apply()
        return true
    }

    /**
     * Prompts the user to unlock the tab at [url].
     *
     * - API 28+ with biometrics enrolled: framework BiometricPrompt;
     *   [onUnlocked] / [onDenied] fire from its callbacks.
     * - Otherwise (no biometric enrolled, or API < 28): the KeyguardManager
     *   device-credential screen via startActivityForResult with
     *   [REQ_TAB_UNLOCK]; this returns true and the caller must handle the
     *   result in onActivityResult (RESULT_OK = unlocked). Returns false
     *   only when no unlock method is available at all (no screen lock),
     *   in which case [onDenied] fires immediately.
     *
     * [onUnlocked] is also invoked immediately when [url] is not locked, so
     * callers can use one code path for locked and unlocked tabs.
     */
    @JvmStatic
    fun promptUnlock(
        activity: Activity,
        url: String,
        onUnlocked: () -> Unit,
        onDenied: () -> Unit
    ): Boolean {
        if (!isLocked(activity, url)) {
            onUnlocked()
            return true
        }
        if (Build.VERSION.SDK_INT >= 28 && hasBiometricEnrolled(activity)) {
            showBiometricPrompt(activity, onUnlocked, onDenied)
            return true
        }
        return requestDeviceCredential(activity, onDenied)
    }

    private fun hasBiometricEnrolled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        return try {
            val manager = context.getSystemService(Context.BIOMETRIC_SERVICE)
                as? android.hardware.biometrics.BiometricManager
            manager?.canAuthenticate() ==
                android.hardware.biometrics.BiometricManager.BIOMETRIC_SUCCESS
        } catch (_: Throwable) {
            false
        }
    }

    private fun showBiometricPrompt(
        activity: Activity,
        onUnlocked: () -> Unit,
        onDenied: () -> Unit
    ) {
        if (Build.VERSION.SDK_INT < 28) {
            onDenied()
            return
        }
        val cancellation = CancellationSignal()
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                onUnlocked()
            }

            override fun onAuthenticationFailed() {
                // A single bad read is not a denial; the prompt stays up.
            }

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                if (errorCode == BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ||
                    errorCode == BiometricPrompt.BIOMETRIC_ERROR_CANCELED
                ) {
                    onDenied()
                } else {
                    // e.g. lockout: fall back to the device credential screen.
                    if (!requestDeviceCredential(activity, onDenied)) onDenied()
                }
            }
        }
        try {
            val prompt = BiometricPrompt.Builder(activity)
                .setTitle("Unlock tab")
                .setSubtitle("Confirm it is you to open this locked tab")
                .setNegativeButton(
                    "Cancel",
                    activity.mainExecutor,
                    { _, _ -> onDenied() }
                )
                .build()
            // BIOMETRIC_WEAK is the API 28+ constant set; strong vs weak is
            // decided by the enrolled biometric, not by us.
            prompt.authenticate(cancellation, activity.mainExecutor, callback)
        } catch (_: Throwable) {
            if (!requestDeviceCredential(activity, onDenied)) onDenied()
        }
    }

    /**
     * Device-credential fallback (same screen AppLock uses). Starts the
     * system confirm screen with [REQ_TAB_UNLOCK]; returns false when the
     * device has no screen lock, in which case [onDenied] fires at once.
     */
    fun requestDeviceCredential(activity: Activity, onDenied: () -> Unit): Boolean {
        val manager = activity.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            ?: run {
                onDenied()
                return false
            }
        val secure = if (Build.VERSION.SDK_INT >= 23) manager.isDeviceSecure
        else @Suppress("DEPRECATION") manager.isKeyguardSecure
        if (!secure) {
            Toast.makeText(
                activity,
                "Set a screen lock (PIN, pattern, password or fingerprint) first",
                Toast.LENGTH_LONG
            ).show()
            onDenied()
            return false
        }
        val intent = try {
            manager.createConfirmDeviceCredentialIntent(
                "Unlock tab",
                "Confirm it is you to open this locked tab"
            )
        } catch (_: Throwable) {
            null
        } ?: run {
            onDenied()
            return false
        }
        return try {
            activity.startActivityForResult(intent, REQ_TAB_UNLOCK)
            true
        } catch (_: Throwable) {
            onDenied()
            false
        }
    }
}

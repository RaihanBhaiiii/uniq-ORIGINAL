package com.uniqbrowser

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast

/**
 * Device-credential gate used by the app lock, the saved-password lock and locked
 * profiles. It deliberately uses the system "confirm it's you" screen instead of a custom
 * prompt: that screen accepts the enrolled fingerprint (or face) and falls back to the
 * device PIN, pattern or password, and it needs no extra dependency.
 */
object AppLock {
    const val KEY_APP_LOCK = "app_lock_enabled"
    const val KEY_LOCK_PASSWORDS = "app_lock_passwords"
    const val KEY_LOCKED_PROFILES = "app_lock_profiles"
    const val KEY_UNLOCKED_PROFILE = "app_lock_unlocked_profile"

    fun keyguard(context: Context): KeyguardManager? =
        context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager

    fun isDeviceSecure(context: Context): Boolean {
        val manager = keyguard(context) ?: return false
        return if (Build.VERSION.SDK_INT >= 23) manager.isDeviceSecure
        else @Suppress("DEPRECATION") manager.isKeyguardSecure
    }

    /** Shows the system unlock screen. Returns false when the device has no screen lock. */
    fun requestUnlock(activity: Activity, requestCode: Int, subtitle: String? = null): Boolean {
        if (!isDeviceSecure(activity)) {
            Toast.makeText(
                activity,
                "Set a screen lock (PIN, pattern, password or fingerprint) first",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        val manager = keyguard(activity) ?: return false
        val intent: Intent? = try {
            manager.createConfirmDeviceCredentialIntent(
                "Unlock Uniq",
                subtitle ?: "Confirm it is you to continue"
            )
        } catch (_: Throwable) {
            null
        }
        if (intent == null) {
            Toast.makeText(activity, "The device unlock screen is unavailable", Toast.LENGTH_LONG).show()
            return false
        }
        return try {
            activity.startActivityForResult(intent, requestCode)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private const val PREFS = "uniq_app_lock"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun lockedProfiles(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_LOCKED_PROFILES, null) ?: return emptySet()
        return try {
            val array = org.json.JSONArray(raw)
            val result = mutableSetOf<String>()
            for (index in 0 until array.length()) {
                val value = array.optString(index).trim()
                if (value.isNotEmpty()) result.add(value)
            }
            result
        } catch (_: Throwable) {
            emptySet()
        }
    }

    fun setLockedProfiles(context: Context, ids: Set<String>) {
        val array = org.json.JSONArray()
        ids.forEach { array.put(it) }
        prefs(context).edit().putString(KEY_LOCKED_PROFILES, array.toString()).apply()
    }
}

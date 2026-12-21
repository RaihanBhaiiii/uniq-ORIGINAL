package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

// Each profile owns a separate SharedPreferences file, so bookmarks, history, tabs,
// passwords and the GitHub account of one profile never reach another.
data class BrowserProfile(
    val id: String,
    val label: String,
    val login: String,
    val name: String,
    val avatarUrl: String,
    val signedIn: Boolean
) {
    val displayName: String
        get() = name.ifBlank { label.ifBlank { if (signedIn) login else "Guest" } }
}

object ProfileStore {
    private const val GLOBAL_PREFS = "uniq_profiles"
    private const val KEY_LIST = "profiles"
    private const val KEY_ACTIVE = "active_profile"
    const val DEFAULT_ID = "local"

    private fun global(context: Context): SharedPreferences =
        context.getSharedPreferences(GLOBAL_PREFS, Context.MODE_PRIVATE)

    fun ensureDefault(context: Context) {
        val prefs = global(context)
        if (prefs.getString(KEY_LIST, null) == null) {
            val list = JSONArray().put(
                JSONObject()
                    .put("id", DEFAULT_ID)
                    .put("label", "Guest")
                    .put("login", "")
                    .put("name", "")
                    .put("avatar", "")
                    .put("signedIn", false)
            )
            prefs.edit()
                .putString(KEY_LIST, list.toString())
                .putString(KEY_ACTIVE, DEFAULT_ID)
                .apply()
        }
        val all = profiles(context)
        if (all.isEmpty()) return
        if (all.none { it.id == activeId(context) }) {
            prefs.edit().putString(KEY_ACTIVE, all.first().id).apply()
        }
    }

    fun profiles(context: Context): List<BrowserProfile> {
        val raw = global(context).getString(KEY_LIST, null) ?: return emptyList()
        val result = mutableListOf<BrowserProfile>()
        try {
            val array = JSONArray(raw)
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val id = item.optString("id")
                if (id.isBlank()) continue
                result.add(
                    BrowserProfile(
                        id = id,
                        label = item.optString("label"),
                        login = item.optString("login"),
                        name = item.optString("name"),
                        avatarUrl = item.optString("avatar"),
                        signedIn = item.optBoolean("signedIn")
                    )
                )
            }
        } catch (_: Throwable) {
            result.clear()
        }
        return result
    }

    fun activeId(context: Context): String =
        global(context).getString(KEY_ACTIVE, DEFAULT_ID) ?: DEFAULT_ID

    fun active(context: Context): BrowserProfile? =
        profiles(context).firstOrNull { it.id == activeId(context) }

    fun setActive(context: Context, id: String) {
        global(context).edit().putString(KEY_ACTIVE, id).apply()
    }

    fun update(context: Context, profile: BrowserProfile) {
        val list = profiles(context).toMutableList()
        val index = list.indexOfFirst { it.id == profile.id }
        if (index >= 0) list[index] = profile else list.add(profile)
        write(context, list)
    }

    fun add(context: Context, label: String): BrowserProfile {
        val id = "p" + System.currentTimeMillis().toString(36) +
            (10..99).random().toString()
        val profile = BrowserProfile(
            id = id,
            label = label,
            login = "",
            name = "",
            avatarUrl = "",
            signedIn = false
        )
        val list = profiles(context).toMutableList()
        list.add(profile)
        write(context, list)
        setActive(context, id)
        return profile
    }

    fun prefsName(context: Context): String {
        val id = activeId(context)
        return if (id == DEFAULT_ID) "uniq_prefs" else "uniq_prefs_$id"
    }

    fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(prefsName(context), Context.MODE_PRIVATE)

    private fun write(context: Context, list: List<BrowserProfile>) {
        val array = JSONArray()
        list.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("label", profile.label)
                    .put("login", profile.login)
                    .put("name", profile.name)
                    .put("avatar", profile.avatarUrl)
                    .put("signedIn", profile.signedIn)
            )
        }
        global(context).edit().putString(KEY_LIST, array.toString()).apply()
    }
}

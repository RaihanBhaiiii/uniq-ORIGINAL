package com.uniqbrowser.ui

import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.uniqbrowser.sync.ProfileStore

/**
 * Workstream A — UniqTileService (Uniq v1.4).
 *
 * Quick Settings tile toggling ad-blocking. It reads/writes the EXISTING
 * preference key "adblock_enabled" (BrowserActivity.KEY_BLOCKING) through
 * [ProfileStore.prefs] — deliberately NOT a new "uniq14_" key, because the
 * tile must flip the same flag the browser itself reads in
 * loadPreferences(). The browser picks the new value up on its next
 * loadPreferences() / restart; see INTEGRATION_A.md.
 *
 * API 24+ (TileService itself requires API 24, which is the app's minSdk).
 * The icon is a framework drawable (android.R.drawable.ic_lock_lock) so no
 * new asset is needed; the coordinator may swap it for an app shield icon.
 */
class UniqTileService : TileService() {

    companion object {
        /** Existing key shared with BrowserActivity.KEY_BLOCKING. */
        const val KEY_ADBLOCK = "adblock_enabled"
    }

    private fun blockerEnabled(): Boolean {
        return try {
            ProfileStore.prefs(this).getBoolean(KEY_ADBLOCK, true)
        } catch (_: Throwable) {
            true
        }
    }

    private fun setBlockerEnabled(enabled: Boolean) {
        try {
            ProfileStore.prefs(this).edit().putBoolean(KEY_ADBLOCK, enabled).apply()
        } catch (_: Throwable) {
            // Tile state still updates below; the write is best-effort.
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        val next = !blockerEnabled()
        setBlockerEnabled(next)
        updateTile()
        try {
            Toast.makeText(
                this,
                if (next) "Uniq ad blocking on" else "Uniq ad blocking off",
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Throwable) {
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val enabled = blockerEnabled()
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Uniq ad block"
        tile.contentDescription = if (enabled) {
            "Uniq ad blocking is on. Tap to turn it off."
        } else {
            "Uniq ad blocking is off. Tap to turn it on."
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "On" else "Off"
        }
        try {
            tile.icon = Icon.createWithResource(this, android.R.drawable.ic_lock_lock)
        } catch (_: Throwable) {
        }
        try {
            tile.updateTile()
        } catch (_: Throwable) {
        }
    }
}

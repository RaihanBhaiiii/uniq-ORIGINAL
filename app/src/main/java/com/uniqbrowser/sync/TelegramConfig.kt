package com.uniqbrowser.sync

import com.uniqbrowser.BuildConfig

object TelegramConfig {
    val apiId: Int get() = BuildConfig.TELEGRAM_API_ID
    val apiHash: String get() = BuildConfig.TELEGRAM_API_HASH
    const val VAULT_CHANNEL_TITLE = "AppSyncVault"
    const val INDEX_TAG = "#uniq_sync_index_v2"
    const val CHUNK_TAG = "#uniq_sync_chunk_v2"
    const val SCHEMA_VERSION = 2
    const val MAX_HISTORY_ROWS = 1000

    fun isConfigured(): Boolean = apiId > 0 && apiHash.isNotBlank()
}

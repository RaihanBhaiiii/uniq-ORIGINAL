package com.uniqbrowser.telegram

/**
 * Telegram application credentials and vault constants.
 *
 * The API ID and hash are the app's own Telegram API credentials, supplied by the
 * app owner. They are not user secrets and never give access to an account
 * without that account's phone confirmation, OTP and (when enabled) 2FA
 * password. Sessions, passwords and encryption keys are never stored here.
 */
object TelegramConfig {
    const val API_ID = 37385618
    const val API_HASH = "b1bab01cb333af3cc6e784f287fdcf4f"
    const val VAULT_TITLE = "AppSyncVault"
    const val VAULT_DESCRIPTION = "Uniq encrypted history vault. Private. Do not delete."
    const val TDLIB_DIR = "uniq_tdlib"
    const val TDLIB_DB_KEY_PREF = "tg_tdlib_db_key"
    const val SEALED_DEK_PREF = "tg_sealed_dek"
    const val MASTER_CONFIGURED_PREF = "tg_master_configured"
    const val AUTO_BACKUP_PREF = "tg_auto_backup"
    const val ACCOUNT_NAME_PREF = "tg_account_name"
    const val ACCOUNT_PHONE_PREF = "tg_account_phone"
    const val ACCOUNT_USERNAME_PREF = "tg_account_username"
}

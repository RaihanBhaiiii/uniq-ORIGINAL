package com.uniqbrowser.sync

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class KeystoreSessionStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun putSecret(key: String, value: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, packed, 0, iv.size)
        System.arraycopy(ct, 0, packed, iv.size, ct.size)
        prefs.edit().putString(key, Base64.getEncoder().encodeToString(packed)).apply()
    }

    fun getSecret(key: String): String? {
        val encoded = prefs.getString(key, null) ?: return null
        return try {
            val packed = Base64.getDecoder().decode(encoded)
            if (packed.size <= IV_BYTES) return null
            val iv = packed.copyOfRange(0, IV_BYTES)
            val ct = packed.copyOfRange(IV_BYTES, packed.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    fun removeLocalOnly(key: String) {
        prefs.edit().remove(key).apply()
    }

    fun deviceId(): String {
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    var vaultChatId: Long
        get() = prefs.getLong(KEY_VAULT_CHAT_ID, 0L)
        set(value) = prefs.edit().putLong(KEY_VAULT_CHAT_ID, value).apply()

    var lastIndexMessageId: Long
        get() = prefs.getLong(KEY_LAST_INDEX_MSG_ID, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_INDEX_MSG_ID, value).apply()

    var lastSyncAt: Long
        get() = prefs.getLong(KEY_LAST_SYNC_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_LAST_SYNC_AT, value).apply()

    var isLoggedIn: Boolean
        get() = prefs.getBoolean(KEY_LOGGED_IN, false)
        set(value) = prefs.edit().putBoolean(KEY_LOGGED_IN, value).apply()

    fun saveSessionPhone(phone: String) = putSecret(KEY_PHONE_ENC, phone)
    fun loadSessionPhone(): String? = getSecret(KEY_PHONE_ENC)
    fun saveLastSyncedSnapshot(json: String) = putSecret(KEY_SNAPSHOT_ENC, json)
    fun loadLastSyncedSnapshot(): String? = getSecret(KEY_SNAPSHOT_ENC)

    fun clearLocalSessionOnly() {
        // Never deletes cloud data on Telegram.
        prefs.edit()
            .remove(KEY_PHONE_ENC)
            .remove(KEY_LOGGED_IN)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "uniq_telegram_sync_keystore"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "uniq_tg_sync_master_aes256"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_BYTES = 12
        private const val TAG_BITS = 128

        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_VAULT_CHAT_ID = "vault_chat_id"
        private const val KEY_LAST_INDEX_MSG_ID = "last_index_msg_id"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LOGGED_IN = "tg_logged_in"
        private const val KEY_PHONE_ENC = "tg_phone_enc"
        private const val KEY_SNAPSHOT_ENC = "tg_snapshot_enc"
    }
}

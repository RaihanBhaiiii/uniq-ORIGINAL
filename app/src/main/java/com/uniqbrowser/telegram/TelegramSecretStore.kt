package com.uniqbrowser.telegram

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.uniqbrowser.telegram.core.Base64Codec
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Android Keystore protection for local Telegram secrets: the TDLib database
 * encryption key and the sealed vault data key. Values sealed here can only be
 * opened on this device by this app; copying SharedPreferences is useless.
 */
class TelegramSecretStore(context: Context) {
    private val appContext = context.applicationContext

    private fun keyStore(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun secretKey(): SecretKey {
        val store = keyStore()
        (store.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    /** Returns null when the Keystore is unavailable. */
    fun seal(plain: String): String? = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + body.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(body, 0, combined, iv.size, body.size)
        PREFIX + Base64Codec.encode(combined)
    } catch (_: Throwable) {
        null
    }

    fun open(blob: String?): String? {
        if (blob == null || !blob.startsWith(PREFIX)) return null
        return try {
            val combined = Base64Codec.decode(blob.removePrefix(PREFIX))
            if (combined.size <= IV_BYTES) return null
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                secretKey(),
                GCMParameterSpec(128, combined, 0, IV_BYTES)
            )
            String(cipher.doFinal(combined, IV_BYTES, combined.size - IV_BYTES), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    /** Loads or creates the random TDLib database encryption key (32 bytes). */
    fun databaseKey(prefs: SharedPreferences): ByteArray {
        val stored = open(prefs.getString(TelegramConfig.TDLIB_DB_KEY_PREF, null))
        if (stored != null) {
            return try {
                Base64Codec.decode(stored).takeIf { it.size == 32 }
            } catch (_: Throwable) {
                null
            } ?: newDatabaseKey(prefs)
        }
        return newDatabaseKey(prefs)
    }

    private fun newDatabaseKey(prefs: SharedPreferences): ByteArray {
        val key = ByteArray(32).also { java.security.SecureRandom().nextBytes(it) }
        val sealedValue = seal(Base64Codec.encode(key))
        if (sealedValue != null) {
            prefs.edit().putString(TelegramConfig.TDLIB_DB_KEY_PREF, sealedValue).apply()
        }
        return key
    }

    fun sealDataKey(dataKey: ByteArray, prefs: SharedPreferences): Boolean {
        val sealedValue = seal(Base64Codec.encode(dataKey)) ?: return false
        prefs.edit().putString(TelegramConfig.SEALED_DEK_PREF, sealedValue).apply()
        return true
    }

    fun openDataKey(prefs: SharedPreferences): ByteArray? {
        val raw = open(prefs.getString(TelegramConfig.SEALED_DEK_PREF, null)) ?: return null
        return try {
            Base64Codec.decode(raw).takeIf { it.size == 32 }
        } catch (_: Throwable) {
            null
        }
    }

    fun isKeystoreAvailable(): Boolean = try {
        keyStore()
        true
    } catch (_: Throwable) {
        false
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val ALIAS = "uniq_telegram_vault_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFIX = "ks1:"
        private const val IV_BYTES = 12
    }
}

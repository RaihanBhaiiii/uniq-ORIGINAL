package com.uniqbrowser.sync

import android.util.Base64
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

// Passwords are encrypted on the device before they ever reach the gist. The vault is the
// same construction Web Crypto's PBKDF2 + AES-GCM produce: Base64(salt || iv || ciphertext),
// with a 256-bit key derived from the user's passphrase. The passphrase itself is never
// stored and never uploaded, so GitHub only ever sees opaque ciphertext.
object SyncCrypto {
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128

    fun encrypt(plain: String, passphrase: String): String? {
        if (passphrase.isEmpty()) return null
        return try {
            val salt = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, derive(passphrase, salt))
            val iv = cipher.iv
            val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
            val combined = ByteArray(salt.size + iv.size + body.size)
            System.arraycopy(salt, 0, combined, 0, salt.size)
            System.arraycopy(iv, 0, combined, salt.size, iv.size)
            System.arraycopy(body, 0, combined, salt.size + iv.size, body.size)
            Base64.encodeToString(combined, Base64.NO_WRAP)
        } catch (_: Throwable) {
            null
        }
    }

    fun decrypt(blob: String, passphrase: String): String? {
        if (blob.isBlank() || passphrase.isEmpty()) return null
        return try {
            val combined = Base64.decode(blob, Base64.NO_WRAP)
            if (combined.size <= SALT_BYTES + IV_BYTES) return null
            val salt = combined.copyOfRange(0, SALT_BYTES)
            val iv = combined.copyOfRange(SALT_BYTES, SALT_BYTES + IV_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                derive(passphrase, salt),
                GCMParameterSpec(TAG_BITS, iv)
            )
            String(
                cipher.doFinal(combined, SALT_BYTES + IV_BYTES, combined.size - SALT_BYTES - IV_BYTES),
                Charsets.UTF_8
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun derive(passphrase: String, salt: ByteArray): SecretKeySpec {
        // PBKDF2WithHmacSHA256 exists from API 26; Android 7 devices fall back to the
        // SHA-1 variant. Mixing the two across devices only affects the oldest phones, and
        // the salt is carried with each vault so decryption stays self-describing.
        val secret = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        } catch (_: Throwable) {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return SecretKeySpec(secret.generateSecret(spec).encoded, "AES")
    }
}

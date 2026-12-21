package com.uniqbrowser.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Local-only GZIP + AES-256-GCM encryption derived from the user's Master Password.
 * Envelope v2: "v2:" + Base64(versionByte(2) || salt(16) || nonce(12) || gcmCiphertext)
 * Backward-compatible decryption for legacy v1 blobs (Base64(salt(16) || iv(12) || ciphertext)).
 */
object SyncCrypto {
    private const val V2_PREFIX = "v2:"
    private const val V2_VERSION: Byte = 2
    private const val ITERATIONS = 210_000
    private const val KEY_BITS = 256
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private val random = SecureRandom()

    fun encrypt(plain: String, passphrase: String): String? {
        if (passphrase.isEmpty()) return null
        return try {
            val compressed = gzip(plain.toByteArray(Charsets.UTF_8))
            val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
            val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
            val key = deriveKey(passphrase, salt)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            val ct = cipher.doFinal(compressed)

            val out = ByteArray(1 + salt.size + iv.size + ct.size)
            out[0] = V2_VERSION
            System.arraycopy(salt, 0, out, 1, salt.size)
            System.arraycopy(iv, 0, out, 1 + salt.size, iv.size)
            System.arraycopy(ct, 0, out, 1 + salt.size + iv.size, ct.size)
            V2_PREFIX + Base64.getEncoder().encodeToString(out)
        } catch (_: Throwable) {
            null
        }
    }

    fun decrypt(blob: String, passphrase: String): String? {
        if (passphrase.isEmpty() || blob.isBlank()) return null
        return if (blob.startsWith(V2_PREFIX)) {
            decryptV2(blob.removePrefix(V2_PREFIX), passphrase)
        } else {
            decryptLegacyV1(blob, passphrase)
        }
    }

    private fun decryptV2(b64: String, passphrase: String): String? {
        return try {
            val raw = Base64.getDecoder().decode(b64)
            if (raw.size <= 1 + SALT_BYTES + IV_BYTES || raw[0] != V2_VERSION) return null
            val salt = raw.copyOfRange(1, 1 + SALT_BYTES)
            val iv = raw.copyOfRange(1 + SALT_BYTES, 1 + SALT_BYTES + IV_BYTES)
            val ct = raw.copyOfRange(1 + SALT_BYTES + IV_BYTES, raw.size)
            val key = deriveKey(passphrase, salt)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            val compressed = cipher.doFinal(ct)
            String(gunzip(compressed), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decryptLegacyV1(b64: String, passphrase: String): String? {
        return try {
            val raw = Base64.getDecoder().decode(b64)
            if (raw.size <= SALT_BYTES + IV_BYTES) return null
            val salt = raw.copyOfRange(0, SALT_BYTES)
            val iv = raw.copyOfRange(SALT_BYTES, SALT_BYTES + IV_BYTES)
            val ct = raw.copyOfRange(SALT_BYTES + IV_BYTES, raw.size)
            val key = deriveKey(passphrase, salt)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    private fun deriveKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val factory = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        } catch (_: Throwable) {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
        }
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, ITERATIONS, KEY_BITS)
        return SecretKeySpec(factory.generateSecret(spec).encoded, "AES")
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun gunzip(bytes: ByteArray): ByteArray {
        val input = ByteArrayInputStream(bytes)
        val out = ByteArrayOutputStream()
        GZIPInputStream(input).use { it.copyTo(out) }
        return out.toByteArray()
    }
}

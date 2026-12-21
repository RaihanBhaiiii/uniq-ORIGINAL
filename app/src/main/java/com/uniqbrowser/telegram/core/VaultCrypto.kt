package com.uniqbrowser.telegram.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Zero-knowledge encryption for Telegram cloud history backups.
 *
 * Pure Kotlin/JVM so the exact same code runs on Android and in JVM unit tests.
 * - Master password -> KEK with PBKDF2-HMAC-SHA256 (implemented with HmacSHA256
 *   directly, so it works on every Android API level and gives identical results
 *   on every device).
 * - KEK wraps a random 256-bit data key (DEK) with AES-256-GCM.
 * - Each backup file is GZIP-compressed, then encrypted with the DEK using
 *   AES-256-GCM and a fresh random 96-bit nonce.
 * - Only encrypted envelopes leave the device. Passwords and raw DEKs are never
 *   uploaded.
 */
object VaultCrypto {
    const val KEY_BYTES = 32
    const val SALT_BYTES = 16
    const val NONCE_BYTES = 12
    const val TAG_BITS = 128
    const val FORMAT_VERSION = 1
    const val KDF_NAME = "PBKDF2-HMAC-SHA256"
    const val PBKDF2_ITERATIONS = 210_000
    const val MIN_ITERATIONS = 10_000
    const val MAX_ITERATIONS = 2_000_000
    private const val GCM_TAG_BYTES = 16

    /** 4-byte magic that starts every encrypted file envelope. */
    private val MAGIC = byteArrayOf(0x55, 0x51, 0x45, 0x31) // "UQE1"

    /** Public (safe to upload) wrapped data key. */
    data class KeyEnvelope(
        val formatVersion: Int = FORMAT_VERSION,
        val kdf: String = KDF_NAME,
        val iterations: Int = PBKDF2_ITERATIONS,
        val saltB64: String,
        val nonceB64: String,
        val wrappedKeyB64: String
    )

    class CryptoException(message: String) : Exception(message)

    fun randomBytes(size: Int, random: SecureRandom = SecureRandom()): ByteArray =
        ByteArray(size).also { random.nextBytes(it) }

    /** Generates a fresh random 256-bit data key. */
    fun newDataKey(random: SecureRandom = SecureRandom()): ByteArray =
        randomBytes(KEY_BYTES, random)

    /** PBKDF2-HMAC-SHA256 with a single 32-byte output block. */
    fun deriveKey(
        password: CharArray,
        salt: ByteArray,
        iterations: Int = PBKDF2_ITERATIONS
    ): ByteArray {
        require(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { "Invalid KDF iteration count" }
        require(salt.isNotEmpty()) { "Empty salt" }
        val passwordBytes = String(password).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(passwordBytes, "HmacSHA256"))
        // U1 = PRF(password, salt || INT(1))
        mac.update(salt)
        mac.update(byteArrayOf(0, 0, 0, 1))
        var u = mac.doFinal()
        val result = u.copyOf()
        var round = 1
        while (round < iterations) {
            u = mac.doFinal(u)
            for (i in result.indices) {
                result[i] = (result[i].toInt() xor u[i].toInt()).toByte()
            }
            round++
        }
        passwordBytes.fill(0)
        return result
    }

    /** Wraps [dataKey] with a key derived from [password]. */
    fun wrapDataKey(
        dataKey: ByteArray,
        password: CharArray,
        iterations: Int = PBKDF2_ITERATIONS,
        random: SecureRandom = SecureRandom()
    ): KeyEnvelope {
        require(dataKey.size == KEY_BYTES) { "Data key must be 32 bytes" }
        val salt = randomBytes(SALT_BYTES, random)
        val kek = deriveKey(password, salt, iterations)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(kek, "AES"))
            val nonce = cipher.iv
            val wrapped = cipher.doFinal(dataKey)
            return KeyEnvelope(
                iterations = iterations,
                saltB64 = Base64Codec.encode(salt),
                nonceB64 = Base64Codec.encode(nonce),
                wrappedKeyB64 = Base64Codec.encode(wrapped)
            )
        } finally {
            kek.fill(0)
        }
    }

    /** Returns the data key, or null when the password is wrong or the envelope is invalid. */
    fun unwrapDataKey(envelope: KeyEnvelope, password: CharArray): ByteArray? {
        if (envelope.formatVersion != FORMAT_VERSION) return null
        if (envelope.kdf != KDF_NAME) return null
        if (envelope.iterations !in MIN_ITERATIONS..MAX_ITERATIONS) return null
        return try {
            val salt = Base64Codec.decode(envelope.saltB64)
            val nonce = Base64Codec.decode(envelope.nonceB64)
            val wrapped = Base64Codec.decode(envelope.wrappedKeyB64)
            if (salt.isEmpty() || nonce.size != NONCE_BYTES || wrapped.size != KEY_BYTES + GCM_TAG_BYTES) {
                return null
            }
            val kek = deriveKey(password, salt, envelope.iterations)
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(
                    Cipher.DECRYPT_MODE,
                    SecretKeySpec(kek, "AES"),
                    GCMParameterSpec(TAG_BITS, nonce)
                )
                val decoded = cipher.doFinal(wrapped)
                if (decoded.size == KEY_BYTES) decoded else {
                    decoded.fill(0)
                    null
                }
            } finally {
                kek.fill(0)
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Encrypts [plain] for an encrypted backup file:
     *   "UQE1" | version(1) | nonce(12) | ciphertext+tag
     * The data is GZIP-compressed before AES-256-GCM encryption.
     */
    fun encrypt(
        plain: ByteArray,
        dataKey: ByteArray,
        random: SecureRandom = SecureRandom()
    ): ByteArray {
        require(dataKey.size == KEY_BYTES) { "Data key must be 32 bytes" }
        val compressed = gzip(plain)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, "AES"))
        val nonce = cipher.iv
        if (nonce.size != NONCE_BYTES) {
            // Force a fresh 12-byte nonce when a provider picks a different IV length.
            val fresh = randomBytes(NONCE_BYTES, random)
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(dataKey, "AES"), GCMParameterSpec(TAG_BITS, fresh))
            val body = cipher.doFinal(compressed)
            return MAGIC + byteArrayOf(FORMAT_VERSION.toByte()) + fresh + body
        }
        val body = cipher.doFinal(compressed)
        val out = ByteArray(4 + 1 + NONCE_BYTES + body.size)
        System.arraycopy(MAGIC, 0, out, 0, 4)
        out[4] = FORMAT_VERSION.toByte()
        System.arraycopy(nonce, 0, out, 5, NONCE_BYTES)
        System.arraycopy(body, 0, out, 5 + NONCE_BYTES, body.size)
        return out
    }

    /** Decrypts and decompresses a backup envelope. Returns null for bad keys or corrupt data. */
    fun decrypt(blob: ByteArray, dataKey: ByteArray): ByteArray? {
        if (dataKey.size != KEY_BYTES) return null
        if (blob.size <= 4 + 1 + NONCE_BYTES + GCM_TAG_BYTES) return null
        for (i in 0 until 4) {
            if (blob[i] != MAGIC[i]) return null
        }
        if (blob[4].toInt() and 0xFF != FORMAT_VERSION) return null
        return try {
            val nonce = blob.copyOfRange(5, 5 + NONCE_BYTES)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(dataKey, "AES"),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            val compressed = cipher.doFinal(blob, 5 + NONCE_BYTES, blob.size - 5 - NONCE_BYTES)
            gunzip(compressed)
        } catch (_: Throwable) {
            null
        }
    }

    fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    fun gunzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun sha256Hex(data: ByteArray): String =
        sha256(data).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun keyEnvelopeToJson(envelope: KeyEnvelope): String =
        "{\"formatVersion\":${envelope.formatVersion},\"kdf\":\"${envelope.kdf}\"," +
            "\"iterations\":${envelope.iterations},\"salt\":\"${envelope.saltB64}\"," +
            "\"nonce\":\"${envelope.nonceB64}\",\"wrappedKey\":\"${envelope.wrappedKeyB64}\"}"

    fun keyEnvelopeFromJson(json: String): KeyEnvelope? = try {
        val obj = org.json.JSONObject(json)
        val version = obj.optInt("formatVersion", -1)
        val kdf = obj.optString("kdf", "")
        val iterations = obj.optInt("iterations", 0)
        val salt = obj.optString("salt", "")
        val nonce = obj.optString("nonce", "")
        val wrapped = obj.optString("wrappedKey", "")
        if (version <= 0 || kdf.isBlank() || iterations <= 0 || salt.isBlank() ||
            nonce.isBlank() || wrapped.isBlank()
        ) {
            null
        } else {
            KeyEnvelope(version, kdf, iterations, salt, nonce, wrapped)
        }
    } catch (_: Throwable) {
        null
    }
}

/** Small dependency-free Base64 (standard alphabet, padded) for portable envelopes. */
object Base64Codec {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val out = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            val triple = (b0 shl 16) or (b1 shl 8) or b2
            out.append(ALPHABET[(triple ushr 18) and 0x3F])
            out.append(ALPHABET[(triple ushr 12) and 0x3F])
            out.append(if (i + 1 < data.size) ALPHABET[(triple ushr 6) and 0x3F] else '=')
            out.append(if (i + 2 < data.size) ALPHABET[triple and 0x3F] else '=')
            i += 3
        }
        return out.toString()
    }

    fun decode(text: String): ByteArray {
        val cleaned = text.trim().filter { !it.isWhitespace() }
        if (cleaned.isEmpty()) return ByteArray(0)
        require(cleaned.length % 4 == 0) { "Invalid base64 length" }
        val out = ByteArrayOutputStream(cleaned.length / 4 * 3)
        var i = 0
        while (i < cleaned.length) {
            val c0 = index(cleaned[i])
            val c1 = index(cleaned[i + 1])
            val c2 = if (cleaned[i + 2] == '=') -1 else index(cleaned[i + 2])
            val c3 = if (cleaned[i + 3] == '=') -1 else index(cleaned[i + 3])
            require(c0 >= 0 && c1 >= 0) { "Invalid base64 character" }
            val triple = (c0 shl 18) or (c1 shl 12) or ((if (c2 < 0) 0 else c2) shl 6) or (if (c3 < 0) 0 else c3)
            out.write((triple ushr 16) and 0xFF)
            if (c2 >= 0) out.write((triple ushr 8) and 0xFF)
            if (c3 >= 0) out.write(triple and 0xFF)
            i += 4
        }
        return out.toByteArray()
    }

    private fun index(ch: Char): Int = when (ch) {
        in 'A'..'Z' -> ch - 'A'
        in 'a'..'z' -> ch - 'a' + 26
        in '0'..'9' -> ch - '0' + 52
        '+' -> 62
        '/' -> 63
        else -> -1
    }
}

package com.uniqbrowser.telegram

import com.uniqbrowser.telegram.core.Base64Codec
import com.uniqbrowser.telegram.core.VaultCrypto
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class VaultCryptoTest {

    @Test
    fun pbkdf2MatchesKnownVector() {
        val derived = VaultCrypto.deriveKey("password".toCharArray(), "salt".toByteArray(), 10_000)
        assertEquals(
            "5ec02b91a4b59c6f59dd5fbe4ca649ece4fa8568cdb8ba36cf41426e8805522b",
            derived.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        )
    }

    @Test
    fun keyDerivationRejectsWeakIterationCounts() {
        var rejected = false
        try {
            VaultCrypto.deriveKey("password".toCharArray(), "salt".toByteArray(), 10)
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
    }

    @Test
    fun encryptDecryptRoundTripWithCompression() {
        val key = VaultCrypto.newDataKey()
        val plain = ("{\"url\":\"https://example.com/page\",\"title\":\"Example\"}").repeat(200).toByteArray()
        val encrypted = VaultCrypto.encrypt(plain, key)
        assertTrue("GZIP should make repeated JSON much smaller", encrypted.size < plain.size)
        val header = String(encrypted, 0, 4, Charsets.US_ASCII)
        assertEquals("UQE1", header)
        assertFalse("Plaintext must not appear in ciphertext", String(encrypted, Charsets.ISO_8859_1).contains("example.com"))
        val decrypted = VaultCrypto.decrypt(encrypted, key)
        assertArrayEquals(plain, decrypted)
    }

    @Test
    fun uniqueNoncesAndCiphertexts() {
        val key = VaultCrypto.newDataKey()
        val plain = "same plaintext".toByteArray()
        val a = VaultCrypto.encrypt(plain, key)
        val b = VaultCrypto.encrypt(plain, key)
        assertNotEquals(VaultCrypto.sha256Hex(a), VaultCrypto.sha256Hex(b))
        assertFalse(a.contentEquals(b))
        val nonceA = a.copyOfRange(5, 17)
        val nonceB = b.copyOfRange(5, 17)
        assertFalse(nonceA.contentEquals(nonceB))
    }

    @Test
    fun wrongKeyAndTamperedDataFailClosed() {
        val key = VaultCrypto.newDataKey()
        val otherKey = VaultCrypto.newDataKey()
        val encrypted = VaultCrypto.encrypt("history".toByteArray(), key)
        assertNull(VaultCrypto.decrypt(encrypted, otherKey))
        val tampered = encrypted.copyOf()
        tampered[tampered.size - 3] = (tampered[tampered.size - 3].toInt() xor 0x01).toByte()
        assertNull(VaultCrypto.decrypt(tampered, key))
        assertNull(VaultCrypto.decrypt(byteArrayOf(1, 2, 3), key))
    }

    @Test
    fun wrapUnwrapDataKey() {
        val random = SecureRandom()
        val dataKey = VaultCrypto.newDataKey(random)
        val envelope = VaultCrypto.wrapDataKey(dataKey, "correct horse battery".toCharArray(), 10_000, random)
        val unwrapped = VaultCrypto.unwrapDataKey(envelope, "correct horse battery".toCharArray())
        assertNotNull(unwrapped)
        assertArrayEquals(dataKey, unwrapped)
        assertNull(VaultCrypto.unwrapDataKey(envelope, "wrong password".toCharArray()))
    }

    @Test
    fun envelopeJsonRoundTripAndWrongKdfRejected() {
        val random = SecureRandom()
        val dataKey = VaultCrypto.newDataKey(random)
        val envelope = VaultCrypto.wrapDataKey(dataKey, "master-password".toCharArray(), 10_000, random)
        val json = VaultCrypto.keyEnvelopeToJson(envelope)
        assertFalse("Envelope must never contain the raw key", json.contains(Base64Codec.encode(dataKey)))
        val parsed = VaultCrypto.keyEnvelopeFromJson(json)
        assertNotNull(parsed)
        assertArrayEquals(dataKey, VaultCrypto.unwrapDataKey(parsed!!, "master-password".toCharArray()))
        assertNull(VaultCrypto.unwrapDataKey(parsed.copy(kdf = "MD5"), "master-password".toCharArray()))
        assertNull(VaultCrypto.unwrapDataKey(parsed.copy(formatVersion = 9), "master-password".toCharArray()))
        assertNull(VaultCrypto.keyEnvelopeFromJson("not json"))
    }

    @Test
    fun base64CodecMatchesJavaBase64() {
        val random = SecureRandom()
        for (size in 0..40) {
            val bytes = ByteArray(size).also { random.nextBytes(it) }
            val encoded = Base64Codec.encode(bytes)
            assertEquals(java.util.Base64.getEncoder().encodeToString(bytes), encoded)
            assertArrayEquals(bytes, Base64Codec.decode(encoded))
        }
    }

    @Test
    fun gzipGunzipRoundTrip() {
        val data = ByteArray(5000) { (it % 251).toByte() }
        assertArrayEquals(data, VaultCrypto.gunzip(VaultCrypto.gzip(data)))
    }
}

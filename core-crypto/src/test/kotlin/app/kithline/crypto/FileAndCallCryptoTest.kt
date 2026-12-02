package app.kithline.crypto

import app.kithline.common.Bytes
import app.kithline.common.fromHex
import app.kithline.common.toHex
import com.google.crypto.tink.subtle.Hkdf
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FileAndCallCryptoTest {
    private fun encrypt(data: ByteArray, key: ByteArray): Pair<ByteArray, EncryptedFile> {
        val out = ByteArrayOutputStream()
        val result = FileCrypto.encrypt(ByteArrayInputStream(data), out, key)
        return out.toByteArray() to result
    }

    private fun decrypt(data: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        FileCrypto.decrypt(ByteArrayInputStream(data), out, key)
        return out.toByteArray()
    }

    @Test
    fun filesRoundTripAcrossSegmentBoundaries() {
        val segment = FileCrypto.SEGMENT_BYTES
        for (size in listOf(0, 1, segment - 56, segment - 55, segment, segment + 1, 3 * segment + 777)) {
            val data = Random(size).nextBytes(size)
            val key = FileCrypto.newKey()
            val (cipher, result) = encrypt(data, key)
            assertEquals(size.toLong(), result.plain.size)
            assertEquals(cipher.size.toLong(), result.cipher.size)
            assertArrayEquals(Bytes.sha256(cipher), result.cipher.sha256)
            assertArrayEquals(Bytes.sha256(data), result.plain.sha256)
            assertArrayEquals(data, decrypt(cipher, key))
        }
    }

    @Test
    fun tamperingTruncationAndWrongKeysAreDetected() {
        val data = Random(1).nextBytes(2 * FileCrypto.SEGMENT_BYTES + 100)
        val key = FileCrypto.newKey()
        val cipher = encrypt(data, key).first
        for (position in listOf(0, 10, 100, FileCrypto.SEGMENT_BYTES, cipher.size - 1)) {
            val damaged = cipher.copyOf().also { it[position] = (it[position].toInt() xor 1).toByte() }
            assertThrows(CryptoException.Invalid::class.java) { decrypt(damaged, key) }
        }
        for (length in listOf(0, 30, FileCrypto.SEGMENT_BYTES, 2 * FileCrypto.SEGMENT_BYTES, cipher.size - 1)) {
            assertThrows(CryptoException.Invalid::class.java) { decrypt(cipher.copyOf(length), key) }
        }
        assertThrows(CryptoException.Invalid::class.java) { decrypt(cipher + byteArrayOf(0), key) }
        assertThrows(CryptoException.Invalid::class.java) { decrypt(cipher, FileCrypto.newKey()) }
        assertThrows(CryptoException.Invalid::class.java) {
            FileCrypto.decrypt(ByteArrayInputStream(cipher), ByteArrayOutputStream(), key, "other context".toByteArray())
        }
    }

    @Test
    fun theSameFileNeverEncryptsTheSameWayTwice() {
        val data = ByteArray(5000)
        val key = FileCrypto.newKey()
        assertFalse(encrypt(data, key).first.contentEquals(encrypt(data, key).first))
    }

    /** Fixed ciphertext produced by this construction; guards the on-disk and on-wire file format. */
    @Test
    fun knownFileVectorStillDecrypts() {
        val key = ByteArray(32) { it.toByte() }
        val vector = javaClass.getResourceAsStream("/vectors/file-v1.hex")!!.readBytes().toString(Charsets.US_ASCII).trim().fromHex()
        assertEquals("Kithline file format vector 1", String(decrypt(vector, key)))
    }

    /** RFC 5869, test case 1. */
    @Test
    fun hkdfKnownAnswer() {
        val output = Hkdf.computeHkdf(
            "HMACSHA256",
            ByteArray(22) { 0x0b },
            "000102030405060708090a0b0c".fromHex(),
            "f0f1f2f3f4f5f6f7f8f9".fromHex(),
            42,
        )
        assertEquals(
            "3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865",
            output.toHex(),
        )
    }

    @Test
    fun callKeysBindSecretsCallAndIdentities() {
        val offer = CallKeys.newSecret()
        val answer = CallKeys.newSecret()
        val a = byteArrayOf(1, 2, 3)
        val b = byteArrayOf(4, 5, 6)
        val key = CallKeys.mediaKey(offer, answer, "call-1", a, b)
        assertArrayEquals(key, CallKeys.mediaKey(offer, answer, "call-1", b, a))
        assertNotEquals(key.toHex(), CallKeys.mediaKey(offer, answer, "call-2", a, b).toHex())
        assertNotEquals(key.toHex(), CallKeys.mediaKey(offer, answer, "call-1", a, byteArrayOf(9)).toHex())
        assertNotEquals(key.toHex(), CallKeys.mediaKey(answer, offer, "call-1", a, b).toHex())
        assertEquals(CallKeys.shortAuthString(key, "AA:BB", "CC:DD"), CallKeys.shortAuthString(key, "cc:dd", "aa:bb"))
        assertNotEquals(CallKeys.shortAuthString(key, "AA:BB", "CC:DD"), CallKeys.shortAuthString(key, "AA:BB", "EE:FF"))
        assertThrows(IllegalArgumentException::class.java) { CallKeys.mediaKey(ByteArray(3), answer, "c", a, b) }
    }
}

package app.kithline.common

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class CommonTest {
    @Test
    fun phoneNumbersNormaliseToE164() {
        assertEquals("+919876543210", PhoneNumbers.toE164("+91 98765-43210"))
        assertEquals("+919876543210", PhoneNumbers.toE164("098765 43210", "IN"))
        assertEquals("+14155552671", PhoneNumbers.toE164("+1 (415) 555-2671"))
    }

    @Test
    fun invalidNumbersAreRejected() {
        assertNull(PhoneNumbers.toE164("98765 43210"))
        assertNull(PhoneNumbers.toE164("+000000"))
        assertNull(PhoneNumbers.toE164("hello"))
        assertNull(PhoneNumbers.toE164(""))
        assertNull(PhoneNumbers.toE164("+" + "9".repeat(200)))
    }

    @Test
    fun phoneParserSurvivesRandomInput() {
        val random = Random(42)
        val alphabet = "+0123456789 ()-.#*abcXYZ\u0000٣"
        repeat(3000) {
            val text = String(CharArray(random.nextInt(0, 30)) { alphabet[random.nextInt(alphabet.length)] })
            PhoneNumbers.toE164(text)?.let { assertTrue(it.startsWith("+")) }
        }
    }

    @Test
    fun accountIdsRoundTripThroughDisplayForm() {
        repeat(200) {
            val id = AccountIds.generate()
            assertTrue(AccountIds.isValid(id))
            assertEquals(id, AccountIds.parse(AccountIds.display(id)))
            assertEquals(id, AccountIds.parse(AccountIds.display(id).lowercase()))
        }
        assertNull(AccountIds.parse("KL-123"))
        assertNotNull(AccountIds.parse(AccountIds.encode(ByteArray(16) { 0xff.toByte() })))
    }

    @Test
    fun hexAndBase64RoundTrip() {
        val data = Bytes.random(33)
        assertArrayEquals(data, data.toHex().fromHex())
        assertArrayEquals(data, data.toBase64().fromBase64())
        assertArrayEquals(data, data.toBase64Url().fromBase64Url())
    }
}

package app.kithline.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SigningPayloadsTest {
    @Test
    fun fieldBoundariesAreUnambiguous() {
        val a = SigningPayloads.register(byteArrayOf(1, 2), byteArrayOf(3), byteArrayOf(4))
        val b = SigningPayloads.register(byteArrayOf(1), byteArrayOf(2, 3), byteArrayOf(4))
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun domainsSeparatePurposes() {
        val register = SigningPayloads.register(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        val link = SigningPayloads.linkRequest(byteArrayOf(1), byteArrayOf(2), byteArrayOf(3))
        assertFalse(register.contentEquals(link))
    }

    @Test
    fun framesRoundTrip() {
        val frame: ClientFrame = ClientFrame.Ack(listOf("a", "b"))
        val text = Protocol.json.encodeToString(ClientFrame.serializer(), frame)
        assertEquals(frame, Protocol.json.decodeFromString(ClientFrame.serializer(), text))
    }
}

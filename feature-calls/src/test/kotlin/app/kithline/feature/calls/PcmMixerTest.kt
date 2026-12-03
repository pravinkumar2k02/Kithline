package app.kithline.feature.calls

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcmMixerTest {
    private fun pcm(vararg values: Int): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putShort(it.toShort()) }
        return buffer.array()
    }

    @Test
    fun bothSidesAreSummedAndClipped() {
        val mixer = PcmMixer()
        mixer.add(true, ShortArray(PcmMixer.FRAME) { 30_000 })
        assertNull("waits for the other side", mixer.frame(flush = false))
        mixer.add(false, ShortArray(PcmMixer.FRAME) { 30_000 })
        assertEquals(Short.MAX_VALUE, mixer.frame(flush = false)!!.first())
        assertNull(mixer.frame(flush = false))
    }

    @Test
    fun severalVoicesAreSummedRatherThanQueued() {
        val mixer = PcmMixer()
        mixer.add(1, ShortArray(PcmMixer.FRAME) { 100 })
        mixer.add(true, ShortArray(PcmMixer.FRAME) { 1 })
        mixer.add(2, ShortArray(PcmMixer.FRAME) { 20 })
        assertEquals(121.toShort(), mixer.frame(flush = false)!!.first())
        assertNull(mixer.frame(flush = true))
    }

    @Test
    fun aSilentSideDoesNotStallTheRecording() {
        val mixer = PcmMixer()
        mixer.add(true, ShortArray(PcmMixer.RATE / 2) { 5 })
        assertEquals(5.toShort(), mixer.frame(flush = false)!!.first())
    }

    @Test
    fun inputIsDownmixedAndResampled() {
        val stereo = PcmMixer.toMono(pcm(100, 300, 100, 300), PcmMixer.RATE, 2)
        assertEquals(listOf<Short>(200, 200), stereo.toList())
        assertEquals(480, PcmMixer.toMono(ByteArray(160 * 2), 16_000, 1).size)
        assertEquals(0, PcmMixer.toMono(ByteArray(10), 0, 1).size)
    }

    @Test
    fun adtsHeaderCarriesTheFrameLength() {
        val header = adtsHeader(300)
        val length = ((header[3].toInt() and 3) shl 11) or ((header[4].toInt() and 0xff) shl 3) or ((header[5].toInt() and 0xff) shr 5)
        assertEquals(307, length)
    }
}

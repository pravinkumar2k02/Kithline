package app.kithline.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformTest {
    @Test
    fun barsAreAFixedCountAndScaledToTheLoudestSample() {
        for (count in listOf(0, 1, 5, 48, 49, 1000)) {
            val bars = VoiceRecorder.waveform(List(count) { it * 7 % 5000 })
            assertEquals(48, bars.size)
            assertTrue(bars.all { it in 0..100 })
        }
        assertTrue(VoiceRecorder.waveform(List(100) { if (it == 50) 30_000 else 10 }).any { it.toInt() == 100 })
    }
}

package app.kithline.feature.calls

import android.content.Context
import android.media.AudioManager
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.ToneGenerator
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import app.kithline.database.RecordingRepository
import app.kithline.engine.RecordingGrant
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import org.webrtc.AudioTrackSink

private const val BIT_RATE = 64_000

/**
 * Records both sides of an audio conversation into an encrypted AAC file. It can only be started
 * with a [RecordingGrant], which the engine issues after the other participant has agreed.
 */
@Singleton
class CallRecorder @Inject constructor(private val recordings: RecordingRepository) {
    /** [source] is null for this phone's microphone, otherwise one of the people heard. */
    private class Chunk(val source: Int?, val samples: ShortArray)

    @Volatile
    private var session: Session? = null

    /** Where the voice arriving over one connection is delivered. */
    fun sink(source: Int) = AudioTrackSink { data, bitsPerSample, sampleRate, channels, frames, _ ->
        if (bitsPerSample == 16) {
            val copy = ByteArray(frames * channels * 2)
            data.duplicate().get(copy, 0, minOf(copy.size, data.remaining()))
            session?.offer(source, copy, sampleRate, channels)
        }
    }

    fun onMicrophone(data: ByteArray, sampleRate: Int, channels: Int) {
        session?.offer(null, data, sampleRate, channels)
    }

    @Synchronized
    fun start(grant: RecordingGrant) {
        check(session == null) { "already recording" }
        val (id, output) = recordings.create(grant.peerId, System.currentTimeMillis())
        session = try {
            Session(id, output).also { it.thread.start() }
        } catch (e: Exception) {
            output.close()
            recordings.delete(id)
            throw e
        }
    }

    @Synchronized
    fun stop() {
        val active = session ?: return
        session = null
        active.finish()
    }

    private inner class Session(private val id: String, private val output: OutputStream) {
        private val queue = LinkedBlockingQueue<Chunk>(2_000)
        private val mixer = PcmMixer()
        private val startedAt = SystemClock.elapsedRealtime()
        private val codec: MediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, PcmMixer.RATE, 1)
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PcmMixer.FRAME * 2)
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        private var encodedSamples = 0L

        @Volatile
        private var stopping = false

        val thread = Thread({ run() }, "call-recorder")

        fun offer(source: Int?, data: ByteArray, sampleRate: Int, channels: Int) {
            if (!stopping) queue.offer(Chunk(source, PcmMixer.toMono(data, sampleRate, channels)))
        }

        fun finish() {
            stopping = true
            thread.join(5_000)
        }

        private fun run() {
            try {
                while (!stopping || queue.isNotEmpty()) {
                    val chunk = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                    val source = chunk.source
                    if (source == null) mixer.add(true, chunk.samples) else mixer.add(source, chunk.samples)
                    while (true) encode(mixer.frame(flush = false) ?: break)
                }
                while (true) encode(mixer.frame(flush = true) ?: break)
                endOfStream()
            } finally {
                runCatching { codec.stop() }
                codec.release()
                runCatching { output.close() }
                recordings.finish(id, SystemClock.elapsedRealtime() - startedAt)
            }
        }

        private fun encode(frame: ShortArray) {
            val index = codec.dequeueInputBuffer(100_000)
            if (index >= 0) {
                val input = codec.getInputBuffer(index)!!
                input.clear()
                input.order(ByteOrder.nativeOrder()).asShortBuffer().put(frame)
                codec.queueInputBuffer(index, 0, frame.size * 2, encodedSamples * 1_000_000 / PcmMixer.RATE, 0)
                encodedSamples += frame.size
            }
            drain(0)
        }

        private fun endOfStream() {
            val index = codec.dequeueInputBuffer(100_000)
            if (index >= 0) codec.queueInputBuffer(index, 0, 0, encodedSamples * 1_000_000 / PcmMixer.RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(100_000)
        }

        private fun drain(timeoutMicros: Long) {
            val info = MediaCodec.BufferInfo()
            while (true) {
                val index = codec.dequeueOutputBuffer(info, timeoutMicros)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                if (index < 0) return
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val buffer: ByteBuffer = codec.getOutputBuffer(index)!!
                    val data = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(data)
                    output.write(adtsHeader(data.size))
                    output.write(data)
                }
                codec.releaseOutputBuffer(index, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }
    }
}

/** The 7-byte ADTS header for one AAC-LC frame at 48 kHz mono. */
fun adtsHeader(payload: Int): ByteArray {
    val length = payload + 7
    return byteArrayOf(
        0xFF.toByte(), 0xF1.toByte(), 0x4C, (0x40 or (length shr 11)).toByte(), (length shr 3).toByte(),
        (((length and 7) shl 5) or 0x1F).toByte(), 0xFC.toByte(),
    )
}

/** Mixes the microphone and everyone heard into 48 kHz mono, tolerating some of them running late. */
class PcmMixer {
    private class Fifo {
        private var data = ShortArray(RATE)
        var size = 0
            private set

        fun add(samples: ShortArray) {
            if (size + samples.size > data.size) data = data.copyOf(maxOf(data.size * 2, size + samples.size))
            samples.copyInto(data, size)
            size += samples.size
        }

        fun take(into: IntArray, count: Int) {
            val available = minOf(count, size)
            for (i in 0 until available) into[i] += data[i].toInt()
            data.copyInto(data, 0, available, size)
            size -= available
        }
    }

    private val local = Fifo()
    private val remote = LinkedHashMap<Int, Fifo>()

    fun add(isLocal: Boolean, samples: ShortArray) = if (isLocal) local.add(samples) else add(0, samples)

    /** Sound from one of the others, told apart by [source] so that voices are summed, not queued. */
    fun add(source: Int, samples: ShortArray) = remote.getOrPut(source) { Fifo() }.add(samples)

    /** The next 20 ms, or null if not enough has arrived yet. */
    fun frame(flush: Boolean): ShortArray? {
        val sides = listOf(local) + remote.values
        val everyone = remote.isNotEmpty() && sides.all { it.size >= FRAME }
        val oneIsFarAhead = sides.any { it.size >= MAX_LAG }
        val leftover = flush && sides.any { it.size > 0 }
        if (!everyone && !oneIsFarAhead && !leftover) return null
        val mixed = IntArray(FRAME)
        sides.forEach { it.take(mixed, FRAME) }
        return ShortArray(FRAME) { mixed[it].coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort() }
    }

    companion object {
        const val RATE = 48_000
        const val FRAME = RATE / 50
        private const val MAX_LAG = RATE / 4

        /** Little-endian PCM16 at any rate and channel count to 48 kHz mono, by linear interpolation. */
        fun toMono(data: ByteArray, sampleRate: Int, channels: Int): ShortArray {
            if (sampleRate <= 0 || channels <= 0) return ShortArray(0)
            val shorts = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val frames = shorts.limit() / channels
            val mono = ShortArray(frames) { f -> (0 until channels).sumOf { shorts.get(f * channels + it).toInt() }.div(channels).toShort() }
            if (sampleRate == RATE || frames == 0) return mono
            val outFrames = (frames.toLong() * RATE / sampleRate).toInt()
            return ShortArray(outFrames) { i ->
                val position = i.toDouble() * sampleRate / RATE
                val index = position.toInt().coerceAtMost(frames - 1)
                val next = (index + 1).coerceAtMost(frames - 1)
                val fraction = position - index
                (mono[index] + (mono[next] - mono[index]) * fraction).toInt().toShort()
            }
        }
    }
}

/** Tells the person on this device, audibly, that recording has started or stopped. */
@Singleton
class CallAnnouncer @Inject constructor(@ApplicationContext private val context: Context) {
    private var speech: TextToSpeech? = null
    private var speechReady = false

    @Synchronized
    fun announce(started: Boolean) {
        // The tone sounds even on devices without a speech engine.
        runCatching {
            val tone = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 100)
            tone.startTone(if (started) ToneGenerator.TONE_PROP_BEEP2 else ToneGenerator.TONE_PROP_NACK, 600)
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ tone.release() }, 900)
        }
        val text = context.getString(if (started) R.string.call_announce_started else R.string.call_announce_stopped)
        val engine = speech
        if (engine != null && speechReady) {
            speak(engine, text)
        } else if (engine == null) {
            speech = TextToSpeech(context) { status ->
                speechReady = status == TextToSpeech.SUCCESS
                speech?.takeIf { speechReady }?.let { speak(it, text) }
            }
        }
    }

    private fun speak(engine: TextToSpeech, text: String) {
        val parameters = Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_VOICE_CALL) }
        engine.speak(text, TextToSpeech.QUEUE_ADD, parameters, "recording")
    }
}

package app.kithline.feature.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import app.kithline.engine.FileArea
import app.kithline.engine.OutgoingAttachment
import app.kithline.model.AttachmentKind
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

private const val THUMBNAIL_EDGE = 200
private const val THUMBNAIL_MAX_BYTES = 24 * 1024
private const val PREVIEW_EDGE = 1280
private const val SHARE_EDGE = 2048
// Photos are kept under this, so that they can wait on the relays and arrive on any network.
private const val SHARE_BYTES = 1_800_000L
private const val STALE_CAPTURE_MS = 24L * 60 * 60 * 1000
private val RECODABLE = setOf("image/jpeg", "image/png", "image/webp", "image/heic", "image/heif")

private val LOCATION_TAGS = listOf(
    ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE,
    ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
    ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_DATESTAMP, ExifInterface.TAG_GPS_PROCESSING_METHOD,
    ExifInterface.TAG_GPS_AREA_INFORMATION, ExifInterface.TAG_GPS_DEST_LATITUDE, ExifInterface.TAG_GPS_DEST_LONGITUDE,
)

/** Turns a file the user picked into a private copy with the renditions the chat needs. */
class AttachmentPreparer(private val context: Context, private val files: FileArea) {

    private fun scratch(suffix: String): File = File(files.temporary, "out-${UUID.randomUUID()}$suffix")

    fun prepare(uri: Uri): OutgoingAttachment {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"
        var name = "file"
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.let { name = it }
        }
        val copy = scratch("")
        try {
            (resolver.openInputStream(uri) ?: throw IOException("cannot read")).use { input ->
                FileOutputStream(copy).use { output -> input.copyTo(output, 256 * 1024) }
            }
            return when {
                mime.startsWith("image/") && mime != "image/gif" && mime != "image/svg+xml" -> image(copy, mime, name)
                mime.startsWith("video/") -> video(copy, mime, name)
                mime.startsWith("audio/") -> OutgoingAttachment(copy, AttachmentKind.AUDIO, mime, name)
                else -> OutgoingAttachment(copy, AttachmentKind.FILE, mime, name)
            }
        } catch (t: Throwable) {
            copy.delete()
            throw t
        }
    }

    /** Where the camera writes a new photo. Not with the other temporary files, which a restart clears. */
    fun newCaptureFile(): File {
        val directory = File(context.cacheDir, "camera").apply { mkdirs() }
        directory.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > STALE_CAPTURE_MS }?.forEach { it.delete() }
        return File(directory, "${UUID.randomUUID()}.jpg")
    }

    /** A photo just taken: always re-encoded, which leaves behind everything the camera noted about it. */
    fun prepareCapture(file: File): OutgoingAttachment {
        if (file.length() == 0L) throw IOException("the camera returned nothing")
        return image(file, "image/jpeg", "photo-${System.currentTimeMillis() / 1000}.jpg", recode = true)
    }

    private fun image(file: File, mime: String, name: String, recode: Boolean = false): OutgoingAttachment {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return OutgoingAttachment(file, AttachmentKind.FILE, mime, name)
        val rotation = runCatching { ExifInterface(file).rotationDegrees }.getOrDefault(0)
        val decode = BitmapFactory.Options().apply {
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SHARE_EDGE) sample *= 2
            inSampleSize = sample
        }
        val decoded = BitmapFactory.decodeFile(file.path, decode) ?: return OutgoingAttachment(file, AttachmentKind.FILE, mime, name)
        val upright = if (rotation == 0) {
            decoded
        } else {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        }
        val preview = scratch(".jpg")
        FileOutputStream(preview).use { scale(upright, PREVIEW_EDGE).compress(Bitmap.CompressFormat.JPEG, 82, it) }
        // A large photo is made smaller, as other messengers do; sent as a document it stays as it is.
        if (recode || (file.length() > SHARE_BYTES && mime in RECODABLE)) {
            val (smaller, size) = compressForSharing(upright)
            file.delete()
            return OutgoingAttachment(
                source = smaller, kind = AttachmentKind.IMAGE, mime = "image/jpeg", fileName = name.substringBeforeLast('.') + ".jpg",
                width = size.first, height = size.second, thumbnail = thumbnail(upright), preview = preview,
            )
        }
        // Where a photo was taken is nobody's business unless the user shares it on purpose.
        stripLocation(file, mime)
        val sideways = rotation % 180 != 0
        return OutgoingAttachment(
            source = file, kind = AttachmentKind.IMAGE, mime = mime, fileName = name,
            width = if (sideways) bounds.outHeight else bounds.outWidth,
            height = if (sideways) bounds.outWidth else bounds.outHeight,
            thumbnail = thumbnail(upright), preview = preview,
        )
    }

    /** A JPEG under [SHARE_BYTES], with its width and height. */
    private fun compressForSharing(bitmap: Bitmap): Pair<File, Pair<Int, Int>> {
        val target = scratch(".jpg")
        var scaled = scale(bitmap, SHARE_EDGE)
        for ((edge, quality) in listOf(SHARE_EDGE to 85, SHARE_EDGE to 75, SHARE_EDGE to 65, 1600 to 65, 1280 to 55)) {
            scaled = scale(bitmap, edge)
            FileOutputStream(target).use { scaled.compress(Bitmap.CompressFormat.JPEG, quality, it) }
            if (target.length() <= SHARE_BYTES) break
        }
        return target to (scaled.width to scaled.height)
    }

    private fun stripLocation(file: File, mime: String) {
        if (mime !in setOf("image/jpeg", "image/png", "image/webp")) return
        runCatching {
            val exif = ExifInterface(file)
            if (LOCATION_TAGS.any { exif.getAttribute(it) != null }) {
                LOCATION_TAGS.forEach { exif.setAttribute(it, null) }
                exif.saveAttributes()
            }
        }
    }

    private fun video(file: File, mime: String, name: String): OutgoingAttachment {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.path)
            fun number(key: Int) = retriever.extractMetadata(key)?.toLongOrNull() ?: 0
            val frame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            OutgoingAttachment(
                source = file, kind = AttachmentKind.VIDEO, mime = mime, fileName = name,
                width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH).toInt(),
                height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT).toInt(),
                durationMs = number(MediaMetadataRetriever.METADATA_KEY_DURATION),
                thumbnail = frame?.let(::thumbnail),
            )
        } catch (_: RuntimeException) {
            OutgoingAttachment(file, AttachmentKind.FILE, mime, name)
        } finally {
            retriever.release()
        }
    }

    private fun scale(bitmap: Bitmap, edge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= edge) return bitmap
        return Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * edge / longest).coerceAtLeast(1), (bitmap.height * edge / longest).coerceAtLeast(1), true,
        )
    }

    private fun thumbnail(bitmap: Bitmap): ByteArray? {
        val small = scale(bitmap, THUMBNAIL_EDGE)
        for (quality in listOf(60, 45, 30, 20)) {
            val out = ByteArrayOutputStream()
            small.compress(Bitmap.CompressFormat.JPEG, quality, out)
            if (out.size() <= THUMBNAIL_MAX_BYTES) return out.toByteArray()
        }
        return null
    }

    fun newVoiceFile(): File = scratch(".m4a")
}

private const val WAVEFORM_BARS = 48

/** Records AAC voice notes and collects loudness samples for the waveform. */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L
    private val samples = ArrayList<Int>()

    val isRecording get() = recorder != null

    @Suppress("DEPRECATION")
    fun start(target: File) {
        stopInternal()
        val created = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
        try {
            created.setAudioSource(MediaRecorder.AudioSource.MIC)
            created.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            created.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            created.setAudioChannels(1)
            created.setAudioSamplingRate(44_100)
            created.setAudioEncodingBitRate(32_000)
            created.setOutputFile(target.path)
            created.prepare()
            created.start()
        } catch (e: Exception) {
            created.release()
            target.delete()
            throw e
        }
        recorder = created
        file = target
        startedAt = SystemClock.elapsedRealtime()
        samples.clear()
    }

    /** Call about ten times a second while recording. Returns the elapsed milliseconds. */
    fun sample(): Long {
        val active = recorder ?: return 0
        samples.add(runCatching { active.maxAmplitude }.getOrDefault(0))
        return SystemClock.elapsedRealtime() - startedAt
    }

    /** Null if the recording was too short to be a message. */
    fun finish(): OutgoingAttachment? {
        val target = file
        val length = SystemClock.elapsedRealtime() - startedAt
        val ok = stopInternal()
        if (target == null || !ok || length < 700) {
            target?.delete()
            return null
        }
        return OutgoingAttachment(
            source = target, kind = AttachmentKind.VOICE, mime = "audio/mp4", fileName = "voice.m4a", durationMs = length,
            waveform = waveform(samples),
        )
    }

    fun cancel() {
        val target = file
        stopInternal()
        target?.delete()
    }

    private fun stopInternal(): Boolean {
        val active = recorder ?: return false
        recorder = null
        file = null
        return try {
            active.stop()
            true
        } catch (_: RuntimeException) {
            false
        } finally {
            active.release()
        }
    }

    companion object {
        /** Reduces the samples to a fixed number of bars scaled 0 to 100. */
        fun waveform(samples: List<Int>): ByteArray {
            if (samples.isEmpty()) return ByteArray(WAVEFORM_BARS)
            val loudest = (samples.maxOrNull() ?: 1).coerceAtLeast(1)
            return ByteArray(WAVEFORM_BARS) { bar ->
                val from = bar * samples.size / WAVEFORM_BARS
                val to = maxOf((bar + 1) * samples.size / WAVEFORM_BARS, from + 1).coerceAtMost(samples.size)
                val peak = samples.subList(from.coerceAtMost(samples.size - 1), to).maxOrNull() ?: 0
                (peak * 100 / loudest).toByte()
            }
        }
    }
}

package app.kithline.database

import app.kithline.crypto.FileCrypto
import app.kithline.engine.FileArea
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

data class Recording(val id: String, val peerId: String, val startedAt: Long, val durationMs: Long, val bytes: Long)

private val CONTEXT = "kithline/recording/v1".toByteArray()

/** Call recordings: local only, each file under its own random key held in the encrypted database. */
class RecordingRepository(database: KithlineDatabase, private val files: FileArea) {
    private val dao = database.dao()

    private fun file(id: String) = File(files.recordings, "$id.klr")

    fun all(): Flow<List<Recording>> = dao.recordingsFlow()
        .map { list -> list.map { Recording(it.id, it.peerId, it.startedAt, it.durationMs, file(it.id).length()) } }
        .flowOn(Dispatchers.IO)

    /** Creates a recording and returns its id with the stream that encrypts into its file. */
    fun create(peerId: String, startedAt: Long): Pair<String, OutputStream> {
        val id = UUID.randomUUID().toString()
        val key = FileCrypto.newKey()
        files.recordings.mkdirs()
        dao.putRecording(RecordingEntity(id, peerId, startedAt, 0, key))
        return id to FileCrypto.encryptingStream(FileOutputStream(file(id)), key, CONTEXT)
    }

    fun finish(id: String, durationMs: Long) {
        val row = dao.recording(id) ?: return
        dao.putRecording(RecordingEntity(row.id, row.peerId, row.startedAt, durationMs, row.key))
    }

    /** Decrypts into a temporary file for playback. */
    fun open(id: String): File {
        val row = dao.recording(id) ?: error("no recording")
        val directory = File(files.temporary, UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(directory, "recording.aac")
        file(id).inputStream().use { input -> target.outputStream().use { FileCrypto.decrypt(input, it, row.key, CONTEXT) } }
        return target
    }

    /** Removing the key is what erases; flash storage may keep unreadable ciphertext for a while. */
    fun delete(id: String) {
        dao.deleteRecording(id)
        file(id).delete()
    }

    /** Applies the retention period. Zero keeps recordings until the user deletes them. */
    fun applyRetention(days: Int, now: Long = System.currentTimeMillis()) {
        if (days <= 0) return
        dao.recordingsBefore(now - days * 86_400_000L).forEach { delete(it.id) }
    }
}

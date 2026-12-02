package app.kithline.server

import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively

/**
 * Object storage for attachment ciphertext, one object per upload part. The interface is small so
 * that an S3-compatible implementation can replace the file system one.
 */
interface BlobStore {
    fun put(objectId: String, part: Int, bytes: ByteArray)

    /** Copies [length] bytes starting at [offset] of one stored part to [output]. */
    fun copy(objectId: String, part: Int, offset: Long, length: Long, output: OutputStream)

    fun delete(objectId: String)

    /** Ids of everything stored, used to remove objects whose database row is gone. */
    fun list(): List<String>
}

class FileBlobStore(private val root: Path) : BlobStore {
    private val validId = Regex("[A-Za-z0-9_-]{20,64}")

    init {
        Files.createDirectories(root)
    }

    private fun directory(objectId: String): Path {
        require(validId.matches(objectId)) { "bad object id" }
        return root.resolve(objectId)
    }

    override fun put(objectId: String, part: Int, bytes: ByteArray) {
        val directory = Files.createDirectories(directory(objectId))
        val temporary = Files.createTempFile(directory, "part", ".tmp")
        Files.write(temporary, bytes)
        Files.move(temporary, directory.resolve("$part"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    override fun copy(objectId: String, part: Int, offset: Long, length: Long, output: OutputStream) {
        Files.newInputStream(directory(objectId).resolve("$part")).use { input ->
            input.skipNBytes(offset)
            copyExactly(input, output, length)
        }
    }

    private fun copyExactly(input: InputStream, output: OutputStream, length: Long) {
        val buffer = ByteArray(64 * 1024)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            check(read >= 0) { "stored part is shorter than recorded" }
            output.write(buffer, 0, read)
            remaining -= read
        }
    }

    @OptIn(ExperimentalPathApi::class)
    override fun delete(objectId: String) = directory(objectId).deleteRecursively()

    override fun list(): List<String> = Files.list(root).use { paths ->
        paths.map { it.fileName.toString() }.filter { validId.matches(it) }.toList()
    }
}

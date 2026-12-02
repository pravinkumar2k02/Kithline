package app.kithline.crypto

import app.kithline.common.Bytes
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.GeneralSecurityException
import java.security.MessageDigest

class FileDigest(val size: Long, val sha256: ByteArray)

class EncryptedFile(val plain: FileDigest, val cipher: FileDigest)

/**
 * Chunked authenticated encryption of files with Tink's AES-256-GCM-HKDF streaming construction
 * (1 MiB segments). Each stream derives its own key from the per-file secret and a random salt, and
 * each segment's nonce carries the segment counter and a last-segment flag, so segments cannot be
 * reordered, dropped, truncated or reuse a nonce.
 */
object FileCrypto {
    const val KEY_BYTES = 32
    const val SEGMENT_BYTES = 1 shl 20

    private val CONTEXT_ATTACHMENT = "kithline/attachment/v1".toByteArray()

    fun newKey(): ByteArray = Bytes.random(KEY_BYTES)

    private fun primitive(key: ByteArray): AesGcmHkdfStreaming {
        require(key.size == KEY_BYTES) { "bad key length" }
        return AesGcmHkdfStreaming(key, "HmacSha256", KEY_BYTES, SEGMENT_BYTES, 0)
    }

    /** Reads [input] to its end and writes the ciphertext to [output]. Neither stream is closed. */
    fun encrypt(input: InputStream, output: OutputStream, key: ByteArray, context: ByteArray = CONTEXT_ATTACHMENT): EncryptedFile {
        val cipherDigest = MessageDigest.getInstance("SHA-256")
        val plainDigest = MessageDigest.getInstance("SHA-256")
        var cipherSize = 0L
        val counting = object : OutputStream() {
            private val digesting = DigestOutputStream(output, cipherDigest)
            override fun write(b: Int) {
                digesting.write(b)
                cipherSize++
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                digesting.write(b, off, len)
                cipherSize += len
            }

            override fun flush() = digesting.flush()
        }
        var plainSize = 0L
        primitive(key).newEncryptingStream(counting, context).use { encrypting ->
            val buffer = ByteArray(64 * 1024)
            val source = DigestInputStream(input, plainDigest)
            while (true) {
                val read = source.read(buffer)
                if (read < 0) break
                encrypting.write(buffer, 0, read)
                plainSize += read
            }
        }
        output.flush()
        return EncryptedFile(FileDigest(plainSize, plainDigest.digest()), FileDigest(cipherSize, cipherDigest.digest()))
    }

    /**
     * Decrypts [input] into [output]. Throws [CryptoException.Invalid] on any tampering or
     * truncation; the caller must then discard whatever was written.
     */
    fun decrypt(input: InputStream, output: OutputStream, key: ByteArray, context: ByteArray = CONTEXT_ATTACHMENT): FileDigest {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        try {
            primitive(key).newDecryptingStream(input, context).use { decrypting ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = decrypting.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    digest.update(buffer, 0, read)
                    size += read
                }
            }
        } catch (e: IOException) {
            throw CryptoException.Invalid("file failed authentication", e)
        } catch (e: GeneralSecurityException) {
            throw CryptoException.Invalid("file failed authentication", e)
        }
        output.flush()
        return FileDigest(size, digest.digest())
    }

    fun encryptingStream(output: OutputStream, key: ByteArray, context: ByteArray): OutputStream =
        primitive(key).newEncryptingStream(output, context)

    fun decryptingStream(input: InputStream, key: ByteArray, context: ByteArray): InputStream =
        primitive(key).newDecryptingStream(input, context)
}

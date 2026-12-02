package app.kithline.engine

import app.kithline.model.AttachmentKind
import app.kithline.model.Content
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.TransferStatus
import app.kithline.server.query
import java.io.File
import java.io.RandomAccessFile
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

private const val PART = 64 * 1024

class TransferTest {
    companion object {
        private lateinit var world: TestServer

        @BeforeClass
        @JvmStatic
        fun start() {
            world = TestServer(partBytes = PART)
        }

        @AfterClass
        @JvmStatic
        fun stop() = world.close()
    }

    private fun pair(): Pair<Client, Client> {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        alice.add(bob)
        return alice to bob
    }

    private fun source(client: Client, bytes: ByteArray, name: String = "report.bin") =
        File(client.root, "outgoing-$name").apply { writeBytes(bytes) }

    private fun Client.status(with: Client, message: Message) = chats.message(with.id, message.id)!!.attachment!!.status

    private fun sendFile(alice: Client, bob: Client, bytes: ByteArray, preview: ByteArray? = null, viewOnce: Boolean = false): Message {
        val message = alice.engine.transfers.sendFile(
            bob.id,
            OutgoingAttachment(
                source(alice, bytes), AttachmentKind.IMAGE, "image/jpeg", "photo.jpg",
                preview = preview?.let { source(alice, it, "preview.jpg") }, thumbnail = byteArrayOf(1, 2, 3),
            ),
            caption = "look", viewOnce = viewOnce,
        )
        runBlocking { alice.engine.transfers.join(message.id) }
        alice.flush()
        return message
    }

    private fun storedBlobs(): List<File> = world.server.config.dataDir.resolve("blobs").toFile().walk().filter { it.isFile }.toList()

    @Test
    fun filesAreEncryptedBeforeUploadAndDecryptOnTheOtherSide() {
        val (alice, bob) = pair()
        val marker = "PLAINTEXT-MARKER-0123456789".toByteArray()
        val bytes = Random(1).nextBytes(5 * PART + 1234).also { marker.copyInto(it, 1000) }
        val preview = Random(2).nextBytes(3000)
        val message = sendFile(alice, bob, bytes, preview)
        assertEquals(TransferStatus.DONE, alice.status(bob, message))
        assertEquals(MessageStatus.SENT, alice.chats.message(bob.id, message.id)!!.status)

        val onServer = storedBlobs().joinToString("") { String(it.readBytes(), Charsets.ISO_8859_1) }
        assertFalse(onServer.contains(String(marker)))
        assertFalse(onServer.contains("photo.jpg"))
        // Neither device keeps the plaintext on disk.
        assertTrue(alice.root.walk().filter { it.isFile }.none { String(it.readBytes(), Charsets.ISO_8859_1).contains(String(marker)) })

        bob.sync()
        await("preview arrives by itself") { bob.chats.message(alice.id, message.id)!!.attachment!!.previewPath != null }
        assertArrayEquals(preview, runBlocking { bob.engine.transfers.open(alice.id, message.id, preview = true) }.readBytes())

        bob.engine.transfers.resume(alice.id, message.id)
        await("download") { bob.status(alice, message) == TransferStatus.DONE }
        val opened = runBlocking { bob.engine.transfers.open(alice.id, message.id) }
        assertEquals("photo.jpg", opened.name)
        assertArrayEquals(bytes, opened.readBytes())
        bob.engine.transfers.clearTemporary()
        assertFalse(opened.exists())
    }

    @Test
    fun anInterruptedUploadResumesWithoutResendingFinishedParts() {
        val (alice, bob) = pair()
        val bytes = Random(3).nextBytes(40 * PART)
        val message = alice.engine.transfers.sendFile(bob.id, OutgoingAttachment(source(alice, bytes), AttachmentKind.FILE, "application/zip", "big.zip"))
        fun uploadId() = (alice.chats.message(bob.id, message.id)!!.content as Content.File).attachment.attachmentId
        fun partsStored() = world.server.services.db.blockingTx {
            query("select count(*) from attachment_parts where attachment_id = ?", uploadId()) { it.getInt(1) }.single()
        }
        await("some parts uploaded") { uploadId().isNotEmpty() && partsStored() > 3 }
        alice.engine.transfers.pause(bob.id, message.id)
        val state = alice.chats.message(bob.id, message.id)!!
        val pointer = (state.content as Content.File).attachment
        if (state.attachment!!.status == TransferStatus.PAUSED) {
            Thread.sleep(200)
            val before = runBlocking { alice.api().uploadState(pointer.attachmentId) }
            assertTrue(before.receivedParts.isNotEmpty())
        }
        alice.engine.transfers.resume(bob.id, message.id)
        runBlocking { alice.engine.transfers.join(message.id) }
        await("upload finishes") { alice.status(bob, message) == TransferStatus.DONE }
        val after = alice.chats.message(bob.id, message.id)!!
        assertEquals("the same upload and ciphertext", pointer.attachmentId, (after.content as Content.File).attachment.attachmentId)
        assertEquals(pointer.cipherSha256, (after.content as Content.File).attachment.cipherSha256)
        alice.flush()
        bob.sync()
        bob.engine.transfers.resume(alice.id, message.id)
        await("download") { bob.status(alice, message) == TransferStatus.DONE }
        assertArrayEquals(bytes, runBlocking { bob.engine.transfers.open(alice.id, message.id) }.readBytes())
    }

    @Test
    fun aPartialDownloadContinuesAndCorruptionIsRejected() {
        val (alice, bob) = pair()
        val bytes = Random(4).nextBytes(6 * PART)
        val message = sendFile(alice, bob, bytes)
        bob.sync()
        val pointer = (bob.chats.message(alice.id, message.id)!!.content as Content.File).attachment
        val aliceCipher = File(alice.chats.message(bob.id, message.id)!!.attachment!!.localPath!!).readBytes()

        // Half the file is already there from an earlier attempt.
        val partial = File(bob.files.attachments, "${message.id}.in.part")
        partial.writeBytes(aliceCipher.copyOf(aliceCipher.size / 2))
        bob.engine.transfers.resume(alice.id, message.id)
        await("resumed download") { bob.status(alice, message) == TransferStatus.DONE }
        assertArrayEquals(bytes, runBlocking { bob.engine.transfers.open(alice.id, message.id) }.readBytes())

        // Corrupt one stored part on the server and fetch again from scratch.
        File(bob.chats.message(alice.id, message.id)!!.attachment!!.localPath!!).delete()
        val blob = world.server.config.dataDir.resolve("blobs").resolve(pointer.attachmentId).resolve("2").toFile()
        RandomAccessFile(blob, "rw").use {
            it.seek(100)
            val original = it.read()
            it.seek(100)
            it.write(original xor 1)
        }
        bob.engine.transfers.resume(alice.id, message.id)
        await("corruption detected") { bob.status(alice, message) == TransferStatus.FAILED }
        assertFalse(File(bob.files.attachments, "${message.id}.kl").exists())
        assertFalse(partial.exists())
    }

    @Test
    fun viewOnceFilesAreErasedAfterViewing() {
        val (alice, bob) = pair()
        val message = sendFile(alice, bob, Random(5).nextBytes(2000), preview = byteArrayOf(9, 9), viewOnce = true)
        bob.sync()
        val received = (bob.chats.message(alice.id, message.id)!!.content as Content.File)
        assertTrue(received.viewOnce)
        assertEquals(null, received.attachment.thumbnail)
        bob.engine.transfers.resume(alice.id, message.id)
        await("download") { bob.status(alice, message) == TransferStatus.DONE }
        val path = bob.chats.message(alice.id, message.id)!!.attachment!!.localPath!!
        bob.engine.transfers.consumeViewOnce(alice.id, message.id)
        assertFalse(File(path).exists())
        val erased = bob.chats.message(alice.id, message.id)!!
        assertEquals("", (erased.content as Content.File).attachment.key)
        bob.flush()
        alice.sync()
        assertTrue(alice.chats.message(bob.id, message.id)!!.viewed)
    }

    @Test
    fun aSendersFileNameCannotEscapeTheDirectory() {
        assertEquals("_.._.._etc_passwd", safeFileName("/../../etc/passwd"))
        assertEquals("file", safeFileName("..."))
        assertNotNull(safeFileName("a".repeat(500)).takeIf { it.length <= 120 })
    }
}

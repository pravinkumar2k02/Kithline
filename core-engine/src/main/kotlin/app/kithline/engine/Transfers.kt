package app.kithline.engine

import app.kithline.common.Bytes
import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.common.toHex
import app.kithline.crypto.CryptoException
import app.kithline.crypto.FileCrypto
import app.kithline.model.AttachmentKind
import app.kithline.model.AttachmentPointer
import app.kithline.model.AttachmentState
import app.kithline.model.Content
import app.kithline.model.Message
import app.kithline.model.ReceiptKind
import app.kithline.model.TransferStatus
import app.kithline.network.ApiFailure
import app.kithline.network.CertificateMismatch
import app.kithline.network.NetworkFailure
import app.kithline.protocol.Limits
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val PARALLEL_PARTS = 3
private const val PART_ATTEMPTS = 3
private const val PROGRESS_INTERVAL_MS = 200L
private const val AUTO_DOWNLOAD_VOICE_BYTES = 4L * 1024 * 1024

/** A file the user chose to send. [source] must be a private copy; it is erased once encrypted. */
class OutgoingAttachment(
    val source: File,
    val kind: AttachmentKind,
    val mime: String,
    val fileName: String,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0,
    val waveform: ByteArray? = null,
    val thumbnail: ByteArray? = null,
    /** Optional medium-sized rendition of a photo; also a private copy. */
    val preview: File? = null,
)

class CorruptDownload : IOException("downloaded file failed its integrity check")

/** Encrypts, uploads, downloads and decrypts attachments, resumably. */
class Transfers(
    private val ctx: EngineContext,
    private val messenger: Messenger,
    private val scope: CoroutineScope,
) {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val partGate = Semaphore(PARALLEL_PARTS)

    /** Direct phone-to-phone transfer, used when there is no server to hold files. */
    internal var peerFiles: PeerFiles? = null

    /** Whether transfers may use the current network, for the "Wi-Fi only" setting. */
    @Volatile
    var networkAllowed: () -> Boolean = { true }

    // --- Sending ---

    fun sendFile(
        conversationId: String,
        file: OutgoingAttachment,
        caption: String = "",
        viewOnce: Boolean = false,
        replyToId: String? = null,
    ): Message {
        require(file.source.isFile) { "no such file" }
        require(file.source.length() <= Limits.DEFAULT_MAX_ATTACHMENT_BYTES) { "file too large" }
        require(!viewOnce || file.kind == AttachmentKind.IMAGE || file.kind == AttachmentKind.VIDEO) { "view once is for photos and videos" }
        val id = ctx.newId()
        val staged = stage(file.source, "$id.staged")
        val stagedPreview = file.preview?.let { stage(it, "$id.preview.staged") }
        fun pointer(name: String, mime: String, size: Long) = AttachmentPointer(
            attachmentId = "", key = FileCrypto.newKey().toBase64(), size = size, cipherSize = 0, cipherSha256 = "",
            plainSha256 = "", mime = mime, fileName = name, kind = file.kind,
        )
        val main = pointer(safeFileName(file.fileName), file.mime, staged.length()).copy(
            width = file.width, height = file.height, durationMs = file.durationMs, waveform = file.waveform?.toBase64(),
            thumbnail = if (viewOnce) null else file.thumbnail?.toBase64(),
            preview = stagedPreview?.takeUnless { viewOnce }?.let { pointer("preview.jpg", "image/jpeg", it.length()) },
        )
        val message = ctx.atomic {
            val content = Content.File(main, caption.trim().take(MAX_TEXT_LENGTH), replyToId?.let { messenger.replyReference(conversationId, it) }, viewOnce = viewOnce)
            messenger.draftOutgoing(conversationId, content, id).copy(
                attachment = AttachmentState(
                    localPath = staged.absolutePath,
                    previewPath = stagedPreview?.takeUnless { viewOnce }?.absolutePath,
                    total = staged.length(),
                    status = TransferStatus.QUEUED,
                ),
            ).also(ctx.chats::saveMessage)
        }
        if (viewOnce) stagedPreview?.delete()
        start(conversationId, id)
        return message
    }

    /** Re-shares an already uploaded file, with the same key, into other conversations. */
    fun forward(source: Message, targets: List<String>) {
        val content = source.content as? Content.File ?: return
        if (content.viewOnce || content.attachment.attachmentId.isEmpty()) return
        for (target in targets) {
            val id = ctx.newId()
            fun copy(path: String?, suffix: String): String? = path?.let(::File)?.takeIf { it.isFile }?.let { from ->
                from.copyTo(File(ctx.files.attachments, "$id$suffix"), overwrite = true).absolutePath
            }
            val local = copy(source.attachment?.localPath, ".kl")
            val preview = copy(source.attachment?.previewPath, ".preview.kl")
            ctx.atomic {
                val message = messenger.draftOutgoing(target, content.copy(replyTo = null, forwarded = true), id)
                    .copy(attachment = AttachmentState(local, preview, content.attachment.cipherSize, content.attachment.cipherSize, TransferStatus.DONE))
                ctx.chats.saveMessage(message)
                messenger.dispatch(message)
            }
        }
    }

    private fun stage(source: File, name: String): File {
        ctx.files.attachments.mkdirs()
        val target = File(ctx.files.attachments, name)
        if (!source.renameTo(target)) {
            source.copyTo(target, overwrite = true)
            source.delete()
        }
        return target
    }

    // --- Jobs ---

    /** Starts or resumes whatever transfer the message needs. */
    fun start(conversationId: String, messageId: String) {
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) { run(conversationId, messageId) }
        val previous = jobs.putIfAbsent(messageId, job)
        if (previous != null && !previous.isCompleted) {
            job.cancel()
            return
        }
        jobs[messageId] = job
        job.invokeOnCompletion { jobs.remove(messageId, job) }
        job.start()
    }

    suspend fun join(messageId: String) {
        jobs[messageId]?.join()
    }

    fun pause(conversationId: String, messageId: String) {
        jobs.remove(messageId)?.cancel()
        setState(conversationId, messageId) { it.copy(status = TransferStatus.PAUSED) }
    }

    fun resume(conversationId: String, messageId: String) {
        setState(conversationId, messageId) { it.copy(status = TransferStatus.QUEUED) }
        start(conversationId, messageId)
    }

    /** Abandons an unsent file. */
    suspend fun cancel(conversationId: String, messageId: String) {
        jobs.remove(messageId)?.cancel()
        val message = ctx.chats.message(conversationId, messageId) ?: return
        if (!message.outgoing) {
            setState(conversationId, messageId) { it.copy(status = TransferStatus.IDLE, transferred = 0) }
            message.attachment?.localPath?.let { File("$it.part").delete() }
            partFile(messageId).delete()
            return
        }
        val pointer = (message.content as? Content.File)?.attachment
        messenger.deleteForMe(conversationId, messageId)
        if (pointer != null && pointer.attachmentId.isNotEmpty()) runCatching { ctx.api.deleteAttachment(pointer.attachmentId) }
    }

    /** Retries downloads from a contact who has just shown signs of life. */
    fun resumeFrom(accountId: String) {
        ctx.chats.activeTransfers().filter { !it.outgoing && it.senderId == accountId }.forEach { start(it.conversationId, it.id) }
    }

    /** Continues transfers interrupted by a restart or a lost connection. */
    fun resumePending() {
        ctx.chats.activeTransfers().forEach { start(it.conversationId, it.id) }
    }

    private suspend fun run(conversationId: String, messageId: String) {
        val message = ctx.chats.message(conversationId, messageId) ?: return
        if (!networkAllowed()) {
            settle(conversationId, messageId, TransferStatus.QUEUED)
            return
        }
        try {
            settle(conversationId, messageId, TransferStatus.RUNNING)
            if (message.outgoing) upload(conversationId, messageId) else download(conversationId, messageId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: NetworkFailure) {
            // Stays queued: the next connection resumes from what has already arrived.
            settle(conversationId, messageId, TransferStatus.QUEUED)
        } catch (_: CertificateMismatch) {
            settle(conversationId, messageId, TransferStatus.FAILED)
        } catch (_: ApiFailure) {
            settle(conversationId, messageId, TransferStatus.FAILED)
        } catch (_: CryptoException) {
            settle(conversationId, messageId, TransferStatus.FAILED)
        } catch (_: IOException) {
            settle(conversationId, messageId, TransferStatus.FAILED)
        }
    }

    /** Records how a job is going, without overriding a pause the user asked for meanwhile. */
    private fun settle(conversationId: String, messageId: String, status: TransferStatus) =
        setState(conversationId, messageId) { if (it.status == TransferStatus.PAUSED) it else it.copy(status = status) }

    private fun setState(conversationId: String, messageId: String, change: (AttachmentState) -> AttachmentState) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        val state = message.attachment ?: return@atomic
        ctx.chats.saveMessage(message.copy(attachment = change(state)))
    }

    private fun fileContent(conversationId: String, messageId: String): Pair<Message, Content.File> {
        val message = ctx.chats.message(conversationId, messageId) ?: throw CancellationException("message gone")
        val content = message.content as? Content.File ?: throw CancellationException("not a file")
        return message to content
    }

    private fun savePointer(conversationId: String, messageId: String, change: (AttachmentPointer) -> AttachmentPointer) = ctx.atomic {
        val (message, content) = fileContent(conversationId, messageId)
        ctx.chats.saveMessage(message.copy(content = content.copy(attachment = change(content.attachment))))
    }

    // --- Upload ---

    private suspend fun upload(conversationId: String, messageId: String) {
        encryptStaged(conversationId, messageId)
        val (message, content) = fileContent(conversationId, messageId)
        val state = message.attachment ?: return
        val pointer = content.attachment
        val preview = pointer.preview
        if (preview != null) {
            val file = File(state.previewPath ?: throw IOException("preview missing"))
            uploadObject(file, preview.attachmentId, { id -> savePointer(conversationId, messageId) { it.copy(preview = it.preview?.copy(attachmentId = id)) } }) {}
        }
        val file = File(state.localPath ?: throw IOException("file missing"))
        var lastReport = 0L
        uploadObject(file, pointer.attachmentId, { id -> savePointer(conversationId, messageId) { it.copy(attachmentId = id) } }) { done ->
            val now = System.currentTimeMillis()
            if (now - lastReport >= PROGRESS_INTERVAL_MS || done == file.length()) {
                lastReport = now
                setState(conversationId, messageId) { it.copy(transferred = done, total = file.length()) }
            }
        }
        currentCoroutineContext().ensureActive()
        ctx.atomic {
            val (current, _) = fileContent(conversationId, messageId)
            val done = current.copy(attachment = current.attachment?.copy(status = TransferStatus.DONE, transferred = file.length()))
            ctx.chats.saveMessage(done)
            messenger.dispatch(done)
        }
    }

    /** Encrypts once. Resumed uploads send the same ciphertext, so no key or nonce is ever reused. */
    private suspend fun encryptStaged(conversationId: String, messageId: String) {
        val (message, content) = fileContent(conversationId, messageId)
        if (content.attachment.cipherSize > 0) return
        val state = message.attachment ?: return
        fun encrypt(plainPath: String, pointer: AttachmentPointer, target: File): AttachmentPointer {
            val result = File(plainPath).inputStream().use { input ->
                FileOutputStream(target).use { output -> FileCrypto.encrypt(input, output, pointer.key.fromBase64()) }
            }
            return pointer.copy(
                size = result.plain.size, plainSha256 = result.plain.sha256.toHex(),
                cipherSize = result.cipher.size, cipherSha256 = result.cipher.sha256.toHex(),
            )
        }
        val staged = state.localPath ?: throw IOException("file missing")
        val target = File(ctx.files.attachments, "$messageId.kl")
        var pointer = encrypt(staged, content.attachment, target)
        val previewTarget = File(ctx.files.attachments, "$messageId.preview.kl")
        val preview = pointer.preview
        if (preview != null && state.previewPath != null) {
            pointer = pointer.copy(preview = encrypt(state.previewPath!!, preview, previewTarget))
        }
        currentCoroutineContext().ensureActive()
        ctx.atomic {
            val (current, currentContent) = fileContent(conversationId, messageId)
            ctx.chats.saveMessage(
                current.copy(
                    content = currentContent.copy(attachment = pointer),
                    attachment = current.attachment?.copy(
                        localPath = target.absolutePath,
                        previewPath = if (pointer.preview != null) previewTarget.absolutePath else null,
                        total = pointer.cipherSize,
                    ),
                ),
            )
        }
        File(staged).delete()
        state.previewPath?.let { File(it).delete() }
    }

    private suspend fun uploadObject(file: File, existingId: String, remember: (String) -> Unit, progress: (Long) -> Unit) {
        val state = existingId.takeIf { it.isNotEmpty() }?.let { id ->
            try {
                ctx.api.uploadState(id)
            } catch (e: ApiFailure) {
                if (e.status == 404) null else throw e
            }
        } ?: ctx.api.createUpload(file.length()).also { remember(it.attachmentId) }
        if (state.complete) {
            progress(file.length())
            return
        }
        val partBytes = state.partBytes.toLong()
        val count = ((file.length() + partBytes - 1) / partBytes).toInt()
        fun sizeOf(part: Int) = minOf(partBytes, file.length() - part * partBytes).toInt()
        val sent = AtomicLong(state.receivedParts.sumOf { sizeOf(it).toLong() })
        progress(sent.get())
        coroutineScope {
            (0 until count).filterNot { it in state.receivedParts }.map { part ->
                async {
                    partGate.withPermit {
                        val bytes = ByteArray(sizeOf(part))
                        RandomAccessFile(file, "r").use {
                            it.seek(part * partBytes)
                            it.readFully(bytes)
                        }
                        withRetries { ctx.api.uploadPart(state.attachmentId, part, bytes, Bytes.sha256(bytes)) }
                        progress(sent.addAndGet(bytes.size.toLong()))
                    }
                }
            }.awaitAll()
        }
        ctx.api.completeUpload(state.attachmentId)
    }

    private suspend fun withRetries(block: suspend () -> Unit) {
        for (attempt in 1..PART_ATTEMPTS) {
            try {
                return block()
            } catch (e: NetworkFailure) {
                if (attempt == PART_ATTEMPTS) throw e
                delay(500L * attempt)
            }
        }
    }

    // --- Download ---

    private fun partFile(messageId: String) = File(ctx.files.attachments, "$messageId.in.part")

    /** Fetches what should arrive without being asked: photo previews and short voice notes. */
    fun autoDownload(conversationId: String, messageId: String) {
        val message = ctx.chats.message(conversationId, messageId) ?: return
        val content = message.content as? Content.File ?: return
        if (content.viewOnce) return
        val preview = content.attachment.preview
        if (preview != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    val target = File(ctx.files.attachments, "$messageId.preview.kl")
                    fetch(message.senderId, preview, File(ctx.files.attachments, "$messageId.preview.part"), target) {}
                    setState(conversationId, messageId) { it.copy(previewPath = target.absolutePath) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The inline thumbnail stays; opening the photo fetches the original.
                }
            }
        } else if (content.attachment.kind == AttachmentKind.VOICE && content.attachment.cipherSize <= AUTO_DOWNLOAD_VOICE_BYTES) {
            resume(conversationId, messageId)
        }
    }

    private suspend fun download(conversationId: String, messageId: String) {
        val (message, content) = fileContent(conversationId, messageId)
        val target = File(ctx.files.attachments, "$messageId.kl")
        var lastReport = 0L
        fetch(message.senderId, content.attachment, partFile(messageId), target) { done ->
            val now = System.currentTimeMillis()
            if (now - lastReport >= PROGRESS_INTERVAL_MS) {
                lastReport = now
                setState(conversationId, messageId) { it.copy(transferred = done) }
            }
        }
        setState(conversationId, messageId) {
            it.copy(localPath = target.absolutePath, transferred = content.attachment.cipherSize, status = TransferStatus.DONE)
        }
    }

    /** The file as left on the relays, if it is all there and is what the sender described. */
    private suspend fun storedCopy(pointer: AttachmentPointer): ByteArray? {
        val bytes = try {
            ctx.api.fetchStored(pointer.attachmentId, pointer.cipherSize)
        } catch (_: NetworkFailure) {
            null
        } ?: return null
        // A relay could hand out anything; whatever does not match is ignored.
        return bytes.takeIf { Bytes.sha256(it).toHex() == pointer.cipherSha256 }
    }

    /** Downloads ciphertext into [part], continuing where it stopped, then checks its hash. */
    private suspend fun fetch(from: String, pointer: AttachmentPointer, part: File, target: File, progress: (Long) -> Unit) {
        if (pointer.cipherSize <= 0 || pointer.cipherSize > 2 * Limits.DEFAULT_MAX_ATTACHMENT_BYTES) throw CorruptDownload()
        if (target.isFile && target.length() == pointer.cipherSize) return
        ctx.files.attachments.mkdirs()
        if (part.length() > pointer.cipherSize) part.delete()
        // Small files wait on the relays, whatever networks the two phones are on.
        if (part.length() < pointer.cipherSize && ctx.api.serverless) {
            storedCopy(pointer)?.let {
                part.writeBytes(it)
                progress(it.size.toLong())
            }
        }
        if (part.length() < pointer.cipherSize && ctx.api.serverless) {
            val direct = peerFiles ?: throw NetworkFailure(IOException("direct transfer unavailable"))
            var total = part.length()
            FileOutputStream(part, true).use { output ->
                direct.receive(from, pointer.attachmentId, total, pointer.cipherSize) { chunk ->
                    output.write(chunk)
                    total += chunk.size
                    progress(total)
                }
            }
        } else if (part.length() < pointer.cipherSize) {
            val job = currentCoroutineContext()
            ctx.api.download(pointer.attachmentId, part.length()) { input, resumed ->
                FileOutputStream(part, resumed).use { output ->
                    var total = if (resumed) part.length() else 0L
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        job.ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        if (total > pointer.cipherSize) throw CorruptDownload()
                        output.write(buffer, 0, read)
                        progress(total)
                    }
                }
            }
        }
        if (part.length() < pointer.cipherSize) throw NetworkFailure(IOException("incomplete"))
        val digest = MessageDigest.getInstance("SHA-256")
        part.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        if (digest.digest().toHex() != pointer.cipherSha256) {
            part.delete()
            throw CorruptDownload()
        }
        target.delete()
        if (!part.renameTo(target)) throw IOException("could not store the file")
    }

    // --- Reading ---

    /** Decrypts into a fresh temporary directory. The caller shows it and [clearTemporary] removes it. */
    suspend fun open(conversationId: String, messageId: String, preview: Boolean = false): File = withContext(Dispatchers.IO) {
        val (message, content) = fileContent(conversationId, messageId)
        val pointer = if (preview) content.attachment.preview ?: throw IOException("no preview") else content.attachment
        val path = (if (preview) message.attachment?.previewPath else message.attachment?.localPath)
            ?: throw IOException("not downloaded")
        // While an outgoing file is still waiting to be encrypted, the staged copy is the file.
        val directory = File(ctx.files.temporary, ctx.newId()).apply { mkdirs() }
        val target = File(directory, pointer.fileName)
        if (pointer.cipherSize == 0L) {
            File(path).copyTo(target, overwrite = true)
            return@withContext target
        }
        try {
            val digest = File(path).inputStream().use { input ->
                FileOutputStream(target).use { output -> FileCrypto.decrypt(input, output, pointer.key.fromBase64()) }
            }
            if (digest.sha256.toHex() != pointer.plainSha256) throw CryptoException.Invalid("file digest mismatch")
        } catch (e: Exception) {
            directory.deleteRecursively()
            throw e
        }
        target
    }

    fun clearTemporary() {
        ctx.files.temporary.listFiles()?.forEach { it.deleteRecursively() }
    }

    /** Erases a view-once file and its key after it has been shown, and tells the sender. */
    fun consumeViewOnce(conversationId: String, messageId: String) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        val content = message.content as? Content.File ?: return@atomic
        if (!content.viewOnce || message.outgoing || message.viewed) return@atomic
        removeFiles(message)
        val erased = content.copy(attachment = content.attachment.copy(attachmentId = "", key = "", thumbnail = null, preview = null))
        ctx.chats.saveMessage(message.copy(content = erased, attachment = null, viewed = true))
        messenger.answer(conversationId, message.senderId, Content.Receipt(ReceiptKind.VIEWED, listOf(messageId)))
    }

    /** Deleting the file and its key row is cryptographic erasure; flash storage may keep ciphertext. */
    fun removeFiles(message: Message) {
        jobs.remove(message.id)?.cancel()
        val state = message.attachment
        listOfNotNull(state?.localPath, state?.previewPath).forEach { File(it).delete() }
        listOf("${message.id}.in.part", "${message.id}.preview.part", "${message.id}.staged", "${message.id}.preview.staged")
            .forEach { File(ctx.files.attachments, it).delete() }
    }
}

package app.kithline.engine

import app.kithline.crypto.PeerAddress
import app.kithline.model.Content
import app.kithline.model.FileSignal
import app.kithline.model.IceCandidateData
import app.kithline.model.Message
import app.kithline.network.ApiFailure
import app.kithline.network.NetworkFailure
import app.kithline.protocol.IceConfig
import app.kithline.protocol.IceServer
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private const val ANSWER_TIMEOUT_MS = 30_000L
private const val OPEN_TIMEOUT_MS = 30_000L
private const val STALL_TIMEOUT_MS = 30_000L
private const val SIGNAL_TTL_SECONDS = 60L
private const val CHUNK_BYTES = 16 * 1024
private const val MAX_SERVING = 3

/** One direct data connection to a contact's phone (a WebRTC data channel on Android). */
interface PeerLink {
    suspend fun createOffer(): String
    suspend fun acceptOffer(sdp: String): String
    suspend fun applyAnswer(sdp: String)
    fun addCandidates(candidates: List<IceCandidateData>)
    suspend fun awaitOpen()
    /** Suspends while too much is waiting to leave. */
    suspend fun send(chunk: ByteArray)
    /** The next chunk, or null once the other side has closed. */
    suspend fun receive(): ByteArray?
    /** Waits until the other side closes, which it does when it has everything. */
    suspend fun awaitClosed()
    fun close()
}

fun interface PeerLinkFactory {
    fun create(ice: IceConfig, onCandidate: (IceCandidateData) -> Unit): PeerLink
}

/**
 * Moves attachment ciphertext from one phone to another when there is no server and it was not
 * left on the relays: directly, or through the call relay if the user allows that. Both apps must
 * be running. The connection is negotiated inside the encrypted session, so it is bound to both
 * identities, and the bytes are already encrypted with the file's own key.
 */
class PeerFiles(
    private val ctx: EngineContext,
    private val delivery: Delivery,
    private val messenger: Messenger,
    private val scope: CoroutineScope,
) {
    @Volatile
    var links: PeerLinkFactory? = null

    private class Exchange(val peer: String) {
        val signals = Channel<FileSignal>(Channel.UNLIMITED)
        @Volatile var device = 0
    }

    private val fetching = ConcurrentHashMap<String, Exchange>()
    private val serving = ConcurrentHashMap<String, Exchange>()

    /** The call relay's allowance is for calls unless the user lets files use it too; otherwise only address discovery is used. */
    private suspend fun fileConnection(): IceConfig {
        val config = ctx.api.iceConfig()
        if (ctx.api.relayCarriesFiles) return config
        val servers = config.servers.mapNotNull { server ->
            val urls = server.urls.filterNot { it.startsWith("turn") }
            if (urls.isEmpty()) null else IceServer(urls)
        }
        return config.copy(servers = servers)
    }

    private suspend fun send(peer: String, signal: FileSignal) {
        val id = ctx.newId()
        delivery.deliver(peer, messenger.plaintext(peer, Content.FileLink(signal), id), urgent = true, ttlSeconds = SIGNAL_TTL_SECONDS, clientMessageId = id)
    }

    private fun candidateSender(peer: String, transferId: String): Pair<(IceCandidateData) -> Unit, Channel<IceCandidateData>> {
        val gathered = Channel<IceCandidateData>(Channel.UNLIMITED)
        return { candidate: IceCandidateData -> gathered.trySend(candidate); Unit } to gathered
    }

    /** Sends candidates in small batches, to spare the relays. */
    private fun CoroutineScope.forward(peer: String, transferId: String, gathered: Channel<IceCandidateData>) = launch {
        for (first in gathered) {
            delay(400)
            val batch = mutableListOf(first)
            while (true) batch.add(gathered.tryReceive().getOrNull() ?: break)
            try {
                send(peer, FileSignal.Candidates(transferId, batch.take(32)))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The transfer will time out if no path is found.
            }
        }
    }

    /** Fetches [expected] bytes of a contact's file starting at [offset]. */
    suspend fun receive(peer: String, attachmentId: String, offset: Long, expected: Long, write: (ByteArray) -> Unit) {
        val factory = links ?: throw NetworkFailure(IOException("direct transfer unavailable"))
        val transferId = ctx.newId()
        val exchange = Exchange(peer)
        fetching[transferId] = exchange
        var link: PeerLink? = null
        val (collect, gathered) = candidateSender(peer, transferId)
        var forwarding: kotlinx.coroutines.Job? = null
        var consuming: kotlinx.coroutines.Job? = null
        try {
            send(peer, FileSignal.Request(transferId, attachmentId, offset))
            val early = mutableListOf<IceCandidateData>()
            val offer = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
                var found: FileSignal.Offer? = null
                while (found == null) {
                    when (val signal = exchange.signals.receive()) {
                        is FileSignal.Offer -> found = signal
                        is FileSignal.Candidates -> early.addAll(signal.candidates)
                        is FileSignal.Unavailable -> throw ApiFailure(404, "peer_no_longer_has_file")
                        else -> Unit
                    }
                }
                found
            } ?: throw NetworkFailure(IOException("the contact's phone did not answer"))
            val created = factory.create(fileConnection(), collect)
            link = created
            val answer = created.acceptOffer(offer.sdp)
            send(peer, FileSignal.Answer(transferId, answer))
            created.addCandidates(early)
            forwarding = scope.forward(peer, transferId, gathered)
            consuming = scope.launch {
                for (signal in exchange.signals) if (signal is FileSignal.Candidates) created.addCandidates(signal.candidates)
            }
            withTimeoutOrNull(OPEN_TIMEOUT_MS) { created.awaitOpen() } ?: throw NetworkFailure(IOException("no direct path"))
            var received = offset
            while (received < expected) {
                val chunk = withTimeoutOrNull(STALL_TIMEOUT_MS) { created.receive() ?: ByteArray(0) }
                if (chunk == null || chunk.isEmpty()) throw NetworkFailure(IOException("transfer interrupted"))
                received += chunk.size
                if (received > expected) throw CorruptDownload()
                write(chunk)
            }
        } finally {
            fetching.remove(transferId)
            forwarding?.cancel()
            consuming?.cancel()
            link?.close()
        }
    }

    /** Routes one signal. Returns at once; anything slow runs on its own. */
    fun onSignal(sender: PeerAddress, signal: FileSignal) {
        if (signal is FileSignal.Request) {
            if (serving.size >= MAX_SERVING || serving.containsKey(signal.transferId)) return
            val exchange = Exchange(sender.accountId).also { it.device = sender.deviceId }
            serving[signal.transferId] = exchange
            scope.launch(Dispatchers.IO) {
                try {
                    serve(exchange, signal)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The requester resumes from where it got to.
                } finally {
                    serving.remove(signal.transferId)
                }
            }
            return
        }
        val exchange = fetching[signal.transferId] ?: serving[signal.transferId] ?: return
        if (exchange.peer == sender.accountId) exchange.signals.trySend(signal)
    }

    /** The stored ciphertext for a file this phone shared with [peer], if it still has it. */
    private fun sharedFile(peer: String, attachmentId: String): File? {
        fun path(message: Message): String? {
            val content = message.content as? Content.File ?: return null
            if (content.viewOnce && !message.outgoing) return null
            return when (attachmentId) {
                content.attachment.attachmentId -> message.attachment?.localPath
                content.attachment.preview?.attachmentId -> message.attachment?.previewPath
                else -> null
            }
        }
        // Only files in conversations the requester is part of: one-to-one, or a group they are in.
        val conversations = listOf(peer) + ctx.groups().filter { !it.left && it.member(peer) != null }.map { it.id }
        return conversations.firstNotNullOfOrNull { ctx.chats.messages(it).asReversed().firstNotNullOfOrNull(::path) }
            ?.let(::File)?.takeIf { it.isFile }
    }

    private suspend fun serve(exchange: Exchange, request: FileSignal.Request) {
        val factory = links ?: return
        if (request.attachmentId.isEmpty()) return
        val file = sharedFile(exchange.peer, request.attachmentId)
        if (file == null || request.offset < 0 || request.offset >= file.length()) {
            send(exchange.peer, FileSignal.Unavailable(request.transferId))
            return
        }
        var link: PeerLink? = null
        val (collect, gathered) = candidateSender(exchange.peer, request.transferId)
        var forwarding: kotlinx.coroutines.Job? = null
        var consuming: kotlinx.coroutines.Job? = null
        try {
            val created = factory.create(fileConnection(), collect)
            link = created
            val offer = created.createOffer()
            send(exchange.peer, FileSignal.Offer(request.transferId, offer))
            forwarding = scope.forward(exchange.peer, request.transferId, gathered)
            val early = mutableListOf<IceCandidateData>()
            val answer = withTimeoutOrNull(ANSWER_TIMEOUT_MS) {
                var found: FileSignal.Answer? = null
                while (found == null) {
                    when (val signal = exchange.signals.receive()) {
                        is FileSignal.Answer -> found = signal
                        is FileSignal.Candidates -> early.addAll(signal.candidates)
                        else -> Unit
                    }
                }
                found
            } ?: return
            created.applyAnswer(answer.sdp)
            created.addCandidates(early)
            consuming = scope.launch {
                for (signal in exchange.signals) if (signal is FileSignal.Candidates) created.addCandidates(signal.candidates)
            }
            withTimeoutOrNull(OPEN_TIMEOUT_MS) { created.awaitOpen() } ?: return
            RandomAccessFile(file, "r").use { source ->
                source.seek(request.offset)
                val buffer = ByteArray(CHUNK_BYTES)
                while (true) {
                    val read = source.read(buffer)
                    if (read < 0) break
                    created.send(buffer.copyOf(read))
                }
            }
            withTimeoutOrNull(STALL_TIMEOUT_MS) { created.awaitClosed() }
        } finally {
            forwarding?.cancel()
            consuming?.cancel()
            link?.close()
        }
    }
}

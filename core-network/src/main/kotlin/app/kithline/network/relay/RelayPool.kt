package app.kithline.network.relay

import app.kithline.common.Bytes
import app.kithline.common.toHex
import app.kithline.network.NetworkFailure
import app.kithline.protocol.Protocol
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

private const val CONNECT_TIMEOUT_MS = 10_000L
private const val PUBLISH_TIMEOUT_MS = 12_000L
private const val QUERY_TIMEOUT_MS = 8_000L
private const val STRAGGLER_MS = 2_000L
private const val MAX_FRAME_CHARS = 1_000_000
private const val DEDUPE_SIZE = 5_000
private const val ALL_DOWN_MS = 20_000L

sealed interface PoolEvent {
    /** At least one relay is connected. */
    data object Connected : PoolEvent
    class Received(val event: NostrEvent) : PoolEvent
    /** Stored events from the connected relays have been delivered; what follows is live. */
    data object CaughtUp : PoolEvent
}

private sealed interface LinkMessage {
    class Event(val event: NostrEvent) : LinkMessage
    data object Stored : LinkMessage
}

private fun relayClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.SECONDS)
    .pingInterval(25, TimeUnit.SECONDS)
    .build()

/**
 * Several public relays used as one. A publish succeeds if any relay accepts it; subscriptions merge
 * and de-duplicate what the relays return. Nothing a relay says is believed without a valid
 * signature.
 */
class RelayPool(
    urls: List<String>,
    private val verifier: SignatureVerifier,
    private val client: OkHttpClient = relayClient(),
    /** Plain `ws://` is accepted only for these hosts (this machine, or the emulator's host). */
    private val insecureHosts: Set<String> = setOf("localhost", "127.0.0.1"),
) : AutoCloseable {
    private val addresses = urls.map { it.trim() }.filter { accepts(it, insecureHosts) }.distinct()

    /** Connections that identify this account: they listen for its messages and publish its keys. */
    private val links = addresses.map(::Link)

    /**
     * Separate connections for sending to others and looking them up, so that a relay is not handed
     * the pairing on one connection. A relay that records IP addresses can still make it.
     */
    private val outbound = addresses.map(::Link)

    val size: Int get() = links.size

    @Volatile
    private var closed = false

    override fun close() {
        closed = true
        (links + outbound).forEach { it.drop(IOException("closed")) }
    }

    companion object {
        /** Whether [url] is an address this app will connect to. */
        fun accepts(url: String, insecureHosts: Set<String>): Boolean {
            val uri = runCatching { URI(url) }.getOrNull() ?: return false
            return !uri.host.isNullOrEmpty() && (uri.scheme == "wss" || (uri.scheme == "ws" && uri.host in insecureHosts))
        }
    }

    private inner class Link(val url: String) {
        private val connecting = Mutex()

        @Volatile
        private var socket: WebSocket? = null
        val accepted = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
        val subscriptions = ConcurrentHashMap<String, SendChannel<LinkMessage>>()

        suspend fun connected(): WebSocket = connecting.withLock {
            if (closed) throw IOException("closed")
            socket?.let { return@withLock it }
            val opened = CompletableDeferred<WebSocket>()
            val created = client.newWebSocket(
                Request.Builder().url(url).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        socket = webSocket
                        opened.complete(webSocket)
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) = handle(text)

                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                        webSocket.close(1000, null)
                        drop(IOException("relay closed"))
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        opened.completeExceptionally(IOException("relay unreachable", t))
                        drop(IOException("relay failed", t))
                    }
                },
            )
            val result = try {
                withTimeoutOrNull(CONNECT_TIMEOUT_MS) { opened.await() }
            } catch (e: CancellationException) {
                created.cancel()
                throw e
            }
            result ?: run {
                created.cancel()
                throw IOException("relay timed out")
            }
        }

        fun drop(cause: IOException) {
            val old = socket
            socket = null
            old?.cancel()
            accepted.values.toList().forEach { it.complete(false) }
            accepted.clear()
            subscriptions.values.toList().forEach { it.close(cause) }
            subscriptions.clear()
        }

        private fun handle(text: String) {
            if (text.length > MAX_FRAME_CHARS) return
            val frame = runCatching { Json.parseToJsonElement(text) as JsonArray }.getOrNull() ?: return
            fun string(index: Int) = runCatching { frame[index].jsonPrimitive.content }.getOrNull()
            when (string(0)) {
                "EVENT" -> {
                    val channel = subscriptions[string(1)] ?: return
                    val element: JsonElement = frame.getOrNull(2) ?: return
                    val event = runCatching { Protocol.json.decodeFromJsonElement(NostrEvent.serializer(), element) }.getOrNull() ?: return
                    if (Nostr.isAuthentic(event, verifier)) channel.trySend(LinkMessage.Event(event))
                }
                "EOSE" -> subscriptions[string(1)]?.trySend(LinkMessage.Stored)
                "OK" -> {
                    val ok = runCatching { frame[2].jsonPrimitive.booleanOrNull }.getOrNull() == true
                    // "duplicate:" means the relay already has it, which is success.
                    val duplicate = string(3)?.startsWith("duplicate") == true
                    accepted.remove(string(1) ?: return)?.complete(ok || duplicate)
                }
                "CLOSED" -> subscriptions.remove(string(1) ?: return)?.close(IOException("subscription refused"))
            }
        }

        suspend fun publish(event: NostrEvent): Boolean {
            val socket = connected()
            val answer = CompletableDeferred<Boolean>()
            accepted[event.id] = answer
            val frame = buildString {
                append("[\"EVENT\",")
                append(Protocol.json.encodeToString(NostrEvent.serializer(), event))
                append(']')
            }
            if (!socket.send(frame)) return false
            return try {
                withTimeoutOrNull(PUBLISH_TIMEOUT_MS) { answer.await() } == true
            } finally {
                accepted.remove(event.id)
            }
        }

        fun subscribe(filters: List<NostrFilter>): Flow<LinkMessage> = callbackFlow {
            val socket = connected()
            val id = Bytes.random(12).toHex()
            subscriptions[id] = channel
            val request = buildString {
                append("[\"REQ\",").append(JsonPrimitive(id).toString())
                filters.forEach { append(',').append(Protocol.json.encodeToString(NostrFilter.serializer(), it)) }
                append(']')
            }
            if (!socket.send(request)) close(IOException("relay not writable"))
            awaitClose {
                subscriptions.remove(id)
                socket.send(JsonArray(listOf(JsonPrimitive("CLOSE"), JsonPrimitive(id))).toString())
            }
        }.buffer(Channel.UNLIMITED)
    }

    /**
     * Sends to every relay at once and returns as soon as one has accepted. [asSelf] is for events
     * signed with the account's own key.
     */
    suspend fun publish(event: NostrEvent, asSelf: Boolean = false) {
        val targets = if (asSelf) links else outbound
        if (targets.isEmpty()) throw NetworkFailure(IOException("no relays configured"))
        val success = CompletableDeferred<Boolean>()
        val remaining = AtomicInteger(targets.size)
        coroutineScope {
            val jobs = targets.map { link ->
                launch {
                    val ok = try {
                        link.publish(event)
                    } catch (_: IOException) {
                        false
                    }
                    if (ok) success.complete(true)
                    if (remaining.decrementAndGet() == 0) success.complete(false)
                }
            }
            val ok = success.await()
            // The slower relays get a moment to store it too, which helps the recipient find it.
            if (ok) withTimeoutOrNull(STRAGGLER_MS) { jobs.forEach { it.join() } }
            jobs.forEach { it.cancel() }
            if (!ok) throw NetworkFailure(IOException("no relay accepted the message"))
        }
    }

    /**
     * One-off lookup: stored events matching [filters] from whichever relays answer. After the first
     * relay has finished, the others get [patienceMillis]; nobody is waited for once [enough] is true.
     */
    suspend fun query(
        filters: List<NostrFilter>,
        timeoutMillis: Long = QUERY_TIMEOUT_MS,
        patienceMillis: Long = STRAGGLER_MS,
        enough: (Collection<NostrEvent>) -> Boolean = { false },
    ): List<NostrEvent> {
        if (outbound.isEmpty()) throw NetworkFailure(IOException("no relays configured"))
        val found = ConcurrentHashMap<String, NostrEvent>()
        val answered = AtomicInteger()
        val first = CompletableDeferred<Unit>()
        val satisfied = CompletableDeferred<Unit>()
        coroutineScope {
            val remaining = AtomicInteger(outbound.size)
            val jobs = outbound.map { link ->
                async {
                    try {
                        withTimeoutOrNull(timeoutMillis) {
                            link.subscribe(filters).collect { message ->
                                when (message) {
                                    is LinkMessage.Event -> {
                                        found[message.event.id] = message.event
                                        if (enough(found.values)) {
                                            satisfied.complete(Unit)
                                            first.complete(Unit)
                                        }
                                    }
                                    LinkMessage.Stored -> throw Answered()
                                }
                            }
                        }
                    } catch (_: Answered) {
                        answered.incrementAndGet()
                        first.complete(Unit)
                    } catch (_: IOException) {
                        // That relay contributes nothing.
                    } finally {
                        if (remaining.decrementAndGet() == 0) first.complete(Unit)
                    }
                }
            }
            first.await()
            withTimeoutOrNull(patienceMillis) {
                while (!satisfied.isCompleted && jobs.any { it.isActive }) delay(50)
            }
            jobs.forEach { it.cancel() }
        }
        if (answered.get() == 0 && !satisfied.isCompleted) throw NetworkFailure(IOException("no relay answered"))
        return found.values.toList()
    }

    private class Answered : CancellationException("stored events received")

    /**
     * A live subscription. Each relay reconnects on its own; the flow fails only when none has been
     * reachable for a while, so the caller can back off.
     */
    fun subscribe(filters: () -> List<NostrFilter>): Flow<PoolEvent> = channelFlow {
        if (links.isEmpty()) throw NetworkFailure(IOException("no relays configured"))
        val seen = LinkedHashSet<String>()
        val lock = Mutex()
        val up = AtomicInteger()
        val stored = AtomicInteger()
        var announced = false
        var caughtUp = false

        suspend fun finishCatchUp() = lock.withLock {
            if (!caughtUp) {
                caughtUp = true
                send(PoolEvent.CaughtUp)
            }
        }

        links.forEach { link ->
            launch {
                var backoff = 1_000L
                while (isActive) {
                    var counted = false
                    try {
                        link.subscribe(filters()).collect { message ->
                            if (!counted) {
                                counted = true
                                up.incrementAndGet()
                                lock.withLock {
                                    if (!announced) {
                                        announced = true
                                        send(PoolEvent.Connected)
                                    }
                                }
                                backoff = 1_000L
                            }
                            when (message) {
                                is LinkMessage.Event -> lock.withLock {
                                    if (seen.add(message.event.id)) {
                                        if (seen.size > DEDUPE_SIZE) seen.remove(seen.first())
                                        send(PoolEvent.Received(message.event))
                                    }
                                }
                                LinkMessage.Stored ->
                                    if (stored.incrementAndGet() >= links.size) {
                                        finishCatchUp()
                                    } else {
                                        // Do not wait long for relays that are slow or down.
                                        this@channelFlow.launch {
                                            delay(STRAGGLER_MS)
                                            finishCatchUp()
                                        }
                                    }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: IOException) {
                        // Reconnect below.
                    } finally {
                        if (counted) up.decrementAndGet()
                    }
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(30_000)
                }
            }
        }
        var downSince = System.currentTimeMillis()
        while (isActive) {
            delay(1_000)
            if (closed) throw NetworkFailure(IOException("relay list changed"))
            if (up.get() > 0) downSince = System.currentTimeMillis()
            if (System.currentTimeMillis() - downSince > ALL_DOWN_MS) throw NetworkFailure(IOException("no relay reachable"))
        }
    }
}

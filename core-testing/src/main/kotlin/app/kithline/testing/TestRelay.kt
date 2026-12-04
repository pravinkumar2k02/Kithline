package app.kithline.testing

import app.kithline.crypto.RelaySigningKey
import app.kithline.network.relay.Nostr
import app.kithline.network.relay.NostrEvent
import app.kithline.network.relay.NostrFilter
import app.kithline.protocol.Protocol
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive

private val REPLACEABLE = 30_000 until 40_000
private val MOMENTARY = 20_000 until 30_000

/**
 * A small Nostr relay (NIP-01) on this machine, enough to behave like the public ones towards the
 * app: it checks signatures, keeps ordinary events, replaces addressable ones, forwards momentary
 * ones without keeping them and honours expiry. [inject] lets a test make it misbehave.
 */
class TestRelay(port: Int = 0, host: String = "127.0.0.1") : AutoCloseable {
    private class Peer {
        val outgoing = Channel<String>(Channel.UNLIMITED)
        val subscriptions = ConcurrentHashMap<String, List<NostrFilter>>()
        val listensFor: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val sent: MutableList<NostrEvent> = java.util.concurrent.CopyOnWriteArrayList()
    }

    private val lock = Any()
    private val events = mutableListOf<NostrEvent>()
    private val everything = mutableListOf<NostrEvent>()
    private val peers = ConcurrentHashMap.newKeySet<Peer>()
    private val allPeers = java.util.concurrent.CopyOnWriteArrayList<Peer>()

    /** Set to refuse all new events, as an overloaded or unwilling relay does. */
    @Volatile
    var refusing = false

    private val server = embeddedServer(Netty, port = port, host = host) {
        install(WebSockets)
        routing {
            webSocket("/") {
                val peer = Peer()
                peers.add(peer)
                allPeers.add(peer)
                val writer = launch {
                    for (text in peer.outgoing) send(Frame.Text(text))
                    close()
                }
                try {
                    for (frame in incoming) if (frame is Frame.Text) handle(peer, frame.readText())
                } finally {
                    peers.remove(peer)
                    writer.cancel()
                }
            }
        }
    }.also { it.start(wait = false) }

    val port: Int = runBlocking { server.engine.resolvedConnectors().first().port }

    val url: String = "ws://$host:${this.port}/"

    /** What the relay currently holds. */
    fun stored(): List<NostrEvent> = synchronized(lock) { events.toList() }

    /** Every event that was ever accepted, including momentary and replaced ones. */
    fun seen(): List<NostrEvent> = synchronized(lock) { everything.toList() }

    /**
     * Events of [kind] that arrived on a connection which also listens for somebody's messages, and
     * so could be attributed to that account from the protocol alone.
     */
    fun attributable(kind: Int): List<NostrEvent> =
        allPeers.filter { it.listensFor.isNotEmpty() }.flatMap { peer -> peer.sent.filter { it.kind == kind } }

    /** Stores and forwards an event without any check, as a hostile relay could. */
    fun inject(event: NostrEvent) = accept(event)

    /** Loses events, as a relay with limited room does. */
    fun forget(matching: (NostrEvent) -> Boolean) {
        synchronized(lock) { events.removeAll(matching) }
    }

    fun dropConnections() {
        peers.toList().forEach { it.outgoing.close() }
    }

    override fun close() {
        server.stop(0, 500)
    }

    private fun handle(peer: Peer, text: String) {
        val frame = Protocol.json.parseToJsonElement(text) as JsonArray
        when (frame[0].jsonPrimitive.content) {
            "EVENT" -> {
                val event = Protocol.json.decodeFromJsonElement(NostrEvent.serializer(), frame[1])
                val problem = when {
                    refusing -> "blocked: not today"
                    !Nostr.isAuthentic(event, RelaySigningKey::verify) -> "invalid: bad signature"
                    expired(event) -> "invalid: expired"
                    else -> null
                }
                if (problem == null) {
                    peer.sent.add(event)
                    accept(event)
                }
                peer.outgoing.trySend(message(JsonPrimitive("OK"), JsonPrimitive(event.id), JsonPrimitive(problem == null), JsonPrimitive(problem.orEmpty())))
            }
            "REQ" -> {
                val id = frame[1].jsonPrimitive.content
                val filters = frame.drop(2).map { Protocol.json.decodeFromJsonElement(NostrFilter.serializer(), it) }
                synchronized(lock) {
                    val matching = filters.flatMap { filter ->
                        // Newest first, which is the order real relays answer in.
                        events.filter { matches(it, filter) && !expired(it) }.sortedByDescending { it.createdAt }
                            .take(filter.limit ?: Int.MAX_VALUE)
                    }.distinctBy { it.id }
                    matching.forEach { peer.outgoing.trySend(delivery(id, it)) }
                    peer.outgoing.trySend(message(JsonPrimitive("EOSE"), JsonPrimitive(id)))
                    peer.subscriptions[id] = filters
                    filters.forEach { filter -> filter.recipients?.let(peer.listensFor::addAll) }
                }
            }
            "CLOSE" -> peer.subscriptions.remove(frame[1].jsonPrimitive.content)
        }
    }

    private fun accept(event: NostrEvent) = synchronized(lock) {
        everything.add(event)
        if (event.kind in REPLACEABLE) {
            val older = events.filter { it.pubkey == event.pubkey && it.kind == event.kind && it.tag("d") == event.tag("d") }
            // Of two versions with the same time, NIP-01 keeps the one with the lower id.
            if (older.any { it.createdAt > event.createdAt || (it.createdAt == event.createdAt && it.id < event.id) }) return@synchronized
            events.removeAll(older.toSet())
        }
        if (event.kind !in MOMENTARY && events.none { it.id == event.id }) events.add(event)
        for (peer in peers) {
            peer.subscriptions.forEach { (id, filters) ->
                if (filters.any { matches(event, it) }) peer.outgoing.trySend(delivery(id, event))
            }
        }
    }

    private fun matches(event: NostrEvent, filter: NostrFilter): Boolean =
        (filter.kinds?.contains(event.kind) != false) &&
            (filter.authors?.contains(event.pubkey) != false) &&
            (filter.recipients?.contains(event.tag("p")) != false) &&
            (filter.identifiers?.contains(event.tag("d")) != false) &&
            (filter.since?.let { event.createdAt >= it } != false)

    private fun expired(event: NostrEvent) =
        event.tag("expiration")?.toLongOrNull()?.let { it * 1000 < System.currentTimeMillis() } == true

    private fun delivery(subscription: String, event: NostrEvent) =
        message(JsonPrimitive("EVENT"), JsonPrimitive(subscription), Protocol.json.encodeToJsonElement(NostrEvent.serializer(), event))

    private fun message(vararg parts: JsonElement) = JsonArray(parts.toList()).toString()
}

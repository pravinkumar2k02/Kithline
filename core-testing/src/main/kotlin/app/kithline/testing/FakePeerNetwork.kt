package app.kithline.testing

import app.kithline.engine.PeerLink
import app.kithline.engine.PeerLinkFactory
import app.kithline.model.IceCandidateData
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel

/** Stands in for WebRTC data channels: connects two [PeerLink]s that exchanged an offer and answer. */
class FakePeerNetwork {
    private val links = ConcurrentHashMap<String, Link>()

    /** Bytes that reached the receiving side, over all connections. */
    val delivered = AtomicLong()

    /** When set, the next connection to carry this many bytes is cut there. */
    @Volatile
    var cutAfter: Long? = null

    val candidatesReceived = AtomicLong()

    /** What each connection was told to use. */
    val configurations = java.util.concurrent.CopyOnWriteArrayList<app.kithline.protocol.IceConfig>()

    fun factory() = PeerLinkFactory { ice, onCandidate ->
        configurations.add(ice)
        Link(onCandidate)
    }

    private inner class Link(private val onCandidate: (IceCandidateData) -> Unit) : PeerLink {
        private val id = UUID.randomUUID().toString()
        private val incoming = Channel<ByteArray>(4)
        private val open = CompletableDeferred<Unit>()
        private val ended = CompletableDeferred<Unit>()
        private var carried = 0L

        @Volatile
        private var other: Link? = null

        @Volatile
        private var routed = false

        /** As with ICE, nothing flows until both ends have been told where the other might be. */
        private fun openIfRouted() {
            val peer = other ?: return
            if (routed && peer.routed) {
                open.complete(Unit)
                peer.open.complete(Unit)
            }
        }

        private fun gather() = onCandidate(IceCandidateData("0", 0, "candidate:$id"))

        override suspend fun createOffer(): String {
            links[id] = this
            gather()
            return "offer:$id"
        }

        override suspend fun acceptOffer(sdp: String): String {
            check(links.containsKey(sdp.removePrefix("offer:"))) { "unknown offer" }
            links[id] = this
            gather()
            return "answer:$id"
        }

        override suspend fun applyAnswer(sdp: String) {
            val answerer = checkNotNull(links[sdp.removePrefix("answer:")]) { "unknown answer" }
            other = answerer
            answerer.other = this
            openIfRouted()
        }

        override fun addCandidates(candidates: List<IceCandidateData>) {
            candidatesReceived.addAndGet(candidates.size.toLong())
            if (candidates.isNotEmpty()) routed = true
            openIfRouted()
        }

        override suspend fun awaitOpen() = open.await()

        override suspend fun send(chunk: ByteArray) {
            val target = other ?: throw IOException("not connected")
            val limit = cutAfter
            if (limit != null && carried + chunk.size > limit) {
                cutAfter = null
                close()
                throw IOException("connection lost")
            }
            try {
                target.incoming.send(chunk)
            } catch (e: Exception) {
                throw IOException("closed", e)
            }
            carried += chunk.size
            delivered.addAndGet(chunk.size.toLong())
        }

        override suspend fun receive(): ByteArray? = incoming.receiveCatching().getOrNull()

        override suspend fun awaitClosed() = ended.await()

        override fun close() {
            links.remove(id)
            incoming.close()
            // What was already sent can still be read, as on a real data channel.
            other?.let {
                it.incoming.close()
                it.ended.complete(Unit)
            }
        }
    }
}

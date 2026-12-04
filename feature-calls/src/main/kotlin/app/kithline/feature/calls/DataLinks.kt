package app.kithline.feature.calls

import app.kithline.database.AppPreferences
import app.kithline.engine.PeerLink
import app.kithline.engine.PeerLinkFactory
import app.kithline.model.IceCandidateData
import app.kithline.network.NetworkFailure
import app.kithline.protocol.IceConfig
import java.io.IOException
import java.nio.ByteBuffer
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SessionDescription

private const val BUFFER_LIMIT_BYTES = 1L shl 20
private const val BUFFER_POLL_MS = 100L
private const val CLOSE_LINGER_MS = 1_500L

/** WebRTC data channels that carry attachment ciphertext to a contact's phone. */
@Singleton
class WebRtcDataLinks @Inject constructor(
    private val calls: WebRtcCalls,
    private val preferences: AppPreferences,
) : PeerLinkFactory {
    private val closing = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun create(ice: IceConfig, onCandidate: (IceCandidateData) -> Unit): PeerLink {
        // A direct connection shows each phone the other's address. With addresses hidden, a file can only
        // go through the call relay, which is offered here only if the user lets files use it.
        val hidden = runBlocking { preferences.current().relayCallsOnly }
        if (hidden && ice.servers.none { server -> server.urls.any { it.startsWith("turn") } }) {
            throw IOException("direct transfer is off while addresses are hidden")
        }
        return try {
            val configuration = PeerConnection.RTCConfiguration(iceServers(ice)).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                if (hidden) iceTransportsType = PeerConnection.IceTransportsType.RELAY
            }
            Link(calls.factory, configuration, onCandidate)
        } catch (e: LinkageError) {
            throw IOException("direct transfer is not supported on this device", e)
        }
    }

    private inner class Link(
        factory: PeerConnectionFactory,
        configuration: PeerConnection.RTCConfiguration,
        private val onCandidate: (IceCandidateData) -> Unit,
    ) : PeerLink {
        private val lock = Any()
        private var closed = false
        private var channel: DataChannel? = null
        private val opened = CompletableDeferred<Unit>()
        private val ended = CompletableDeferred<Unit>()
        private val incoming = Channel<ByteArray>(Channel.UNLIMITED)
        private val drained = Channel<Unit>(Channel.CONFLATED)
        private val connection: PeerConnection =
            factory.createPeerConnection(configuration, observer()) ?: throw IOException("WebRTC unavailable")

        private fun end() {
            opened.completeExceptionally(NetworkFailure(IOException("no direct path to the other phone")))
            ended.complete(Unit)
            // What has already arrived can still be read.
            incoming.close()
            drained.trySend(Unit)
        }

        private fun adopt(created: DataChannel) {
            synchronized(lock) {
                if (closed) return
                channel = created
            }
            created.registerObserver(
                object : DataChannel.Observer {
                    override fun onBufferedAmountChange(previous: Long) {
                        drained.trySend(Unit)
                    }

                    override fun onStateChange() = onState(created)

                    override fun onMessage(buffer: DataChannel.Buffer) {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        incoming.trySend(bytes)
                    }
                },
            )
            onState(created)
        }

        private fun onState(current: DataChannel) {
            val state = synchronized(lock) { if (closed) return else current.state() }
            when (state) {
                DataChannel.State.OPEN -> opened.complete(Unit)
                DataChannel.State.CLOSING, DataChannel.State.CLOSED -> end()
                else -> Unit
            }
        }

        private fun open() {
            synchronized(lock) { if (closed) throw NetworkFailure(IOException("link closed")) }
        }

        private suspend fun <T> negotiate(block: suspend () -> T): T = try {
            open()
            block()
        } catch (e: IllegalStateException) {
            throw IOException("could not negotiate a direct connection", e)
        }

        override suspend fun createOffer(): String = negotiate {
            adopt(connection.createDataChannel("file", DataChannel.Init().apply { ordered = true }))
            val offer = createDescription { connection.createOffer(it, MediaConstraints()) }
            setDescription { connection.setLocalDescription(it, offer) }
            offer.description
        }

        override suspend fun acceptOffer(sdp: String): String = negotiate {
            setDescription { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.OFFER, sdp)) }
            val answer = createDescription { connection.createAnswer(it, MediaConstraints()) }
            setDescription { connection.setLocalDescription(it, answer) }
            answer.description
        }

        override suspend fun applyAnswer(sdp: String) = negotiate {
            setDescription { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }
        }

        override fun addCandidates(candidates: List<IceCandidateData>) {
            synchronized(lock) {
                if (closed) return
                candidates.forEach { connection.addIceCandidate(IceCandidate(it.sdpMid, it.sdpMLineIndex, it.candidate)) }
            }
        }

        override suspend fun awaitOpen() = opened.await()

        override suspend fun send(chunk: ByteArray) {
            while (true) {
                // Null: too much is still waiting to leave.
                val accepted: Boolean? = synchronized(lock) {
                    val current = channel
                    if (closed || current == null || ended.isCompleted) throw NetworkFailure(IOException("link closed"))
                    if (current.bufferedAmount() > BUFFER_LIMIT_BYTES) null else current.send(DataChannel.Buffer(ByteBuffer.wrap(chunk), true))
                }
                when (accepted) {
                    true -> return
                    false -> throw NetworkFailure(IOException("the connection would not take more data"))
                    null -> withTimeoutOrNull(BUFFER_POLL_MS) { drained.receive() }
                }
            }
        }

        override suspend fun receive(): ByteArray? = incoming.receiveCatching().getOrNull()

        override suspend fun awaitClosed() = ended.await()

        override fun close() {
            val current = synchronized(lock) {
                if (closed) return
                closed = true
                channel
            }
            end()
            // Closing the channel first tells the other phone before the connection disappears.
            runCatching { current?.close() }
            closing.launch {
                delay(CLOSE_LINGER_MS)
                runCatching {
                    current?.unregisterObserver()
                    current?.dispose()
                }
                runCatching {
                    connection.close()
                    connection.dispose()
                }
            }
        }

        private fun observer() = object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate) {
                onCandidate(IceCandidateData(candidate.sdpMid.orEmpty(), candidate.sdpMLineIndex, candidate.sdp))
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
                if (newState == PeerConnection.PeerConnectionState.FAILED || newState == PeerConnection.PeerConnectionState.CLOSED) end()
            }

            override fun onDataChannel(created: DataChannel) = adopt(created)
            override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) = Unit
            override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
            override fun onAddStream(stream: MediaStream) = Unit
            override fun onRemoveStream(stream: MediaStream) = Unit
            override fun onRenegotiationNeeded() = Unit
        }
    }
}

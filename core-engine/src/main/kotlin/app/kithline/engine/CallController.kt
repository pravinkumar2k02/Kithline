package app.kithline.engine

import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.crypto.CallKeys
import app.kithline.crypto.CryptoException
import app.kithline.crypto.PeerAddress
import app.kithline.model.CallSignal
import app.kithline.model.Content
import app.kithline.model.GroupCallSignal
import app.kithline.model.HangupReason
import app.kithline.model.IceCandidateData
import app.kithline.model.SystemEvent
import app.kithline.protocol.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

const val RING_TIMEOUT_MS = 45_000L
const val OFFER_LIFETIME_MS = 90_000L
private const val CLOCK_SKEW_MS = 5 * 60_000L
private const val RECONNECT_TIMEOUT_MS = 30_000L
private const val MAX_ICE_RESTARTS = 3
private const val CONNECT_TIMEOUT_MS = 45_000L
private const val SIGNAL_TTL_SECONDS = 60L
private val FINGERPRINT = Regex("a=fingerprint:\\S+ ([0-9A-Fa-f:]+)")

fun dtlsFingerprint(sdp: String): String? = FINGERPRINT.find(sdp)?.groupValues?.get(1)?.uppercase()

/**
 * State machine of one-to-one calls. Signalling travels inside the messaging session, so the offer,
 * answer, DTLS fingerprints and media secrets are authenticated by both identity keys and invisible
 * to the server.
 */
class CallController internal constructor(
    private val ctx: EngineContext,
    private val delivery: Delivery,
    private val messenger: Messenger,
    private val scope: CoroutineScope,
    /** Set when this carries one connection of a group call, which keeps its own history. */
    private val link: GroupLink? = null,
) {
    @Volatile
    var platform: CallPlatform? = null

    /** Whether a call of another kind is in progress. */
    internal var elsewhere: () -> Boolean = { false }

    val busy: Boolean get() = mutableState.value?.let { it.phase != CallPhase.ENDED } == true

    private val mutableState = MutableStateFlow<CallState?>(null)
    val state: StateFlow<CallState?> = mutableState.asStateFlow()

    private val mutex = Mutex()
    private var session: Session? = null

    /** What the media engine reports, as call id and state, in the order it happened. */
    private val connectionChanges = Channel<Pair<String, MediaConnection>>(Channel.UNLIMITED)

    init {
        // One consumer: handled separately, "disconnected" could overtake the "connected" that
        // followed it, leaving a working call marked as lost until it was ended.
        scope.launch {
            for ((callId, connection) in connectionChanges) {
                try {
                    mutex.withLock { onMediaConnection(callId, connection) }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The call's own timers end it if it cannot recover.
                }
            }
        }
    }

    /** Everything belonging to the current call. */
    private class Session(val callId: String, val peerId: String) {
        var media: CallMedia? = null
        var peerDevice: Int? = null
        var offer: CallSignal.Offer? = null
        var offerSecret: ByteArray? = null
        var localFingerprint: String? = null
        var peerFingerprint: String? = null
        var remoteDescriptionSet = false
        var signalSent = false
        var restarts = 0
        val remoteCandidates = mutableListOf<IceCandidateData>()
        val localCandidates = mutableListOf<IceCandidateData>()
        var ringTimer: Job? = null
        var reconnectTimer: Job? = null
    }

    private fun current(): Pair<Session, CallState>? {
        val session = session ?: return null
        val state = mutableState.value ?: return null
        return if (state.phase == CallPhase.ENDED) null else session to state
    }

    private fun update(change: (CallState) -> CallState) {
        mutableState.value = mutableState.value?.let(change)
    }

    // --- User actions ---

    suspend fun start(peerId: String, video: Boolean) = mutex.withLock {
        val platform = checkNotNull(platform) { "calls are not available" }
        check(current() == null && !elsewhere()) { "a call is already in progress" }
        check(ctx.chats.contact(peerId)?.keyChangePending != true) { "accept the contact's new key first" }
        check(ctx.chats.contact(peerId)?.blocked != true) { "contact is blocked" }
        val call = Session(ctx.newId(), peerId)
        session = call
        mutableState.value = CallState(call.callId, peerId, outgoing = true, video = video, phase = CallPhase.DIALING, startedAt = ctx.clock())
        try {
            val media = platform.createMedia(video, ctx.api.iceConfig(), listener(call.callId))
            call.media = media
            val secret = CallKeys.newSecret()
            call.offerSecret = secret
            val sdp = media.createOffer(iceRestart = false)
            call.localFingerprint = dtlsFingerprint(sdp)
            send(peerId, CallSignal.Offer(call.callId, Protocol.CALL_PROTOCOL_VERSION, video, sdp, secret.toBase64(), ctx.clock()))
            signalSent(call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finish(HangupReason.FAILED, notifyPeer = false, failure = describe("start", e))
            throw e
        }
        call.ringTimer = scope.launch {
            delay(RING_TIMEOUT_MS)
            mutex.withLock {
                val (active, state) = current() ?: return@withLock
                if (active.callId == call.callId && state.phase in setOf(CallPhase.DIALING, CallPhase.RINGING)) {
                    finish(HangupReason.TIMEOUT, notifyPeer = true)
                }
            }
        }
    }

    suspend fun accept() = mutex.withLock {
        val (call, state) = current() ?: return@withLock
        if (state.phase != CallPhase.INCOMING) return@withLock
        val offer = call.offer ?: return@withLock
        val platform = platform ?: return@withLock
        call.ringTimer?.cancel()
        update { it.copy(phase = CallPhase.CONNECTING) }
        try {
            val media = platform.createMedia(offer.video, ctx.api.iceConfig(), listener(call.callId))
            call.media = media
            val answerSecret = CallKeys.newSecret()
            val key = mediaKey(offer.mediaSecret.fromBase64(), answerSecret, call)
            // Keys go in before any description, so there is no moment of unencrypted frames.
            media.setMediaKey(key)
            val sdp = media.acceptOffer(offer.sdp)
            call.remoteDescriptionSet = true
            call.localFingerprint = dtlsFingerprint(sdp)
            showSecurityCode(call, key)
            send(call.peerId, CallSignal.Answer(call.callId, Protocol.CALL_PROTOCOL_VERSION, sdp, answerSecret.toBase64()))
            signalSent(call)
            applyRemoteCandidates(call)
            watchConnecting(call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finish(HangupReason.FAILED, notifyPeer = true, failure = describe("accept", e))
        }
    }

    suspend fun hangUp() = mutex.withLock {
        val (_, state) = current() ?: return@withLock
        val reason = when (state.phase) {
            CallPhase.INCOMING -> HangupReason.DECLINED
            CallPhase.DIALING, CallPhase.RINGING -> HangupReason.CANCELLED
            else -> HangupReason.HANGUP
        }
        finish(reason, notifyPeer = true)
    }

    /** Clears a finished call from the screen. */
    fun dismiss() {
        if (mutableState.value?.phase == CallPhase.ENDED) mutableState.value = null
    }

    suspend fun setMicrophone(on: Boolean) = mutex.withLock {
        val (call, _) = current() ?: return@withLock
        call.media?.setMicrophone(on)
        update { it.copy(microphoneOn = on) }
        announceMedia(call)
    }

    suspend fun setCamera(on: Boolean) = mutex.withLock {
        val (call, state) = current() ?: return@withLock
        if (!state.video) return@withLock
        call.media?.setCamera(on)
        update { it.copy(cameraOn = on) }
        announceMedia(call)
    }

    private fun announceMedia(call: Session) {
        val state = mutableState.value ?: return
        if (state.phase == CallPhase.CONNECTED) {
            sendLater(call.peerId, CallSignal.MediaState(call.callId, state.microphoneOn, state.cameraOn))
        }
    }

    /** The device moved between networks; the caller gathers new candidates. */
    suspend fun onNetworkChanged() = mutex.withLock {
        val (call, state) = current() ?: return@withLock
        if (state.outgoing && state.phase in setOf(CallPhase.CONNECTED, CallPhase.RECONNECTING)) restartIce(call)
    }

    // --- Recording, only with everyone's consent ---

    suspend fun requestRecording(lawNoticeAccepted: Boolean) = mutex.withLock {
        val (call, state) = current() ?: return@withLock
        require(lawNoticeAccepted) { "the recording-law notice must be accepted" }
        if (state.phase != CallPhase.CONNECTED || state.recording != RecordingStatus.Off) return@withLock
        val id = ctx.newId()
        update { it.copy(recording = RecordingStatus.AwaitingPeer(id)) }
        sendLater(call.peerId, CallSignal.RecordingRequest(call.callId, id))
    }

    suspend fun answerRecordingRequest(accept: Boolean, lawNoticeAccepted: Boolean) = mutex.withLock {
        val (call, state) = current() ?: return@withLock
        val asked = state.recording as? RecordingStatus.AwaitingMe ?: return@withLock
        require(!accept || lawNoticeAccepted) { "the recording-law notice must be accepted" }
        update { it.copy(recording = if (accept) RecordingStatus.Agreed(asked.id) else RecordingStatus.Off) }
        sendLater(call.peerId, CallSignal.RecordingReply(call.callId, asked.id, accept))
    }

    /** Either side may withdraw at any time; recording stops. */
    suspend fun revokeRecording() = mutex.withLock {
        val (call, state) = current() ?: return@withLock
        when (val recording = state.recording) {
            RecordingStatus.Off -> return@withLock
            is RecordingStatus.AwaitingMe -> {
                update { it.copy(recording = RecordingStatus.Off) }
                sendLater(call.peerId, CallSignal.RecordingReply(call.callId, recording.id, false))
            }
            is RecordingStatus.AwaitingPeer -> {
                update { it.copy(recording = RecordingStatus.Off) }
                sendLater(call.peerId, CallSignal.RecordingRevoke(call.callId, recording.id))
            }
            is RecordingStatus.Agreed -> {
                update { it.copy(recording = RecordingStatus.Off) }
                sendLater(call.peerId, CallSignal.RecordingRevoke(call.callId, recording.id))
            }
            is RecordingStatus.Active -> {
                stopRecording(call, recording, "me")
                sendLater(
                    call.peerId,
                    if (recording.byMe) CallSignal.RecordingState(call.callId, recording.id, false) else CallSignal.RecordingRevoke(call.callId, recording.id),
                )
            }
        }
    }

    private fun stopRecording(call: Session, recording: RecordingStatus.Active, stoppedBy: String) {
        if (recording.byMe) runCatching { platform?.stopRecording() }
        platform?.announceRecording(false)
        update { it.copy(recording = RecordingStatus.Off) }
        ctx.atomic { ctx.notice(call.peerId, SystemEvent.RECORDING_STOPPED, stoppedBy) }
    }

    private suspend fun onRecordingSignal(call: Session, state: CallState, signal: CallSignal) {
        // A group call asks everyone at once; its connections never record on their own.
        if (link != null) return
        val recording = state.recording
        when (signal) {
            is CallSignal.RecordingRequest ->
                if (state.phase == CallPhase.CONNECTED && recording == RecordingStatus.Off) {
                    update { it.copy(recording = RecordingStatus.AwaitingMe(signal.recordingId)) }
                } else {
                    sendLater(call.peerId, CallSignal.RecordingReply(call.callId, signal.recordingId, false))
                }

            is CallSignal.RecordingReply -> {
                if (recording !is RecordingStatus.AwaitingPeer || recording.id != signal.recordingId) return
                if (!signal.accepted) {
                    update { it.copy(recording = RecordingStatus.Off) }
                    return
                }
                val started = runCatching { platform!!.startRecording(RecordingGrant(call.callId, recording.id, call.peerId)) }.isSuccess
                if (started) {
                    platform?.announceRecording(true)
                    update { it.copy(recording = RecordingStatus.Active(recording.id, byMe = true, since = ctx.clock())) }
                    ctx.atomic { ctx.notice(call.peerId, SystemEvent.RECORDING_STARTED, "me") }
                } else {
                    update { it.copy(recording = RecordingStatus.Off) }
                }
                sendLater(call.peerId, CallSignal.RecordingState(call.callId, recording.id, started))
            }

            is CallSignal.RecordingState ->
                if (signal.active) {
                    if (recording is RecordingStatus.Agreed && recording.id == signal.recordingId) {
                        platform?.announceRecording(true)
                        update { it.copy(recording = RecordingStatus.Active(recording.id, byMe = false, since = ctx.clock())) }
                        ctx.atomic { ctx.notice(call.peerId, SystemEvent.RECORDING_STARTED, "peer") }
                    } else if (recording !is RecordingStatus.Active || recording.id != signal.recordingId) {
                        // The other side says it is recording something this user never agreed to.
                        finish(HangupReason.SECURITY, notifyPeer = true)
                    }
                } else if (recording is RecordingStatus.Active && !recording.byMe && recording.id == signal.recordingId) {
                    stopRecording(call, recording, "peer")
                } else if (recording is RecordingStatus.Agreed && recording.id == signal.recordingId) {
                    update { it.copy(recording = RecordingStatus.Off) }
                }

            is CallSignal.RecordingRevoke -> when {
                recording is RecordingStatus.Active && recording.id == signal.recordingId -> {
                    stopRecording(call, recording, "peer")
                    if (recording.byMe) sendLater(call.peerId, CallSignal.RecordingState(call.callId, recording.id, false))
                }
                recording is RecordingStatus.AwaitingPeer && recording.id == signal.recordingId ||
                    recording is RecordingStatus.AwaitingMe && recording.id == signal.recordingId ||
                    recording is RecordingStatus.Agreed && recording.id == signal.recordingId ->
                    update { it.copy(recording = RecordingStatus.Off) }
                else -> Unit
            }

            else -> Unit
        }
    }

    // --- Incoming signals ---

    suspend fun onSignal(sender: PeerAddress, signal: CallSignal) = mutex.withLock {
        if (signal is CallSignal.Offer) {
            onOffer(sender, signal)
            return@withLock
        }
        val (call, state) = current() ?: return@withLock
        if (call.callId != signal.callId || call.peerId != sender.accountId) return@withLock
        // Once a device has answered or offered, nothing else may steer the call.
        if (call.peerDevice != null && call.peerDevice != sender.deviceId) return@withLock
        when (signal) {
            is CallSignal.Ringing -> if (state.outgoing && state.phase == CallPhase.DIALING) update { it.copy(phase = CallPhase.RINGING) }
            is CallSignal.Answer -> onAnswer(call, state, sender, signal)
            is CallSignal.Candidates -> {
                call.remoteCandidates.addAll(signal.candidates.take(64))
                applyRemoteCandidates(call)
            }
            is CallSignal.Renegotiate -> onRenegotiate(call, signal)
            is CallSignal.Hangup -> finish(signal.reason, notifyPeer = false)
            is CallSignal.MediaState -> update { it.copy(peerMicrophoneOn = signal.microphoneOn, peerCameraOn = signal.cameraOn) }
            is CallSignal.RecordingRequest, is CallSignal.RecordingReply, is CallSignal.RecordingState, is CallSignal.RecordingRevoke ->
                onRecordingSignal(call, state, signal)
            is CallSignal.Offer -> Unit
        }
    }

    private fun onOffer(sender: PeerAddress, offer: CallSignal.Offer) {
        val peer = sender.accountId
        if (ctx.chats.contact(peer)?.blocked == true) return
        // A repeated call id is a replay.
        if (!ctx.atomic { ctx.chats.markSeen("call/$peer/${offer.callId}", ctx.clock()) }) return
        val secretOk = runCatching { offer.mediaSecret.fromBase64().size == CallKeys.SECRET_BYTES }.getOrDefault(false)
        if (offer.version < Protocol.MIN_CALL_PROTOCOL_VERSION || !secretOk || dtlsFingerprint(offer.sdp) == null) {
            note(peer, SystemEvent.CALL_REJECTED_INSECURE)
            sendLater(peer, CallSignal.Hangup(offer.callId, HangupReason.SECURITY))
            return
        }
        val age = ctx.clock() - offer.createdAt
        if (age > OFFER_LIFETIME_MS || age < -CLOCK_SKEW_MS || platform == null) {
            note(peer, SystemEvent.CALL_MISSED, if (offer.video) "video" else "audio")
            return
        }
        if (current() != null || elsewhere()) {
            note(peer, SystemEvent.CALL_MISSED, if (offer.video) "video" else "audio")
            sendLater(peer, CallSignal.Hangup(offer.callId, HangupReason.BUSY))
            return
        }
        val call = Session(offer.callId, peer)
        call.offer = offer
        call.peerDevice = sender.deviceId
        call.peerFingerprint = dtlsFingerprint(offer.sdp)
        session = call
        mutableState.value = CallState(offer.callId, peer, outgoing = false, video = offer.video, phase = CallPhase.INCOMING, startedAt = ctx.clock())
        sendLater(peer, CallSignal.Ringing(offer.callId))
        call.ringTimer = scope.launch {
            delay(RING_TIMEOUT_MS)
            mutex.withLock {
                val (active, state) = current() ?: return@withLock
                if (active.callId == call.callId && state.phase == CallPhase.INCOMING) finish(HangupReason.TIMEOUT, notifyPeer = true)
            }
        }
    }

    private suspend fun onAnswer(call: Session, state: CallState, sender: PeerAddress, answer: CallSignal.Answer) {
        if (!state.outgoing || state.phase !in setOf(CallPhase.DIALING, CallPhase.RINGING)) return
        val media = call.media ?: return
        val fingerprint = dtlsFingerprint(answer.sdp)
        val secret = runCatching { answer.mediaSecret.fromBase64() }.getOrNull()
        if (answer.version < Protocol.MIN_CALL_PROTOCOL_VERSION || fingerprint == null || secret?.size != CallKeys.SECRET_BYTES) {
            finish(HangupReason.SECURITY, notifyPeer = true)
            return
        }
        call.peerDevice = sender.deviceId
        call.peerFingerprint = fingerprint
        call.ringTimer?.cancel()
        update { it.copy(phase = CallPhase.CONNECTING) }
        try {
            val key = mediaKey(call.offerSecret!!, secret, call)
            media.setMediaKey(key)
            media.applyAnswer(answer.sdp)
            call.remoteDescriptionSet = true
            showSecurityCode(call, key)
            applyRemoteCandidates(call)
            watchConnecting(call)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finish(HangupReason.FAILED, notifyPeer = true, failure = describe("answer", e))
        }
    }

    private suspend fun onRenegotiate(call: Session, signal: CallSignal.Renegotiate) {
        val media = call.media ?: return
        // An ICE restart keeps the DTLS certificate. A different one means a different endpoint.
        if (dtlsFingerprint(signal.sdp) != call.peerFingerprint) {
            finish(HangupReason.SECURITY, notifyPeer = true)
            return
        }
        try {
            if (signal.isOffer) {
                val answer = media.acceptOffer(signal.sdp)
                sendLater(call.peerId, CallSignal.Renegotiate(call.callId, answer, isOffer = false))
            } else {
                media.applyAnswer(signal.sdp)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finish(HangupReason.FAILED, notifyPeer = true, failure = describe("renegotiate", e))
        }
    }

    private fun watchConnecting(call: Session) {
        scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            mutex.withLock {
                val (active, state) = current() ?: return@withLock
                if (active === call && state.phase == CallPhase.CONNECTING) {
                    finish(HangupReason.FAILED, notifyPeer = true, failure = "no media path")
                }
            }
        }
    }

    private fun mediaKey(offerSecret: ByteArray, answerSecret: ByteArray, call: Session): ByteArray {
        val peer = PeerAddress(call.peerId, call.peerDevice ?: throw CryptoException.NoSession())
        val peerIdentity = ctx.crypto.peerIdentity(peer) ?: throw CryptoException.NoSession()
        return CallKeys.mediaKey(offerSecret, answerSecret, call.callId, ctx.crypto.identityKey(), peerIdentity)
    }

    private fun showSecurityCode(call: Session, key: ByteArray) {
        val mine = call.localFingerprint ?: return
        val theirs = call.peerFingerprint ?: return
        update { it.copy(securityCode = CallKeys.shortAuthString(key, mine, theirs)) }
    }

    private fun applyRemoteCandidates(call: Session) {
        val media = call.media ?: return
        if (!call.remoteDescriptionSet || call.remoteCandidates.isEmpty()) return
        media.addCandidates(call.remoteCandidates.toList())
        call.remoteCandidates.clear()
    }

    // --- Media events ---

    private fun listener(callId: String) = object : CallMediaListener {
        override fun onCandidate(candidate: IceCandidateData) {
            scope.launch {
                mutex.withLock {
                    val (call, _) = current() ?: return@withLock
                    if (call.callId != callId) return@withLock
                    call.localCandidates.add(candidate)
                    if (call.signalSent && call.localCandidates.size == 1) scheduleCandidates(call)
                }
            }
        }

        override fun onConnection(state: MediaConnection) {
            connectionChanges.trySend(callId to state)
        }
    }

    /** Candidates must not overtake the offer or answer they belong to; later ones are batched. */
    private fun signalSent(call: Session) {
        call.signalSent = true
        if (call.localCandidates.isNotEmpty()) scheduleCandidates(call)
    }

    private fun scheduleCandidates(call: Session) {
        scope.launch {
            delay(150)
            val batch = mutex.withLock {
                val (active, _) = current() ?: return@withLock emptyList()
                if (active !== call) return@withLock emptyList()
                call.localCandidates.toList().also { call.localCandidates.clear() }
            }
            if (batch.isNotEmpty()) runCatching { send(call.peerId, CallSignal.Candidates(call.callId, batch)) }
        }
    }

    private suspend fun onMediaConnection(callId: String, connection: MediaConnection) {
        val (call, state) = current() ?: return
        if (call.callId != callId) return
        when (connection) {
            MediaConnection.CONNECTING -> Unit
            MediaConnection.CONNECTED -> {
                call.reconnectTimer?.cancel()
                call.reconnectTimer = null
                call.restarts = 0
                update { it.copy(phase = CallPhase.CONNECTED, connectedAt = if (it.connectedAt == 0L) ctx.clock() else it.connectedAt) }
                announceMedia(call)
            }
            MediaConnection.DISCONNECTED, MediaConnection.FAILED -> {
                if (state.phase !in setOf(CallPhase.CONNECTING, CallPhase.CONNECTED, CallPhase.RECONNECTING)) return
                update { it.copy(phase = CallPhase.RECONNECTING) }
                if (call.reconnectTimer == null) {
                    call.reconnectTimer = scope.launch {
                        delay(RECONNECT_TIMEOUT_MS)
                        mutex.withLock {
                            val (active, now) = current() ?: return@withLock
                            if (active === call && now.phase == CallPhase.RECONNECTING) {
                                finish(HangupReason.FAILED, notifyPeer = true, failure = "connection lost")
                            }
                        }
                    }
                }
                if (connection == MediaConnection.FAILED && state.outgoing) restartIce(call)
            }
        }
    }

    private suspend fun restartIce(call: Session) {
        val media = call.media ?: return
        if (call.restarts >= MAX_ICE_RESTARTS) return
        call.restarts++
        try {
            val offer = media.createOffer(iceRestart = true)
            sendLater(call.peerId, CallSignal.Renegotiate(call.callId, offer, isOffer = true))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            finish(HangupReason.FAILED, notifyPeer = true, failure = describe("restart", e))
        }
    }

    /** Adds a line to the history of a one-to-one conversation. */
    private fun note(peerId: String, event: SystemEvent, detail: String? = null) {
        if (link == null) ctx.atomic { ctx.notice(peerId, event, detail) }
    }

    // The exception text is left out: media errors can quote parts of a session description.
    private fun describe(step: String, error: Exception) = "$step: ${error.javaClass.simpleName}"

    private fun finish(reason: HangupReason, notifyPeer: Boolean, failure: String? = null) {
        val (call, state) = current() ?: return
        call.ringTimer?.cancel()
        call.reconnectTimer?.cancel()
        (state.recording as? RecordingStatus.Active)?.let { stopRecording(call, it, "callEnd") }
        runCatching { call.media?.close() }
        val kind = if (state.video) "video" else "audio"
        if (link == null) ctx.atomic {
            when {
                reason == HangupReason.SECURITY -> ctx.notice(call.peerId, SystemEvent.CALL_REJECTED_INSECURE)
                !state.outgoing && state.phase == CallPhase.INCOMING && reason != HangupReason.DECLINED ->
                    ctx.notice(call.peerId, SystemEvent.CALL_MISSED, kind)
                else -> {
                    val seconds = if (state.connectedAt > 0) (ctx.clock() - state.connectedAt) / 1000 else 0
                    ctx.notice(call.peerId, SystemEvent.CALL_COMPLETED, "$kind:$seconds:${reason.name}:${if (state.outgoing) "out" else "in"}")
                }
            }
        }
        mutableState.value = mutableState.value?.copy(phase = CallPhase.ENDED, endReason = reason, failure = failure, recording = RecordingStatus.Off)
        session = null
        if (notifyPeer) sendLater(call.peerId, CallSignal.Hangup(call.callId, reason))
    }

    // --- Sending ---

    private val outbound = Mutex()

    private suspend fun send(peerId: String, signal: CallSignal) {
        val id = ctx.newId()
        val content = if (link == null) Content.Call(signal) else Content.GroupCall(link.callId, GroupCallSignal.Link(signal))
        val plaintext = messenger.plaintext(peerId, content, id, group = link?.groupId)
        delivery.deliver(peerId, plaintext, urgent = true, ttlSeconds = SIGNAL_TTL_SECONDS, clientMessageId = id)
    }

    /** Sends without blocking the state machine, keeping the order in which signals were produced. */
    private fun sendLater(peerId: String, signal: CallSignal) {
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            outbound.withLock {
                try {
                    send(peerId, signal)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Signals expire anyway; timeouts end a call whose peer cannot be reached.
                }
            }
        }
    }
}

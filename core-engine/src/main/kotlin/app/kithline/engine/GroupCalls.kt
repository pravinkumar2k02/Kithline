package app.kithline.engine

import app.kithline.crypto.PeerAddress
import app.kithline.model.CallSignal
import app.kithline.model.Content
import app.kithline.model.Group
import app.kithline.model.GroupCallSignal
import app.kithline.model.HangupReason
import app.kithline.model.SystemEvent
import app.kithline.protocol.IceConfig
import app.kithline.protocol.Protocol
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Each phone sends to every other one, so a call can only be as large as the weakest uplink allows. */
const val MAX_AUDIO_CALL = 8
const val MAX_VIDEO_CALL = 4

private const val CLOCK_SKEW_MS = 5 * 60_000L
private const val SIGNAL_TTL_SECONDS = 60L
private const val LINK_ATTEMPTS = 3
private const val RETRY_DELAY_MS = 2_000L

enum class GroupCallPhase { INCOMING, ACTIVE, ENDED }

data class Participant(
    val accountId: String,
    val phase: CallPhase,
    val microphoneOn: Boolean = true,
    val cameraOn: Boolean = true,
    /** Six digits this person and the user can compare aloud. */
    val securityCode: String? = null,
)

sealed interface GroupRecording {
    data object Off : GroupRecording
    /** We asked everyone in the call; [waitingFor] have not answered. */
    data class AskingOthers(val id: String, val waitingFor: Set<String>) : GroupRecording
    /** [by] asked; the user has to decide. */
    data class AskedMe(val id: String, val by: String) : GroupRecording
    /** The user agreed; recording starts when everyone else has. */
    data class Agreed(val id: String, val by: String) : GroupRecording
    data class Active(val id: String, val by: String, val byMe: Boolean, val since: Long) : GroupRecording
}

data class GroupCallState(
    val callId: String,
    val groupId: String,
    val startedBy: String,
    val video: Boolean,
    val phase: GroupCallPhase,
    val startedAt: Long,
    val connectedAt: Long = 0,
    /** The others known to be in the call. */
    val participants: List<Participant> = emptyList(),
    val microphoneOn: Boolean = true,
    val cameraOn: Boolean = video,
    val recording: GroupRecording = GroupRecording.Off,
    val endReason: HangupReason? = null,
)

/** The part a one-to-one connection plays inside a group call. */
internal class GroupLink(val groupId: String, val callId: String)

/**
 * Calls between the members of a group, with no server mixing or forwarding anything: every pair of
 * phones holds its own connection, set up exactly like a one-to-one call, with its own media key and
 * security code. Of two members, the one with the lower account id offers the connection.
 *
 * Recording needs the consent of everyone in the call, and stops when someone new comes in.
 */
class GroupCalls internal constructor(
    private val ctx: EngineContext,
    private val delivery: Delivery,
    private val messenger: Messenger,
    private val scope: CoroutineScope,
    private val oneToOne: CallController,
) {
    @Volatile
    var platform: CallPlatform? = null

    private val mutableState = MutableStateFlow<GroupCallState?>(null)
    val state: StateFlow<GroupCallState?> = mutableState.asStateFlow()

    val busy: Boolean get() = mutableState.value?.let { it.phase != GroupCallPhase.ENDED } == true

    private val mutex = Mutex()
    private var call: Call? = null

    private class Link(val controller: CallController) {
        var watcher: Job? = null
    }

    private class Call(val id: String, val groupId: String, val video: Boolean) {
        /** The others who are in the call, as far as we have heard. */
        val present = mutableSetOf<String>()
        val links = mutableMapOf<String, Link>()
        val failures = mutableMapOf<String, Int>()
        /** Recordings the user withdrew from, whose start may still be on its way. */
        val withdrawn = mutableSetOf<String>()
        var timer: Job? = null
        var hadCompany = false
    }

    private fun current(): Pair<Call, GroupCallState>? {
        val active = call ?: return null
        val state = mutableState.value ?: return null
        return if (state.phase == GroupCallPhase.ENDED) null else active to state
    }

    private fun update(change: (GroupCallState) -> GroupCallState) {
        mutableState.value = mutableState.value?.let(change)
    }

    private fun me() = ctx.account().accountId

    private fun offers(peer: String) = me() < peer

    private fun others(group: Group) = group.members.map { it.accountId }.filterNot { it == me() }
        .filterNot { ctx.chats.contact(it)?.blocked == true }

    // --- What the user does ---

    suspend fun start(groupId: String, video: Boolean) = mutex.withLock {
        checkNotNull(platform) { "calls are not available" }
        check(current() == null && !oneToOne.busy) { "a call is already in progress" }
        val group = requireNotNull(ctx.group(groupId)) { "no such group" }
        check(!group.left && others(group).isNotEmpty()) { "there is nobody to call" }
        val created = Call(ctx.newId(), groupId, video)
        call = created
        mutableState.value = GroupCallState(created.id, groupId, me(), video, GroupCallPhase.ACTIVE, ctx.clock())
        tellMembers(created, GroupCallSignal.Start(Protocol.CALL_PROTOCOL_VERSION, video, ctx.clock()))
        waitForCompany(created)
    }

    /** Answers a ringing group call. */
    suspend fun join() = mutex.withLock {
        val (active, state) = current() ?: return@withLock
        if (state.phase != GroupCallPhase.INCOMING || platform == null) return@withLock
        active.timer?.cancel()
        update { it.copy(phase = GroupCallPhase.ACTIVE) }
        tellMembers(active, GroupCallSignal.Join)
        active.present.toList().forEach { connect(active, it) }
        publish(active)
        waitForCompany(active)
    }

    /** Declines a ringing call, or leaves one. The others carry on. */
    suspend fun hangUp() = mutex.withLock {
        val (active, state) = current() ?: return@withLock
        if (state.phase == GroupCallPhase.INCOMING) {
            finish(active, HangupReason.DECLINED, tellOthers = false)
        } else {
            finish(active, HangupReason.HANGUP, tellOthers = true)
        }
    }

    fun dismiss() {
        if (mutableState.value?.phase == GroupCallPhase.ENDED) mutableState.value = null
    }

    suspend fun setMicrophone(on: Boolean) = mutex.withLock {
        val (active, _) = current() ?: return@withLock
        update { it.copy(microphoneOn = on) }
        active.links.values.forEach { it.controller.setMicrophone(on) }
    }

    suspend fun setCamera(on: Boolean) = mutex.withLock {
        val (active, state) = current() ?: return@withLock
        if (!state.video) return@withLock
        update { it.copy(cameraOn = on) }
        active.links.values.forEach { it.controller.setCamera(on) }
    }

    suspend fun onNetworkChanged() = mutex.withLock {
        current()?.first?.links?.values?.forEach { it.controller.onNetworkChanged() }
        Unit
    }

    /** The group's members changed: whoever is no longer one is no longer in its call either. */
    internal suspend fun groupChanged(groupId: String) = mutex.withLock {
        val (active, _) = current() ?: return@withLock
        if (active.groupId != groupId) return@withLock
        val group = ctx.group(groupId)
        if (group == null || group.left) {
            finish(active, HangupReason.HANGUP, tellOthers = true)
        } else {
            active.present.filter { group.member(it) == null }.forEach { departed(active, it) }
        }
    }

    // --- Recording, only with everyone's consent ---

    suspend fun requestRecording(lawNoticeAccepted: Boolean) = mutex.withLock {
        val (active, state) = current() ?: return@withLock
        require(lawNoticeAccepted) { "the recording-law notice must be accepted" }
        val connected = state.participants.isNotEmpty() && state.participants.all { it.phase == CallPhase.CONNECTED }
        if (state.phase != GroupCallPhase.ACTIVE || state.recording != GroupRecording.Off || !connected) return@withLock
        val id = ctx.newId()
        update { it.copy(recording = GroupRecording.AskingOthers(id, active.present.toSet())) }
        tellPresent(active, GroupCallSignal.RecordingRequest(id))
    }

    suspend fun answerRecordingRequest(accept: Boolean, lawNoticeAccepted: Boolean) = mutex.withLock {
        val (active, state) = current() ?: return@withLock
        val asked = state.recording as? GroupRecording.AskedMe ?: return@withLock
        require(!accept || lawNoticeAccepted) { "the recording-law notice must be accepted" }
        update { it.copy(recording = if (accept) GroupRecording.Agreed(asked.id, asked.by) else GroupRecording.Off) }
        tell(active, asked.by, GroupCallSignal.RecordingReply(asked.id, accept))
    }

    /** Anyone may withdraw at any time; recording stops for everyone. */
    suspend fun revokeRecording() = mutex.withLock {
        val (active, state) = current() ?: return@withLock
        when (val recording = state.recording) {
            GroupRecording.Off -> return@withLock
            is GroupRecording.AskingOthers -> cancelOwnRecording(active, "me")
            is GroupRecording.AskedMe -> {
                update { it.copy(recording = GroupRecording.Off) }
                tell(active, recording.by, GroupCallSignal.RecordingReply(recording.id, false))
            }
            is GroupRecording.Agreed -> {
                active.withdrawn.add(recording.id)
                update { it.copy(recording = GroupRecording.Off) }
                tell(active, recording.by, GroupCallSignal.RecordingRevoke(recording.id))
            }
            is GroupRecording.Active ->
                if (recording.byMe) {
                    cancelOwnRecording(active, "me")
                } else {
                    active.withdrawn.add(recording.id)
                    stopRecording(active, recording, "me")
                    tell(active, recording.by, GroupCallSignal.RecordingRevoke(recording.id))
                }
        }
    }

    private fun stopRecording(active: Call, recording: GroupRecording.Active, stoppedBy: String) {
        if (recording.byMe) runCatching { platform?.stopRecording() }
        platform?.announceRecording(false)
        update { it.copy(recording = GroupRecording.Off) }
        ctx.atomic { ctx.notice(active.groupId, SystemEvent.RECORDING_STOPPED, stoppedBy) }
    }

    /** Ends a recording, or a request for one, that this user started. */
    private fun cancelOwnRecording(active: Call, stoppedBy: String) {
        val recording = mutableState.value?.recording ?: return
        val id = when {
            recording is GroupRecording.AskingOthers -> {
                update { it.copy(recording = GroupRecording.Off) }
                recording.id
            }
            recording is GroupRecording.Active && recording.byMe -> {
                stopRecording(active, recording, stoppedBy)
                recording.id
            }
            else -> return
        }
        tellPresent(active, GroupCallSignal.RecordingState(id, false))
    }

    private fun beginRecording(active: Call, id: String) {
        val started = runCatching { platform!!.startRecording(RecordingGrant(active.id, id, active.groupId)) }.isSuccess
        if (started) {
            platform?.announceRecording(true)
            update { it.copy(recording = GroupRecording.Active(id, me(), byMe = true, since = ctx.clock())) }
            ctx.atomic { ctx.notice(active.groupId, SystemEvent.RECORDING_STARTED, "me") }
        } else {
            update { it.copy(recording = GroupRecording.Off) }
        }
        tellPresent(active, GroupCallSignal.RecordingState(id, started))
    }

    private suspend fun onRecording(active: Call, peer: String, signal: GroupCallSignal) {
        val state = mutableState.value ?: return
        val recording = state.recording
        when (signal) {
            is GroupCallSignal.RecordingRequest ->
                if (state.phase == GroupCallPhase.ACTIVE && recording == GroupRecording.Off && peer in active.present) {
                    update { it.copy(recording = GroupRecording.AskedMe(signal.recordingId, peer)) }
                } else {
                    tell(active, peer, GroupCallSignal.RecordingReply(signal.recordingId, false))
                }

            is GroupCallSignal.RecordingReply -> {
                if (recording !is GroupRecording.AskingOthers || recording.id != signal.recordingId || peer !in recording.waitingFor) return
                if (!signal.accepted) {
                    cancelOwnRecording(active, "peer")
                    return
                }
                val waiting = recording.waitingFor - peer
                update { it.copy(recording = recording.copy(waitingFor = waiting)) }
                if (waiting.isEmpty()) beginRecording(active, recording.id)
            }

            is GroupCallSignal.RecordingState ->
                if (signal.active) {
                    if (recording is GroupRecording.Agreed && recording.id == signal.recordingId && recording.by == peer) {
                        platform?.announceRecording(true)
                        update { it.copy(recording = GroupRecording.Active(recording.id, peer, byMe = false, since = ctx.clock())) }
                        ctx.atomic { ctx.notice(active.groupId, SystemEvent.RECORDING_STARTED, "peer") }
                    } else if (signal.recordingId !in active.withdrawn && (recording as? GroupRecording.Active)?.id != signal.recordingId) {
                        // Someone says they are recording something this user never agreed to.
                        finish(active, HangupReason.SECURITY, tellOthers = true)
                    }
                } else if (recording is GroupRecording.Active && recording.id == signal.recordingId && recording.by == peer) {
                    stopRecording(active, recording, "peer")
                } else if (
                    (recording as? GroupRecording.Agreed)?.let { it.id == signal.recordingId && it.by == peer } == true ||
                    (recording as? GroupRecording.AskedMe)?.let { it.id == signal.recordingId && it.by == peer } == true
                ) {
                    update { it.copy(recording = GroupRecording.Off) }
                }

            is GroupCallSignal.RecordingRevoke -> {
                val mine = recording is GroupRecording.Active && recording.byMe && recording.id == signal.recordingId ||
                    recording is GroupRecording.AskingOthers && recording.id == signal.recordingId
                if (mine) cancelOwnRecording(active, "peer")
            }

            else -> Unit
        }
    }

    // --- What the others tell us ---

    suspend fun onSignal(sender: PeerAddress, groupId: String, content: Content.GroupCall) = mutex.withLock {
        val peer = sender.accountId
        val group = ctx.group(groupId) ?: return@withLock
        if (group.left || group.member(peer) == null || ctx.chats.contact(peer)?.blocked == true) return@withLock
        val signal = content.signal
        if (signal is GroupCallSignal.Start) {
            onStart(peer, groupId, content.callId, signal)
            return@withLock
        }
        val (active, state) = current() ?: return@withLock
        if (active.id != content.callId || active.groupId != groupId) return@withLock
        when (signal) {
            GroupCallSignal.Join -> {
                arrived(active, peer)
                if (state.phase == GroupCallPhase.ACTIVE) {
                    // So that someone who has just joined learns who else is here.
                    tell(active, peer, GroupCallSignal.Present)
                    connect(active, peer)
                }
                publish(active)
            }
            GroupCallSignal.Present -> {
                arrived(active, peer)
                if (state.phase == GroupCallPhase.ACTIVE) connect(active, peer)
                publish(active)
            }
            GroupCallSignal.Leave -> departed(active, peer)
            is GroupCallSignal.Link -> onLink(active, sender, signal.signal)
            else -> onRecording(active, peer, signal)
        }
    }

    private fun onStart(peer: String, groupId: String, callId: String, start: GroupCallSignal.Start) {
        // A repeated call id is a replay.
        if (!ctx.atomic { ctx.chats.markSeen("groupCall/$callId", ctx.clock()) }) return
        if (start.version < Protocol.MIN_CALL_PROTOCOL_VERSION) {
            ctx.atomic { ctx.notice(groupId, SystemEvent.CALL_REJECTED_INSECURE) }
            return
        }
        val age = ctx.clock() - start.createdAt
        if (age > OFFER_LIFETIME_MS || age < -CLOCK_SKEW_MS || platform == null || current() != null || oneToOne.busy) {
            ctx.atomic { ctx.notice(groupId, SystemEvent.CALL_MISSED, kind(start.video)) }
            return
        }
        val ringing = Call(callId, groupId, start.video)
        ringing.present.add(peer)
        call = ringing
        mutableState.value = GroupCallState(callId, groupId, peer, start.video, GroupCallPhase.INCOMING, ctx.clock())
        publish(ringing)
        ringing.timer = scope.launch {
            delay(RING_TIMEOUT_MS)
            mutex.withLock {
                if (current()?.takeIf { it.first === ringing }?.second?.phase == GroupCallPhase.INCOMING) {
                    finish(ringing, HangupReason.TIMEOUT, tellOthers = false)
                }
            }
        }
    }

    private fun waitForCompany(active: Call) {
        active.timer = scope.launch {
            delay(RING_TIMEOUT_MS)
            mutex.withLock {
                if (current()?.first === active && !active.hadCompany) finish(active, HangupReason.TIMEOUT, tellOthers = true)
            }
        }
    }

    private fun arrived(active: Call, peer: String) {
        if (!active.present.add(peer)) return
        // They have agreed to nothing: whatever we were recording stops before they can be heard.
        cancelOwnRecording(active, "joined")
    }

    private suspend fun departed(active: Call, peer: String) {
        if (!active.present.remove(peer)) return
        drop(active, peer)
        when (val recording = mutableState.value?.recording) {
            is GroupRecording.AskingOthers -> {
                val waiting = recording.waitingFor - peer
                update { it.copy(recording = recording.copy(waitingFor = waiting)) }
                if (waiting.isEmpty() && active.present.isNotEmpty()) beginRecording(active, recording.id)
            }
            is GroupRecording.Active -> if (recording.by == peer) stopRecording(active, recording, "peer")
            is GroupRecording.AskedMe -> if (recording.by == peer) update { it.copy(recording = GroupRecording.Off) }
            is GroupRecording.Agreed -> if (recording.by == peer) update { it.copy(recording = GroupRecording.Off) }
            else -> Unit
        }
        publish(active)
        endIfAlone(active)
    }

    private fun endIfAlone(active: Call) {
        if (current()?.first !== active || active.present.isNotEmpty()) return
        if (mutableState.value?.phase == GroupCallPhase.INCOMING) {
            finish(active, HangupReason.CANCELLED, tellOthers = false)
        } else if (active.hadCompany) {
            finish(active, HangupReason.HANGUP, tellOthers = false)
        }
    }

    // --- The connections between pairs ---

    /** Opens a connection to [peer] if it is ours to open and there is room. */
    private suspend fun connect(active: Call, peer: String) {
        if (!offers(peer) || active.links.containsKey(peer) || full(active)) return
        val link = open(active, peer) ?: return
        try {
            link.controller.start(peer, active.video)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            drop(active, peer)
            return
        }
        matchOwnSettings(link)
    }

    private suspend fun onLink(active: Call, sender: PeerAddress, signal: CallSignal) {
        if (mutableState.value?.phase != GroupCallPhase.ACTIVE) return
        val peer = sender.accountId
        if (signal !is CallSignal.Offer) {
            active.links[peer]?.controller?.onSignal(sender, signal)
            return
        }
        // Only the side whose turn it is may offer, so that two offers cannot cross.
        if (offers(peer)) return
        arrived(active, peer)
        drop(active, peer)
        if (full(active)) return
        val link = open(active, peer) ?: return
        link.controller.onSignal(sender, signal)
        link.controller.accept()
        matchOwnSettings(link)
        publish(active)
    }

    private fun full(active: Call) = active.links.size >= (if (active.video) MAX_VIDEO_CALL else MAX_AUDIO_CALL) - 1

    private fun open(active: Call, peer: String): Link? {
        val media = platform ?: return null
        val controller = CallController(ctx, delivery, messenger, scope, GroupLink(active.groupId, active.id))
        controller.platform = LinkPlatform(media, peer)
        val link = Link(controller)
        active.links[peer] = link
        link.watcher = scope.launch {
            controller.state.collect { state ->
                if (state != null) mutex.withLock { onLinkState(active, peer, link, state) }
            }
        }
        return link
    }

    private suspend fun matchOwnSettings(link: Link) {
        val state = mutableState.value ?: return
        if (!state.microphoneOn) link.controller.setMicrophone(false)
        if (state.video && !state.cameraOn) link.controller.setCamera(false)
    }

    private fun onLinkState(active: Call, peer: String, link: Link, state: CallState) {
        if (call !== active || active.links[peer] !== link) return
        if (state.phase == CallPhase.CONNECTED) {
            active.hadCompany = true
            active.failures.remove(peer)
            update { if (it.connectedAt == 0L) it.copy(connectedAt = ctx.clock()) else it }
        }
        if (state.phase != CallPhase.ENDED) {
            publish(active)
            return
        }
        active.links.remove(peer)
        link.watcher?.cancel()
        if (state.endReason == HangupReason.SECURITY) ctx.atomic { ctx.notice(active.groupId, SystemEvent.CALL_REJECTED_INSECURE) }
        if (state.endReason == HangupReason.FAILED || state.endReason == HangupReason.TIMEOUT) {
            val failures = (active.failures[peer] ?: 0) + 1
            active.failures[peer] = failures
            if (failures < LINK_ATTEMPTS) {
                scope.launch {
                    delay(RETRY_DELAY_MS)
                    mutex.withLock { if (current()?.first === active && peer in active.present) connect(active, peer) }
                }
            }
        }
        publish(active)
    }

    private suspend fun drop(active: Call, peer: String) {
        val link = active.links.remove(peer) ?: return
        link.watcher?.cancel()
        link.controller.hangUp()
    }

    private fun publish(active: Call) {
        if (call !== active) return
        val participants = active.present.sorted().map { peer ->
            val state = active.links[peer]?.controller?.state?.value
            if (state == null) {
                Participant(peer, CallPhase.CONNECTING, cameraOn = active.video)
            } else {
                Participant(peer, state.phase, state.peerMicrophoneOn, state.peerCameraOn, state.securityCode)
            }
        }
        update { it.copy(participants = participants) }
    }

    private fun kind(video: Boolean) = if (video) "video" else "audio"

    private fun finish(active: Call, reason: HangupReason, tellOthers: Boolean) {
        val state = mutableState.value ?: return
        active.timer?.cancel()
        (state.recording as? GroupRecording.Active)?.let { stopRecording(active, it, "callEnd") }
        if (tellOthers) tellMembers(active, GroupCallSignal.Leave)
        val links = active.links.values.toList()
        active.links.clear()
        call = null
        mutableState.value = mutableState.value?.copy(
            phase = GroupCallPhase.ENDED, endReason = reason, participants = emptyList(), recording = GroupRecording.Off,
        )
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            links.forEach {
                it.watcher?.cancel()
                it.controller.hangUp()
            }
        }
        ctx.atomic {
            if (state.phase == GroupCallPhase.INCOMING && reason != HangupReason.DECLINED) {
                ctx.notice(active.groupId, SystemEvent.CALL_MISSED, kind(active.video))
            } else if (reason != HangupReason.SECURITY) {
                val seconds = if (state.connectedAt > 0) (ctx.clock() - state.connectedAt) / 1000 else 0
                val direction = if (state.startedBy == me()) "out" else "in"
                ctx.notice(active.groupId, SystemEvent.CALL_COMPLETED, "${kind(active.video)}:$seconds:${reason.name}:$direction")
            } else {
                ctx.notice(active.groupId, SystemEvent.CALL_REJECTED_INSECURE)
            }
        }
    }

    // --- Sending ---

    private val outbound = Mutex()

    private fun tell(active: Call, peer: String, signal: GroupCallSignal) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            outbound.withLock {
                try {
                    val id = ctx.newId()
                    val plaintext = messenger.plaintext(peer, Content.GroupCall(active.id, signal), id, group = active.groupId)
                    delivery.deliver(peer, plaintext, urgent = true, ttlSeconds = SIGNAL_TTL_SECONDS, clientMessageId = id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Signals expire anyway; timeouts deal with a member who cannot be reached.
                }
            }
        }
    }

    private fun tellMembers(active: Call, signal: GroupCallSignal) {
        val group = ctx.group(active.groupId) ?: return
        others(group).forEach { tell(active, it, signal) }
    }

    private fun tellPresent(active: Call, signal: GroupCallSignal) {
        active.present.toList().forEach { tell(active, it, signal) }
    }

    /** Media for one connection of a group call; recording belongs to the group call, not to it. */
    private class LinkPlatform(private val platform: CallPlatform, private val peer: String) : CallPlatform {
        override fun createMedia(video: Boolean, ice: IceConfig, listener: CallMediaListener) =
            platform.createGroupMedia(peer, video, ice, listener)

        override fun createGroupMedia(peerId: String, video: Boolean, ice: IceConfig, listener: CallMediaListener) =
            platform.createGroupMedia(peerId, video, ice, listener)
        override fun startRecording(grant: RecordingGrant) = Unit
        override fun stopRecording() = Unit
        override fun announceRecording(started: Boolean) = Unit
    }
}

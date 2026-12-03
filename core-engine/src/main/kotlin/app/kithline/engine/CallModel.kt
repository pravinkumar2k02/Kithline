package app.kithline.engine

import app.kithline.model.HangupReason
import app.kithline.model.IceCandidateData
import app.kithline.protocol.IceConfig

enum class MediaConnection { CONNECTING, CONNECTED, DISCONNECTED, FAILED }

interface CallMediaListener {
    fun onCandidate(candidate: IceCandidateData)
    fun onConnection(state: MediaConnection)
}

/** The media engine of one call (WebRTC on Android). */
interface CallMedia {
    suspend fun createOffer(iceRestart: Boolean): String
    /** Applies the remote offer and returns the local answer. */
    suspend fun acceptOffer(sdp: String): String
    suspend fun applyAnswer(sdp: String)
    fun addCandidates(candidates: List<IceCandidateData>)
    /** Keys the frame encryption layered over DTLS-SRTP. No media is intelligible without it. */
    fun setMediaKey(key: ByteArray)
    fun setMicrophone(on: Boolean)
    fun setCamera(on: Boolean)
    fun close()
}

/**
 * Proof that every participant has agreed to recording. Only the call controllers can make one, so
 * no recorder can be started without the consent exchange having completed. [peerId] is the contact,
 * or the group, whose conversation the recording belongs to.
 */
class RecordingGrant internal constructor(val callId: String, val recordingId: String, val peerId: String)

interface CallPlatform {
    fun createMedia(video: Boolean, ice: IceConfig, listener: CallMediaListener): CallMedia
    /** Media for the connection with [peerId] in a group call. All connections send the same microphone and camera. */
    fun createGroupMedia(peerId: String, video: Boolean, ice: IceConfig, listener: CallMediaListener): CallMedia
    fun startRecording(grant: RecordingGrant)
    fun stopRecording()
    /** An audible announcement that recording has started or ended. */
    fun announceRecording(started: Boolean)
}

enum class CallPhase { DIALING, RINGING, INCOMING, CONNECTING, CONNECTED, RECONNECTING, ENDED }

sealed interface RecordingStatus {
    data object Off : RecordingStatus
    /** We asked; the other side has not answered. */
    data class AwaitingPeer(val id: String) : RecordingStatus
    /** They asked; the user has to decide. */
    data class AwaitingMe(val id: String) : RecordingStatus
    /** The user agreed and recording is about to start on the other side. */
    data class Agreed(val id: String) : RecordingStatus
    data class Active(val id: String, val byMe: Boolean, val since: Long) : RecordingStatus
}

data class CallState(
    val callId: String,
    val peerId: String,
    val outgoing: Boolean,
    val video: Boolean,
    val phase: CallPhase,
    val startedAt: Long,
    val connectedAt: Long = 0,
    val endReason: HangupReason? = null,
    /** Why a call failed, as a short category for diagnostics. Holds no identifiers or key material. */
    val failure: String? = null,
    /** Six digits the two people can compare aloud. */
    val securityCode: String? = null,
    val microphoneOn: Boolean = true,
    val cameraOn: Boolean = video,
    val peerMicrophoneOn: Boolean = true,
    val peerCameraOn: Boolean = video,
    val recording: RecordingStatus = RecordingStatus.Off,
)

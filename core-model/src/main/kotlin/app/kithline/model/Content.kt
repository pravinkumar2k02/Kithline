package app.kithline.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * What travels inside the end-to-end encrypted payload. The server never sees any of it.
 *
 * [from], [fromDevice] and [to] repeat the routing data so that the receiver can reject a ciphertext
 * the server has re-attributed or re-addressed.
 */
@Serializable
data class Plaintext(
    val v: Int,
    val id: String,
    val from: String,
    val fromDevice: Int,
    val to: String,
    val sentAt: Long,
    val content: Content,
    val profileName: String? = null,
    /** Disappearing-message lifetime in seconds, when the conversation has one. */
    val expiresIn: Long? = null,
    /** The group this belongs to; null in a one-to-one conversation. */
    val group: String? = null,
)

@Serializable
data class ReplyRef(val messageId: String, val authorId: String, val excerpt: String)

enum class AttachmentKind { IMAGE, VIDEO, VOICE, AUDIO, FILE }

/** Everything needed to fetch and decrypt one file. Travels only inside the encrypted payload. */
@Serializable
data class AttachmentPointer(
    val attachmentId: String,
    /** Random per-file key, base64. */
    val key: String,
    val size: Long,
    val cipherSize: Long,
    val cipherSha256: String,
    val plainSha256: String,
    val mime: String,
    val fileName: String,
    val kind: AttachmentKind,
    val width: Int = 0,
    val height: Int = 0,
    val durationMs: Long = 0,
    /** Voice note loudness bars, one byte each (0-100), base64. */
    val waveform: String? = null,
    /** Small JPEG shown while scrolling, base64. */
    val thumbnail: String? = null,
    /** Medium-sized rendition of a photo, fetched before the original. */
    val preview: AttachmentPointer? = null,
)

enum class ReceiptKind { DELIVERED, READ, VIEWED }

@Serializable
sealed interface Content {
    @Serializable
    @SerialName("text")
    data class Text(val text: String, val replyTo: ReplyRef? = null, val forwarded: Boolean = false) : Content

    @Serializable
    @SerialName("file")
    data class File(
        val attachment: AttachmentPointer,
        val caption: String = "",
        val replyTo: ReplyRef? = null,
        val forwarded: Boolean = false,
        val viewOnce: Boolean = false,
    ) : Content

    @Serializable
    @SerialName("reaction")
    data class Reaction(val targetId: String, val emoji: String, val remove: Boolean = false) : Content

    @Serializable
    @SerialName("edit")
    data class Edit(val targetId: String, val text: String) : Content

    /** A request to delete for everyone. Honoured only from the author of the target. */
    @Serializable
    @SerialName("delete")
    data class Delete(val targetId: String) : Content

    @Serializable
    @SerialName("receipt")
    data class Receipt(val kind: ReceiptKind, val ids: List<String>) : Content

    @Serializable
    @SerialName("typing")
    data class Typing(val active: Boolean) : Content

    @Serializable
    @SerialName("timer")
    data class TimerChange(val seconds: Long) : Content

    @Serializable
    @SerialName("call")
    data class Call(val signal: CallSignal) : Content

    /** A copy of something this account sent from another of its devices. */
    @Serializable
    @SerialName("syncSent")
    data class SyncSent(val conversationId: String, val original: Plaintext) : Content

    /** Another of this account's devices has read these messages. */
    @Serializable
    @SerialName("syncRead")
    data class SyncRead(val conversationId: String, val ids: List<String>) : Content

    /** Carries nothing. Sent so that a contact receives this account's current keys. */
    @Serializable
    @SerialName("hello")
    data object Hello : Content

    /** Sets up a direct phone-to-phone transfer of one file's ciphertext. */
    @Serializable
    @SerialName("fileLink")
    data class FileLink(val signal: FileSignal) : Content

    /** The name and members of a group as of [revision]. Honoured only from one of its admins. */
    @Serializable
    @SerialName("group")
    data class GroupUpdate(val groupId: String, val name: String, val members: List<GroupRosterEntry>, val revision: Long) : Content

    /** Signalling of a call between the members of a group; [Plaintext.group] names the group. */
    @Serializable
    @SerialName("groupCall")
    data class GroupCall(val callId: String, val signal: GroupCallSignal) : Content

    /** The sender has left a group. */
    @Serializable
    @SerialName("groupLeave")
    data class GroupLeave(val groupId: String) : Content
}

@Serializable
sealed interface FileSignal {
    val transferId: String

    @Serializable
    @SerialName("want")
    data class Request(override val transferId: String, val attachmentId: String, val offset: Long) : FileSignal

    @Serializable
    @SerialName("offer")
    data class Offer(override val transferId: String, val sdp: String) : FileSignal

    @Serializable
    @SerialName("answer")
    data class Answer(override val transferId: String, val sdp: String) : FileSignal

    @Serializable
    @SerialName("ice")
    data class Candidates(override val transferId: String, val candidates: List<IceCandidateData>) : FileSignal

    @Serializable
    @SerialName("gone")
    data class Unavailable(override val transferId: String) : FileSignal
}

@Serializable
data class GroupRosterEntry(
    val accountId: String,
    val admin: Boolean,
    /** Without a server, where this member is reached. The account id is derived from it. */
    val relayKey: String? = null,
    /** The name the member chose for themselves, for members the reader does not know. */
    val name: String? = null,
    /** The revision that added them, which tells a new invitation from an out-of-date list. */
    val since: Long = 1,
)

@Serializable
data class IceCandidateData(val sdpMid: String, val sdpMLineIndex: Int, val candidate: String)

enum class HangupReason { HANGUP, DECLINED, CANCELLED, TIMEOUT, BUSY, FAILED, SECURITY }

/** What members of a group tell each other about a call. Each pair then sets up its own connection. */
@Serializable
sealed interface GroupCallSignal {
    @Serializable
    @SerialName("start")
    data class Start(val version: Int, val video: Boolean, val createdAt: Long) : GroupCallSignal

    /** The sender has joined. */
    @Serializable
    @SerialName("join")
    data object Join : GroupCallSignal

    /** The sender is already in the call, told to someone who has just joined. */
    @Serializable
    @SerialName("present")
    data object Present : GroupCallSignal

    @Serializable
    @SerialName("leave")
    data object Leave : GroupCallSignal

    /** Signalling of the connection between the sender and the recipient. */
    @Serializable
    @SerialName("link")
    data class Link(val signal: CallSignal) : GroupCallSignal

    @Serializable
    @SerialName("recordRequest")
    data class RecordingRequest(val recordingId: String) : GroupCallSignal

    @Serializable
    @SerialName("recordReply")
    data class RecordingReply(val recordingId: String, val accepted: Boolean) : GroupCallSignal

    @Serializable
    @SerialName("recordState")
    data class RecordingState(val recordingId: String, val active: Boolean) : GroupCallSignal

    @Serializable
    @SerialName("recordRevoke")
    data class RecordingRevoke(val recordingId: String) : GroupCallSignal
}

/** Call signalling. Because it is encrypted by the messaging session, it is bound to both identities. */
@Serializable
sealed interface CallSignal {
    val callId: String

    @Serializable
    @SerialName("offer")
    data class Offer(
        override val callId: String,
        val version: Int,
        val video: Boolean,
        val sdp: String,
        /** The caller's half of the media key, base64. */
        val mediaSecret: String,
        val createdAt: Long,
    ) : CallSignal

    @Serializable
    @SerialName("ringing")
    data class Ringing(override val callId: String) : CallSignal

    @Serializable
    @SerialName("answer")
    data class Answer(override val callId: String, val version: Int, val sdp: String, val mediaSecret: String) : CallSignal

    @Serializable
    @SerialName("ice")
    data class Candidates(override val callId: String, val candidates: List<IceCandidateData>) : CallSignal

    /** A new offer or answer within an established call, used to restart ICE after a network change. */
    @Serializable
    @SerialName("renegotiate")
    data class Renegotiate(override val callId: String, val sdp: String, val isOffer: Boolean) : CallSignal

    @Serializable
    @SerialName("hangup")
    data class Hangup(override val callId: String, val reason: HangupReason) : CallSignal

    @Serializable
    @SerialName("media")
    data class MediaState(override val callId: String, val microphoneOn: Boolean, val cameraOn: Boolean) : CallSignal

    @Serializable
    @SerialName("recordAsk")
    data class RecordingRequest(override val callId: String, val recordingId: String) : CallSignal

    @Serializable
    @SerialName("recordReply")
    data class RecordingReply(override val callId: String, val recordingId: String, val accepted: Boolean) : CallSignal

    @Serializable
    @SerialName("recordState")
    data class RecordingState(override val callId: String, val recordingId: String, val active: Boolean) : CallSignal

    @Serializable
    @SerialName("recordRevoke")
    data class RecordingRevoke(override val callId: String, val recordingId: String) : CallSignal
}

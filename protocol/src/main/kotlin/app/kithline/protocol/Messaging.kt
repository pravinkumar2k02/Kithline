package app.kithline.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class OutgoingEnvelope(val deviceId: Int, val registrationId: Int, val type: Int, val content: String)

/**
 * One logical message, encrypted separately for every destination device.
 * [urgent] marks traffic that should wake the recipient; [ttlSeconds] expires it if undelivered.
 */
@Serializable
data class SendRequest(
    val clientMessageId: String,
    val suite: Int,
    val urgent: Boolean = false,
    val ttlSeconds: Long? = null,
    val envelopes: List<OutgoingEnvelope>,
    val groupId: String? = null,
)

@Serializable
data class SendResponse(val serverTimestamp: Long)

/** Returned with HTTP 409 when the envelopes do not match the destination's current devices. */
@Serializable
data class DeviceMismatch(
    val missing: List<Int> = emptyList(),
    val extra: List<Int> = emptyList(),
    val stale: List<Int> = emptyList(),
)

@Serializable
data class IncomingEnvelope(
    val id: String,
    val senderAccountId: String,
    val senderDeviceId: Int,
    val type: Int,
    val suite: Int,
    val content: String,
    val serverTimestamp: Long,
    val clientMessageId: String,
    val groupId: String? = null,
)

@Serializable
data class PendingResponse(val envelopes: List<IncomingEnvelope>, val more: Boolean)

@Serializable
data class AckRequest(val ids: List<String>)

@Serializable
sealed interface ServerFrame {
    @Serializable
    @SerialName("envelope")
    data class Delivery(val envelope: IncomingEnvelope) : ServerFrame

    /** Everything queued when the socket opened has been sent. */
    @Serializable
    @SerialName("drained")
    data object Drained : ServerFrame

    @Serializable
    @SerialName("keysLow")
    data class KeysLow(val oneTimePreKeys: Int, val oneTimeKyberPreKeys: Int) : ServerFrame
}

@Serializable
sealed interface ClientFrame {
    @Serializable
    @SerialName("ack")
    data class Ack(val ids: List<String>) : ClientFrame
}

// --- Attachments (ciphertext only) ---

@Serializable
data class CreateUploadRequest(val size: Long)

@Serializable
data class UploadState(
    val attachmentId: String,
    val size: Long,
    val partBytes: Int,
    val receivedParts: List<Int>,
    val complete: Boolean,
    val expiresAt: Long,
)

// --- Calls ---

@Serializable
data class IceServer(val urls: List<String>, val username: String? = null, val credential: String? = null)

@Serializable
data class IceConfig(val servers: List<IceServer>, val ttlSeconds: Long)

// --- Groups ---

@Serializable
data class GroupMember(val accountId: String, val role: String, val deviceIds: List<Int>)

/** [digest] changes whenever members or their devices change; sends must quote the current one. */
@Serializable
data class GroupState(val groupId: String, val revision: Long, val digest: String, val members: List<GroupMember>)

@Serializable
data class CreateGroupRequest(val members: List<String>)

@Serializable
data class AddMembersRequest(val members: List<String>)

@Serializable
data class SetRoleRequest(val role: String)

@Serializable
data class GroupListResponse(val groups: List<GroupState>)

@Serializable
data class GroupSendRequest(
    val clientMessageId: String,
    val suite: Int,
    val digest: String,
    val content: String,
    val urgent: Boolean = false,
)

@Serializable
data class CreateInviteRequest(val ttlSeconds: Long, val maxUses: Int)

@Serializable
data class InviteResponse(val token: String, val expiresAt: Long, val maxUses: Int)

@Serializable
data class JoinInviteRequest(val token: String)

object GroupRoles {
    const val ADMIN = "admin"
    const val MEMBER = "member"
}

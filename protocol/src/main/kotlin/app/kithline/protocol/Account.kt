package app.kithline.protocol

import kotlinx.serialization.Serializable

@Serializable
data class ServerInfo(
    val apiVersion: Int,
    val maxAttachmentBytes: Long,
    val partBytes: Int,
    val maxGroupMembers: Int,
    val attachmentRetentionDays: Int,
)

/** Public view of an account. The server holds no display names. */
@Serializable
data class AccountView(val accountId: String, val numberVerified: Boolean, val devices: List<DeviceIdentity>)

@Serializable
data class SetPhoneRequest(val e164: String? = null, val discoverable: Boolean = false)

@Serializable
data class PhoneStatus(val set: Boolean, val verified: Boolean, val discoverable: Boolean)

@Serializable
data class LookupRequest(val e164: String)

@Serializable
data class LookupResponse(val matches: List<AccountView>)

@Serializable
data class PrivacySettings(
    val showOnline: Boolean = false,
    val showLastSeen: Boolean = false,
    val allowGroupAdd: Boolean = true,
)

@Serializable
data class PresenceResponse(val online: Boolean? = null, val lastSeenAt: Long? = null)

@Serializable
data class DeviceInfo(
    val deviceId: Int,
    val name: String,
    val platform: String,
    val createdAt: Long,
    val lastSeenAt: Long,
    val current: Boolean,
)

@Serializable
data class DeviceListResponse(val devices: List<DeviceInfo>)

/** Everything the server stores about the requesting account (data export). */
@Serializable
data class AccountExport(
    val accountId: String,
    val createdAt: Long,
    val phone: PhoneStatus,
    val privacy: PrivacySettings,
    val devices: List<DeviceInfo>,
    val blocked: List<String>,
    val groups: List<String>,
    val pendingEnvelopes: Int,
    val attachmentBytes: Long,
)

@Serializable
data class BlockListResponse(val blocked: List<String>)

@Serializable
data class ReportRequest(val accountId: String, val reason: String, val note: String? = null)

@Serializable
data class ApiError(val code: String, val message: String)

// --- Linking an additional device ---

@Serializable
data class LinkCreateRequest(
    val challengeId: String,
    val authPublicKey: String,
    val signature: String,
    val device: DeviceDescriptor,
    val keys: DeviceKeys,
)

@Serializable
data class LinkCreateResponse(val requestId: String, val expiresAt: Long)

@Serializable
data class LinkDetails(val requestId: String, val device: DeviceDescriptor, val authPublicKey: String, val identityKey: String)

@Serializable
data class LinkStatusRequest(val challengeId: String, val signature: String)

@Serializable
data class LinkStatusResponse(val approved: Boolean, val session: SessionResponse? = null)

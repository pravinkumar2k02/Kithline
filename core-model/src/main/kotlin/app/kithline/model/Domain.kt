package app.kithline.model

import kotlinx.serialization.Serializable

data class LocalAccount(
    val accountId: String,
    val deviceId: Int,
    val displayName: String,
    val serverUrl: String,
    val serverCertificateSha256: String?,
)

enum class ContactTrust { UNVERIFIED, VERIFIED }

data class Contact(
    val accountId: String,
    /** Name the contact chose, learned from their encrypted messages. */
    val profileName: String? = null,
    /** Name the user chose; takes precedence. */
    val localName: String? = null,
    val phoneE164: String? = null,
    /** Whether the server's operator or a verification provider confirmed their number. */
    val numberVerified: Boolean = false,
    val trust: ContactTrust = ContactTrust.UNVERIFIED,
    /** A device identity changed and the user has not yet accepted it. */
    val keyChangePending: Boolean = false,
    val blocked: Boolean = false,
) {
    val name: String get() = localName?.takeIf { it.isNotBlank() } ?: profileName?.takeIf { it.isNotBlank() } ?: shortId
    val shortId: String get() = "KL-" + accountId.take(5) + "-" + accountId.takeLast(5)
}

enum class ConversationKind { DIRECT, GROUP }

data class Conversation(
    /** The peer's account id for a direct conversation, the group id for a group. */
    val id: String,
    val kind: ConversationKind,
    val title: String? = null,
    val lastPreview: String = "",
    val lastActivityAt: Long = 0,
    val unread: Int = 0,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val muted: Boolean = false,
    val draft: String = "",
    val disappearingSeconds: Long = 0,
)

/** A group as this device knows it. Every member keeps their own copy; there is no master copy. */
@Serializable
data class Group(
    val id: String,
    val name: String,
    val members: List<GroupRosterEntry>,
    val revision: Long,
    /** The admin whose list this is, which settles two changes made at the same revision. */
    val author: String,
    /** Accounts that left or were removed, with the revision at which that happened. */
    val departed: Map<String, Long> = emptyMap(),
    /** This account is no longer a member. */
    val left: Boolean = false,
) {
    fun member(accountId: String): GroupRosterEntry? = members.firstOrNull { it.accountId == accountId }
    fun isAdmin(accountId: String): Boolean = !left && member(accountId)?.admin == true
}

enum class MessageStatus { SENDING, SENT, DELIVERED, READ, FAILED, RECEIVED }

enum class SystemEvent {
    KEY_CHANGED,
    DECRYPTION_FAILED,
    TIMER_CHANGED,
    CALL_MISSED,
    CALL_COMPLETED,
    CALL_REJECTED_INSECURE,
    RECORDING_STARTED,
    RECORDING_STOPPED,
    NEW_DEVICE,
    GROUP_CHANGED,
}

@Serializable
data class AttachmentState(
    /** Decrypted file in app-private storage, when present. */
    val localPath: String? = null,
    val previewPath: String? = null,
    val transferred: Long = 0,
    val total: Long = 0,
    val status: TransferStatus = TransferStatus.IDLE,
)

enum class TransferStatus { IDLE, QUEUED, RUNNING, PAUSED, FAILED, DONE }

data class Message(
    val id: String,
    val conversationId: String,
    val senderId: String,
    val outgoing: Boolean,
    val sentAt: Long,
    val receivedAt: Long,
    val status: MessageStatus,
    /** Null for system notices and for messages deleted for everyone. */
    val content: Content? = null,
    val system: SystemEvent? = null,
    val systemDetail: String? = null,
    val deleted: Boolean = false,
    val reactions: Map<String, String> = emptyMap(),
    /** Earlier versions of an edited text, oldest first. Kept so that edits are visible. */
    val editHistory: List<String> = emptyList(),
    val starred: Boolean = false,
    val expiresInSeconds: Long = 0,
    val expiresAt: Long = 0,
    /** When this user read an incoming message; zero while unread. */
    val readAt: Long = 0,
    /** A view-once attachment that has been opened and erased. */
    val viewed: Boolean = false,
    val attachment: AttachmentState? = null,
) {
    val text: String
        get() = when (val body = content) {
            is Content.Text -> body.text
            is Content.File -> body.caption
            else -> ""
        }
}

/** Something waiting to be encrypted and sent. */
@Serializable
data class OutboxItem(
    val id: String,
    val recipientId: String,
    val group: Boolean,
    val plaintext: Plaintext,
    val urgent: Boolean,
    val ttlSeconds: Long?,
    val createdAt: Long,
    /** Message whose status follows this send, if any. */
    val messageId: String?,
    val attempts: Int = 0,
    /** Set while sending is waiting for the user to accept a changed key. */
    val blockedOnKeyChange: Boolean = false,
)

data class ClientSettings(
    val readReceipts: Boolean = true,
    val typingIndicators: Boolean = true,
)

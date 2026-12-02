package app.kithline.database

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import app.kithline.model.AttachmentState
import app.kithline.model.Contact
import app.kithline.model.ContactTrust
import app.kithline.model.Content
import app.kithline.model.Conversation
import app.kithline.model.ConversationKind
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.OutboxItem
import app.kithline.model.SystemEvent
import app.kithline.protocol.Protocol
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

@Entity(tableName = "secrets", primaryKeys = ["namespace", "name"])
class SecretEntity(val namespace: String, val name: String, val value: ByteArray)

@Entity(tableName = "preferences")
class PreferenceEntity(@PrimaryKey val name: String, val value: String)

@Entity(tableName = "contacts")
data class ContactEntity(
    @PrimaryKey val accountId: String,
    val profileName: String?,
    val localName: String?,
    val phoneE164: String?,
    val numberVerified: Boolean,
    val trust: String,
    val keyChangePending: Boolean,
    val blocked: Boolean,
) {
    fun toModel() = Contact(accountId, profileName, localName, phoneE164, numberVerified, ContactTrust.valueOf(trust), keyChangePending, blocked)

    companion object {
        fun from(c: Contact) = ContactEntity(
            c.accountId, c.profileName, c.localName, c.phoneE164, c.numberVerified, c.trust.name, c.keyChangePending, c.blocked,
        )
    }
}

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val kind: String,
    val title: String?,
    val lastPreview: String,
    val lastActivityAt: Long,
    val unread: Int,
    val pinned: Boolean,
    val archived: Boolean,
    val muted: Boolean,
    val draft: String,
    val disappearingSeconds: Long,
) {
    fun toModel() = Conversation(
        id, ConversationKind.valueOf(kind), title, lastPreview, lastActivityAt, unread, pinned, archived, muted, draft, disappearingSeconds,
    )

    companion object {
        fun from(c: Conversation) = ConversationEntity(
            c.id, c.kind.name, c.title, c.lastPreview, c.lastActivityAt, c.unread, c.pinned, c.archived, c.muted, c.draft,
            c.disappearingSeconds,
        )
    }
}

private val reactionsSerializer = MapSerializer(String.serializer(), String.serializer())
private val historySerializer = ListSerializer(String.serializer())

@Entity(
    tableName = "messages",
    primaryKeys = ["conversationId", "id"],
    indices = [Index("conversationId", "receivedAt"), Index("expiresAt"), Index("transferStatus"), Index("system")],
)
data class MessageEntity(
    val conversationId: String,
    val id: String,
    val senderId: String,
    val outgoing: Boolean,
    val sentAt: Long,
    val receivedAt: Long,
    val status: String,
    val content: String?,
    val system: String?,
    val systemDetail: String?,
    val deleted: Boolean,
    val reactions: String,
    val editHistory: String,
    val starred: Boolean,
    val expiresInSeconds: Long,
    val expiresAt: Long,
    val readAt: Long,
    val viewed: Boolean,
    val attachment: String?,
    /** Copied out of [attachment] so that unfinished transfers can be found. */
    val transferStatus: String?,
    /** Text and captions, for search inside the encrypted database. */
    val searchText: String,
) {
    fun toModel() = Message(
        id = id, conversationId = conversationId, senderId = senderId, outgoing = outgoing, sentAt = sentAt, receivedAt = receivedAt,
        status = MessageStatus.valueOf(status),
        content = content?.let { Protocol.json.decodeFromString(Content.serializer(), it) },
        system = system?.let(SystemEvent::valueOf), systemDetail = systemDetail, deleted = deleted,
        reactions = Protocol.json.decodeFromString(reactionsSerializer, reactions),
        editHistory = Protocol.json.decodeFromString(historySerializer, editHistory),
        starred = starred, expiresInSeconds = expiresInSeconds, expiresAt = expiresAt, readAt = readAt, viewed = viewed,
        attachment = attachment?.let { Protocol.json.decodeFromString(AttachmentState.serializer(), it) },
    )

    companion object {
        fun from(m: Message) = MessageEntity(
            m.conversationId, m.id, m.senderId, m.outgoing, m.sentAt, m.receivedAt, m.status.name,
            m.content?.let { Protocol.json.encodeToString(Content.serializer(), it) },
            m.system?.name, m.systemDetail, m.deleted,
            Protocol.json.encodeToString(reactionsSerializer, m.reactions),
            Protocol.json.encodeToString(historySerializer, m.editHistory),
            m.starred, m.expiresInSeconds, m.expiresAt, m.readAt, m.viewed,
            m.attachment?.let { Protocol.json.encodeToString(AttachmentState.serializer(), it) },
            m.attachment?.status?.name,
            m.text.lowercase(),
        )
    }
}

@Entity(tableName = "outbox")
class OutboxEntity(@PrimaryKey val id: String, val createdAt: Long, val item: String) {
    fun toModel(): OutboxItem = Protocol.json.decodeFromString(OutboxItem.serializer(), item)

    companion object {
        fun from(o: OutboxItem) = OutboxEntity(o.id, o.createdAt, Protocol.json.encodeToString(OutboxItem.serializer(), o))
    }
}

@Entity(tableName = "seen", indices = [Index("at")])
class SeenEntity(@PrimaryKey val name: String, val at: Long)

/** One call recording. [key] encrypts its file; deleting this row makes the file unreadable. */
@Entity(tableName = "recordings")
class RecordingEntity(@PrimaryKey val id: String, val peerId: String, val startedAt: Long, val durationMs: Long, val key: ByteArray)

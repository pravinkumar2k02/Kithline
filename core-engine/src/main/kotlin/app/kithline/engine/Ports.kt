package app.kithline.engine

import app.kithline.model.ClientSettings
import app.kithline.model.Contact
import app.kithline.model.Conversation
import app.kithline.model.LocalAccount
import app.kithline.model.Message
import app.kithline.model.OutboxItem
import java.io.File

/**
 * Application data on this device. Implementations must encrypt at rest. [transaction] must share
 * its atomicity with the [app.kithline.crypto.SecretStore] used alongside it.
 */
interface ChatStore {
    fun <T> transaction(block: () -> T): T

    fun account(): LocalAccount?
    fun saveAccount(account: LocalAccount)
    fun settings(): ClientSettings
    fun saveSettings(settings: ClientSettings)

    fun contact(accountId: String): Contact?
    fun saveContact(contact: Contact)
    fun contacts(): List<Contact>

    fun conversation(id: String): Conversation?
    fun saveConversation(conversation: Conversation)
    /** Removes the conversation and its messages. */
    fun deleteConversation(id: String)
    fun conversations(): List<Conversation>

    fun message(conversationId: String, messageId: String): Message?
    fun saveMessage(message: Message)
    fun deleteMessage(conversationId: String, messageId: String)
    /** Oldest first. */
    fun messages(conversationId: String): List<Message>
    fun unreadMessages(conversationId: String): List<Message>
    /** Case-insensitive search of text and captions, newest first. Runs only on this device. */
    fun search(query: String, limit: Int = 100): List<Message>
    fun expiredMessages(now: Long): List<Message>
    /** Messages whose attachment is queued or in transit. */
    fun activeTransfers(): List<Message>

    fun saveOutbox(item: OutboxItem)
    /** Oldest first. */
    fun outbox(): List<OutboxItem>
    fun removeOutbox(id: String)

    /** Records [key] and returns false if it had been recorded before. */
    fun markSeen(key: String, at: Long): Boolean
    fun forgetSeenBefore(time: Long)

    fun clear()
}

/** The device authentication key. On Android it is a non-exportable Keystore key. */
interface DeviceSigner {
    /** Creates the key if there is none. */
    fun ensureKey()
    /** X.509 SubjectPublicKeyInfo of a P-256 key. */
    fun publicKey(): ByteArray
    /** ECDSA with SHA-256, DER encoded. */
    fun sign(payload: ByteArray): ByteArray
    fun delete()
}

/** App-private directories. */
interface FileArea {
    /** Attachments, always as ciphertext. */
    val attachments: File
    /** Short-lived decrypted copies for viewing; emptied often. */
    val temporary: File
    /** Encrypted call recordings. */
    val recordings: File
}

sealed interface EngineEvent {
    data class MessageArrived(val conversationId: String, val messageId: String) : EngineEvent
    data class Typing(val conversationId: String, val accountId: String, val active: Boolean) : EngineEvent
    data class KeyChanged(val accountId: String) : EngineEvent
    /** This device is no longer authorised; local data has been erased. */
    data object Revoked : EngineEvent
}

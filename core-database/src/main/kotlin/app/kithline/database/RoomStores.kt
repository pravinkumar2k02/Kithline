package app.kithline.database

import app.kithline.crypto.SecretStore
import app.kithline.engine.ChatStore
import app.kithline.model.ClientSettings
import app.kithline.model.Contact
import app.kithline.model.Conversation
import app.kithline.model.LocalAccount
import app.kithline.model.Message
import app.kithline.model.OutboxItem
import java.util.concurrent.Callable

internal const val ACCOUNT_ID = "account.id"
internal const val ACCOUNT_DEVICE = "account.device"
internal const val ACCOUNT_NAME = "account.name"
internal const val ACCOUNT_URL = "account.url"
internal const val ACCOUNT_PIN = "account.pin"
private const val READ_RECEIPTS = "settings.readReceipts"
private const val TYPING = "settings.typing"

private fun <T> KithlineDatabase.inTransaction(block: () -> T): T {
    @Suppress("UNCHECKED_CAST")
    return runInTransaction(Callable<Any?> { block() }) as T
}

/** libsignal state inside the SQLCipher database, sharing its transactions with [RoomChatStore]. */
class RoomSecretStore(private val database: KithlineDatabase) : SecretStore {
    private val dao = database.dao()

    override fun get(namespace: String, key: String): ByteArray? = dao.secret(namespace, key)
    override fun put(namespace: String, key: String, value: ByteArray) = dao.putSecret(SecretEntity(namespace, key, value))
    override fun delete(namespace: String, key: String) = dao.deleteSecret(namespace, key)
    override fun keys(namespace: String): List<String> = dao.secretNames(namespace)
    override fun clear() = dao.clearSecrets()
    override fun <T> transaction(block: () -> T): T = database.inTransaction(block)
}

class RoomChatStore(private val database: KithlineDatabase) : ChatStore {
    private val dao = database.dao()

    override fun <T> transaction(block: () -> T): T = database.inTransaction(block)

    override fun account(): LocalAccount? {
        val id = dao.preference(ACCOUNT_ID) ?: return null
        return LocalAccount(
            id, dao.preference(ACCOUNT_DEVICE)?.toIntOrNull() ?: return null, dao.preference(ACCOUNT_NAME).orEmpty(),
            dao.preference(ACCOUNT_URL) ?: return null, dao.preference(ACCOUNT_PIN)?.takeIf { it.isNotEmpty() },
        )
    }

    override fun saveAccount(account: LocalAccount) = transaction {
        put(ACCOUNT_DEVICE, account.deviceId.toString())
        put(ACCOUNT_NAME, account.displayName)
        put(ACCOUNT_URL, account.serverUrl)
        put(ACCOUNT_PIN, account.serverCertificateSha256.orEmpty())
        // Written last: its presence means the account is complete.
        put(ACCOUNT_ID, account.accountId)
    }

    private fun put(name: String, value: String) = dao.putPreference(PreferenceEntity(name, value))

    override fun settings(): ClientSettings = ClientSettings(
        readReceipts = dao.preference(READ_RECEIPTS) != "false",
        typingIndicators = dao.preference(TYPING) != "false",
    )

    override fun saveSettings(settings: ClientSettings) = transaction {
        put(READ_RECEIPTS, settings.readReceipts.toString())
        put(TYPING, settings.typingIndicators.toString())
    }

    override fun contact(accountId: String): Contact? = dao.contact(accountId)?.toModel()
    override fun saveContact(contact: Contact) = dao.putContact(ContactEntity.from(contact))
    override fun contacts(): List<Contact> = dao.contacts().map { it.toModel() }

    override fun conversation(id: String): Conversation? = dao.conversation(id)?.toModel()
    override fun saveConversation(conversation: Conversation) = dao.putConversation(ConversationEntity.from(conversation))
    override fun deleteConversation(id: String) = transaction {
        dao.deleteMessagesOf(id)
        dao.deleteConversation(id)
    }
    override fun conversations(): List<Conversation> = dao.conversations().map { it.toModel() }

    override fun message(conversationId: String, messageId: String): Message? = dao.message(conversationId, messageId)?.toModel()
    override fun saveMessage(message: Message) = dao.putMessage(MessageEntity.from(message))
    override fun deleteMessage(conversationId: String, messageId: String) = dao.deleteMessage(conversationId, messageId)
    override fun messages(conversationId: String): List<Message> = dao.messages(conversationId).map { it.toModel() }
    override fun unreadMessages(conversationId: String): List<Message> = dao.unread(conversationId).map { it.toModel() }

    override fun search(query: String, limit: Int): List<Message> {
        val escaped = query.lowercase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        return dao.search("%$escaped%", limit).map { it.toModel() }
    }

    override fun expiredMessages(now: Long): List<Message> = dao.expired(now).map { it.toModel() }
    override fun activeTransfers(): List<Message> = dao.activeTransfers().map { it.toModel() }

    override fun saveOutbox(item: OutboxItem) = dao.putOutbox(OutboxEntity.from(item))
    override fun outbox(): List<OutboxItem> = dao.outbox().map { it.toModel() }
    override fun removeOutbox(id: String) = dao.deleteOutbox(id)

    override fun markSeen(key: String, at: Long): Boolean = dao.insertSeen(SeenEntity(key, at)) != -1L
    override fun forgetSeenBefore(time: Long) = dao.forgetSeen(time)

    override fun clear() = transaction {
        dao.clearPreferences()
        dao.clearContacts()
        dao.clearConversations()
        dao.clearMessages()
        dao.clearOutbox()
        dao.clearSeen()
        dao.clearRecordings()
    }
}

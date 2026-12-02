package app.kithline.testing

import app.kithline.engine.ChatStore
import app.kithline.model.ClientSettings
import app.kithline.model.Contact
import app.kithline.model.Conversation
import app.kithline.model.LocalAccount
import app.kithline.model.Message
import app.kithline.model.OutboxItem
import app.kithline.model.TransferStatus
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * In-memory application data that isolates transactions the way the real database (SQLite with a
 * write-ahead log) does: until a transaction commits, only the thread inside it sees its changes,
 * and other readers neither block nor see them. Signalling another thread before the commit is
 * therefore a bug here too.
 */
class InMemoryChatStore : ChatStore {
    private class State(
        var account: LocalAccount? = null,
        var settings: ClientSettings = ClientSettings(),
        val contacts: LinkedHashMap<String, Contact> = LinkedHashMap(),
        val conversations: LinkedHashMap<String, Conversation> = LinkedHashMap(),
        val messages: LinkedHashMap<Pair<String, String>, Message> = LinkedHashMap(),
        val outbox: LinkedHashMap<String, OutboxItem> = LinkedHashMap(),
        val seen: HashMap<String, Long> = HashMap(),
    ) {
        fun copy() = State(
            account, settings, LinkedHashMap(contacts), LinkedHashMap(conversations), LinkedHashMap(messages),
            LinkedHashMap(outbox), HashMap(seen),
        )
    }

    private val writer = ReentrantLock()

    /** Never modified after being published. */
    @Volatile
    private var committed = State()

    @Volatile
    private var owner: Thread? = null
    private var draft: State? = null

    /** Widens the window between a transaction's work and its commit, to expose ordering mistakes. */
    @Volatile
    var commitDelayMillis = 0L

    private fun view(): State = if (owner === Thread.currentThread()) draft!! else committed

    override fun <T> transaction(block: () -> T): T = writer.withLock {
        if (owner === Thread.currentThread()) return block()
        val working = committed.copy()
        draft = working
        owner = Thread.currentThread()
        try {
            val result = block()
            if (commitDelayMillis > 0) Thread.sleep(commitDelayMillis)
            committed = working
            result
        } finally {
            owner = null
            draft = null
        }
    }

    private fun <T> write(change: State.() -> T): T = transaction { view().change() }

    override fun account() = view().account
    override fun saveAccount(account: LocalAccount) = write { this.account = account }
    override fun settings() = view().settings
    override fun saveSettings(settings: ClientSettings) = write { this.settings = settings }
    override fun contact(accountId: String) = view().contacts[accountId]
    override fun saveContact(contact: Contact) = write { contacts[contact.accountId] = contact }
    override fun contacts() = view().contacts.values.toList()
    override fun conversation(id: String) = view().conversations[id]
    override fun saveConversation(conversation: Conversation) = write { conversations[conversation.id] = conversation }
    override fun deleteConversation(id: String) = write {
        conversations.remove(id)
        messages.keys.removeAll { it.first == id }
        Unit
    }
    override fun conversations() = view().conversations.values.sortedByDescending { it.lastActivityAt }
    override fun message(conversationId: String, messageId: String) = view().messages[conversationId to messageId]
    override fun saveMessage(message: Message) = write { messages[message.conversationId to message.id] = message }
    override fun deleteMessage(conversationId: String, messageId: String) = write {
        messages.remove(conversationId to messageId)
        Unit
    }
    override fun messages(conversationId: String) =
        view().messages.values.filter { it.conversationId == conversationId }.sortedBy { it.receivedAt }
    override fun unreadMessages(conversationId: String) = messages(conversationId).filter { !it.outgoing && it.readAt == 0L }
    override fun search(query: String, limit: Int) =
        view().messages.values.filter { it.text.contains(query, ignoreCase = true) }.sortedByDescending { it.receivedAt }.take(limit)
    override fun expiredMessages(now: Long) = view().messages.values.filter { it.expiresAt in 1..now }
    override fun activeTransfers() = view().messages.values
        .filter { it.attachment?.status == TransferStatus.QUEUED || it.attachment?.status == TransferStatus.RUNNING }
    override fun saveOutbox(item: OutboxItem) = write { outbox[item.id] = item }
    override fun outbox() = view().outbox.values.sortedBy { it.createdAt }
    override fun removeOutbox(id: String) = write {
        outbox.remove(id)
        Unit
    }
    override fun markSeen(key: String, at: Long) = write { seen.putIfAbsent(key, at) == null }
    override fun forgetSeenBefore(time: Long) = write {
        seen.values.removeAll { it < time }
        Unit
    }
    override fun clear() = transaction {
        val empty = view()
        empty.account = null
        empty.settings = ClientSettings()
        empty.contacts.clear()
        empty.conversations.clear()
        empty.messages.clear()
        empty.outbox.clear()
        empty.seen.clear()
    }
}

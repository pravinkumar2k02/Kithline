package app.kithline.engine

import app.kithline.common.Bytes
import app.kithline.common.toBase64Url
import app.kithline.crypto.DeviceCrypto
import app.kithline.crypto.PeerAddress
import app.kithline.crypto.SecretStore
import app.kithline.model.Contact
import app.kithline.model.Conversation
import app.kithline.model.ConversationKind
import app.kithline.model.LocalAccount
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.SystemEvent
import app.kithline.network.KithlineApi
import kotlinx.coroutines.flow.MutableSharedFlow

/** Shared state of the engine's parts. */
class EngineContext(
    val secrets: SecretStore,
    val chats: ChatStore,
    val signer: DeviceSigner,
    val files: FileArea,
    val clock: () -> Long,
) {
    val crypto = DeviceCrypto(secrets, clock)
    val events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 256)

    @Volatile
    internal var apiOrNull: KithlineApi? = null

    /** Rebuilds the client for a saved account on first use, so that creating the engine reads nothing. */
    internal var attach: () -> Unit = {}

    val api: KithlineApi
        get() {
            if (apiOrNull == null) attach()
            return apiOrNull ?: error("not signed in")
        }

    fun account(): LocalAccount = chats.account() ?: error("not signed in")

    fun ownAddress(): PeerAddress = account().let { PeerAddress(it.accountId, it.deviceId) }

    private val deferred = ThreadLocal<MutableList<() -> Unit>?>()

    /** Ratchet state and messages change together or not at all. */
    fun <T> atomic(block: () -> T): T {
        if (deferred.get() != null) return secrets.transaction { chats.transaction(block) }
        val actions = mutableListOf<() -> Unit>()
        deferred.set(actions)
        val result = try {
            secrets.transaction { chats.transaction(block) }
        } finally {
            deferred.set(null)
        }
        actions.forEach { it() }
        return result
    }

    /**
     * Runs [action] once the current transaction has committed, or at once outside one. Anything
     * that makes another thread look at the database must go through here: before the commit that
     * thread would not see the change, and nothing would tell it to look again.
     */
    fun afterCommit(action: () -> Unit) {
        val pending = deferred.get()
        if (pending == null) action() else pending.add(action)
    }

    fun emit(event: EngineEvent) = afterCommit { events.tryEmit(event) }

    fun newId(): String = Bytes.random(16).toBase64Url()

    fun contactOrNew(accountId: String): Contact = chats.contact(accountId) ?: Contact(accountId).also(chats::saveContact)

    fun directConversation(peerId: String): Conversation = chats.conversation(peerId)
        ?: Conversation(peerId, ConversationKind.DIRECT, lastActivityAt = clock()).also(chats::saveConversation)

    /** Adds a local notice, such as a security warning, to a conversation. */
    fun notice(conversationId: String, event: SystemEvent, detail: String? = null) {
        val conversation = chats.conversation(conversationId) ?: directConversation(conversationId)
        val now = clock()
        chats.saveMessage(
            Message(
                id = newId(), conversationId = conversation.id, senderId = "", outgoing = false, sentAt = now, receivedAt = now,
                status = MessageStatus.RECEIVED, system = event, systemDetail = detail, readAt = now,
            ),
        )
        chats.saveConversation(conversation.copy(lastActivityAt = now))
    }

    /**
     * Warns about an identity key that changed under a contact. Verification does not survive a key
     * change, and nothing is sent to them until the user accepts it.
     */
    fun flagKeyChange(accountId: String) {
        val contact = contactOrNew(accountId)
        if (contact.keyChangePending) return
        chats.saveContact(contact.copy(keyChangePending = true, trust = app.kithline.model.ContactTrust.UNVERIFIED))
        notice(accountId, SystemEvent.KEY_CHANGED)
        emit(EngineEvent.KeyChanged(accountId))
    }

    fun flagNewDevice(accountId: String) {
        val contact = contactOrNew(accountId)
        chats.saveContact(contact.copy(trust = app.kithline.model.ContactTrust.UNVERIFIED))
        notice(accountId, SystemEvent.NEW_DEVICE)
    }
}

package app.kithline.testing

import app.kithline.engine.CallMedia
import app.kithline.engine.CallMediaListener
import app.kithline.engine.CallPlatform
import app.kithline.engine.ChatStore
import app.kithline.engine.DeviceSigner
import app.kithline.engine.FileArea
import app.kithline.engine.RecordingGrant
import app.kithline.model.ClientSettings
import app.kithline.model.Contact
import app.kithline.model.Conversation
import app.kithline.model.IceCandidateData
import app.kithline.model.LocalAccount
import app.kithline.model.Message
import app.kithline.model.OutboxItem
import app.kithline.model.TransferStatus
import app.kithline.protocol.IceConfig
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** In-memory application data with real transaction rollback. */
class InMemoryChatStore : ChatStore {
    private data class State(
        var account: LocalAccount? = null,
        var settings: ClientSettings = ClientSettings(),
        val contacts: LinkedHashMap<String, Contact> = LinkedHashMap(),
        val conversations: LinkedHashMap<String, Conversation> = LinkedHashMap(),
        val messages: LinkedHashMap<Pair<String, String>, Message> = LinkedHashMap(),
        val outbox: LinkedHashMap<String, OutboxItem> = LinkedHashMap(),
        val seen: HashMap<String, Long> = HashMap(),
    ) {
        fun snapshot() = State(
            account, settings, LinkedHashMap(contacts), LinkedHashMap(conversations), LinkedHashMap(messages),
            LinkedHashMap(outbox), HashMap(seen),
        )
    }

    private var state = State()
    private var depth = 0

    override fun <T> transaction(block: () -> T): T = synchronized(this) {
        val snapshot = if (depth == 0) state.snapshot() else null
        depth++
        try {
            block()
        } catch (t: Throwable) {
            if (snapshot != null) state = snapshot
            throw t
        } finally {
            depth--
        }
    }

    @Synchronized override fun account() = state.account
    @Synchronized override fun saveAccount(account: LocalAccount) { state.account = account }
    @Synchronized override fun settings() = state.settings
    @Synchronized override fun saveSettings(settings: ClientSettings) { state.settings = settings }
    @Synchronized override fun contact(accountId: String) = state.contacts[accountId]
    @Synchronized override fun saveContact(contact: Contact) { state.contacts[contact.accountId] = contact }
    @Synchronized override fun contacts() = state.contacts.values.toList()
    @Synchronized override fun conversation(id: String) = state.conversations[id]
    @Synchronized override fun saveConversation(conversation: Conversation) { state.conversations[conversation.id] = conversation }
    @Synchronized override fun deleteConversation(id: String) {
        state.conversations.remove(id)
        state.messages.keys.removeAll { it.first == id }
    }
    @Synchronized override fun conversations() = state.conversations.values.sortedByDescending { it.lastActivityAt }
    @Synchronized override fun message(conversationId: String, messageId: String) = state.messages[conversationId to messageId]
    @Synchronized override fun saveMessage(message: Message) { state.messages[message.conversationId to message.id] = message }
    @Synchronized override fun deleteMessage(conversationId: String, messageId: String) { state.messages.remove(conversationId to messageId) }
    @Synchronized override fun messages(conversationId: String) =
        state.messages.values.filter { it.conversationId == conversationId }.sortedBy { it.receivedAt }
    @Synchronized override fun unreadMessages(conversationId: String) = messages(conversationId).filter { !it.outgoing && it.readAt == 0L }
    @Synchronized override fun search(query: String, limit: Int) =
        state.messages.values.filter { it.text.contains(query, ignoreCase = true) }.sortedByDescending { it.receivedAt }.take(limit)
    @Synchronized override fun expiredMessages(now: Long) = state.messages.values.filter { it.expiresAt in 1..now }
    @Synchronized override fun activeTransfers() = state.messages.values
        .filter { it.attachment?.status == TransferStatus.QUEUED || it.attachment?.status == TransferStatus.RUNNING }
    @Synchronized override fun saveOutbox(item: OutboxItem) { state.outbox[item.id] = item }
    @Synchronized override fun outbox() = state.outbox.values.sortedBy { it.createdAt }
    @Synchronized override fun removeOutbox(id: String) { state.outbox.remove(id) }
    @Synchronized override fun markSeen(key: String, at: Long) = state.seen.putIfAbsent(key, at) == null
    @Synchronized override fun forgetSeenBefore(time: Long) { state.seen.values.removeAll { it < time } }
    @Synchronized override fun clear() { state = State() }
}

class SoftwareDeviceSigner : DeviceSigner {
    private var pair: KeyPair? = null

    override fun ensureKey() {
        if (pair == null) pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    }

    override fun publicKey(): ByteArray = pair!!.public.encoded

    override fun sign(payload: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(checkNotNull(pair) { "no key" }.private)
        update(payload)
        sign()
    }

    override fun delete() { pair = null }
}

class DirectoryFileArea(root: File) : FileArea {
    override val attachments = File(root, "attachments").apply { mkdirs() }
    override val temporary = File(root, "temporary").apply { mkdirs() }
    override val recordings = File(root, "recordings").apply { mkdirs() }
}

private fun sdp(fingerprint: String, kind: String) =
    "v=0\r\no=- $kind 2 IN IP4 127.0.0.1\r\na=fingerprint:sha-256 $fingerprint\r\n"

/** Stands in for WebRTC so that the call state machine can be driven deterministically. */
class FakeCallMedia(val listener: CallMediaListener, val video: Boolean, private val fingerprint: String) : CallMedia {
    @Volatile var key: ByteArray? = null
    @Volatile var remoteSdp: String? = null
    @Volatile var keyWasSetBeforeRemoteDescription = false
    @Volatile var closed = false
    @Volatile var restarts = 0
    val candidates = java.util.concurrent.CopyOnWriteArrayList<IceCandidateData>()
    @Volatile var microphoneEnabled = true

    override suspend fun createOffer(iceRestart: Boolean): String {
        if (iceRestart) restarts++
        listener.onCandidate(IceCandidateData("0", 0, "candidate:$fingerprint"))
        return sdp(fingerprint, "offer")
    }

    override suspend fun acceptOffer(sdp: String): String {
        keyWasSetBeforeRemoteDescription = key != null
        remoteSdp = sdp
        listener.onCandidate(IceCandidateData("0", 0, "candidate:$fingerprint"))
        return sdp(fingerprint, "answer")
    }

    override suspend fun applyAnswer(sdp: String) {
        keyWasSetBeforeRemoteDescription = key != null
        remoteSdp = sdp
    }

    override fun addCandidates(candidates: List<IceCandidateData>) { this.candidates.addAll(candidates) }
    override fun setMediaKey(key: ByteArray) { this.key = key.copyOf() }
    override fun setMicrophone(on: Boolean) { microphoneEnabled = on }
    override fun setCamera(on: Boolean) = Unit
    override fun close() { closed = true }
}

class FakeCallPlatform(private val fingerprint: String) : CallPlatform {
    @Volatile var media: FakeCallMedia? = null
    val recordings = java.util.concurrent.CopyOnWriteArrayList<RecordingGrant>()
    @Volatile var recording = false
    val announcements = java.util.concurrent.CopyOnWriteArrayList<Boolean>()

    override fun createMedia(video: Boolean, ice: IceConfig, listener: CallMediaListener) =
        FakeCallMedia(listener, video, fingerprint).also { media = it }

    override fun startRecording(grant: RecordingGrant) {
        recordings.add(grant)
        recording = true
    }

    override fun stopRecording() { recording = false }
    override fun announceRecording(started: Boolean) { announcements.add(started) }
}

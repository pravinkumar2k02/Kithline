package app.kithline.engine

import app.kithline.common.Bytes
import app.kithline.common.RelayIds
import app.kithline.common.fromBase64
import app.kithline.common.fromHex
import app.kithline.common.toBase64
import app.kithline.common.toHex
import app.kithline.crypto.CryptoException
import app.kithline.crypto.RelayBox
import app.kithline.crypto.RelaySigningKey
import app.kithline.crypto.SecretStore
import app.kithline.network.ApiFailure
import app.kithline.network.Backend
import app.kithline.network.SocketEvent
import app.kithline.network.relay.EventSigner
import app.kithline.network.relay.Nostr
import app.kithline.network.relay.NostrEvent
import app.kithline.network.relay.NostrFilter
import app.kithline.network.relay.PoolEvent
import app.kithline.network.relay.RelayPool
import app.kithline.protocol.AccountExport
import app.kithline.protocol.AccountView
import app.kithline.protocol.BlockListResponse
import app.kithline.protocol.ChallengeResponse
import app.kithline.protocol.ClientFrame
import app.kithline.protocol.DeviceIdentity
import app.kithline.protocol.DeviceInfo
import app.kithline.protocol.DeviceKeys
import app.kithline.protocol.DeviceListResponse
import app.kithline.protocol.DevicePreKeyBundle
import app.kithline.protocol.EnvelopeType
import app.kithline.protocol.IceConfig
import app.kithline.protocol.IceServer
import app.kithline.protocol.IncomingEnvelope
import app.kithline.protocol.KeyCountResponse
import app.kithline.protocol.Limits
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.LookupResponse
import app.kithline.protocol.PendingResponse
import app.kithline.protocol.PhoneStatus
import app.kithline.protocol.PreKeyBundleResponse
import app.kithline.protocol.PresenceResponse
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.Protocol
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.ReplaceIdentityRequest
import app.kithline.protocol.ReportRequest
import app.kithline.protocol.SendRequest
import app.kithline.protocol.SendResponse
import app.kithline.protocol.ServerFrame
import app.kithline.protocol.ServerInfo
import app.kithline.protocol.SessionResponse
import app.kithline.protocol.SetPhoneRequest
import app.kithline.protocol.SignedPublicKey
import app.kithline.protocol.SigningPayloads
import app.kithline.protocol.UploadKeysRequest
import app.kithline.protocol.UploadState
import java.io.InputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.Serializable

/** The value stored as the "server address" of an account that has no server. */
const val RELAY_ACCOUNT_URL = "relays:"

/**
 * Without a server, encrypted files up to this size are left on the relays in pieces, so that they
 * arrive on any network and while the recipient is away. Larger ones go only from phone to phone.
 */
const val RELAY_FILE_LIMIT = 2L * 1024 * 1024

private const val NAMESPACE = "relay"
private const val PEERS = "relayPeer"
private const val BOXES = "relayBox"
private const val SEEN = "relaySeen"
private const val SIGNING_KEY = "signingKey"
private const val BOX_KEY = "boxKey"
private const val BOX_PUBLIC_KEY = "boxPublicKey"
private const val BUNDLE = "bundle"
private const val SETTINGS = "settings"
private const val CURSOR = "cursor"
private const val PUBLISHED_AT = "publishedAt"
private const val BUNDLE_STAMP = "bundleStamp"

private const val KIND_BUNDLE = 30078
private const val KIND_MESSAGE = 4944
private const val KIND_MOMENTARY = 24944
private const val KIND_CHUNK = 4946
private const val BUNDLE_ID = "kithline/bundle/v1"
private const val MOMENTARY_TTL_SECONDS = 15L
private const val LOOKBACK_SECONDS = 3L * 24 * 60 * 60
private const val REPUBLISH_MS = 12L * 60 * 60 * 1000
private const val SEEN_RETENTION_MS = 8L * 24 * 60 * 60 * 1000
private const val PADDING = 1024
private const val MAX_RELAY_CONTENT = 120_000
private const val UPLOADS = "relayUpload"
// As base64 inside an event this stays under the 128 KiB that the stricter relays accept.
private const val CHUNK_BYTES = 48 * 1024
private const val CHUNK_LIFETIME_SECONDS = 14L * 24 * 60 * 60
private const val CHUNK_TIMEOUT_MS = 90_000L
private const val CHUNK_PATIENCE_MS = 30_000L
private const val CHUNK_ATTEMPTS = 3

/** What is wrong with settings the user typed. */
enum class RelayProblem { NO_RELAY, BAD_RELAY, BAD_CALL_RELAY }

private val CALL_RELAY = Regex("turns?:[A-Za-z0-9.\\-]+(:[0-9]{1,5})?(\\?transport=(udp|tcp))?")

@Serializable
data class RelaySettings(
    val relays: List<String> = DEFAULT_RELAYS,
    /** Optional call relay for networks that block direct connections, e.g. `turn:host:3478`. May list several. */
    val turnUrl: String = "",
    val turnUser: String = "",
    val turnPassword: String = "",
    /** The user can switch the call relay off without losing its details. */
    val turnEnabled: Boolean = true,
    /** Files too large for the relays may use the call relay too. Off unless asked for: it spends the allowance. */
    val turnForFiles: Boolean = false,
) {
    /** The call relay addresses, one entry each. */
    val callRelays: List<String> get() = turnUrl.split(' ', ',', '\n', '\r', '\t').filter { it.isNotEmpty() }

    val usesCallRelay: Boolean get() = turnEnabled && callRelays.isNotEmpty()

    val usesCallRelayForFiles: Boolean get() = turnForFiles && usesCallRelay

    companion object {
        /** Free public relays that accept events without an account. Users can change the list. */
        val DEFAULT_RELAYS = listOf("wss://relay.damus.io", "wss://nos.lol", "wss://relay.primal.net", "wss://nostr.mom")
        val STUN = listOf("stun:stun.l.google.com:19302", "stun:stun.cloudflare.com:3478")
    }
}

/** A file being left on the relays: which pieces have been accepted. */
@Serializable
private data class StoredUpload(val size: Long, val done: Set<Int> = emptySet(), val complete: Boolean = false)

/** What an account publishes so that others can start an encrypted session with it. */
@Serializable
private data class PublishedBundle(
    val v: Int = 1,
    val registrationId: Int,
    val identityKey: String,
    val boxKey: String,
    val signedPreKey: SignedPublicKey,
    val kyberPreKey: SignedPublicKey,
    val updatedAt: Long,
    val revoked: Boolean = false,
)

/** Everything about one message, readable only by its recipient. */
@Serializable
private data class SealedMessage(
    val v: Int = 1,
    val from: String,
    val box: String,
    val to: String,
    val type: Int,
    val suite: Int,
    val id: String,
    /** When it was sent, in milliseconds, to restore order. */
    val at: Long,
    val ct: String,
    val sig: String,
)

private class Incoming(val envelope: IncomingEnvelope, val at: Long)

/**
 * Reaches contacts through public Nostr relays instead of a server.
 *
 * Each account has a signing key (its address) and a box key. A message is the libsignal ciphertext,
 * signed by the sender's account key and sealed to the recipient's box key, posted under a throwaway
 * key. What a relay stores names only the recipient, a time and a size. A relay does see the IP
 * addresses that connect to it, and could use them to work out who is writing to whom.
 */
class RelayBackend(
    private val secrets: SecretStore,
    private val clock: () -> Long,
    private val displayDevice: String = "This phone",
    private val insecureHosts: Set<String> = setOf("localhost", "127.0.0.1"),
) : Backend {
    override val serverless: Boolean = true

    @Volatile
    private var pool: Pair<List<String>, RelayPool>? = null

    private fun text(namespace: String, key: String): String? = secrets.get(namespace, key)?.toString(Charsets.UTF_8)

    private fun save(namespace: String, key: String, value: String) = secrets.put(namespace, key, value.toByteArray())

    fun settings(): RelaySettings =
        text(NAMESPACE, SETTINGS)?.let { runCatching { Protocol.json.decodeFromString(RelaySettings.serializer(), it) }.getOrNull() }
            ?: RelaySettings()

    fun problem(settings: RelaySettings): RelayProblem? = when {
        settings.relays.isEmpty() -> RelayProblem.NO_RELAY
        settings.relays.any { !RelayPool.accepts(it, insecureHosts) } -> RelayProblem.BAD_RELAY
        // WebRTC refuses a TURN server without credentials, which would stop every call.
        settings.usesCallRelay &&
            (!settings.callRelays.all(CALL_RELAY::matches) || settings.turnUser.isBlank() || settings.turnPassword.isEmpty()) ->
            RelayProblem.BAD_CALL_RELAY
        else -> null
    }

    fun saveSettings(settings: RelaySettings) {
        // Relays that are new to the list need to be told this account's keys.
        if (settings.relays != settings().relays) secrets.delete(NAMESPACE, PUBLISHED_AT)
        save(NAMESPACE, SETTINGS, Protocol.json.encodeToString(RelaySettings.serializer(), settings))
    }

    @Synchronized
    private fun relays(): RelayPool {
        val urls = settings().relays
        pool?.let { if (it.first == urls) return it.second }
        pool?.second?.close()
        val created = RelayPool(urls, RelaySigningKey::verify, insecureHosts = insecureHosts)
        pool = urls to created
        return created
    }

    @Synchronized
    override fun close() {
        pool?.second?.close()
        pool = null
    }

    private fun signingKey(): RelaySigningKey {
        secrets.get(NAMESPACE, SIGNING_KEY)?.let { return RelaySigningKey(it) }
        val secret = RelaySigningKey.newSecret()
        secrets.put(NAMESPACE, SIGNING_KEY, secret)
        return RelaySigningKey(secret)
    }

    /** The box key pair as (private, public), created on first use. */
    @Synchronized
    private fun boxKeys(): Pair<ByteArray, ByteArray> {
        val private = secrets.get(NAMESPACE, BOX_KEY)
        val public = secrets.get(NAMESPACE, BOX_PUBLIC_KEY)
        if (private != null && public != null) return private to public
        val pair = RelayBox.newKeyPair()
        secrets.transaction {
            secrets.put(NAMESPACE, BOX_KEY, pair.first)
            secrets.put(NAMESPACE, BOX_PUBLIC_KEY, pair.second)
        }
        return pair
    }

    private fun boxPrivateKey(): ByteArray = boxKeys().first

    private fun boxPublicKey(): String = boxKeys().second.toBase64()

    private fun RelaySigningKey.signer() = object : EventSigner {
        override val publicKey: String = this@signer.publicKey
        override fun sign(hash: ByteArray) = this@signer.sign(hash)
    }

    override fun ownRelayKey(): String = signingKey().publicKey

    override fun relayKeyOf(accountId: String): String? = text(PEERS, accountId)

    private fun ownAccountId() = RelayIds.accountId(ownRelayKey())

    override fun remember(accountId: String, relayKey: String) {
        require(RelayIds.accountId(relayKey) == accountId) { "relay key does not match the account" }
        save(PEERS, accountId, relayKey)
    }

    private fun peerKey(accountId: String): String = text(PEERS, accountId) ?: throw ApiFailure(404, "account_unknown")

    // --- Account ---

    override suspend fun info() = ServerInfo(
        Protocol.API_VERSION, Limits.DEFAULT_MAX_ATTACHMENT_BYTES, Limits.DEFAULT_PART_BYTES, Limits.DEFAULT_MAX_GROUP_MEMBERS, 0,
    )

    override suspend fun challenge() = ChallengeResponse("local", Bytes.random(32).toBase64(), clock() + 60_000)

    private fun session() = SessionResponse(ownAccountId(), 1, "relay", Long.MAX_VALUE / 2)

    /** "Registering" is publishing the public keys; there is nobody to register with. */
    override suspend fun register(request: RegisterRequest): SessionResponse {
        publish(bundleFrom(request.keys))
        return session()
    }

    override suspend fun login(request: LoginRequest) = session()

    private fun bundleFrom(keys: DeviceKeys) = PublishedBundle(
        registrationId = keys.registrationId,
        identityKey = keys.identityKey,
        boxKey = boxPublicKey(),
        signedPreKey = keys.signedPreKey,
        // Without a server nobody can hand out one-time keys, so the signed last-resort key is used.
        kyberPreKey = keys.lastResortKyberPreKey,
        updatedAt = clock(),
    )

    private fun ownBundle(): PublishedBundle? =
        text(NAMESPACE, BUNDLE)?.let { Protocol.json.decodeFromString(PublishedBundle.serializer(), it) }

    private suspend fun publish(bundle: PublishedBundle) {
        val content = Protocol.json.encodeToString(PublishedBundle.serializer(), bundle)
        save(NAMESPACE, BUNDLE, content)
        // Relays keep one bundle per account and may keep either of two with the same second.
        val previous = secrets.get(NAMESPACE, BUNDLE_STAMP)?.let { ByteBuffer.wrap(it).long } ?: 0
        val stamp = maxOf(clock() / 1000, previous + 1)
        secrets.put(NAMESPACE, BUNDLE_STAMP, ByteBuffer.allocate(8).putLong(stamp).array())
        val event = Nostr.sign(signingKey().signer(), stamp, KIND_BUNDLE, listOf(listOf("d", BUNDLE_ID)), content)
        relays().publish(event, asSelf = true)
        secrets.put(NAMESPACE, PUBLISHED_AT, ByteBuffer.allocate(8).putLong(clock()).array())
    }

    private suspend fun fetch(relayKey: String): PublishedBundle {
        val events = relays().query(
            listOf(NostrFilter(kinds = listOf(KIND_BUNDLE), authors = listOf(relayKey), identifiers = listOf(BUNDLE_ID), limit = 1)),
        )
        val newest = events.filter { it.pubkey == relayKey && it.kind == KIND_BUNDLE && it.tag("d") == BUNDLE_ID }.maxByOrNull { it.createdAt }
            ?: throw ApiFailure(404, "account_unknown")
        val bundle = runCatching { Protocol.json.decodeFromString(PublishedBundle.serializer(), newest.content) }.getOrNull()
        if (bundle == null || bundle.v != 1 || bundle.revoked) throw ApiFailure(404, "account_unknown")
        return bundle
    }

    private suspend fun fetchFor(accountId: String): PublishedBundle =
        fetch(peerKey(accountId)).also { save(BOXES, accountId, it.boxKey) }

    override suspend fun account(accountId: String): AccountView {
        val bundle = fetchFor(accountId)
        return AccountView(accountId, false, listOf(DeviceIdentity(1, bundle.registrationId, bundle.identityKey)))
    }

    override suspend fun bundles(accountId: String, deviceId: Int?): PreKeyBundleResponse {
        if (accountId == ownAccountId()) return PreKeyBundleResponse(accountId, emptyList())
        val bundle = fetchFor(accountId)
        return PreKeyBundleResponse(
            accountId,
            listOf(DevicePreKeyBundle(1, bundle.registrationId, bundle.identityKey, bundle.signedPreKey, null, bundle.kyberPreKey)),
        )
    }

    override suspend fun uploadKeys(request: UploadKeysRequest) {
        val current = ownBundle() ?: return
        val changed = request.signedPreKey != null || request.lastResortKyberPreKey != null
        val published = secrets.get(NAMESPACE, PUBLISHED_AT)?.let { ByteBuffer.wrap(it).long } ?: 0
        // Relays may forget old events, so the bundle is posted again from time to time.
        if (!changed && clock() - published < REPUBLISH_MS) return
        publish(
            current.copy(
                signedPreKey = request.signedPreKey ?: current.signedPreKey,
                kyberPreKey = request.lastResortKyberPreKey ?: current.kyberPreKey,
                updatedAt = clock(),
            ),
        )
    }

    /** Nothing is consumed, so there is never anything to top up. */
    override suspend fun keyCount() = KeyCountResponse(Int.MAX_VALUE, Int.MAX_VALUE)

    override suspend fun replaceIdentity(request: ReplaceIdentityRequest) = publish(bundleFrom(request.keys))

    private suspend fun revoke() {
        val current = ownBundle() ?: return
        publish(current.copy(revoked = true, updatedAt = clock()))
    }

    override suspend fun removeDevice(deviceId: Int) = revoke()

    override suspend fun deleteAccount() = revoke()

    override suspend fun devices() = DeviceListResponse(listOf(DeviceInfo(1, displayDevice, "android", 0, clock(), true)))

    override suspend fun privacy() = PrivacySettings()
    override suspend fun setPrivacy(settings: PrivacySettings) = Unit
    override suspend fun phoneStatus() = PhoneStatus(set = false, verified = false, discoverable = false)
    override suspend fun presence(accountId: String) = PresenceResponse()
    override suspend fun blocks() = BlockListResponse(emptyList())
    /** Blocking is enforced on this phone: messages from a blocked account are discarded unread. */
    override suspend fun block(accountId: String) = Unit
    override suspend fun unblock(accountId: String) = Unit

    private fun unsupported(): Nothing = throw ApiFailure(501, "needs_server")

    override suspend fun export(): AccountExport = unsupported()
    override suspend fun setPhone(request: SetPhoneRequest): PhoneStatus = unsupported()
    override suspend fun lookup(e164: String): LookupResponse = unsupported()
    override suspend fun report(request: ReportRequest): Unit = unsupported()

    // --- Messages ---

    override suspend fun send(accountId: String, request: SendRequest): SendResponse {
        val now = clock()
        if (accountId == ownAccountId()) return SendResponse(now)
        val to = peerKey(accountId)
        val box = text(BOXES, accountId) ?: fetchFor(accountId).boxKey
        val me = signingKey()
        val ownBox = boxPublicKey()
        val ttl = request.ttlSeconds
        for (envelope in request.envelopes) {
            val content = envelope.content.fromBase64()
            val signed = SigningPayloads.relayEnvelope(to, me.publicKey, ownBox, envelope.type, request.suite, request.clientMessageId, content)
            val message = SealedMessage(
                from = me.publicKey, box = ownBox, to = to, type = envelope.type, suite = request.suite, id = request.clientMessageId,
                at = now, ct = envelope.content, sig = me.sign(Bytes.sha256(signed)).toBase64(),
            )
            val json = Protocol.json.encodeToString(SealedMessage.serializer(), message).toByteArray()
            // Padded to whole blocks; trailing spaces are ignored when parsing.
            val padded = json.copyOf((json.size + PADDING - 1) / PADDING * PADDING).also { it.fill(' '.code.toByte(), json.size) }
            val sealed = RelayBox.seal(box.fromBase64(), padded, to.toByteArray()).toBase64()
            if (sealed.length > MAX_RELAY_CONTENT) throw ApiFailure(413, "message_too_large")
            val momentary = ttl != null && ttl <= MOMENTARY_TTL_SECONDS
            val tags = buildList {
                add(listOf("p", to))
                if (ttl != null) add(listOf("expiration", (now / 1000 + ttl).toString()))
            }
            val throwaway = RelaySigningKey(RelaySigningKey.newSecret()).signer()
            relays().publish(Nostr.sign(throwaway, now / 1000, if (momentary) KIND_MOMENTARY else KIND_MESSAGE, tags, sealed))
        }
        return SendResponse(now)
    }

    /** Opens one relay event addressed to us; null for anything that is not a genuine message. */
    private fun read(event: NostrEvent): Incoming? {
        val me = signingKey().publicKey
        if (event.tag("p") != me || event.content.length > MAX_RELAY_CONTENT) return null
        val expires = event.tag("expiration")?.toLongOrNull()
        if (expires != null && expires * 1000 < clock()) return null
        if (secrets.get(SEEN, event.id) != null) return null
        val message = try {
            val opened = RelayBox.open(boxPrivateKey(), event.content.fromBase64(), me.toByteArray())
            Protocol.json.decodeFromString(SealedMessage.serializer(), opened.toString(Charsets.UTF_8).trimEnd())
        } catch (_: CryptoException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (message.v != 1 || message.to != me || !RelayIds.isPublicKey(message.from) || message.from == me) return null
        if (message.type != EnvelopeType.SIGNAL && message.type != EnvelopeType.PREKEY) return null
        val content = runCatching { message.ct.fromBase64() }.getOrNull() ?: return null
        val signed = SigningPayloads.relayEnvelope(me, message.from, message.box, message.type, message.suite, message.id, content)
        val signature = runCatching { message.sig.fromBase64() }.getOrNull() ?: return null
        // The signature proves the sender holds the account key the account id is derived from.
        if (!RelaySigningKey.verify(message.from, Bytes.sha256(signed), signature)) return null
        val sender = RelayIds.accountId(message.from)
        save(PEERS, sender, message.from)
        save(BOXES, sender, message.box)
        return Incoming(
            IncomingEnvelope(
                id = event.id, senderAccountId = sender, senderDeviceId = 1, type = message.type, suite = message.suite,
                content = message.ct, serverTimestamp = event.createdAt * 1000, clientMessageId = message.id,
            ),
            message.at,
        )
    }

    private fun filter(): List<NostrFilter> {
        val cursor = secrets.get(NAMESPACE, CURSOR)?.let { ByteBuffer.wrap(it).long } ?: 0
        val since = if (cursor == 0L) clock() / 1000 - LOOKBACK_SECONDS else cursor / 1000 - LOOKBACK_SECONDS
        return listOf(NostrFilter(kinds = listOf(KIND_MESSAGE, KIND_MOMENTARY), recipients = listOf(ownRelayKey()), since = since.coerceAtLeast(0)))
    }

    private fun markSeen(ids: List<String>) {
        val stamp = ByteBuffer.allocate(8).putLong(clock()).array()
        ids.forEach { secrets.put(SEEN, it, stamp) }
    }

    private fun advanceCursor(to: Long) {
        secrets.put(NAMESPACE, CURSOR, ByteBuffer.allocate(8).putLong(to).array())
        secrets.keys(SEEN).forEach { id ->
            val at = secrets.get(SEEN, id)?.let { ByteBuffer.wrap(it).long } ?: 0
            if (to - at > SEEN_RETENTION_MS) secrets.delete(SEEN, id)
        }
    }

    override fun socket(): Flow<SocketEvent> = flow {
        val started = clock()
        // Relays return stored messages newest first; they are put back in order before processing.
        var backlog: MutableList<Incoming>? = mutableListOf()
        relays().subscribe(::filter).collect { event ->
            when (event) {
                PoolEvent.Connected -> emit(
                    SocketEvent.Opened { frame ->
                        if (frame is ClientFrame.Ack) markSeen(frame.ids)
                        true
                    },
                )
                is PoolEvent.Received -> {
                    val incoming = read(event.event) ?: return@collect
                    val waiting = backlog
                    if (waiting != null) waiting.add(incoming) else emit(SocketEvent.Received(ServerFrame.Delivery(incoming.envelope)))
                }
                PoolEvent.CaughtUp -> {
                    backlog.orEmpty().sortedBy { it.at }.forEach { emit(SocketEvent.Received(ServerFrame.Delivery(it.envelope))) }
                    backlog = null
                    // Everything before this subscription has now been processed.
                    advanceCursor(started)
                    emit(SocketEvent.Received(ServerFrame.Drained))
                }
            }
        }
    }

    override suspend fun pending(): PendingResponse {
        val found = relays().query(filter()).mapNotNull(::read).sortedBy { it.at }
        return PendingResponse(found.map { it.envelope }, more = false)
    }

    override suspend fun acknowledge(ids: List<String>) = markSeen(ids)

    // --- Calls and files ---

    override val relayCarriesFiles: Boolean get() = settings().usesCallRelayForFiles

    override suspend fun iceConfig(): IceConfig {
        val settings = settings()
        val servers = mutableListOf(IceServer(RelaySettings.STUN))
        if (settings.usesCallRelay && problem(settings) != RelayProblem.BAD_CALL_RELAY) {
            servers.add(IceServer(settings.callRelays, settings.turnUser.trim(), settings.turnPassword))
        }
        return IceConfig(servers, 3600)
    }

    private fun upload(id: String): StoredUpload? =
        text(UPLOADS, id)?.let { Protocol.json.decodeFromString(StoredUpload.serializer(), it) }

    @Synchronized
    private fun changeUpload(id: String, change: (StoredUpload) -> StoredUpload) {
        upload(id)?.let { save(UPLOADS, id, Protocol.json.encodeToString(StoredUpload.serializer(), change(it))) }
    }

    private fun state(id: String, upload: StoredUpload?) = if (upload == null) {
        // Too large for the relays: the file stays on this phone and is sent directly when asked for.
        UploadState(id, 0, Limits.DEFAULT_PART_BYTES, emptyList(), true, Long.MAX_VALUE / 2)
    } else {
        UploadState(id, upload.size, CHUNK_BYTES, upload.done.sorted(), upload.complete, Long.MAX_VALUE / 2)
    }

    override suspend fun createUpload(size: Long): UploadState {
        val id = Bytes.random(24).toHex()
        if (size in 1..RELAY_FILE_LIMIT) {
            save(UPLOADS, id, Protocol.json.encodeToString(StoredUpload.serializer(), StoredUpload(size)))
        }
        return state(id, upload(id))
    }

    override suspend fun uploadState(id: String) = state(id, upload(id))

    /** The name a piece is filed under. Only someone told the file's id can work it out. */
    private fun chunkName(id: String, part: Int) = Bytes.sha256("kithline/chunk/v1/$id/$part".toByteArray()).toHex()

    override suspend fun uploadPart(id: String, part: Int, bytes: ByteArray, sha256: ByteArray) {
        if (upload(id) == null) return
        val now = clock() / 1000
        val tags = listOf(listOf("d", chunkName(id, part)), listOf("expiration", (now + CHUNK_LIFETIME_SECONDS).toString()))
        // The bytes are already encrypted with a key that travels only inside the message.
        relays().publish(Nostr.sign(RelaySigningKey(RelaySigningKey.newSecret()).signer(), now, KIND_CHUNK, tags, bytes.toBase64()))
        changeUpload(id) { it.copy(done = it.done + part) }
    }

    override suspend fun completeUpload(id: String): UploadState {
        changeUpload(id) { it.copy(complete = true) }
        return uploadState(id)
    }

    override suspend fun deleteAttachment(id: String) = secrets.delete(UPLOADS, id)

    override suspend fun fetchStored(id: String, size: Long): ByteArray? {
        if (size !in 1..RELAY_FILE_LIMIT) return null
        val count = ((size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()
        val names = (0 until count).associateBy { chunkName(id, it) }
        val pieces = HashMap<Int, ByteArray>()
        fun piece(event: NostrEvent): Pair<Int, ByteArray>? {
            val part = names[event.tag("d")] ?: return null
            val bytes = runCatching { event.content.fromBase64() }.getOrNull() ?: return null
            val expected = minOf(CHUNK_BYTES.toLong(), size - part.toLong() * CHUNK_BYTES).toInt()
            return if (event.kind == KIND_CHUNK && bytes.size == expected) part to bytes else null
        }
        for (attempt in 1..CHUNK_ATTEMPTS) {
            val missing = names.filterValues { it !in pieces }.keys.toList()
            if (missing.isEmpty()) break
            val events = relays().query(
                listOf(NostrFilter(kinds = listOf(KIND_CHUNK), identifiers = missing)),
                CHUNK_TIMEOUT_MS, CHUNK_PATIENCE_MS,
            ) { found -> found.mapNotNullTo(HashSet()) { names[it.tag("d")] }.size >= missing.size }
            val found = events.mapNotNull(::piece)
            found.forEach { (part, bytes) -> pieces.putIfAbsent(part, bytes) }
            // Nothing at all means it was never left here, or is long gone: no point asking again.
            if (found.isEmpty()) break
        }
        if (pieces.size < count) return null
        val whole = ByteArray(size.toInt())
        pieces.forEach { (part, bytes) -> bytes.copyInto(whole, part * CHUNK_BYTES) }
        return whole
    }

    override suspend fun download(id: String, offset: Long, consume: suspend (InputStream, resumed: Boolean) -> Unit): Unit = unsupported()
}

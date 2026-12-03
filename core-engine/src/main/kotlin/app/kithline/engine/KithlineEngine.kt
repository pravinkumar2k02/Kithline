package app.kithline.engine

import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.crypto.SecretStore
import app.kithline.model.Content
import app.kithline.model.LocalAccount
import app.kithline.network.ApiFailure
import app.kithline.network.Backend
import app.kithline.network.KithlineApi
import app.kithline.network.SocketClosed
import app.kithline.network.SocketEvent
import app.kithline.network.TokenSource
import app.kithline.protocol.ClientFrame
import app.kithline.protocol.ReplaceIdentityRequest
import app.kithline.protocol.ServerAddress
import app.kithline.protocol.ServerFrame
import app.kithline.protocol.SigningPayloads
import app.kithline.protocol.UploadKeysRequest
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

private const val LOW_PREKEYS = 25
private const val PREKEY_TARGET = 100
private const val SIGNED_KEY_ROTATION_MS = 7L * 24 * 60 * 60 * 1000
private const val ENGINE = "engine"
private const val PENDING_IDENTITY = "pendingIdentity"
private const val OUTBOX_SWEEP_MS = 30_000L
private const val TRANSFER_RETRY_MS = 60_000L

/** The whole client, independent of Android. The app and the tests drive this same object. */
class KithlineEngine(
    secrets: SecretStore,
    chats: ChatStore,
    signer: DeviceSigner,
    private val files: FileArea,
    clock: () -> Long = System::currentTimeMillis,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    apiFactory: (ServerAddress, TokenSource) -> Backend = { address, tokens -> KithlineApi(address, tokens) },
    /** Hosts to which unencrypted `ws://` relay connections are allowed: only this machine. */
    insecureRelayHosts: Set<String> = setOf("localhost", "127.0.0.1"),
) {
    private val ctx = EngineContext(secrets, chats, signer, files, clock)

    private val relay = RelayBackend(secrets, clock, insecureHosts = insecureRelayHosts)
    val session = AccountSession(ctx, apiFactory, { relay }) { revoked() }
    internal val delivery = Delivery(ctx)
    private var transfersReference: Transfers? = null
    val messenger: Messenger = Messenger(ctx, delivery) { transfersReference?.removeFiles(it) }
    val transfers: Transfers = Transfers(ctx, messenger, scope).also { transfersReference = it }
    val contacts = Contacts(ctx, delivery)
    val groups = Groups(ctx, delivery)
    val calls = CallController(ctx, delivery, messenger, scope)
    val groupCalls = GroupCalls(ctx, delivery, messenger, scope, calls)
    val peerFiles = PeerFiles(ctx, delivery, messenger, scope).also { transfers.peerFiles = it }
    private val inbox = Inbox(ctx, messenger, transfers, calls, groupCalls, peerFiles, groups)

    val crypto get() = ctx.crypto
    val chats get() = ctx.chats
    val api: Backend get() = ctx.api

    /** True for an account that uses public relays instead of a server. */
    val serverless: Boolean get() = account?.serverUrl == RELAY_ACCOUNT_URL

    fun relaySettings(): RelaySettings = relay.settings()

    fun relayProblem(settings: RelaySettings): RelayProblem? = relay.problem(settings)

    /** Takes effect at the next connection. */
    fun saveRelaySettings(settings: RelaySettings) {
        relay.saveSettings(settings)
        relay.close()
    }
    val events: SharedFlow<EngineEvent> = ctx.events.asSharedFlow()

    private val mutableConnected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = mutableConnected.asStateFlow()

    private val receiving = Mutex()

    init {
        ctx.attach = session::attach
        calls.elsewhere = { groupCalls.busy }
        groups.onChange = { groupId -> scope.launch { groupCalls.groupChanged(groupId) } }
    }

    val account: LocalAccount? get() = ctx.chats.account()

    suspend fun register(address: ServerAddress, displayName: String, deviceName: String): LocalAccount =
        session.register(address, displayName, deviceName)

    suspend fun registerWithoutServer(displayName: String, deviceName: String): LocalAccount =
        session.registerWithoutServer(displayName, deviceName)

    // --- Receiving and sending ---

    /** Holds the real-time connection until cancelled, reconnecting with increasing delay. */
    suspend fun run() = coroutineScope {
        launch {
            while (isActive) {
                var sent = true
                quietly { if (account != null) sent = delivery.flush() }
                if (!sent) {
                    delay(5_000)
                    continue
                }
                // Woken as soon as something is queued; the timeout is a safety net.
                withTimeoutOrNull(OUTBOX_SWEEP_MS) { delivery.wake.receive() }
            }
        }
        launch {
            while (isActive) {
                quietly { messenger.purgeExpired() }
                delay(5_000)
            }
        }
        launch {
            // Direct file transfers need the other phone online, so waiting ones are tried again.
            while (isActive) {
                delay(TRANSFER_RETRY_MS)
                quietly { if (serverless) transfers.resumePending() }
            }
        }
        var backoff = 1_000L
        while (isActive) {
            if (account == null) {
                delay(1_000)
                continue
            }
            try {
                var send: ((ClientFrame) -> Boolean)? = null
                ctx.api.socket().collect { event ->
                    when (event) {
                        is SocketEvent.Opened -> {
                            send = event.send
                            backoff = 1_000L
                            mutableConnected.value = true
                            delivery.wake.trySend(Unit)
                            launch { quietly { maintain() } }
                            transfers.resumePending()
                        }
                        is SocketEvent.Received -> when (val frame = event.frame) {
                            is ServerFrame.Delivery -> {
                                receiving.withLock { inbox.process(frame.envelope) }
                                val ids = listOf(frame.envelope.id)
                                if (send?.invoke(ClientFrame.Ack(ids)) != true) quietly { ctx.api.acknowledge(ids) }
                            }
                            is ServerFrame.KeysLow -> launch { quietly { maintain() } }
                            ServerFrame.Drained -> Unit
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: SocketClosed) {
                // Either this device was removed or a token ran out; logging in tells which.
                if (e.code == 4401) quietly { session.token(refresh = true) }
            } catch (_: IOException) {
                // Reconnect below.
            } catch (_: Exception) {
                // For example a full disk while storing. Nothing was acknowledged, so reconnecting
                // delivers it again; one failure must not take the app down.
            } finally {
                mutableConnected.value = false
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(30_000)
        }
    }

    /** One round trip for a background wake-up: fetch, process, acknowledge, send what is waiting. */
    suspend fun syncOnce() {
        if (account == null) return
        do {
            val page = ctx.api.pending()
            for (envelope in page.envelopes) {
                receiving.withLock { inbox.process(envelope) }
                ctx.api.acknowledge(listOf(envelope.id))
            }
        } while (page.more)
        delivery.flush()
        messenger.purgeExpired()
    }

    suspend fun flushOutbox(): Boolean = delivery.flush()

    /** Keeps enough one-time prekeys on the server and rotates the medium-term keys. */
    suspend fun maintain() {
        if (ctx.secrets.get(ENGINE, PENDING_IDENTITY) != null) publishIdentity()
        // Public relays may drop old events, so an account without a server re-announces itself.
        if (ctx.api.serverless) ctx.api.uploadKeys(UploadKeysRequest())
        val stock = ctx.api.keyCount()
        if (stock.oneTimePreKeys < LOW_PREKEYS || stock.oneTimeKyberPreKeys < LOW_PREKEYS) {
            ctx.api.uploadKeys(
                ctx.crypto.newOneTimeKeys(
                    (PREKEY_TARGET - stock.oneTimePreKeys).coerceAtLeast(0),
                    (PREKEY_TARGET - stock.oneTimeKyberPreKeys).coerceAtLeast(0),
                ),
            )
        }
        if (ctx.crypto.newestSignedPreKeyAgeMillis() > SIGNED_KEY_ROTATION_MS) {
            val rotated: UploadKeysRequest = ctx.crypto.rotateSignedKeys()
            ctx.api.uploadKeys(rotated)
        }
    }

    /** New identity keys for this device. Contacts will be warned that the safety number changed. */
    suspend fun resetEncryptionKeys() {
        ctx.api.keyCount() // Fail early when the server cannot be reached.
        ctx.atomic { ctx.secrets.put(ENGINE, PENDING_IDENTITY, byteArrayOf(1)) }
        publishIdentity()
    }

    private suspend fun publishIdentity() {
        val challenge = ctx.api.challenge()
        // Without a server nobody can hand out one-time keys, so none are made.
        val keys = ctx.crypto.resetIdentity(if (ctx.api.serverless) 0 else PREKEY_TARGET)
        val signature = ctx.signer.sign(SigningPayloads.replaceIdentity(challenge.nonce.fromBase64(), keys.identityKey.fromBase64()))
        ctx.api.replaceIdentity(ReplaceIdentityRequest(challenge.challengeId, signature.toBase64(), keys))
        ctx.secrets.delete(ENGINE, PENDING_IDENTITY)
        if (ctx.api.serverless) announceKeys()
    }

    /**
     * A server tells senders that their copy of a key is out of date. Without one, contacts hear it
     * from this phone: a message in a new session makes their app show the safety warning.
     */
    private fun announceKeys() = ctx.atomic {
        ctx.chats.contacts().filterNot { it.blocked }.forEach { messenger.control(it.accountId, Content.Hello) }
    }

    // --- Leaving ---

    /** Revokes this device on the server, then erases local data. Fails if the server is unreachable. */
    suspend fun logout() {
        val account = account ?: return
        try {
            ctx.api.removeDevice(account.deviceId)
        } catch (e: ApiFailure) {
            if (e.status != 401 && e.status != 404) throw e
        }
        wipe()
    }

    suspend fun deleteAccount() {
        ctx.api.deleteAccount()
        wipe()
    }

    /** Erases keys first, which makes any ciphertext left on the storage unreadable. */
    fun wipe() {
        session.detach()
        ctx.signer.delete()
        ctx.secrets.clear()
        ctx.chats.clear()
        listOf(files.attachments, files.temporary, files.recordings).forEach { directory ->
            directory.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun revoked() {
        wipe()
        ctx.events.tryEmit(EngineEvent.Revoked)
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best effort; retried on the next connection.
        }
    }
}

package app.kithline.engine

import app.kithline.common.toBase64
import app.kithline.crypto.CryptoException
import app.kithline.crypto.PeerAddress
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.OutboxItem
import app.kithline.model.Plaintext
import app.kithline.network.ApiFailure
import app.kithline.network.CertificateMismatch
import app.kithline.network.MismatchFailure
import app.kithline.network.NetworkFailure
import app.kithline.protocol.OutgoingEnvelope
import app.kithline.protocol.Protocol
import app.kithline.protocol.SendRequest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_ATTEMPTS = 5

fun encodePlaintext(plaintext: Plaintext): ByteArray =
    Protocol.json.encodeToString(Plaintext.serializer(), plaintext).toByteArray()

/** Encrypts for every device of a recipient and keeps the device list in step with the server. */
class Delivery(private val ctx: EngineContext) {
    private val recipientLocks = ConcurrentHashMap<String, Mutex>()
    private val flushLock = Mutex()

    /** Signalled whenever something new is waiting to be sent. */
    val wake = Channel<Unit>(Channel.CONFLATED)

    fun enqueue(item: OutboxItem) {
        ctx.chats.saveOutbox(item)
        ctx.afterCommit { wake.trySend(Unit) }
    }

    /** Sends one plaintext now. Throws if it cannot be delivered to the server. */
    suspend fun deliver(recipient: String, plaintext: Plaintext, urgent: Boolean, ttlSeconds: Long?, clientMessageId: String): Long =
        recipientLocks.getOrPut(recipient) { Mutex() }.withLock {
            val own = ctx.account()
            val toSelf = recipient == own.accountId
            val bytes = encodePlaintext(plaintext)
            if (!toSelf && ctx.crypto.sessionDevices(recipient).isEmpty()) establish(recipient, null)
            repeat(MAX_ATTEMPTS) {
                if (ctx.crypto.hasPendingIdentityChange(recipient)) {
                    ctx.atomic { ctx.flagKeyChange(recipient) }
                    throw CryptoException.UntrustedIdentity(PeerAddress(recipient, 0), null)
                }
                val envelopes = ctx.crypto.sessionDevices(recipient)
                    .filterNot { toSelf && it == own.deviceId }
                    .map { deviceId ->
                        val encrypted = ctx.crypto.encrypt(PeerAddress(recipient, deviceId), bytes)
                        OutgoingEnvelope(deviceId, encrypted.registrationId, encrypted.type, encrypted.body.toBase64())
                    }
                try {
                    val request = SendRequest(clientMessageId, Protocol.SUITE_PQXDH_TRIPLE_RATCHET, urgent, ttlSeconds, envelopes)
                    return@withLock ctx.api.send(recipient, request).serverTimestamp
                } catch (e: MismatchFailure) {
                    e.mismatch.extra.forEach { ctx.crypto.forgetDevice(PeerAddress(recipient, it)) }
                    e.mismatch.stale.forEach { ctx.crypto.deleteSession(PeerAddress(recipient, it)) }
                    val known = ctx.crypto.knownDevices(recipient)
                    val added = e.mismatch.missing.filterNot { it in known }
                    (e.mismatch.missing + e.mismatch.stale).forEach { establish(recipient, it) }
                    if (!toSelf && added.isNotEmpty() && known.isNotEmpty()) ctx.atomic { ctx.flagNewDevice(recipient) }
                }
            }
            throw ApiFailure(409, "device_list_unstable")
        }

    private suspend fun establish(accountId: String, deviceId: Int?) {
        val response = ctx.api.bundles(accountId, deviceId)
        for (bundle in response.devices) {
            try {
                ctx.crypto.processBundle(accountId, bundle)
            } catch (e: CryptoException.UntrustedIdentity) {
                ctx.atomic { ctx.flagKeyChange(accountId) }
                throw e
            }
        }
    }

    /**
     * Sends everything waiting, in order for each recipient. Returns false if the network failed and
     * the rest should be retried later.
     */
    suspend fun flush(): Boolean = flushLock.withLock {
        val held = HashSet<String>()
        for (item in ctx.chats.outbox()) {
            if (item.recipientId in held) continue
            if (item.blockedOnKeyChange) {
                held.add(item.recipientId)
                continue
            }
            try {
                val sentAt = deliver(item.recipientId, item.plaintext, item.urgent, item.ttlSeconds, item.id)
                ctx.atomic {
                    ctx.chats.removeOutbox(item.id)
                    item.messageId?.let { markSent(item, it, sentAt) }
                }
            } catch (_: NetworkFailure) {
                return@withLock false
            } catch (_: CertificateMismatch) {
                return@withLock false
            } catch (_: CryptoException.UntrustedIdentity) {
                ctx.chats.saveOutbox(item.copy(blockedOnKeyChange = true))
                held.add(item.recipientId)
            } catch (e: ApiFailure) {
                // A lapsed token, throttling or a server fault passes; the message is not at fault.
                if (e.status == 401 || e.status == 429 || e.status >= 500) return@withLock false
                fail(item)
            } catch (_: CryptoException) {
                fail(item)
            }
        }
        true
    }

    private fun markSent(item: OutboxItem, messageId: String, sentAt: Long) {
        val conversationId = item.recipientId
        val message: Message = ctx.chats.message(conversationId, messageId) ?: return
        if (message.status != MessageStatus.SENDING && message.status != MessageStatus.FAILED) return
        val expiresAt = if (message.expiresInSeconds > 0) sentAt + message.expiresInSeconds * 1000 else 0
        ctx.chats.saveMessage(message.copy(status = MessageStatus.SENT, expiresAt = expiresAt))
    }

    private fun fail(item: OutboxItem) = ctx.atomic {
        ctx.chats.removeOutbox(item.id)
        val messageId = item.messageId ?: return@atomic
        val message = ctx.chats.message(item.recipientId, messageId) ?: return@atomic
        if (message.status == MessageStatus.SENDING) ctx.chats.saveMessage(message.copy(status = MessageStatus.FAILED))
    }

    /** After the user accepts a new key, releases what was held for it. */
    fun release(recipient: String) {
        ctx.chats.outbox().filter { it.recipientId == recipient && it.blockedOnKeyChange }
            .forEach { ctx.chats.saveOutbox(it.copy(blockedOnKeyChange = false)) }
        wake.trySend(Unit)
    }
}

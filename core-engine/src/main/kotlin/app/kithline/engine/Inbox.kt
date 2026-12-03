package app.kithline.engine

import app.kithline.common.fromBase64
import app.kithline.crypto.CryptoException
import app.kithline.crypto.PeerAddress
import app.kithline.model.AttachmentState
import app.kithline.model.Content
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.Plaintext
import app.kithline.model.ReceiptKind
import app.kithline.model.SystemEvent
import app.kithline.protocol.IncomingEnvelope
import app.kithline.protocol.Protocol
import kotlinx.coroutines.CancellationException

private const val SEEN_RETENTION_MS = 45L * 24 * 60 * 60 * 1000
private val MESSAGE_ID = Regex("[A-Za-z0-9_-]{8,64}")

/** Strips path separators and control characters from names chosen by someone else. */
fun safeFileName(name: String): String =
    name.map { if (it.isISOControl() || it in "/\\:*?\"<>|") '_' else it }.joinToString("").trim().trimStart('.').takeLast(120)
        .ifEmpty { "file" }

private fun safeDisplayName(name: String): String =
    name.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(64)

/** Decrypts, authenticates and applies what other devices send. */
class Inbox(
    private val ctx: EngineContext,
    private val messenger: Messenger,
    private val transfers: Transfers,
    private val calls: CallController,
    private val groupCalls: GroupCalls,
    private val peerFiles: PeerFiles,
    private val groups: Groups,
) {
    /** Returns once the envelope is dealt with and may be acknowledged. Never throws for bad input. */
    suspend fun process(envelope: IncomingEnvelope) {
        val sender = PeerAddress(envelope.senderAccountId, envelope.senderDeviceId)
        val own = ctx.account()
        val fromSelf = sender.accountId == own.accountId
        if (fromSelf && sender.deviceId == own.deviceId) return
        if (ctx.chats.contact(sender.accountId)?.blocked == true) return
        if (envelope.suite < Protocol.MIN_SUITE) {
            ctx.atomic { ctx.notice(sender.accountId, SystemEvent.DECRYPTION_FAILED, "downgrade") }
            return
        }

        val effects = mutableListOf<suspend () -> Unit>()
        try {
            val body = try {
                envelope.content.fromBase64()
            } catch (e: IllegalArgumentException) {
                throw CryptoException.Invalid("encoding", e)
            }
            ctx.atomic {
                val devicesBefore = ctx.crypto.knownDevices(sender.accountId)
                val changeBefore = ctx.crypto.hasPendingIdentityChange(sender.accountId)
                val plaintext = parse(ctx.crypto.decrypt(sender, envelope.type, body))
                authenticateRouting(plaintext, sender, own.accountId)
                if (!ctx.chats.markSeen("$sender/${plaintext.id}", ctx.clock())) return@atomic
                if (!fromSelf) {
                    if (!changeBefore && ctx.crypto.hasPendingIdentityChange(sender.accountId)) {
                        ctx.flagKeyChange(sender.accountId)
                    } else if (devicesBefore.isNotEmpty() && sender.deviceId !in devicesBefore) {
                        ctx.flagNewDevice(sender.accountId)
                    }
                }
                if (fromSelf) {
                    applyOwn(plaintext)
                } else {
                    apply(plaintext, sender, effects)
                    // Their phone is evidently on: downloads waiting for it can continue.
                    if (ctx.api.serverless && plaintext.content !is Content.FileLink) effects.add { transfers.resumeFrom(sender.accountId) }
                }
            }
        } catch (_: CryptoException.Replay) {
            // Already handled once.
        } catch (_: IllegalArgumentException) {
            // Content that authenticates but makes no sense. Dropping it keeps the queue moving.
            if (!fromSelf) ctx.atomic { ctx.notice(sender.accountId, SystemEvent.DECRYPTION_FAILED, "content") }
        } catch (e: CryptoException) {
            if (!fromSelf) {
                ctx.atomic {
                    ctx.notice(sender.accountId, SystemEvent.DECRYPTION_FAILED, e.javaClass.simpleName)
                    // With no usable session, the next message we send starts a fresh one.
                    if (e is CryptoException.NoSession) ctx.crypto.deleteSession(sender)
                }
            }
        }
        for (effect in effects) {
            try {
                effect()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Follow-up work (receipts, thumbnails, call replies) is retried by its own means.
            }
        }
        ctx.chats.forgetSeenBefore(ctx.clock() - SEEN_RETENTION_MS)
    }

    private fun parse(bytes: ByteArray): Plaintext = try {
        Protocol.json.decodeFromString(Plaintext.serializer(), bytes.toString(Charsets.UTF_8))
    } catch (e: IllegalArgumentException) {
        throw CryptoException.Invalid("unreadable content", e)
    }

    /** The server chooses the routing fields; the sender's authenticated copy must agree. */
    private fun authenticateRouting(plaintext: Plaintext, sender: PeerAddress, ownAccount: String) {
        if (plaintext.v != Protocol.PLAINTEXT_VERSION) throw CryptoException.Downgrade("content version ${plaintext.v}")
        if (plaintext.from != sender.accountId || plaintext.fromDevice != sender.deviceId) {
            throw CryptoException.Invalid("sender mismatch")
        }
        if (plaintext.to != ownAccount && sender.accountId != ownAccount) throw CryptoException.Invalid("recipient mismatch")
        if (!MESSAGE_ID.matches(plaintext.id)) throw CryptoException.Invalid("message id")
    }

    private fun apply(plaintext: Plaintext, sender: PeerAddress, effects: MutableList<suspend () -> Unit>) {
        val peer = sender.accountId
        val contact = ctx.contactOrNew(peer)
        val name = plaintext.profileName?.let(::safeDisplayName)?.takeIf { it.isNotEmpty() }
        if (name != null && name != contact.profileName) ctx.chats.saveContact(contact.copy(profileName = name))

        when (val content = plaintext.content) {
            is Content.GroupUpdate -> {
                groups.onUpdate(peer, content)
                // Messages that overtook the news of the group can be shown now.
                groups.release(content.groupId).forEach { (from, held) -> apply(held, from, effects) }
                return
            }
            is Content.GroupLeave -> {
                groups.onLeave(peer, content.groupId)
                return
            }
            is Content.GroupCall -> {
                // Never held for later: a call that cannot be placed now is over by then.
                plaintext.group?.let { group -> effects.add { groupCalls.onSignal(sender, group, content) } }
                return
            }
            else -> Unit
        }
        if (!groups.admit(sender, plaintext)) return
        val group = plaintext.group
        val conversationId = group ?: peer

        when (val content = plaintext.content) {
            is Content.Text -> receive(plaintext, conversationId, peer, content.copy(text = content.text.take(MAX_TEXT_LENGTH)), effects)
            is Content.File -> {
                val pointer = content.attachment.copy(
                    fileName = safeFileName(content.attachment.fileName),
                    preview = content.attachment.preview?.let { it.copy(fileName = safeFileName(it.fileName), preview = null) },
                )
                receive(plaintext, conversationId, peer, content.copy(attachment = pointer, caption = content.caption.take(MAX_TEXT_LENGTH)), effects)
            }
            is Content.Reaction -> target(conversationId, content.targetId)?.let { message ->
                val reactions = if (content.remove) message.reactions - peer else message.reactions + (peer to content.emoji.take(16))
                ctx.chats.saveMessage(message.copy(reactions = reactions))
            }
            is Content.Edit -> target(conversationId, content.targetId)?.let { message ->
                // Only the author may edit, and only text.
                val body = message.content as? Content.Text
                if (message.senderId == peer && !message.outgoing && body != null) {
                    ctx.chats.saveMessage(
                        message.copy(
                            content = body.copy(text = content.text.take(MAX_TEXT_LENGTH)),
                            editHistory = (message.editHistory + body.text).takeLast(20),
                        ),
                    )
                }
            }
            is Content.Delete -> target(conversationId, content.targetId)?.let { message ->
                if (message.senderId == peer && !message.outgoing) {
                    transfers.removeFiles(message)
                    ctx.chats.saveMessage(message.erased())
                }
            }
            is Content.Receipt -> if (group != null) {
                groups.onReceipt(group, peer, content)
            } else {
                content.ids.take(500).forEach { applyReceipt(peer, it, content.kind) }
            }
            is Content.Typing -> if (group == null) ctx.emit(EngineEvent.Typing(peer, peer, content.active))
            is Content.TimerChange -> {
                val conversation = ctx.conversationFor(conversationId)
                val seconds = content.seconds.coerceIn(0, 366L * 86_400)
                if (conversation.disappearingSeconds != seconds) {
                    ctx.chats.saveConversation(conversation.copy(disappearingSeconds = seconds))
                    ctx.notice(conversationId, SystemEvent.TIMER_CHANGED, seconds.toString())
                }
            }
            is Content.Call -> if (group == null) effects.add { calls.onSignal(sender, content.signal) }
            is Content.FileLink -> effects.add { peerFiles.onSignal(sender, content.signal) }
            // Not accepted from other accounts. Group changes were handled above.
            is Content.SyncSent, is Content.SyncRead, is Content.GroupUpdate, is Content.GroupLeave, is Content.GroupCall -> Unit
            // Its effect, a changed key, was noticed while decrypting.
            Content.Hello -> Unit
        }
    }

    private fun target(conversationId: String, messageId: String): Message? =
        ctx.chats.message(conversationId, messageId)?.takeUnless { it.deleted || it.system != null }

    private fun receive(plaintext: Plaintext, conversationId: String, peer: String, content: Content, effects: MutableList<suspend () -> Unit>) {
        if (ctx.chats.message(conversationId, plaintext.id) != null) return
        val conversation = ctx.conversationFor(conversationId)
        val now = ctx.clock()
        val expiresIn = (plaintext.expiresIn ?: 0).coerceIn(0, 366L * 86_400)
        val attachment = (content as? Content.File)?.let { AttachmentState(total = it.attachment.cipherSize) }
        ctx.chats.saveMessage(
            Message(
                id = plaintext.id, conversationId = conversationId, senderId = peer, outgoing = false,
                sentAt = minOf(plaintext.sentAt, now), receivedAt = now, status = MessageStatus.RECEIVED, content = content,
                expiresInSeconds = expiresIn, attachment = attachment,
            ),
        )
        ctx.chats.saveConversation(
            conversation.copy(
                unread = conversation.unread + 1,
                lastPreview = previewOf(content),
                lastActivityAt = now,
                disappearingSeconds = expiresIn,
                archived = conversation.archived && conversation.muted,
            ),
        )
        messenger.answer(conversationId, peer, Content.Receipt(ReceiptKind.DELIVERED, listOf(plaintext.id)))
        ctx.emit(EngineEvent.MessageArrived(conversationId, plaintext.id))
        if (content is Content.File) effects.add { transfers.autoDownload(conversationId, plaintext.id) }
    }

    private fun applyReceipt(peer: String, messageId: String, kind: ReceiptKind) {
        val message = ctx.chats.message(peer, messageId) ?: return
        if (!message.outgoing) return
        val status = if (kind == ReceiptKind.DELIVERED) MessageStatus.DELIVERED else MessageStatus.READ
        var updated = ctx.advanced(message, status)
        if (kind == ReceiptKind.VIEWED) updated = updated.copy(viewed = true)
        if (updated != message) ctx.chats.saveMessage(updated)
    }

    /** Messages from this account's other devices. */
    private fun applyOwn(plaintext: Plaintext) {
        when (val content = plaintext.content) {
            is Content.SyncRead -> content.ids.forEach { id ->
                ctx.chats.message(content.conversationId, id)?.let { ctx.chats.saveMessage(it.copy(readAt = ctx.clock())) }
            }
            else -> Unit
        }
    }
}

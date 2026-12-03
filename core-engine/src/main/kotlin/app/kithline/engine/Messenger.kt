package app.kithline.engine

import app.kithline.model.Content
import app.kithline.model.ConversationKind
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.OutboxItem
import app.kithline.model.Plaintext
import app.kithline.model.ReceiptKind
import app.kithline.model.ReplyRef
import app.kithline.model.SystemEvent
import app.kithline.protocol.Protocol

const val MAX_TEXT_LENGTH = 16_000
const val EDIT_WINDOW_MS = 24L * 60 * 60 * 1000
private const val TYPING_TTL_SECONDS = 10L

/** Short, content-derived text for the conversation list. Stored only in the encrypted database. */
fun previewOf(content: Content?): String = when (content) {
    is Content.Text -> content.text.take(120)
    is Content.File -> if (content.viewOnce) "①" else content.caption.ifBlank { content.attachment.fileName }.take(120)
    else -> ""
}

/** Everything the user does in a conversation. */
class Messenger(private val ctx: EngineContext, private val delivery: Delivery, private val removeFiles: (Message) -> Unit) {

    internal fun plaintext(to: String, content: Content, id: String, expiresIn: Long? = null, group: String? = null): Plaintext {
        val account = ctx.account()
        return Plaintext(
            v = Protocol.PLAINTEXT_VERSION, id = id, from = account.accountId, fromDevice = account.deviceId, to = to,
            sentAt = ctx.clock(), content = content, profileName = account.displayName, expiresIn = expiresIn, group = group,
        )
    }

    /** The other members of a group, or the peer of a one-to-one conversation. */
    private fun recipients(conversationId: String): List<String> {
        val group = ctx.group(conversationId) ?: return listOf(conversationId)
        if (group.left) return emptyList()
        val me = ctx.account().accountId
        return group.members.map { it.accountId }.filterNot { it == me }
    }

    private fun queueControl(recipient: String, content: Content, group: String?, urgent: Boolean) {
        val id = ctx.newId()
        delivery.enqueue(
            OutboxItem(id, recipient, group != null, plaintext(recipient, content, id, group = group), urgent, null, ctx.clock(), null),
        )
    }

    /** Queues a control message that has no row of its own, for everyone in the conversation. */
    internal fun control(conversationId: String, content: Content, urgent: Boolean = false) {
        val group = ctx.group(conversationId)?.id
        recipients(conversationId).forEach { queueControl(it, content, group, urgent) }
    }

    /** A control message only [author] of something in the conversation needs, such as a receipt. */
    internal fun answer(conversationId: String, author: String, content: Content) {
        val group = ctx.group(conversationId)?.id
        if (author in recipients(conversationId)) queueControl(author, content, group, urgent = false)
    }

    /** Creates the local row for a new outgoing message, without sending it yet. */
    internal fun draftOutgoing(conversationId: String, content: Content, id: String = ctx.newId()): Message {
        check(ctx.group(conversationId)?.left != true) { "not a member of this group" }
        val conversation = ctx.directConversation(conversationId)
        val now = ctx.clock()
        val message = Message(
            id = id, conversationId = conversationId, senderId = ctx.account().accountId, outgoing = true, sentAt = now,
            receivedAt = now, status = MessageStatus.SENDING, content = content,
            expiresInSeconds = conversation.disappearingSeconds, readAt = now,
        )
        ctx.chats.saveMessage(message)
        ctx.chats.saveConversation(
            conversation.copy(lastActivityAt = now, lastPreview = previewOf(content), draft = "", archived = false),
        )
        return message
    }

    /** Queues a drafted message for sending. */
    internal fun dispatch(message: Message) {
        val content = message.content ?: return
        val expiresIn = message.expiresInSeconds.takeIf { it > 0 }
        val group = ctx.group(message.conversationId)?.id
        val recipients = recipients(message.conversationId)
        // Alone in a group, there is nobody to wait for.
        if (recipients.isEmpty()) ctx.chats.saveMessage(message.copy(status = MessageStatus.SENT))
        for (recipient in recipients) {
            // One queue entry for each member, all of them carrying the same message.
            val entry = if (group == null) message.id else "${message.id}_$recipient"
            delivery.enqueue(
                OutboxItem(
                    entry, recipient, group != null, plaintext(recipient, content, message.id, expiresIn, group),
                    urgent = true, ttlSeconds = null, createdAt = ctx.clock(), messageId = message.id,
                ),
            )
        }
    }

    /** Takes whatever has not left yet out of the queue; true if some of it never left at all. */
    private fun unqueue(conversationId: String, messageId: String): Boolean {
        val waiting = ctx.chats.outbox().filter { it.messageId == messageId && (it.plaintext.group ?: it.recipientId) == conversationId }
        waiting.forEach { ctx.chats.removeOutbox(it.id) }
        return waiting.isNotEmpty() && !delivery.reachedSomeone(messageId)
    }

    fun replyReference(conversationId: String, messageId: String): ReplyRef? {
        val target = ctx.chats.message(conversationId, messageId) ?: return null
        if (target.deleted || target.system != null) return null
        return ReplyRef(target.id, target.senderId, previewOf(target.content).take(80))
    }

    fun sendText(conversationId: String, text: String, replyToId: String? = null, forwarded: Boolean = false): Message {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= MAX_TEXT_LENGTH) { "bad message length" }
        return ctx.atomic {
            val content = Content.Text(trimmed, replyToId?.let { replyReference(conversationId, it) }, forwarded)
            draftOutgoing(conversationId, content).also(::dispatch)
        }
    }

    /** Sends a failed message again. */
    fun retry(conversationId: String, messageId: String) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        if (!message.outgoing || message.status != MessageStatus.FAILED) return@atomic
        val pending = message.copy(status = MessageStatus.SENDING)
        ctx.chats.saveMessage(pending)
        dispatch(pending)
    }

    /** A null [emoji] removes this user's reaction. */
    fun react(conversationId: String, messageId: String, emoji: String?) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        if (message.deleted || message.system != null) return@atomic
        val me = ctx.account().accountId
        val reactions = if (emoji == null) message.reactions - me else message.reactions + (me to emoji.take(16))
        ctx.chats.saveMessage(message.copy(reactions = reactions))
        control(conversationId, Content.Reaction(messageId, emoji?.take(16) ?: "", remove = emoji == null))
    }

    fun canEdit(message: Message): Boolean = message.outgoing && !message.deleted && message.content is Content.Text &&
        ctx.clock() - message.sentAt < EDIT_WINDOW_MS

    /** Edits are visible: the earlier text is kept and the message is marked edited on both sides. */
    fun edit(conversationId: String, messageId: String, newText: String) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        val body = message.content as? Content.Text ?: return@atomic
        val text = newText.trim()
        if (!canEdit(message) || text.isEmpty() || text == body.text || text.length > MAX_TEXT_LENGTH) return@atomic
        ctx.chats.saveMessage(message.copy(content = body.copy(text = text), editHistory = message.editHistory + body.text))
        control(conversationId, Content.Edit(messageId, text))
    }

    fun deleteForEveryone(conversationId: String, messageId: String) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        if (!message.outgoing || message.system != null) return@atomic
        removeFiles(message)
        ctx.chats.saveMessage(message.erased())
        // If it never left, taking it out of the queue is enough.
        if (!unqueue(conversationId, messageId)) control(conversationId, Content.Delete(messageId))
    }

    fun deleteForMe(conversationId: String, messageId: String) = ctx.atomic {
        val message = ctx.chats.message(conversationId, messageId) ?: return@atomic
        removeFiles(message)
        unqueue(conversationId, messageId)
        ctx.chats.deleteMessage(conversationId, messageId)
    }

    fun forwardText(source: Message, targets: List<String>) {
        val text = (source.content as? Content.Text)?.text ?: return
        targets.forEach { sendText(it, text, forwarded = true) }
    }

    fun setDisappearingTimer(conversationId: String, seconds: Long) = ctx.atomic {
        require(seconds >= 0)
        val conversation = ctx.directConversation(conversationId)
        if (conversation.disappearingSeconds == seconds) return@atomic
        ctx.chats.saveConversation(conversation.copy(disappearingSeconds = seconds))
        ctx.notice(conversationId, SystemEvent.TIMER_CHANGED, seconds.toString())
        control(conversationId, Content.TimerChange(seconds))
    }

    /** Clears the unread count, starts disappearing timers and, if enabled, sends read receipts. */
    fun markRead(conversationId: String) = ctx.atomic {
        val conversation = ctx.chats.conversation(conversationId) ?: return@atomic
        val unread = ctx.chats.unreadMessages(conversationId)
        if (unread.isEmpty() && conversation.unread == 0) return@atomic
        val now = ctx.clock()
        unread.forEach {
            val expiresAt = if (it.expiresInSeconds > 0) now + it.expiresInSeconds * 1000 else 0
            ctx.chats.saveMessage(it.copy(readAt = now, expiresAt = expiresAt))
        }
        ctx.chats.saveConversation(conversation.copy(unread = 0))
        if (!ctx.chats.settings().readReceipts) return@atomic
        // In a group each author hears only about their own messages.
        unread.filter { it.system == null }.groupBy { it.senderId }.forEach { (author, messages) ->
            messages.map { it.id }.chunked(100).forEach { answer(conversationId, author, Content.Receipt(ReceiptKind.READ, it)) }
        }
    }

    /** Typing notices are best effort and never queued. */
    suspend fun sendTyping(conversationId: String, active: Boolean) {
        // Not sent in groups: it would cost a message to every member at every pause.
        if (!ctx.chats.settings().typingIndicators || ctx.group(conversationId) != null) return
        // Never start a session, and so consume the peer's one-time keys, just to say "typing".
        if (ctx.crypto.sessionDevices(conversationId).isEmpty()) return
        val id = ctx.newId()
        runCatching {
            delivery.deliver(conversationId, plaintext(conversationId, Content.Typing(active), id), false, TYPING_TTL_SECONDS, id)
        }
    }

    fun purgeExpired() = ctx.atomic {
        val now = ctx.clock()
        for (message in ctx.chats.expiredMessages(now)) {
            removeFiles(message)
            unqueue(message.conversationId, message.id)
            ctx.chats.deleteMessage(message.conversationId, message.id)
            ctx.chats.conversation(message.conversationId)?.let { conversation ->
                val last = ctx.chats.messages(conversation.id).lastOrNull { it.system == null }
                ctx.chats.saveConversation(conversation.copy(lastPreview = previewOf(last?.content)))
            }
        }
    }
}

/** A message deleted for everyone keeps its place but none of its content. */
fun Message.erased(): Message = copy(
    content = null, deleted = true, reactions = emptyMap(), editHistory = emptyList(), attachment = null, starred = false,
)

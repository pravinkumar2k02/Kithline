package app.kithline.engine

import app.kithline.common.RelayIds
import app.kithline.crypto.PeerAddress
import app.kithline.model.Content
import app.kithline.model.Conversation
import app.kithline.model.ConversationKind
import app.kithline.model.Group
import app.kithline.model.GroupRosterEntry
import app.kithline.model.Message
import app.kithline.model.MessageStatus
import app.kithline.model.Plaintext
import app.kithline.model.ReceiptKind
import app.kithline.model.SystemEvent
import app.kithline.protocol.Protocol
import kotlinx.serialization.Serializable

/** Every message is encrypted once per member, so groups are kept small. */
const val MAX_GROUP_MEMBERS = 32
const val MAX_GROUP_NAME = 64

private val GROUP_ID = Regex("[A-Za-z0-9_-]{16,40}")
private const val HELD = "groupHeld"
private const val RECEIPTS = "groupReceipt"
private const val MAX_HELD = 200
private const val HELD_RETENTION_MS = 7L * 24 * 60 * 60 * 1000

/** A group message that arrived before this device knew its sender belonged to the group. */
@Serializable
internal data class HeldMessage(val device: Int, val at: Long, val plaintext: Plaintext)

@Serializable
private data class MemberReceipts(val delivered: Set<String> = emptySet(), val read: Set<String> = emptySet())

fun cleanGroupName(name: String): String =
    name.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }.trim().take(MAX_GROUP_NAME)

/**
 * Groups without anyone in charge of them but their admins.
 *
 * Messages travel over the one-to-one sessions, one copy per member, so they keep the forward and
 * post-compromise security of those sessions and a removed member simply stops receiving. The list
 * of members is sent inside the same encryption; a device accepts a new list only from someone who
 * is an admin in the list it already has. Servers and relays are never told that a group exists.
 */
class Groups(private val ctx: EngineContext, private val delivery: Delivery) {

    /** Told once a change to a group's members has been stored. */
    internal var onChange: (groupId: String) -> Unit = {}

    private fun save(group: Group) {
        ctx.saveGroup(group)
        ctx.afterCommit { onChange(group.id) }
    }

    fun get(groupId: String): Group? = ctx.group(groupId)

    fun all(): List<Group> = ctx.groups()

    private fun me() = ctx.account().accountId

    // --- What the user does ---

    /** Creates a group with the user as admin and invites [memberIds]. */
    fun create(name: String, memberIds: List<String>): Conversation {
        val title = cleanGroupName(name)
        require(title.isNotEmpty()) { "a group needs a name" }
        val others = memberIds.distinct().filterNot { it == me() }
        require(others.isNotEmpty() && others.size < MAX_GROUP_MEMBERS) { "a group needs 2 to $MAX_GROUP_MEMBERS members" }
        return ctx.atomic {
            val id = ctx.newId()
            val own = GroupRosterEntry(me(), admin = true, relayKey = ctx.api.ownRelayKey(), name = ctx.account().displayName)
            val group = Group(id, title, listOf(own) + others.map { entry(it, since = 1) }, revision = 1, author = me())
            store(group)
            ctx.notice(id, SystemEvent.GROUP_CHANGED, "created")
            announce(group, group.members.map { it.accountId })
            checkNotNull(ctx.chats.conversation(id))
        }
    }

    fun rename(groupId: String, name: String) {
        val title = cleanGroupName(name)
        require(title.isNotEmpty()) { "a group needs a name" }
        change(groupId) { group, _ -> if (group.name == title) null else group.copy(name = title) to listOf("renamed|$title") }
    }

    fun add(groupId: String, accountIds: List<String>) = change(groupId) { group, next ->
        val added = accountIds.distinct().filter { group.member(it) == null }
        require(group.members.size + added.size <= MAX_GROUP_MEMBERS) { "the group is full" }
        if (added.isEmpty()) {
            null
        } else {
            group.copy(members = group.members + added.map { entry(it, since = next) }) to added.map { "added|$it" }
        }
    }

    fun remove(groupId: String, accountId: String) = change(groupId) { group, next ->
        require(accountId != me()) { "leave the group instead" }
        if (group.member(accountId) == null) {
            null
        } else {
            group.copy(
                members = group.members.filterNot { it.accountId == accountId },
                departed = group.departed + (accountId to next - 1),
            ) to listOf("removed|$accountId")
        }
    }

    fun setAdmin(groupId: String, accountId: String, admin: Boolean) = change(groupId) { group, _ ->
        val member = group.member(accountId) ?: return@change null
        if (member.admin == admin) return@change null
        val members = group.members.map { if (it.accountId == accountId) it.copy(admin = admin) else it }
        require(members.any { it.admin }) { "a group needs an admin" }
        group.copy(members = members) to listOf((if (admin) "admin|" else "notAdmin|") + accountId)
    }

    fun leave(groupId: String) {
        ctx.atomic {
            val group = ctx.group(groupId) ?: return@atomic
            if (group.left) return@atomic
            val others = group.members.map { it.accountId }.filterNot { it == me() }
            dropQueuedFor(group.id, emptySet())
            others.forEach { send(it, Content.GroupLeave(group.id)) }
            save(
                group.copy(
                    members = group.members.filterNot { it.accountId == me() },
                    departed = group.departed + (me() to group.revision),
                    left = true,
                ),
            )
            ctx.notice(groupId, SystemEvent.GROUP_CHANGED, "youLeft")
        }
    }

    /** Removes a group the user has left from this device. */
    fun delete(groupId: String, removeFiles: (Message) -> Unit) {
        ctx.atomic {
            check(ctx.group(groupId)?.left != false) { "leave the group first" }
            ctx.chats.messages(groupId).forEach(removeFiles)
            ctx.chats.deleteConversation(groupId)
        }
    }

    private fun entry(accountId: String, since: Long): GroupRosterEntry {
        val relayKey = ctx.api.relayKeyOf(accountId)
        if (ctx.api.serverless) requireNotNull(relayKey) { "add this contact by their code first" }
        return GroupRosterEntry(accountId, admin = false, relayKey = relayKey, name = ctx.chats.contact(accountId)?.profileName, since = since)
    }

    /** An admin's change: [edit] returns the new group and what to note, or null for no change. */
    private fun change(groupId: String, edit: (Group, nextRevision: Long) -> Pair<Group, List<String>>?) {
        ctx.atomic {
            val group = requireNotNull(ctx.group(groupId)) { "no such group" }
            require(group.isAdmin(me())) { "only an admin can change the group" }
            val next = group.revision + 1
            val (edited, notes) = edit(group, next) ?: return@atomic
            val updated = edited.copy(revision = next, author = me())
            val everyoneAffected = (group.members + updated.members).map { it.accountId }.distinct()
            store(updated)
            dropQueuedFor(groupId, updated.members.map { it.accountId }.toSet())
            notes.forEach { ctx.notice(groupId, SystemEvent.GROUP_CHANGED, it) }
            // Whoever was removed is told too, so that their app stops offering to write here.
            announce(updated, everyoneAffected)
        }
    }

    private fun announce(group: Group, recipients: List<String>) {
        val update = Content.GroupUpdate(group.id, group.name, group.members, group.revision)
        recipients.filterNot { it == me() }.forEach { send(it, update) }
    }

    /** Queued behind whatever is already waiting for that member, so changes and messages keep their order. */
    private fun send(recipient: String, content: Content) {
        val id = ctx.newId()
        val account = ctx.account()
        val plaintext = Plaintext(
            Protocol.PLAINTEXT_VERSION, id, account.accountId, account.deviceId, recipient, ctx.clock(), content,
            profileName = account.displayName,
        )
        delivery.enqueue(app.kithline.model.OutboxItem(id, recipient, false, plaintext, false, null, ctx.clock(), null))
    }

    private fun store(group: Group) {
        save(group)
        val existing = ctx.chats.conversation(group.id)
            ?: Conversation(group.id, ConversationKind.GROUP, lastActivityAt = ctx.clock())
        ctx.chats.saveConversation(existing.copy(title = group.name))
        for (member in group.members) {
            if (member.accountId == me()) continue
            if (ctx.api.serverless) member.relayKey?.let { ctx.api.remember(member.accountId, it) }
            val contact = ctx.contactOrNew(member.accountId)
            val claimed = member.name?.let(::cleanGroupName)?.takeIf { it.isNotEmpty() }
            if (contact.profileName == null && claimed != null) ctx.chats.saveContact(contact.copy(profileName = claimed))
        }
    }

    /** Nothing more of this group goes to anyone outside [members]. */
    private fun dropQueuedFor(groupId: String, members: Set<String>) {
        val dropped = ctx.chats.outbox().filter { it.plaintext.group == groupId && it.recipientId !in members }
        dropped.forEach { ctx.chats.removeOutbox(it.id) }
        val waiting = ctx.chats.outbox().mapNotNull { it.messageId }.toSet()
        dropped.mapNotNull { it.messageId }.distinct().filterNot { it in waiting }.forEach { id ->
            val message = ctx.chats.message(groupId, id) ?: return@forEach
            if (message.status == MessageStatus.SENDING) ctx.chats.saveMessage(message.copy(status = MessageStatus.SENT))
        }
    }

    // --- What others tell us ---

    /** Applies a member list received from [sender]. Runs inside the transaction that decrypted it. */
    internal fun onUpdate(sender: String, update: Content.GroupUpdate) {
        if (!wellFormed(update)) return
        val local = ctx.group(update.groupId)
        if (local == null) {
            val admin = update.members.any { it.accountId == sender && it.admin }
            // A group id can never take over an existing conversation.
            if (!admin || update.members.none { it.accountId == me() } || ctx.chats.conversation(update.groupId) != null) return
            store(Group(update.groupId, cleanGroupName(update.name), update.members, update.revision, author = sender))
            ctx.notice(update.groupId, SystemEvent.GROUP_CHANGED, "invited|$sender")
            return
        }
        // Authority comes from the list this device already holds, never from the new one.
        if (local.member(sender)?.admin != true) return
        val newer = update.revision > local.revision || (update.revision == local.revision && sender < local.author)
        if (!newer) return
        // A list written without knowing that someone had gone does not bring them back.
        val members = update.members.filterNot { entry -> local.departed[entry.accountId]?.let { entry.since <= it } == true }
        val mine = members.firstOrNull { it.accountId == me() }
        if (local.left && mine == null) return
        if (members.none { it.admin }) return

        val departed = local.departed.toMutableMap()
        local.members.filter { old -> members.none { it.accountId == old.accountId } }
            .forEach { departed[it.accountId] = update.revision - 1 }
        val next = Group(
            local.id, cleanGroupName(update.name), members, update.revision, author = sender,
            departed = departed, left = mine == null,
        )
        val notes = mutableListOf<String>()
        if (mine == null) {
            notes.add("youRemoved|$sender")
        } else if (local.left) {
            notes.add("invited|$sender")
        } else {
            if (next.name != local.name) notes.add("renamed|${next.name}")
            members.filter { local.member(it.accountId) == null }.forEach { notes.add("added|${it.accountId}") }
            local.members.filter { next.member(it.accountId) == null }.forEach { notes.add("removed|${it.accountId}") }
            members.filter { local.member(it.accountId)?.admin == false && it.admin }.forEach { notes.add("admin|${it.accountId}") }
            members.filter { local.member(it.accountId)?.admin == true && !it.admin }.forEach { notes.add("notAdmin|${it.accountId}") }
        }
        store(next)
        dropQueuedFor(next.id, if (next.left) emptySet() else members.map { it.accountId }.toSet())
        notes.forEach { ctx.notice(next.id, SystemEvent.GROUP_CHANGED, it) }
    }

    private fun wellFormed(update: Content.GroupUpdate): Boolean {
        if (!GROUP_ID.matches(update.groupId) || cleanGroupName(update.name).isEmpty() || update.revision < 1) return false
        if (update.members.isEmpty() || update.members.size > MAX_GROUP_MEMBERS) return false
        if (update.members.distinctBy { it.accountId }.size != update.members.size) return false
        // Without a server the key must be the one the account id was derived from.
        return !ctx.api.serverless || update.members.all { entry ->
            entry.relayKey?.let { RelayIds.isPublicKey(it) && RelayIds.accountId(it) == entry.accountId } == true
        }
    }

    internal fun onLeave(sender: String, groupId: String) {
        val group = ctx.group(groupId) ?: return
        if (group.left || group.member(sender) == null) return
        var members = group.members.filterNot { it.accountId == sender }
        // With no admin left, every device promotes the same member.
        if (members.isNotEmpty() && members.none { it.admin }) {
            val heir = members.minOf { it.accountId }
            members = members.map { if (it.accountId == heir) it.copy(admin = true) else it }
        }
        val next = group.copy(members = members, departed = group.departed + (sender to group.revision))
        save(next)
        dropQueuedFor(groupId, members.map { it.accountId }.toSet())
        ctx.notice(groupId, SystemEvent.GROUP_CHANGED, "left|$sender")
    }

    /**
     * Whether a message from [sender] belongs in the group now. Otherwise it is kept for later, if
     * the group or the sender's place in it may simply not have reached this device yet.
     */
    internal fun admit(sender: PeerAddress, plaintext: Plaintext): Boolean {
        val groupId = plaintext.group ?: return true
        if (!GROUP_ID.matches(groupId)) return false
        val group = ctx.group(groupId)
        if (group != null && group.left) {
            // They still think we are in: say again that we are not.
            if (group.departed.containsKey(me()) && group.member(sender.accountId) != null && plaintext.content !is Content.Receipt) {
                send(sender.accountId, Content.GroupLeave(groupId))
            }
            return false
        }
        if (group != null && group.member(sender.accountId) != null) return true
        val keys = ctx.secrets.keys(HELD)
        if (keys.size < MAX_HELD) {
            val held = HeldMessage(sender.deviceId, ctx.clock(), plaintext)
            ctx.secrets.put(HELD, "$groupId/${sender.accountId}/${plaintext.id}", encode(HeldMessage.serializer(), held))
        }
        return false
    }

    /** Messages that were waiting for [groupId] and whose senders are now members, oldest first. */
    internal fun release(groupId: String): List<Pair<PeerAddress, Plaintext>> {
        val group = ctx.group(groupId)
        val ready = mutableListOf<Pair<PeerAddress, Plaintext>>()
        for (key in ctx.secrets.keys(HELD)) {
            val held = ctx.secrets.get(HELD, key)?.let { decode(HeldMessage.serializer(), it) }
            if (held == null || ctx.clock() - held.at > HELD_RETENTION_MS) {
                ctx.secrets.delete(HELD, key)
                continue
            }
            val sender = held.plaintext.from
            if (held.plaintext.group != groupId || group == null || group.left || group.member(sender) == null) continue
            ctx.secrets.delete(HELD, key)
            ready.add(PeerAddress(sender, held.device) to held.plaintext)
        }
        return ready.sortedBy { it.second.sentAt }
    }

    /** A group message counts as delivered or read once every other member has said so. */
    internal fun onReceipt(groupId: String, sender: String, receipt: Content.Receipt) {
        val group = ctx.group(groupId) ?: return
        val others = group.members.map { it.accountId }.filterNot { it == me() }.toSet()
        for (id in receipt.ids.take(500)) {
            val message = ctx.chats.message(groupId, id) ?: continue
            if (!message.outgoing) continue
            val before = ctx.secrets.get(RECEIPTS, id)?.let { decode(MemberReceipts.serializer(), it) } ?: MemberReceipts()
            val after = if (receipt.kind == ReceiptKind.DELIVERED) {
                before.copy(delivered = before.delivered + sender)
            } else {
                MemberReceipts(before.delivered + sender, before.read + sender)
            }
            ctx.secrets.put(RECEIPTS, id, encode(MemberReceipts.serializer(), after))
            val reached = when {
                after.read.containsAll(others) -> MessageStatus.READ
                after.delivered.containsAll(others) -> MessageStatus.DELIVERED
                else -> null
            }
            var updated = if (reached != null) ctx.advanced(message, reached) else message
            if (receipt.kind == ReceiptKind.VIEWED) updated = updated.copy(viewed = true)
            if (updated != message) ctx.chats.saveMessage(updated)
        }
    }

    private fun <T> encode(serializer: kotlinx.serialization.KSerializer<T>, value: T): ByteArray =
        Protocol.json.encodeToString(serializer, value).toByteArray()

    private fun <T> decode(serializer: kotlinx.serialization.KSerializer<T>, bytes: ByteArray): T =
        Protocol.json.decodeFromString(serializer, bytes.toString(Charsets.UTF_8))
}

package app.kithline.engine

import app.kithline.model.AttachmentKind
import app.kithline.model.Content
import app.kithline.model.ConversationKind
import app.kithline.model.MessageStatus
import app.kithline.model.OutboxItem
import app.kithline.model.SystemEvent
import app.kithline.model.TransferStatus
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Groups between phones with no server: nobody keeps the list of members but the members. */
class GroupTest {
    @get:Rule
    val limit: Timeout = Timeout.seconds(120)

    private val world = RelayWorld()

    @After
    fun stop() = world.close()

    private class Trio(val alice: Client, val bob: Client, val carol: Client, val group: String) {
        val all = listOf(alice, bob, carol)

        /** Lets every waiting message travel, including the answers it provokes. */
        fun settle(vararg among: Client = arrayOf(alice, bob, carol)) = repeat(2) {
            among.forEach {
                it.flush()
                it.sync()
            }
        }
    }

    /** Alice knows Bob and Carol; Bob and Carol do not know each other. */
    private fun trio(): Trio {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        val carol = world.client("Carol")
        alice.addByCode(bob)
        alice.addByCode(carol)
        val group = alice.engine.groups.create("Mountain trip", listOf(bob.id, carol.id)).id
        return Trio(alice, bob, carol, group).also { it.settle() }
    }

    private fun Client.group(id: String) = engine.groups.get(id)!!

    private fun Client.members(id: String) = group(id).members.map { it.accountId }.toSet()

    private fun Client.notes(group: String) = chats.messages(group).filter { it.system == SystemEvent.GROUP_CHANGED }.map { it.systemDetail }

    private fun Client.say(group: String, text: String) = engine.messenger.sendText(group, text).also { flush() }

    private fun Client.statusOf(group: String, id: String) = chats.message(group, id)!!.status

    @Test
    fun membersWhoDoNotKnowEachOtherCanTalk() {
        val t = trio()
        for (client in t.all) {
            assertEquals(ConversationKind.GROUP, client.chats.conversation(t.group)!!.kind)
            assertEquals("Mountain trip", client.chats.conversation(t.group)!!.title)
            assertEquals(t.all.map { it.id }.toSet(), client.members(t.group))
        }
        assertEquals(listOf("invited|${t.alice.id}"), t.bob.notes(t.group))

        t.carol.say(t.group, "snow on the pass MARKER-91c")
        t.settle()
        for (client in t.all) assertEquals(listOf("snow on the pass MARKER-91c"), client.textsIn(t.group))
        assertEquals(t.carol.id, t.bob.chats.messages(t.group).last { it.system == null }.senderId)
        assertEquals("Carol", t.bob.chats.contact(t.carol.id)!!.name)
        // Nothing about a group is visible outside the encrypted payload.
        val visible = world.relay.seen().filter { it.kind == 4944 }.joinToString("\n")
        for (secret in listOf("MARKER", "Mountain", t.group)) assertFalse(secret, visible.contains(secret))
    }

    @Test
    fun aMessageIsDeliveredAndReadOnlyWhenEveryMemberHasIt() {
        val t = trio()
        val message = t.alice.say(t.group, "meet at six")
        assertEquals(MessageStatus.SENT, t.alice.statusOf(t.group, message.id))
        t.settle(t.alice, t.bob)
        assertEquals(MessageStatus.SENT, t.alice.statusOf(t.group, message.id))
        t.settle()
        assertEquals(MessageStatus.DELIVERED, t.alice.statusOf(t.group, message.id))
        t.bob.engine.messenger.markRead(t.group)
        t.settle(t.alice, t.bob)
        assertEquals(MessageStatus.DELIVERED, t.alice.statusOf(t.group, message.id))
        t.carol.engine.messenger.markRead(t.group)
        t.settle()
        assertEquals(MessageStatus.READ, t.alice.statusOf(t.group, message.id))
    }

    @Test
    fun reactionsEditsAndDeletionReachTheWholeGroup() {
        val t = trio()
        val message = t.bob.say(t.group, "i can bring the tent")
        t.settle()
        t.carol.engine.messenger.react(t.group, message.id, "👍")
        t.settle()
        for (client in t.all) assertEquals(mapOf(t.carol.id to "👍"), client.chats.message(t.group, message.id)!!.reactions)

        t.bob.engine.messenger.edit(t.group, message.id, "i can bring two tents")
        t.settle()
        assertEquals(listOf("i can bring two tents"), t.alice.textsIn(t.group))
        // Only the author can delete for everyone.
        t.carol.engine.messenger.deleteForEveryone(t.group, message.id)
        t.settle()
        assertEquals(listOf("i can bring two tents"), t.alice.textsIn(t.group))
        t.bob.engine.messenger.deleteForEveryone(t.group, message.id)
        t.settle()
        for (client in t.all) assertTrue(client.chats.message(t.group, message.id)!!.deleted)
    }

    @Test
    fun aRemovedMemberHearsNothingMoreAndCannotSpeak() {
        val t = trio()
        t.alice.engine.groups.remove(t.group, t.carol.id)
        t.settle()
        assertTrue(t.carol.group(t.group).left)
        assertTrue("youRemoved|${t.alice.id}" in t.carol.notes(t.group))
        assertEquals(setOf(t.alice.id, t.bob.id), t.bob.members(t.group))
        assertThrows(IllegalStateException::class.java) { t.carol.engine.messenger.sendText(t.group, "let me in") }

        t.bob.say(t.group, "just us now")
        t.settle()
        assertEquals(listOf("just us now"), t.alice.textsIn(t.group))
        assertTrue(t.carol.textsIn(t.group).isEmpty())

        // Even a modified app cannot post: the others no longer count Carol as a member.
        forge(t.carol, t.bob, Content.Text("still here"), t.group)
        t.settle()
        assertEquals(listOf("just us now"), t.bob.textsIn(t.group))
    }

    @Test
    fun onlyAnAdminCanChangeTheGroup() {
        val t = trio()
        assertThrows(IllegalArgumentException::class.java) { t.bob.engine.groups.rename(t.group, "Bob's group") }
        // A modified app claiming the role is not believed.
        val roster = t.bob.group(t.group).members.map { it.copy(admin = it.accountId == t.bob.id) }
        for (target in listOf(t.alice, t.carol)) forge(t.bob, target, Content.GroupUpdate(t.group, "Taken over", roster, 99), null)
        t.settle()
        for (client in t.all) {
            assertEquals("Mountain trip", client.group(t.group).name)
            assertTrue(client.group(t.group).isAdmin(t.alice.id) || client.group(t.group).member(t.alice.id)!!.admin)
        }

        t.alice.engine.groups.setAdmin(t.group, t.bob.id, true)
        t.settle()
        t.bob.engine.groups.rename(t.group, "Mountain trip 2")
        t.settle()
        for (client in t.all) assertEquals("Mountain trip 2", client.chats.conversation(t.group)!!.title)
    }

    @Test
    fun someoneAddedLaterSeesOnlyWhatFollows() {
        val t = trio()
        t.alice.say(t.group, "before")
        t.settle()
        val dave = world.client("Dave")
        t.alice.addByCode(dave)
        t.alice.engine.groups.add(t.group, listOf(dave.id))
        t.settle(t.alice, t.bob, t.carol, dave)
        dave.say(t.group, "hello all")
        t.settle(t.alice, t.bob, t.carol, dave)
        assertEquals(listOf("hello all"), dave.textsIn(t.group))
        assertEquals(listOf("before", "hello all"), t.carol.textsIn(t.group))
        assertTrue("added|${dave.id}" in t.bob.notes(t.group))
    }

    @Test
    fun whenTheOnlyAdminLeavesEveryoneAgreesOnTheNextOne() {
        val t = trio()
        t.alice.engine.groups.leave(t.group)
        t.settle()
        assertTrue(t.alice.group(t.group).left)
        val heir = minOf(t.bob.id, t.carol.id)
        for (client in listOf(t.bob, t.carol)) {
            assertEquals(setOf(t.bob.id, t.carol.id), client.members(t.group))
            assertEquals(listOf(heir), client.group(t.group).members.filter { it.admin }.map { it.accountId })
        }
        val admin = if (heir == t.bob.id) t.bob else t.carol
        admin.engine.groups.rename(t.group, "The two of us")
        t.settle()
        assertEquals("The two of us", t.bob.group(t.group).name)
        assertEquals("The two of us", t.carol.group(t.group).name)

        t.alice.engine.groups.delete(t.group) {}
        assertEquals(null, t.alice.chats.conversation(t.group))
    }

    @Test
    fun anOutdatedChangeDoesNotBringBackSomeoneWhoLeft() {
        val t = trio()
        t.alice.engine.groups.setAdmin(t.group, t.bob.id, true)
        t.settle()
        t.carol.engine.groups.leave(t.group)
        t.carol.flush()
        t.alice.sync()
        // Bob has not heard yet, and his change still lists Carol.
        t.bob.engine.groups.rename(t.group, "Renamed by Bob")
        t.bob.flush()
        t.alice.sync()
        assertEquals("Renamed by Bob", t.alice.group(t.group).name)
        assertEquals(setOf(t.alice.id, t.bob.id), t.alice.members(t.group))
        t.settle()
        for (client in listOf(t.alice, t.bob)) assertEquals(setOf(t.alice.id, t.bob.id), client.members(t.group))
        assertTrue(t.carol.group(t.group).left)

        // A new invitation is something else.
        t.alice.engine.groups.add(t.group, listOf(t.carol.id))
        t.settle()
        assertFalse(t.carol.group(t.group).left)
        for (client in t.all) assertEquals(t.all.map { it.id }.toSet(), client.members(t.group))
    }

    @Test
    fun aMessageThatOvertakesTheInvitationAppearsOnceItArrives() {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        val carol = world.client("Carol")
        alice.addByCode(bob)
        alice.addByCode(carol)
        val group = alice.engine.groups.create("Early bird", listOf(bob.id, carol.id)).id
        alice.flush()
        bob.sync()
        // Bob's clock is an hour slow, so his message is handled before the invitation.
        bob.clockOffset.set(-3_600_000)
        bob.say(group, "first!")
        carol.sync()
        assertEquals(listOf("first!"), carol.textsIn(group))
        assertEquals("Early bird", carol.chats.conversation(group)!!.title)
    }

    @Test
    fun filesSentToAGroupComeFromTheSendersPhone() {
        val t = trio()
        t.all.forEach { it.connect() }
        val bytes = Random(7).nextBytes(150_000)
        val source = File(t.alice.root, "map.bin").apply { writeBytes(bytes) }
        val message = t.alice.engine.transfers.sendFile(t.group, OutgoingAttachment(source, AttachmentKind.FILE, "application/octet-stream", "map.bin"))
        for (member in listOf(t.bob, t.carol)) {
            await("message") { member.chats.message(t.group, message.id) != null }
            member.engine.transfers.resume(t.group, message.id)
            await("download") { member.chats.message(t.group, message.id)!!.attachment!!.status == TransferStatus.DONE }
            assertArrayEquals(bytes, runBlocking { member.engine.transfers.open(t.group, message.id) }.readBytes())
        }
        await("everyone has it") { t.alice.statusOf(t.group, message.id) == MessageStatus.DELIVERED }
    }

    /** What a modified app could send: any content, in the sender's real session, outside the rules. */
    private fun forge(from: Client, to: Client, content: Content, group: String?) {
        val id = "forged-" + System.nanoTime()
        val plaintext = from.engine.messenger.plaintext(to.id, content, id, group = group)
        from.engine.delivery.enqueue(OutboxItem(id, to.id, group != null, plaintext, false, null, System.currentTimeMillis(), null))
        from.flush()
    }
}

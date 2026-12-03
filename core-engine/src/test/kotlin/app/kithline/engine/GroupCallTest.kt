package app.kithline.engine

import app.kithline.common.toHex
import app.kithline.model.Content
import app.kithline.model.GroupCallSignal
import app.kithline.model.HangupReason
import app.kithline.model.OutboxItem
import app.kithline.model.SystemEvent
import app.kithline.protocol.Protocol
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

/** Group calls between phones with no server. The media itself is stood in for. */
class GroupCallTest {
    @get:Rule
    val limit: Timeout = Timeout.seconds(120)

    private val world = RelayWorld()

    @After
    fun stop() = world.close()

    private class Trio(val alice: Client, val bob: Client, val carol: Client, val group: String) {
        val all = listOf(alice, bob, carol)
    }

    private fun trio(): Trio {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        val carol = world.client("Carol")
        alice.addByCode(bob)
        alice.addByCode(carol)
        val group = alice.engine.groups.create("Choir", listOf(bob.id, carol.id)).id
        val trio = Trio(alice, bob, carol, group)
        trio.all.forEach { it.connect() }
        await("everyone is in the group") { trio.all.all { it.engine.groups.get(group) != null } }
        return trio
    }

    private val Client.call get() = engine.groupCalls.state.value

    private fun Client.media() = calls.groupMedia.filter { !it.closed }

    private fun Client.heard(other: Client) = call?.participants?.firstOrNull { it.accountId == other.id }

    private fun Client.notes(group: String) = chats.messages(group).mapNotNull { it.system }

    private fun Trio.ring(video: Boolean = false) {
        runBlocking { alice.engine.groupCalls.start(group, video) }
        await("ringing") { bob.call?.phase == GroupCallPhase.INCOMING && carol.call?.phase == GroupCallPhase.INCOMING }
    }

    /** Waits for the offers and answers to cross, then lets the stand-in media connect. */
    private fun linkUp(vararg members: Client) {
        val others = members.size - 1
        await("connections negotiated") { members.all { m -> m.media().size == others && m.media().all { it.remoteSdp != null } } }
        members.forEach { member -> member.media().forEach { it.listener.onConnection(MediaConnection.CONNECTED) } }
        await("connections up") {
            members.all { m -> m.call?.participants?.size == others && m.call!!.participants.all { it.phase == CallPhase.CONNECTED } }
        }
    }

    private fun Client.join() = runBlocking { engine.groupCalls.join() }

    private fun Client.leave() = runBlocking { engine.groupCalls.hangUp() }

    @Test
    fun everyPairGetsItsOwnEncryptedConnection() {
        val t = trio()
        t.ring()
        assertEquals(t.alice.id, t.bob.call!!.startedBy)
        t.bob.join()
        t.carol.join()
        linkUp(t.alice, t.bob, t.carol)

        fun Client.keys() = media().map { it.key!!.toHex() }.toSet()
        val shared = listOf(t.alice to t.bob, t.alice to t.carol, t.bob to t.carol).map { (one, other) ->
            assertEquals(one.heard(other)!!.securityCode, other.heard(one)!!.securityCode)
            (one.keys() intersect other.keys()).single()
        }
        assertEquals("three pairs, three keys", 3, shared.toSet().size)
        for (client in t.all) assertTrue(client.media().all { it.keyWasSetBeforeRemoteDescription })
        val visible = world.relay.seen().joinToString("\n") { it.content }
        assertFalse(visible.contains("candidate:"))
        assertFalse(visible.contains("fingerprint"))

        runBlocking { t.bob.engine.groupCalls.setMicrophone(false) }
        await("mute is shown") { t.alice.heard(t.bob)?.microphoneOn == false && t.carol.heard(t.bob)?.microphoneOn == false }

        t.carol.leave()
        await("two left") { t.alice.call?.participants?.size == 1 && t.bob.call?.participants?.size == 1 }
        assertEquals(GroupCallPhase.ACTIVE, t.alice.call!!.phase)
        assertEquals(1, t.alice.media().size)
        t.alice.leave()
        await("over") { t.bob.call?.phase == GroupCallPhase.ENDED }
        assertTrue(t.alice.media().isEmpty() && t.bob.media().isEmpty() && t.carol.media().isEmpty())
        for (client in t.all) assertTrue(SystemEvent.CALL_COMPLETED in client.notes(t.group))
        // Nothing of the connections shows up as calls between pairs.
        assertTrue(t.bob.chats.messages(t.alice.id).none { it.system == SystemEvent.CALL_COMPLETED })
        assertNull(t.bob.engine.calls.state.value)
    }

    @Test
    fun aCallGivenUpBeforeAnyoneAnswersIsMissed() {
        val t = trio()
        t.ring()
        t.alice.leave()
        await("stopped ringing") { t.bob.call?.phase == GroupCallPhase.ENDED && t.carol.call?.phase == GroupCallPhase.ENDED }
        assertEquals(HangupReason.CANCELLED, t.bob.call!!.endReason)
        assertTrue(SystemEvent.CALL_MISSED in t.bob.notes(t.group))
    }

    @Test
    fun decliningLeavesTheOthersTalkingAndTheDeclinerReachable() {
        val t = trio()
        t.ring()
        t.carol.leave()
        t.bob.join()
        linkUp(t.alice, t.bob)
        assertEquals(listOf(t.bob.id), t.alice.call!!.participants.map { it.accountId })
        assertTrue(t.carol.media().isEmpty())

        // Whoever is in the group call is busy for a one-to-one call.
        t.carol.addByCode(t.alice)
        runBlocking { t.carol.engine.calls.start(t.alice.id, video = false) }
        await("busy") { t.carol.engine.calls.state.value?.endReason == HangupReason.BUSY }
        assertThrows(IllegalStateException::class.java) { runBlocking { t.bob.engine.calls.start(t.alice.id, video = false) } }
    }

    @Test
    fun recordingNeedsEveryoneAndStopsWhenSomeoneComesIn() {
        val t = trio()
        t.ring()
        t.bob.join()
        linkUp(t.alice, t.bob)

        assertThrows(IllegalArgumentException::class.java) { runBlocking { t.alice.engine.groupCalls.requestRecording(false) } }
        runBlocking { t.alice.engine.groupCalls.requestRecording(true) }
        await("asked") { t.bob.call?.recording is GroupRecording.AskedMe }
        assertFalse(t.alice.calls.recording)
        runBlocking { t.bob.engine.groupCalls.answerRecordingRequest(accept = true, lawNoticeAccepted = true) }
        await("recording") { t.alice.calls.recording && t.bob.call?.recording is GroupRecording.Active }
        assertEquals(t.group, t.alice.calls.recordings.last().peerId)

        // Carol comes in, having agreed to nothing: it stops before there is any way to hear her.
        t.carol.join()
        await("stopped") { !t.alice.calls.recording && t.bob.call?.recording == GroupRecording.Off }
        linkUp(t.alice, t.bob, t.carol)
        assertFalse(t.alice.calls.recording)

        // One refusal is enough.
        runBlocking { t.alice.engine.groupCalls.requestRecording(true) }
        await("asked again") { t.bob.call?.recording is GroupRecording.AskedMe && t.carol.call?.recording is GroupRecording.AskedMe }
        runBlocking { t.bob.engine.groupCalls.answerRecordingRequest(accept = true, lawNoticeAccepted = true) }
        runBlocking { t.carol.engine.groupCalls.answerRecordingRequest(accept = false, lawNoticeAccepted = false) }
        await("refused") { t.alice.call?.recording == GroupRecording.Off && t.bob.call?.recording == GroupRecording.Off }
        assertFalse(t.alice.calls.recording)

        // And any one of them can take it back.
        runBlocking { t.alice.engine.groupCalls.requestRecording(true) }
        await("asked once more") { t.bob.call?.recording is GroupRecording.AskedMe && t.carol.call?.recording is GroupRecording.AskedMe }
        runBlocking { t.bob.engine.groupCalls.answerRecordingRequest(accept = true, lawNoticeAccepted = true) }
        runBlocking { t.carol.engine.groupCalls.answerRecordingRequest(accept = true, lawNoticeAccepted = true) }
        await("recording again") { t.alice.calls.recording && t.carol.call?.recording is GroupRecording.Active }
        runBlocking { t.carol.engine.groupCalls.revokeRecording() }
        await("withdrawn") { !t.alice.calls.recording && t.bob.call?.recording == GroupRecording.Off }
        for (client in t.all) assertEquals(GroupCallPhase.ACTIVE, client.call!!.phase)
        assertTrue(SystemEvent.RECORDING_STARTED in t.carol.notes(t.group))
        assertTrue(SystemEvent.RECORDING_STOPPED in t.carol.notes(t.group))
    }

    @Test
    fun someoneRemovedFromTheGroupIsCutOffItsCall() {
        val t = trio()
        t.ring()
        t.bob.join()
        t.carol.join()
        linkUp(t.alice, t.bob, t.carol)
        t.alice.engine.groups.remove(t.group, t.carol.id)
        await("cut off") {
            t.carol.call?.phase == GroupCallPhase.ENDED && t.alice.call?.participants?.size == 1 && t.bob.call?.participants?.size == 1
        }
        await("connections closed") { t.carol.media().isEmpty() && t.alice.media().size == 1 && t.bob.media().size == 1 }
        assertEquals(GroupCallPhase.ACTIVE, t.bob.call!!.phase)
    }

    @Test
    fun someoneOutsideTheGroupCannotRingIt() {
        val t = trio()
        val mallory = world.client("Mallory")
        mallory.addByCode(t.bob)
        val id = "forged-call-0001"
        val start = Content.GroupCall("call-from-outside", GroupCallSignal.Start(Protocol.CALL_PROTOCOL_VERSION, false, System.currentTimeMillis()))
        val plaintext = mallory.engine.messenger.plaintext(t.bob.id, start, id, group = t.group)
        mallory.engine.delivery.enqueue(OutboxItem(id, t.bob.id, true, plaintext, true, 60, System.currentTimeMillis(), null))
        mallory.flush()
        mallory.send(t.bob, "afterwards")
        await("later message arrives") { t.bob.textsIn(mallory.id) == listOf("afterwards") }
        assertNull(t.bob.call)
    }
}

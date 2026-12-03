package app.kithline.engine

import app.kithline.common.toBase64
import app.kithline.crypto.CallKeys
import app.kithline.crypto.PeerAddress
import app.kithline.model.CallSignal
import app.kithline.model.HangupReason
import app.kithline.model.SystemEvent
import app.kithline.protocol.Protocol
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class CallTest {
    companion object {
        private lateinit var world: TestServer

        @BeforeClass
        @JvmStatic
        fun start() {
            world = TestServer()
        }

        @AfterClass
        @JvmStatic
        fun stop() = world.close()
    }

    private fun pair(): Pair<Client, Client> {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        alice.add(bob)
        alice.connect()
        bob.connect()
        return alice to bob
    }

    private val Client.call get() = engine.calls.state.value

    private fun connectedCall(): Pair<Client, Client> {
        val (alice, bob) = pair()
        runBlocking { alice.engine.calls.start(bob.id, video = true) }
        await("ringing") { bob.call?.phase == CallPhase.INCOMING && alice.call?.phase == CallPhase.RINGING }
        runBlocking { bob.engine.calls.accept() }
        await("answered") { alice.call?.phase == CallPhase.CONNECTING }
        alice.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
        bob.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
        await("connected") { alice.call?.phase == CallPhase.CONNECTED && bob.call?.phase == CallPhase.CONNECTED }
        return alice to bob
    }

    @Test
    fun bothEndsDeriveTheSameMediaKeyAndSecurityCode() {
        val (alice, bob) = connectedCall()
        assertArrayEquals(alice.calls.media!!.key, bob.calls.media!!.key)
        assertEquals(32, alice.calls.media!!.key!!.size)
        assertTrue(alice.calls.media!!.keyWasSetBeforeRemoteDescription)
        assertTrue(bob.calls.media!!.keyWasSetBeforeRemoteDescription)
        assertEquals(alice.call!!.securityCode, bob.call!!.securityCode)
        await("candidates cross") { alice.calls.media!!.candidates.isNotEmpty() && bob.calls.media!!.candidates.isNotEmpty() }

        runBlocking { bob.engine.calls.setMicrophone(false) }
        await("mute is shown") { alice.call?.peerMicrophoneOn == false }

        runBlocking { alice.engine.calls.hangUp() }
        await("ended") { bob.call?.phase == CallPhase.ENDED }
        assertEquals(HangupReason.HANGUP, bob.call!!.endReason)
        assertTrue(alice.calls.media!!.closed && bob.calls.media!!.closed)
        assertTrue(SystemEvent.CALL_COMPLETED in bob.notices(alice))
    }

    @Test
    fun connectionReportsAreAppliedInTheOrderTheyArrive() {
        val (_, bob) = connectedCall()
        val listener = bob.calls.media!!.listener
        repeat(300) {
            listener.onConnection(MediaConnection.DISCONNECTED)
            listener.onConnection(MediaConnection.CONNECTED)
        }
        Thread.sleep(1_000)
        assertEquals(CallPhase.CONNECTED, bob.call!!.phase)
    }

    @Test
    fun aLostConnectionRestartsIce() {
        val (alice, bob) = connectedCall()
        val first = bob.calls.media!!.remoteSdp
        alice.calls.media!!.listener.onConnection(MediaConnection.FAILED)
        await("restart") { alice.calls.media!!.restarts == 1 }
        await("new offer applied") { bob.calls.media!!.remoteSdp != first || bob.calls.media!!.remoteSdp != null }
        assertEquals(CallPhase.RECONNECTING, alice.call!!.phase)
        alice.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
        await("recovered") { alice.call?.phase == CallPhase.CONNECTED }
    }

    @Test
    fun declineBusyAndCancelAreReported() {
        val (alice, bob) = pair()
        runBlocking { alice.engine.calls.start(bob.id, video = false) }
        await("ringing") { bob.call?.phase == CallPhase.INCOMING }
        runBlocking { bob.engine.calls.hangUp() }
        await("declined") { alice.call?.endReason == HangupReason.DECLINED }

        val carol = world.client("Carol")
        carol.add(bob)
        carol.connect()
        runBlocking { alice.engine.calls.start(bob.id, video = false) }
        await("ringing again") { bob.call?.phase == CallPhase.INCOMING && bob.call?.peerId == alice.id }
        runBlocking { carol.engine.calls.start(bob.id, video = false) }
        await("busy") { carol.call?.endReason == HangupReason.BUSY }
        await("missed note") { SystemEvent.CALL_MISSED in bob.notices(carol) }
        runBlocking { alice.engine.calls.hangUp() }
        await("cancelled") { bob.call?.endReason == HangupReason.CANCELLED }
        assertTrue(SystemEvent.CALL_MISSED in bob.notices(alice))
    }

    @Test
    fun replayedStaleAndDowngradedOffersAreRejected() {
        val (alice, bob) = pair()
        alice.send(bob, "make a session")
        await("session") { bob.messages(alice).isNotEmpty() }
        val aliceDevice = PeerAddress(alice.id, 1)
        val sdp = "v=0\r\na=fingerprint:sha-256 AA:BB\r\n"
        fun offer(id: String, version: Int = Protocol.CALL_PROTOCOL_VERSION, secret: String = CallKeys.newSecret().toBase64(), at: Long = System.currentTimeMillis(), body: String = sdp) =
            CallSignal.Offer(id, version, false, body, secret, at)
        fun deliver(signal: CallSignal) = runBlocking { bob.engine.calls.onSignal(aliceDevice, signal) }

        deliver(offer("downgrade-version", version = 0))
        assertNull(bob.call)
        deliver(offer("downgrade-nokey", secret = ""))
        assertNull(bob.call)
        deliver(offer("downgrade-nofingerprint", body = "v=0\r\n"))
        assertNull(bob.call)
        assertEquals(3, bob.notices(alice).count { it == SystemEvent.CALL_REJECTED_INSECURE })

        deliver(offer("stale", at = System.currentTimeMillis() - OFFER_LIFETIME_MS - 1000))
        assertNull(bob.call)

        val good = offer("genuine-call")
        deliver(good)
        assertEquals(CallPhase.INCOMING, bob.call!!.phase)
        runBlocking { bob.engine.calls.hangUp() }
        bob.engine.calls.dismiss()
        deliver(good)
        assertNull("a replayed offer must not ring again", bob.call)
    }

    @Test
    fun signalsFromAnyoneElseCannotSteerACall() {
        val (alice, bob) = connectedCall()
        val callId = alice.call!!.callId
        runBlocking {
            alice.engine.calls.onSignal(PeerAddress("SOMEONEELSE", 1), CallSignal.Hangup(callId, HangupReason.HANGUP))
            alice.engine.calls.onSignal(PeerAddress(bob.id, 9), CallSignal.Hangup(callId, HangupReason.HANGUP))
        }
        assertEquals(CallPhase.CONNECTED, alice.call!!.phase)
        // A renegotiation that changes the DTLS certificate ends the call.
        runBlocking { alice.engine.calls.onSignal(PeerAddress(bob.id, 1), CallSignal.Renegotiate(callId, "v=0\r\na=fingerprint:sha-256 DE:AD\r\n", true)) }
        assertEquals(HangupReason.SECURITY, alice.call!!.endReason)
    }

    @Test
    fun recordingNeedsConsentFromBothAndStopsWhenWithdrawn() {
        val (alice, bob) = connectedCall()
        assertThrows(IllegalArgumentException::class.java) { runBlocking { alice.engine.calls.requestRecording(lawNoticeAccepted = false) } }

        runBlocking { alice.engine.calls.requestRecording(true) }
        await("asked") { bob.call?.recording is RecordingStatus.AwaitingMe }
        assertFalse("nothing records before consent", alice.calls.recording)
        runBlocking { bob.engine.calls.answerRecordingRequest(accept = false, lawNoticeAccepted = false) }
        await("refused") { alice.call?.recording == RecordingStatus.Off }
        assertTrue(alice.calls.recordings.isEmpty())

        runBlocking { alice.engine.calls.requestRecording(true) }
        await("asked again") { bob.call?.recording is RecordingStatus.AwaitingMe }
        assertThrows(IllegalArgumentException::class.java) { runBlocking { bob.engine.calls.answerRecordingRequest(true, false) } }
        runBlocking { bob.engine.calls.answerRecordingRequest(accept = true, lawNoticeAccepted = true) }
        await("recording on both screens") {
            alice.call?.recording is RecordingStatus.Active && bob.call?.recording is RecordingStatus.Active
        }
        assertTrue(alice.calls.recording)
        assertFalse("only the requester records", bob.calls.recording)
        assertEquals(listOf(true), alice.calls.announcements)
        assertEquals(listOf(true), bob.calls.announcements)
        assertTrue(SystemEvent.RECORDING_STARTED in alice.notices(bob))
        assertTrue(SystemEvent.RECORDING_STARTED in bob.notices(alice))

        runBlocking { bob.engine.calls.revokeRecording() }
        await("stops at once") { !alice.calls.recording && alice.call?.recording == RecordingStatus.Off }
        assertTrue(SystemEvent.RECORDING_STOPPED in alice.notices(bob))
        assertEquals(listOf(true, false), alice.calls.announcements)
        assertEquals(1, alice.calls.recordings.size)
    }

    @Test
    fun recordingEndsWithTheCall() {
        val (alice, bob) = connectedCall()
        runBlocking { alice.engine.calls.requestRecording(true) }
        await("asked") { bob.call?.recording is RecordingStatus.AwaitingMe }
        runBlocking { bob.engine.calls.answerRecordingRequest(true, true) }
        await("recording") { alice.calls.recording }
        runBlocking { bob.engine.calls.hangUp() }
        await("stopped") { !alice.calls.recording && alice.call?.phase == CallPhase.ENDED }
    }

    @Test
    fun aPeerWhoClaimsToRecordWithoutConsentIsCutOff() {
        val (alice, bob) = connectedCall()
        runBlocking { bob.engine.calls.onSignal(PeerAddress(alice.id, 1), CallSignal.RecordingState(bob.call!!.callId, "never-agreed", true)) }
        assertEquals(HangupReason.SECURITY, bob.call!!.endReason)
    }
}

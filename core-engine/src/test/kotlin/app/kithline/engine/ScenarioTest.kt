package app.kithline.engine

import app.kithline.model.AttachmentKind
import app.kithline.model.TransferStatus
import app.kithline.server.query
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The whole story with two clients and a real server: register, find each other, exchange messages
 * while one is offline, verify, transfer a file, and set up a call. Run it with
 * `scripts/scenario.ps1` or `scripts/scenario.sh` to read the narration.
 *
 * Call media is simulated here (there is no camera or WebRTC on the JVM); everything else is real,
 * including the call signalling, key agreement and security code.
 */
class ScenarioTest {
    private fun step(text: String) = println("  • $text")

    @Test
    fun twoPeopleFromRegistrationToACall() {
        TestServer().use { world ->
            println("Kithline scenario")
            step("Server started on ${world.address.url} with a pinned certificate")
            val alice = world.client("Test Alice")
            val bob = world.client("Test Bob")
            step("Two devices registered: ${alice.id} and ${bob.id}")

            val added = runBlocking { alice.engine.contacts.addFromCode(bob.engine.contacts.myCode(), scannedInPerson = true) }
            step("Alice scanned Bob's code: key verified = ${added.codeMatched}")

            alice.send(bob, "Hello Bob, this waits on the server as ciphertext.")
            val queued = world.server.services.db.blockingTx {
                query("select length(content) from envelopes where recipient_account = ?", bob.id) { it.getInt(1) }
            }
            step("Bob is offline; the server holds ${queued.size} envelope of ${queued.single()} unreadable bytes")
            bob.sync()
            step("Bob came online and read: \"${bob.messages(alice).single().text}\"")
            alice.sync()
            step("Alice sees the message as ${alice.messages(bob).single().status}")

            bob.sync()
            val mine = alice.engine.contacts.safetyNumbers(bob.id).single().safetyNumber.digits
            val theirs = bob.engine.contacts.safetyNumbers(alice.id).single().safetyNumber.digits
            assertEquals(mine, theirs)
            step("Safety numbers match: ${mine.take(20)}…")

            val data = Random(1).nextBytes(700_000)
            val source = File(alice.root, "holiday.bin").apply { writeBytes(data) }
            val file = alice.engine.transfers.sendFile(bob.id, OutgoingAttachment(source, AttachmentKind.FILE, "application/octet-stream", "holiday.bin"))
            runBlocking { alice.engine.transfers.join(file.id) }
            alice.flush()
            bob.sync()
            bob.engine.transfers.resume(alice.id, file.id)
            await("file download") { bob.chats.message(alice.id, file.id)?.attachment?.status == TransferStatus.DONE }
            assertArrayEquals(data, runBlocking { bob.engine.transfers.open(alice.id, file.id) }.readBytes())
            step("A ${data.size}-byte file went up encrypted, came down and matched")

            alice.connect()
            bob.connect()
            runBlocking { alice.engine.calls.start(bob.id, video = true) }
            await("ringing") { bob.engine.calls.state.value?.phase == CallPhase.INCOMING }
            runBlocking { bob.engine.calls.accept() }
            await("answer") { alice.engine.calls.state.value?.phase == CallPhase.CONNECTING }
            alice.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
            bob.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
            await("connected") { bob.engine.calls.state.value?.phase == CallPhase.CONNECTED }
            await("both connected") { alice.engine.calls.state.value?.phase == CallPhase.CONNECTED }
            assertEquals(alice.engine.calls.state.value!!.securityCode, bob.engine.calls.state.value!!.securityCode)
            step("Video call set up (media simulated); security code on both: ${bob.engine.calls.state.value!!.securityCode}")
            runBlocking { alice.engine.calls.hangUp() }
            await("hang up") { bob.engine.calls.state.value?.phase == CallPhase.ENDED }
            step("Call ended. Scenario complete.")
        }
    }
}

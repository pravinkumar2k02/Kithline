package app.kithline.engine

import app.kithline.common.fromBase64
import app.kithline.model.Content
import app.kithline.model.ContactTrust
import app.kithline.model.MessageStatus
import app.kithline.model.SystemEvent
import app.kithline.network.CertificateMismatch
import app.kithline.network.NetworkFailure
import app.kithline.protocol.ServerAddress
import app.kithline.protocol.SetPhoneRequest
import app.kithline.server.execute
import app.kithline.server.query
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

class MessagingTest {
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

    private val db get() = world.server.services.db

    private fun pair(): Pair<Client, Client> {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        alice.add(bob)
        return alice to bob
    }

    private fun queuedContents(recipient: Client): List<ByteArray> = db.blockingTx {
        query("select content from envelopes where recipient_account = ? order by seq", recipient.id) { it.getBytes(1) }
    }

    @Test
    fun messagesWaitForAnOfflineDeviceAndTheServerCannotReadThem() {
        val (alice, bob) = pair()
        val secret = "the-launch-code-is-sunflower-42"
        val sent = alice.send(bob, secret)
        alice.send(bob, "second")
        assertEquals(MessageStatus.SENT, alice.chats.message(bob.id, sent.id)!!.status)

        val queued = queuedContents(bob)
        assertEquals(2, queued.size)
        for (bytes in queued) {
            val readable = String(bytes, Charsets.ISO_8859_1)
            assertFalse(readable.contains(secret))
            assertFalse(readable.contains("sunflower"))
            assertFalse(readable.contains("Alice"))
        }

        bob.sync()
        assertEquals(listOf(secret, "second"), bob.messages(alice).map { it.text })
        assertEquals("Alice", bob.chats.contact(alice.id)!!.name)
        assertEquals(2, bob.chats.conversation(alice.id)!!.unread)
        assertEquals(ContactTrust.UNVERIFIED, bob.chats.contact(alice.id)!!.trust)
        assertTrue(queuedContents(bob).isEmpty())

        alice.sync()
        assertEquals(MessageStatus.DELIVERED, alice.chats.message(bob.id, sent.id)!!.status)
        bob.engine.messenger.markRead(alice.id)
        bob.flush()
        alice.sync()
        assertEquals(MessageStatus.READ, alice.chats.message(bob.id, sent.id)!!.status)
    }

    @Test
    fun connectedDevicesExchangeInRealTimeWithRepliesReactionsEditsAndDeletes() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        val first = alice.engine.messenger.sendText(bob.id, "first draft")
        await("delivery") { bob.messages(alice).size == 1 }

        val reply = bob.engine.messenger.sendText(alice.id, "replying", replyToId = first.id)
        await("reply") { alice.chats.message(bob.id, reply.id) != null }
        assertEquals("first draft", (alice.chats.message(bob.id, reply.id)!!.content as Content.Text).replyTo!!.excerpt)

        bob.engine.messenger.react(alice.id, first.id, "👍")
        await("reaction") { alice.chats.message(bob.id, first.id)!!.reactions[bob.id] == "👍" }

        alice.engine.messenger.edit(bob.id, first.id, "second draft")
        await("edit") { bob.chats.message(alice.id, first.id)!!.text == "second draft" }
        assertEquals(listOf("first draft"), bob.chats.message(alice.id, first.id)!!.editHistory)

        alice.engine.messenger.deleteForEveryone(bob.id, first.id)
        await("delete") { bob.chats.message(alice.id, first.id)!!.deleted }
        assertNull(bob.chats.message(alice.id, first.id)!!.content)
        assertTrue(bob.chats.message(alice.id, first.id)!!.editHistory.isEmpty())
    }

    @Test
    fun nothingIsSignalledBeforeItIsCommitted() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        // A slow commit: any thread woken too early would look, find nothing and go back to sleep.
        alice.chats.commitDelayMillis = 150
        bob.chats.commitDelayMillis = 150
        val seenAtNotification = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val watcher = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            bob.engine.events.collect { event ->
                if (event is EngineEvent.MessageArrived) {
                    // Read as another thread would, the way the notification code does.
                    val visible = java.util.concurrent.CompletableFuture.supplyAsync {
                        bob.chats.message(event.conversationId, event.messageId) != null
                    }.get()
                    seenAtNotification.add(visible)
                }
            }
        }
        val message = alice.engine.messenger.sendText(bob.id, "are you reading?")
        await("delivered", 10_000) { alice.chats.message(bob.id, message.id)!!.status == MessageStatus.DELIVERED }
        bob.engine.messenger.markRead(alice.id)
        await("read receipt arrives", 10_000) { alice.chats.message(bob.id, message.id)!!.status == MessageStatus.READ }
        watcher.cancel()
        assertEquals(listOf(true), seenAtNotification.toList())
        alice.chats.commitDelayMillis = 0
        bob.chats.commitDelayMillis = 0
    }

    @Test
    fun onlyTheAuthorCanEditOrDeleteAMessage() {
        val (alice, bob) = pair()
        val original = alice.send(bob, "mine")
        bob.sync()
        // A modified client on Bob's side tries to rewrite and delete Alice's message on her phone.
        bob.engine.messenger.react(alice.id, original.id, "x")
        val forged = bob.engine.messenger
        forged.control(alice.id, Content.Edit(original.id, "rewritten"))
        forged.control(alice.id, Content.Delete(original.id))
        bob.flush()
        alice.sync()
        val kept = alice.chats.message(bob.id, original.id)!!
        assertEquals("mine", kept.text)
        assertFalse(kept.deleted)
    }

    @Test
    fun disappearingMessagesExpireOnBothDevices() {
        val (alice, bob) = pair()
        alice.engine.messenger.setDisappearingTimer(bob.id, 60)
        val message = alice.send(bob, "gone soon")
        bob.sync()
        assertEquals(60, bob.chats.conversation(alice.id)!!.disappearingSeconds)
        assertEquals(0, bob.chats.message(alice.id, message.id)!!.expiresAt)
        bob.engine.messenger.markRead(alice.id)
        assertTrue(bob.chats.message(alice.id, message.id)!!.expiresAt > 0)
        alice.clockOffset.set(61_000)
        bob.clockOffset.set(61_000)
        alice.engine.messenger.purgeExpired()
        bob.engine.messenger.purgeExpired()
        assertNull(alice.chats.message(bob.id, message.id))
        assertNull(bob.chats.message(alice.id, message.id))
    }

    @Test
    fun searchRunsOverLocallyDecryptedMessages() {
        val (alice, bob) = pair()
        alice.send(bob, "Dinner on Friday?")
        alice.send(bob, "nothing here")
        bob.sync()
        assertEquals(listOf("Dinner on Friday?"), bob.chats.search("friday").map { it.text })
    }

    @Test
    fun aRedeliveredEnvelopeIsProcessedOnce() {
        val (alice, bob) = pair()
        alice.send(bob, "once")
        db.blockingTx {
            execute(
                """
                insert into envelopes (id, recipient_account, recipient_device, sender_account, sender_device, type, suite,
                    content, client_message_id, server_timestamp, expires_at)
                select id || 'x', recipient_account, recipient_device, sender_account, sender_device, type, suite,
                    content, client_message_id, server_timestamp, expires_at from envelopes where recipient_account = ?
                """,
                bob.id,
            )
        }
        bob.sync()
        assertEquals(listOf("once"), bob.messages(alice).map { it.text })
        assertTrue(bob.notices(alice).isEmpty())
    }

    @Test
    fun aServerThatCorruptsDowngradesOrReattributesAMessageIsDetected() {
        val (alice, bob) = pair()
        val mallory = world.client("Mallory")

        alice.send(bob, "tamper me")
        db.blockingTx {
            execute("update envelopes set content = set_byte(content, length(content) - 3, (get_byte(content, length(content) - 3) + 1) % 256) where recipient_account = ?", bob.id)
        }
        bob.sync()
        assertTrue(bob.messages(alice).isEmpty())
        assertEquals(listOf(SystemEvent.DECRYPTION_FAILED), bob.notices(alice))

        alice.send(bob, "downgrade me")
        db.blockingTx { execute("update envelopes set suite = 0 where recipient_account = ?", bob.id) }
        bob.sync()
        assertTrue(bob.messages(alice).isEmpty())
        assertEquals(2, bob.notices(alice).size)

        alice.send(bob, "reattribute me")
        db.blockingTx { execute("update envelopes set sender_account = ? where recipient_account = ?", mallory.id, bob.id) }
        bob.sync()
        assertTrue(bob.messages(mallory).isEmpty())
        assertTrue(bob.messages(alice).isEmpty())

        alice.send(bob, "still works")
        bob.sync()
        assertEquals(listOf("still works"), bob.messages(alice).map { it.text })
    }

    @Test
    fun groupsAlsoWorkThroughAServer() {
        val (alice, bob) = pair()
        val carol = world.client("Carol")
        alice.add(carol)
        val group = alice.engine.groups.create("Weekend", listOf(bob.id, carol.id)).id
        alice.flush()
        bob.sync()
        carol.sync()
        carol.engine.messenger.sendText(group, "who is driving?")
        carol.flush()
        alice.sync()
        bob.sync()
        assertEquals(listOf("who is driving?"), alice.textsIn(group))
        assertEquals(listOf("who is driving?"), bob.textsIn(group))
        assertTrue(bob.messages(carol).isEmpty())
    }

    @Test
    fun resettingKeysWarnsTheContactAndHoldsMessagesUntilAccepted() {
        val (alice, bob) = pair()
        alice.send(bob, "before")
        bob.sync()
        bob.send(alice, "answer")
        alice.sync()
        alice.engine.contacts.setVerified(bob.id, true)
        val oldNumber = alice.engine.contacts.safetyNumbers(bob.id).single().safetyNumber.digits
        assertEquals(oldNumber, bob.engine.contacts.safetyNumbers(alice.id).single().safetyNumber.digits)

        runBlocking { bob.engine.resetEncryptionKeys() }
        runBlocking { alice.engine.contacts.refresh(bob.id) }
        val contact = alice.chats.contact(bob.id)!!
        assertTrue(contact.keyChangePending)
        assertEquals(ContactTrust.UNVERIFIED, contact.trust)
        assertTrue(SystemEvent.KEY_CHANGED in alice.notices(bob))

        val held = alice.send(bob, "held back")
        assertEquals(MessageStatus.SENDING, alice.chats.message(bob.id, held.id)!!.status)
        assertTrue(queuedContents(bob).isEmpty())

        alice.engine.contacts.acceptKeyChange(bob.id)
        alice.flush()
        assertEquals(MessageStatus.SENT, alice.chats.message(bob.id, held.id)!!.status)
        bob.sync()
        assertEquals("held back", bob.messages(alice).last().text)
        assertFalse(oldNumber == alice.engine.contacts.safetyNumbers(bob.id).single().safetyNumber.digits)
    }

    @Test
    fun aKeySubstitutedByTheServerIsNotUsedSilently() {
        val (alice, bob) = pair()
        val eve = world.client("Eve")
        // The server replaces Bob's published identity and prekeys with someone else's.
        db.blockingTx {
            execute(
                """
                update devices set identity_key = e.identity_key, signed_prekey = e.signed_prekey, signed_prekey_sig = e.signed_prekey_sig,
                    signed_prekey_id = e.signed_prekey_id, last_kyber = e.last_kyber, last_kyber_sig = e.last_kyber_sig, last_kyber_id = e.last_kyber_id
                from (select * from devices where account_id = ?) e where devices.account_id = ?
                """,
                eve.id, bob.id,
            )
            execute("delete from one_time_prekeys where account_id = ?", bob.id)
            execute("delete from one_time_kyber_prekeys where account_id = ?", bob.id)
        }
        // Alice had already seen Bob's real key when she added him.
        val message = alice.send(bob, "for bob only")
        assertEquals(MessageStatus.SENDING, alice.chats.message(bob.id, message.id)!!.status)
        assertTrue(alice.chats.contact(bob.id)!!.keyChangePending)
        assertTrue(queuedContents(bob).isEmpty())
    }

    @Test
    fun contactsCanBeFoundByNumberAndVerifiedByCode() {
        val alice = world.client("Alice")
        val bob = world.client("Bob")
        runBlocking { bob.api().setPhone(SetPhoneRequest("+919000012345", true)) }
        val search = runBlocking { alice.engine.contacts.findByNumber("+91 90000 12345") }!!
        assertEquals(bob.id, search.matches.single().accountId)
        assertFalse(search.matches.single().numberVerified)
        runBlocking { alice.engine.contacts.add(bob.id, phoneE164 = search.e164) }
        assertNull(runBlocking { alice.engine.contacts.findByNumber("not a number") })

        // The number later leads to a different account: warn instead of trusting the match.
        runBlocking { bob.api().setPhone(SetPhoneRequest(null)) }
        val carol = world.client("Carol")
        runBlocking { carol.api().setPhone(SetPhoneRequest("+919000012345", true)) }
        val again = runBlocking { alice.engine.contacts.findByNumber("+919000012345") }!!
        assertEquals(carol.id, again.matches.single().accountId)
        assertEquals(bob.id, again.previousOwner!!.accountId)

        val dave = world.client("Dave")
        val added = runBlocking { dave.engine.contacts.addFromCode(bob.engine.contacts.myCode(), scannedInPerson = true) }
        assertEquals(true, added.codeMatched)
        assertEquals(ContactTrust.VERIFIED, added.contact.trust)
        val wrong = bob.engine.contacts.myCode().copy(identitySha256 = "0".repeat(64))
        val erin = world.client("Erin")
        val suspicious = runBlocking { erin.engine.contacts.addFromCode(wrong, scannedInPerson = true) }
        assertEquals(false, suspicious.codeMatched)
        assertTrue(suspicious.contact.keyChangePending)
    }

    @Test
    fun blockingStopsDeliveryInBothTheServerAndTheClient() {
        val (alice, bob) = pair()
        alice.send(bob, "hello")
        bob.sync()
        runBlocking { bob.engine.contacts.setBlocked(alice.id, true) }
        alice.send(bob, "are you there")
        bob.sync()
        assertEquals(listOf("hello"), bob.messages(alice).map { it.text })
    }

    @Test
    fun logoutAndRevocationRemoveAuthorisationAndLocalData() {
        val (alice, bob) = pair()
        alice.send(bob, "hi")
        val api = alice.api()
        runBlocking { alice.engine.logout() }
        assertNull(alice.engine.account)
        assertTrue(alice.secrets.snapshot().isEmpty())
        assertThrows(Exception::class.java) { runBlocking { api.devices() } }

        // Remote revocation: the server forgets Bob's device while Bob is connected.
        bob.connect()
        val bobId = bob.id
        runBlocking { world.server.services.accounts.removeDevice(bobId, 1) }
        await("revoked device wipes itself") { bob.engine.account == null }
        assertTrue(bob.secrets.snapshot().isEmpty())
        assertTrue(bob.chats.conversations().isEmpty())
    }

    @Test
    fun theClientRefusesAServerWithTheWrongCertificate() {
        val stranger = world.client("Stranger", register = false)
        val wrong = ServerAddress(world.address.url, "ab".repeat(32))
        assertThrows(CertificateMismatch::class.java) { runBlocking { stranger.engine.register(wrong, "x", "y") } }
        val unreachable = ServerAddress("https://127.0.0.1:1", world.address.certificateSha256)
        assertThrows(NetworkFailure::class.java) { runBlocking { stranger.engine.register(unreachable, "x", "y") } }
        assertNull(stranger.engine.account)
        assertNotNull(world.address.certificateSha256!!.length.also { assertEquals(64, it) })
        runBlocking { stranger.engine.register(world.address, "x", "y") }
        assertEquals(32, stranger.engine.contacts.myCode().identitySha256!!.length / 2)
        assertTrue(stranger.engine.contacts.myCode().identitySha256!!.isNotEmpty())
        assertEquals(26, stranger.id.length)
        "".fromBase64()
    }
}

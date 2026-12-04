package app.kithline.engine

import app.kithline.common.Bytes
import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.crypto.RelayBox
import app.kithline.crypto.RelaySigningKey
import app.kithline.model.AttachmentKind
import app.kithline.model.CallSignal
import app.kithline.model.Content
import app.kithline.model.ContactCode
import app.kithline.model.ContactTrust
import app.kithline.model.HangupReason
import app.kithline.model.MessageStatus
import app.kithline.model.SystemEvent
import app.kithline.model.TransferStatus
import app.kithline.network.ApiFailure
import app.kithline.network.relay.EventSigner
import app.kithline.network.relay.Nostr
import app.kithline.network.relay.NostrEvent
import app.kithline.protocol.EnvelopeType
import app.kithline.protocol.Protocol
import app.kithline.protocol.SigningPayloads
import app.kithline.testing.TestRelay
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Rule
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.rules.Timeout

private const val MESSAGE_KIND = 4944
private const val BUNDLE_KIND = 30078
private const val CHUNK_KIND = 4946

/** Two or three real clients with no server at all: only a relay that must learn nothing. */
class RelayTest {
    @get:Rule
    val limit: Timeout = Timeout.seconds(120)

    private val world = RelayWorld()
    private val relay = world.relay
    private val peers = world.peers

    @After
    fun stop() = world.close()

    private fun client(name: String): Client = world.client(name)

    private fun pair(): Pair<Client, Client> {
        val alice = client("Alice")
        val bob = client("Bob")
        alice.addByCode(bob)
        return alice to bob
    }

    private fun Client.texts(with: Client) = textsIn(with.id)

    private fun Client.relayKey() = engine.api.ownRelayKey()!!

    private fun relayMessages() = relay.seen().filter { it.kind == MESSAGE_KIND }

    @Test
    fun twoPhonesTalkThroughARelayThatStoresNeitherSenderNorContent() {
        val (alice, bob) = pair()
        assertTrue(alice.engine.serverless)
        assertEquals(ContactTrust.VERIFIED, alice.chats.contact(bob.id)!!.trust)
        // The code carries the name, so the contact is not just a number before they write.
        assertEquals("Bob", alice.chats.contact(bob.id)!!.name)

        val sent = alice.send(bob, "meet at noon MARKER-7f3a")
        assertEquals(MessageStatus.SENT, alice.chats.message(bob.id, sent.id)!!.status)
        bob.sync()
        assertEquals(listOf("meet at noon MARKER-7f3a"), bob.texts(alice))
        assertEquals("Alice", bob.chats.contact(alice.id)!!.profileName)

        bob.flush()
        alice.sync()
        assertEquals(MessageStatus.DELIVERED, alice.chats.message(bob.id, sent.id)!!.status)
        bob.send(alice, "on my way")
        alice.sync()
        assertEquals(listOf("meet at noon MARKER-7f3a", "on my way"), alice.texts(bob))
        assertEquals(alice.engine.contacts.safetyNumbers(bob.id).single().safetyNumber.digits, bob.engine.contacts.safetyNumbers(alice.id).single().safetyNumber.digits)

        val messages = relayMessages()
        assertTrue(messages.size >= 3)
        val visible = messages.joinToString("\n")
        for (secret in listOf("MARKER", "on my way", "Alice", alice.id, bob.id)) assertFalse(secret, visible.contains(secret))
        // Every event is signed by a key used once, and names only who should receive it.
        assertEquals(messages.size, messages.map { it.pubkey }.toSet().size)
        assertTrue(messages.none { it.pubkey == alice.relayKey() || it.pubkey == bob.relayKey() })
        assertEquals(setOf(alice.relayKey(), bob.relayKey()), messages.mapNotNull { it.tag("p") }.toSet())
    }

    @Test
    fun messagesAreNotSentOnTheConnectionThatListensForTheSender() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        alice.engine.messenger.sendText(bob.id, "one")
        // Bob learns where Alice can be reached from her first message.
        await("first arrives") { bob.texts(alice) == listOf("one") }
        bob.engine.messenger.sendText(alice.id, "two")
        await("answer arrives") { alice.texts(bob) == listOf("one", "two") }
        assertTrue(relayMessages().isNotEmpty())
        assertTrue(relay.attributable(MESSAGE_KIND).isEmpty())
    }

    @Test
    fun aContactCodeCarriesAnyNameSafely() {
        val code = ContactCode("0".repeat(26), "a".repeat(64), "b".repeat(64), "Zoë & the <crew> 100%")
        assertEquals(code, ContactCode.parse(code.toUri()))
        assertFalse(code.toUri().contains(' '))
        assertEquals(null, ContactCode.parse(code.copy(name = null).toUri() + "&n=%zz")!!.name)
        assertEquals("ab", ContactCode.parse(code.copy(name = "a\u202eb").toUri())!!.name)
    }

    @Test
    fun aChangedRelayListIsToldTheAccountsKeys() {
        val alice = client("Alice")
        TestRelay().use { second ->
            alice.engine.saveRelaySettings(RelaySettings(relays = listOf(second.url)))
            assertTrue(second.stored().isEmpty())
            runBlocking { alice.engine.maintain() }
            assertEquals(listOf(alice.relayKey()), second.stored().filter { it.kind == BUNDLE_KIND }.map { it.pubkey })
        }
    }

    @Test
    fun messagesWaitOnTheRelayAndArriveOnceInOrder() {
        val (alice, bob) = pair()
        val texts = listOf("one", "two", "three", "four", "five")
        texts.forEach { alice.send(bob, it) }

        bob.connect()
        await("backlog") { bob.texts(alice).size == texts.size }
        assertEquals(texts, bob.texts(alice))
        bob.disconnect()
        bob.connect()
        alice.send(bob, "six")
        await("live message") { bob.texts(alice).size == 6 }
        assertEquals(texts + "six", bob.texts(alice))
        assertTrue(bob.notices(alice).none { it == SystemEvent.DECRYPTION_FAILED })
    }

    @Test
    fun conversationIsLiveAndSurvivesADroppedConnection() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        val first = alice.engine.messenger.sendText(bob.id, "are you there")
        await("delivered") { alice.chats.message(bob.id, first.id)!!.status == MessageStatus.DELIVERED }

        relay.dropConnections()
        val second = bob.engine.messenger.sendText(alice.id, "still here")
        await("after reconnecting", 40_000) { alice.texts(bob).contains("still here") }
        await("receipt") { bob.chats.message(alice.id, second.id)!!.status == MessageStatus.DELIVERED }
    }

    @Test
    fun aMessageIsKeptUntilARelayAcceptsIt() {
        val (alice, bob) = pair()
        relay.refusing = true
        val message = alice.send(bob, "patience")
        assertEquals(MessageStatus.SENDING, alice.chats.message(bob.id, message.id)!!.status)
        relay.refusing = false
        alice.flush()
        assertEquals(MessageStatus.SENT, alice.chats.message(bob.id, message.id)!!.status)
        bob.sync()
        assertEquals(listOf("patience"), bob.texts(alice))
    }

    @Test
    fun forgedImpersonatedAndReplayedEventsChangeNothing() {
        val (alice, bob) = pair()
        alice.send(bob, "genuine")
        bob.sync()
        val genuine = relayMessages().single { it.tag("p") == bob.relayKey() }
        val noticesBefore = bob.notices(alice)

        // Changed on the way: the signature no longer fits.
        relay.inject(genuine.copy(content = genuine.content.reversed()))
        // Replayed under a new envelope.
        relay.inject(throwawayEvent(bob.relayKey(), genuine.content))
        // Readable by Bob but claiming to be Alice, without Alice's signature.
        relay.inject(throwawayEvent(bob.relayKey(), impersonation(claiming = alice, to = bob)))
        // Rubbish.
        relay.inject(throwawayEvent(bob.relayKey(), Bytes.random(300).toBase64()))
        bob.sync()

        assertEquals(listOf("genuine"), bob.texts(alice))
        assertEquals(noticesBefore, bob.notices(alice))
        alice.send(bob, "still works")
        bob.sync()
        assertEquals(listOf("genuine", "still works"), bob.texts(alice))
    }

    @Test
    fun aCodeCannotPointAnAccountAtSomeoneElsesKey() {
        val (alice, bob) = pair()
        val eve = client("Eve")
        val forged = bob.engine.contacts.myCode().copy(relayKey = eve.relayKey())
        assertThrows(IllegalArgumentException::class.java) { runBlocking { alice.engine.contacts.addFromCode(forged, true) } }
        // Without the code there is no way to find an account.
        val stranger = client("Stranger")
        val failure = assertThrows(ApiFailure::class.java) { runBlocking { stranger.engine.contacts.add(bob.id) } }
        assertEquals("account_unknown", failure.code)
    }

    @Test
    fun resettingKeysIsAnnouncedAndHoldsTheContactsMessagesUntilAccepted() {
        val (alice, bob) = pair()
        alice.send(bob, "before")
        bob.sync()
        bob.send(alice, "answer")
        alice.sync()
        val oldNumber = alice.engine.contacts.safetyNumbers(bob.id).single().safetyNumber.digits

        runBlocking { bob.engine.resetEncryptionKeys() }
        bob.flush()
        alice.sync()
        assertTrue(alice.chats.contact(bob.id)!!.keyChangePending)
        assertTrue(SystemEvent.KEY_CHANGED in alice.notices(bob))

        val held = alice.send(bob, "held back")
        assertEquals(MessageStatus.SENDING, alice.chats.message(bob.id, held.id)!!.status)
        alice.engine.contacts.acceptKeyChange(bob.id)
        alice.flush()
        bob.sync()
        assertEquals("held back", bob.texts(alice).last())
        assertFalse(oldNumber == alice.engine.contacts.safetyNumbers(bob.id).single().safetyNumber.digits)
    }

    @Test
    fun aBlockedContactIsIgnored() {
        val (alice, bob) = pair()
        alice.send(bob, "hello")
        bob.sync()
        runBlocking { bob.engine.contacts.setBlocked(alice.id, true) }
        alice.send(bob, "let me in")
        bob.sync()
        assertEquals(listOf("hello"), bob.texts(alice))
    }

    @Test
    fun settingsThatCannotWorkAreRefusedAndACallRelayIsPassedOn() {
        val alice = client("Alice")
        val engine = alice.engine
        assertEquals(RelayProblem.NO_RELAY, engine.relayProblem(RelaySettings(relays = emptyList())))
        for (bad in listOf("https://relay.example", "ws://relay.example", "relay.example")) {
            assertEquals(bad, RelayProblem.BAD_RELAY, engine.relayProblem(RelaySettings(relays = listOf(bad))))
        }
        assertEquals(null, engine.relayProblem(RelaySettings()))
        assertEquals(RelayProblem.BAD_CALL_RELAY, engine.relayProblem(RelaySettings(turnUrl = "turn:host.example:80")))
        assertEquals(RelayProblem.BAD_CALL_RELAY, engine.relayProblem(RelaySettings(turnUrl = "https://x", turnUser = "u", turnPassword = "p")))
        val settings = RelaySettings(
            relays = listOf(relay.url), turnUrl = "turn:host.example:80\nturns:host.example:443?transport=tcp",
            turnUser = "someone", turnPassword = "secret",
        )
        assertEquals(null, engine.relayProblem(settings))
        engine.saveRelaySettings(settings)
        val ice = runBlocking { engine.api.iceConfig() }
        assertEquals(settings.callRelays, ice.servers.last().urls)
        assertEquals("someone", ice.servers.last().username)
    }

    private fun source(client: Client, bytes: ByteArray, name: String) = File(client.root, "outgoing-$name").apply { writeBytes(bytes) }

    private fun Client.status(with: Client, id: String) = chats.message(with.id, id)!!.attachment!!.status

    private fun sendFile(from: Client, to: Client, bytes: ByteArray, preview: ByteArray? = null): String {
        val message = from.engine.transfers.sendFile(
            to.id,
            OutgoingAttachment(
                source(from, bytes, "photo.jpg"), AttachmentKind.IMAGE, "image/jpeg", "photo.jpg",
                preview = preview?.let { source(from, it, "preview.jpg") },
            ),
        )
        runBlocking { from.engine.transfers.join(message.id) }
        from.flush()
        return message.id
    }

    @Test
    fun filesGoStraightFromPhoneToPhone() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        val bytes = "PLAINTEXT-MARKER".toByteArray() + Random(1).nextBytes(2_500_000)
        val preview = Random(2).nextBytes(4000)
        val id = sendFile(alice, bob, bytes, preview)

        await("preview arrives by itself") { bob.chats.message(alice.id, id)?.attachment?.previewPath != null }
        assertArrayEquals(preview, runBlocking { bob.engine.transfers.open(alice.id, id, preview = true) }.readBytes())
        bob.engine.transfers.resume(alice.id, id)
        await("download") { bob.status(alice, id) == TransferStatus.DONE }
        assertArrayEquals(bytes, runBlocking { bob.engine.transfers.open(alice.id, id) }.readBytes())
        assertTrue(peers.candidatesReceived.get() > 0)
        // A file this large is never left on a relay, which carries only the negotiation.
        assertTrue(relay.seen().sumOf { it.content.length } < bytes.size / 2)
    }

    @Test
    fun anInterruptedDirectTransferContinuesWhereItStopped() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        val bytes = Random(3).nextBytes(3_000_000)
        val id = sendFile(alice, bob, bytes)
        await("message") { bob.chats.message(alice.id, id) != null }

        peers.cutAfter = 200_000
        bob.engine.transfers.resume(alice.id, id)
        await("interrupted") { peers.cutAfter == null && bob.status(alice, id) == TransferStatus.QUEUED }
        val soFar = peers.delivered.get()
        assertTrue(soFar in 100_000..200_000)
        // Hearing from the sender again is enough to carry on.
        alice.engine.messenger.sendText(bob.id, "back")
        await("completed") { bob.status(alice, id) == TransferStatus.DONE }
        assertArrayEquals(bytes, runBlocking { bob.engine.transfers.open(alice.id, id) }.readBytes())
        val size = (bob.chats.message(alice.id, id)!!.content as Content.File).attachment.cipherSize
        assertTrue("not sent twice", peers.delivered.get() <= size + 64 * 1024)
    }

    @Test
    fun onlyTheRecipientCanFetchAFileAndADeletedFileIsReportedGone() {
        val (alice, bob) = pair()
        val carol = client("Carol")
        carol.addByCode(alice)
        alice.connect()
        bob.connect()
        carol.connect()
        val id = sendFile(alice, bob, Random(4).nextBytes(2_500_000))
        await("message") { bob.chats.message(alice.id, id) != null }
        val pointer = (bob.chats.message(alice.id, id)!!.content as Content.File).attachment

        val refused = assertThrows(ApiFailure::class.java) {
            runBlocking { carol.engine.peerFiles.receive(alice.id, pointer.attachmentId, 0, pointer.cipherSize) {} }
        }
        assertEquals("peer_no_longer_has_file", refused.code)

        alice.engine.messenger.deleteForMe(bob.id, id)
        bob.engine.transfers.resume(alice.id, id)
        await("gone") { bob.status(alice, id) == TransferStatus.FAILED }
    }

    @Test
    fun aSmallFileWaitsOnTheRelayForARecipientWhoIsAway() {
        val (alice, bob) = pair()
        val bytes = "PLAINTEXT-MARKER".toByteArray() + Random(11).nextBytes(500_000)
        val preview = Random(12).nextBytes(30_000)
        val id = sendFile(alice, bob, bytes, preview)
        assertEquals(TransferStatus.DONE, alice.status(bob, id))
        // The sender's app is closed from here on, and the two never connect to each other.
        bob.sync()
        bob.engine.transfers.resume(alice.id, id)
        await("download") { bob.status(alice, id) == TransferStatus.DONE }
        assertArrayEquals(bytes, runBlocking { bob.engine.transfers.open(alice.id, id) }.readBytes())
        await("preview") { bob.chats.message(alice.id, id)!!.attachment!!.previewPath != null }
        assertArrayEquals(preview, runBlocking { bob.engine.transfers.open(alice.id, id, preview = true) }.readBytes())
        assertEquals(0L, peers.delivered.get())
        val pieces = relay.stored().filter { it.kind == CHUNK_KIND }
        assertTrue(pieces.size > 10)
        // Pieces are ciphertext under one-time keys, none large enough to be refused.
        assertTrue(pieces.all { it.content.length < 70_000 && it.tag("expiration") != null })
        assertEquals(pieces.size, pieces.map { it.pubkey }.toSet().size)
        assertTrue(pieces.none { String(it.content.fromBase64(), Charsets.ISO_8859_1).contains("PLAINTEXT-MARKER") })
    }

    @Test
    fun aPieceTheRelaysLostOrChangedIsFetchedFromTheSenderInstead() {
        val (alice, bob) = pair()
        val bytes = Random(13).nextBytes(200_000)
        val id = sendFile(alice, bob, bytes)
        relay.forget { it.kind == CHUNK_KIND && it.content.length < 60_000 }
        alice.connect()
        bob.connect()
        await("message") { bob.chats.message(alice.id, id) != null }
        bob.engine.transfers.resume(alice.id, id)
        await("download") { bob.status(alice, id) == TransferStatus.DONE }
        assertArrayEquals(bytes, runBlocking { bob.engine.transfers.open(alice.id, id) }.readBytes())
        assertTrue(peers.delivered.get() > 0)
    }

    @Test
    fun theCallRelayIsUsedForCallsOnlyAndSwitchingItOffKeepsItsDetails() {
        val (alice, bob) = pair()
        for (client in listOf(alice, bob)) {
            client.engine.saveRelaySettings(
                RelaySettings(relays = listOf(relay.url), turnUrl = "turn:relay.example:3478", turnUser = "u", turnPassword = "p"),
            )
        }
        fun addresses(ice: List<app.kithline.protocol.IceServer>) = ice.flatMap { it.urls }
        assertTrue("turn:relay.example:3478" in addresses(runBlocking { alice.engine.api.iceConfig() }.servers))

        alice.connect()
        bob.connect()
        val id = sendFile(alice, bob, Random(14).nextBytes(2_500_000))
        await("message") { bob.chats.message(alice.id, id) != null }
        bob.engine.transfers.resume(alice.id, id)
        await("download") { bob.status(alice, id) == TransferStatus.DONE }
        assertTrue(peers.configurations.isNotEmpty())
        assertTrue(peers.configurations.all { config -> addresses(config.servers).none { it.startsWith("turn") } })
        assertTrue(peers.configurations.all { config -> addresses(config.servers).any { it.startsWith("stun") } })

        val off = alice.engine.relaySettings().copy(turnEnabled = false)
        alice.engine.saveRelaySettings(off)
        assertEquals("turn:relay.example:3478", alice.engine.relaySettings().turnUrl)
        assertEquals("p", alice.engine.relaySettings().turnPassword)
        assertTrue(addresses(runBlocking { alice.engine.api.iceConfig() }.servers).none { it.startsWith("turn") })
    }

    @Test
    fun largeFilesUseTheCallRelayOnlyWhenAllowed() {
        val (alice, bob) = pair()
        val allowed = RelaySettings(
            relays = listOf(relay.url), turnUrl = "turn:relay.example:3478", turnUser = "u", turnPassword = "p", turnForFiles = true,
        )
        alice.engine.saveRelaySettings(allowed)
        bob.engine.saveRelaySettings(allowed)
        alice.connect()
        bob.connect()
        val id = sendFile(alice, bob, Random(15).nextBytes(2_500_000))
        await("message") { bob.chats.message(alice.id, id) != null }
        bob.engine.transfers.resume(alice.id, id)
        await("download") { bob.status(alice, id) == TransferStatus.DONE }
        assertTrue(peers.configurations.size >= 2)
        assertTrue(peers.configurations.all { config -> config.servers.any { "turn:relay.example:3478" in it.urls } })

        // Switching the call relay off takes it away from files too, and the choice is remembered.
        alice.engine.saveRelaySettings(allowed.copy(turnEnabled = false))
        assertFalse(alice.engine.api.relayCarriesFiles)
        assertTrue(alice.engine.relaySettings().turnForFiles)
        assertTrue(ExpressTurn.apply(alice.engine.relaySettings(), "user", "secret", "")!!.usesCallRelayForFiles)
    }

    @Test
    fun expressTurnCredentialsBecomeCallRelaySettings() {
        val base = RelaySettings(turnEnabled = false)
        val applied = ExpressTurn.apply(base, " user1 ", "secret", "free.expressturn.com:3478")!!
        assertEquals(listOf("turn:free.expressturn.com:3478", "turn:free.expressturn.com:3478?transport=tcp"), applied.callRelays)
        assertEquals("user1", applied.turnUser)
        assertTrue(applied.usesCallRelay)
        assertEquals(null, client("Alice").engine.relayProblem(applied.copy(relays = listOf(relay.url))))
        assertEquals(null, ExpressTurn.apply(base, "", "secret", ""))
        // A page cannot point calls anywhere else.
        assertTrue(ExpressTurn.apply(base, "u", "p", "turn:evil.example:3478")!!.callRelays.all { "free.expressturn.com" in it })
        assertTrue(ExpressTurn.isOwnPage("https://www.expressturn.com/#dashboard"))
        for (other in listOf("http://www.expressturn.com/", "https://expressturn.com.evil.example/", "https://evilexpressturn.com/", "javascript:alert(1)")) {
            assertFalse(other, ExpressTurn.isOwnPage(other))
        }
    }

    @Test
    fun callsAreSetUpThroughTheRelay() {
        val (alice, bob) = pair()
        alice.connect()
        bob.connect()
        runBlocking { alice.engine.calls.start(bob.id, video = true) }
        await("ringing") { bob.engine.calls.state.value?.phase == CallPhase.INCOMING }
        runBlocking { bob.engine.calls.accept() }
        await("answered") { alice.engine.calls.state.value?.phase == CallPhase.CONNECTING }
        alice.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
        bob.calls.media!!.listener.onConnection(MediaConnection.CONNECTED)
        await("connected") { alice.engine.calls.state.value?.phase == CallPhase.CONNECTED }
        assertArrayEquals(alice.calls.media!!.key, bob.calls.media!!.key)
        await("candidates cross") { alice.calls.media!!.candidates.isNotEmpty() && bob.calls.media!!.candidates.isNotEmpty() }

        // Recording still needs the other side's agreement.
        runBlocking { alice.engine.calls.requestRecording(lawNoticeAccepted = true) }
        await("asked") { bob.engine.calls.state.value?.recording is RecordingStatus.AwaitingMe }
        assertFalse(alice.calls.recording)
        runBlocking { alice.engine.calls.hangUp() }
        await("ended") { bob.engine.calls.state.value?.phase == CallPhase.ENDED }
        assertEquals(HangupReason.HANGUP, bob.engine.calls.state.value!!.endReason)
        val visible = relay.seen().joinToString("\n") { it.content }
        assertFalse(visible.contains("candidate:"))
        assertFalse(visible.contains("fingerprint"))
    }

    // --- Playing the attacker ---

    private fun oneTimeSigner(): EventSigner {
        val key = RelaySigningKey(RelaySigningKey.newSecret())
        return object : EventSigner {
            override val publicKey = key.publicKey
            override fun sign(hash: ByteArray) = key.sign(hash)
        }
    }

    private fun throwawayEvent(to: String, content: String): NostrEvent =
        Nostr.sign(oneTimeSigner(), System.currentTimeMillis() / 1000, MESSAGE_KIND, listOf(listOf("p", to)), content)

    /** A message sealed correctly to [to] that names [claiming] as sender but is signed by a stranger. */
    private fun impersonation(claiming: Client, to: Client): String {
        val published = relay.stored().single { it.kind == BUNDLE_KIND && it.pubkey == to.relayKey() }
        val box = (Protocol.json.parseToJsonElement(published.content) as JsonObject).getValue("boxKey").jsonPrimitive.content
        val stranger = RelaySigningKey(RelaySigningKey.newSecret())
        val body = Bytes.random(200)
        val signed = SigningPayloads.relayEnvelope(
            to.relayKey(), claiming.relayKey(), box, EnvelopeType.SIGNAL, Protocol.SUITE_PQXDH_TRIPLE_RATCHET, "forged-message-1", body,
        )
        val message = buildJsonObject {
            put("v", 1)
            put("from", claiming.relayKey())
            put("box", box)
            put("to", to.relayKey())
            put("type", EnvelopeType.SIGNAL)
            put("suite", Protocol.SUITE_PQXDH_TRIPLE_RATCHET)
            put("id", "forged-message-1")
            put("at", System.currentTimeMillis())
            put("ct", body.toBase64())
            put("sig", stranger.sign(Bytes.sha256(signed)).toBase64())
        }
        return RelayBox.seal(box.fromBase64(), message.toString().toByteArray(), to.relayKey().toByteArray()).toBase64()
    }
}

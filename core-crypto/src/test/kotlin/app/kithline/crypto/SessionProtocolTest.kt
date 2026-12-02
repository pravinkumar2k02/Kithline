package app.kithline.crypto

import app.kithline.common.toBase64
import app.kithline.protocol.DeviceKeys
import app.kithline.protocol.DevicePreKeyBundle
import app.kithline.protocol.EnvelopeType
import app.kithline.testing.InMemorySecretStore
import java.util.UUID
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.signal.libsignal.protocol.message.PreKeySignalMessage

private class Device(val accountId: String) {
    val store = InMemorySecretStore()
    val crypto = DeviceCrypto(store).also { it.createIdentity() }
    val address = PeerAddress(accountId, 1)
    var keys: DeviceKeys = crypto.publishableKeys(oneTimeCount = 3)
    private var served = 0

    /** What the server would hand out: one-time keys while they last, then the last-resort key. */
    fun bundle(): DevicePreKeyBundle {
        val index = served++
        return DevicePreKeyBundle(
            1, keys.registrationId, keys.identityKey, keys.signedPreKey,
            keys.oneTimePreKeys.getOrNull(index),
            keys.oneTimeKyberPreKeys.getOrNull(index) ?: keys.lastResortKyberPreKey,
        )
    }

    fun reset() {
        keys = crypto.resetIdentity(3)
        served = 0
    }
}

private fun Device.sendTo(other: Device, text: String): EncryptedPayload = crypto.encrypt(other.address, text.toByteArray())

private fun Device.receive(from: Device, payload: EncryptedPayload) = String(crypto.decrypt(from.address, payload.type, payload.body))

class SessionProtocolTest {
    private val alice = Device("ALICE")
    private val bob = Device("BOB")

    private fun connect() {
        alice.crypto.processBundle(bob.accountId, bob.bundle())
        assertEquals("hello", bob.receive(alice, alice.sendTo(bob, "hello")))
        assertEquals("hi", alice.receive(bob, bob.sendTo(alice, "hi")))
    }

    @Test
    fun sessionUsesPqxdhAndThePostQuantumRatchet() {
        alice.crypto.processBundle(bob.accountId, bob.bundle())
        val first = alice.sendTo(bob, "first")
        assertEquals(EnvelopeType.PREKEY, first.type)
        val parsed = PreKeySignalMessage(first.body)
        assertEquals(4, parsed.messageVersion)
        assertTrue("PQ ratchet missing", parsed.whisperMessage.pqRatchet.isNotEmpty())
        assertEquals("first", bob.receive(alice, first))

        val reply = bob.sendTo(alice, "reply")
        assertEquals(EnvelopeType.SIGNAL, reply.type)
        assertEquals("reply", alice.receive(bob, reply))
        assertEquals(EnvelopeType.SIGNAL, alice.sendTo(bob, "second").type)
    }

    @Test
    fun lostAndReorderedMessagesStillDecrypt() {
        connect()
        val messages = (1..8).map { alice.sendTo(bob, "m$it") }
        for (index in listOf(7, 0, 4, 2)) assertEquals("m${index + 1}", bob.receive(alice, messages[index]))
        // A long gap, then a late arrival.
        repeat(50) { alice.sendTo(bob, "dropped") }
        assertEquals("late", bob.receive(alice, alice.sendTo(bob, "late")))
        assertEquals("m2", bob.receive(alice, messages[1]))
    }

    @Test
    fun replayedMessagesAreRejected() {
        alice.crypto.processBundle(bob.accountId, bob.bundle())
        val first = alice.sendTo(bob, "first")
        bob.receive(alice, first)
        assertThrows(CryptoException.Replay::class.java) { bob.receive(alice, first) }
        alice.receive(bob, bob.sendTo(alice, "ack"))
        val next = alice.sendTo(bob, "next")
        bob.receive(alice, next)
        assertThrows(CryptoException.Replay::class.java) { bob.receive(alice, next) }
    }

    @Test
    fun aReplayedHandshakeOnTheLastResortKeyIsRejected() {
        val exhausted = Device("CAROL").apply { repeat(3) { bundle() } }
        alice.crypto.processBundle(exhausted.accountId, exhausted.bundle())
        val first = alice.sendTo(exhausted, "only once")
        exhausted.receive(alice, first)
        // Even if the session is thrown away, the same handshake cannot be accepted again.
        exhausted.crypto.deleteSession(alice.address)
        assertThrows(CryptoException::class.java) { exhausted.receive(alice, first) }
    }

    @Test
    fun corruptedAndRandomInputIsRejectedWithoutDamagingTheSession() {
        connect()
        val message = alice.sendTo(bob, "intact")
        val random = Random(7)
        repeat(120) {
            val damaged = message.body.copyOf()
            val at = random.nextInt(damaged.size)
            damaged[at] = (damaged[at].toInt() xor (1 shl random.nextInt(8))).toByte()
            assertThrows(CryptoException::class.java) { bob.crypto.decrypt(alice.address, message.type, damaged) }
        }
        repeat(200) {
            val noise = random.nextBytes(random.nextInt(0, 600))
            val type = listOf(EnvelopeType.PREKEY, EnvelopeType.SIGNAL, EnvelopeType.SENDER_KEY, 99).random(random)
            assertThrows(CryptoException::class.java) { bob.crypto.decrypt(alice.address, type, noise) }
        }
        for (length in 0 until message.body.size step 7) {
            assertThrows(CryptoException::class.java) {
                bob.crypto.decrypt(alice.address, message.type, message.body.copyOf(length))
            }
        }
        assertEquals("intact", bob.receive(alice, message))
    }

    @Test
    fun olderProtocolVersionsAreRefused() {
        alice.crypto.processBundle(bob.accountId, bob.bundle())
        val first = alice.sendTo(bob, "x")
        assertEquals(0x44, first.body[0].toInt())
        val downgraded = first.body.copyOf().also { it[0] = 0x33 }
        assertThrows(CryptoException::class.java) { bob.crypto.decrypt(alice.address, first.type, downgraded) }
        assertEquals("x", bob.receive(alice, first))
    }

    @Test
    fun aTamperedPrekeyBundleIsRejected() {
        val bundle = bob.bundle()
        val forgedSigned = bundle.copy(signedPreKey = bundle.signedPreKey.copy(signature = ByteArray(64).toBase64()))
        assertThrows(CryptoException.Invalid::class.java) { alice.crypto.processBundle(bob.accountId, forgedSigned) }
        val forgedKyber = bundle.copy(kyberPreKey = bundle.kyberPreKey.copy(signature = ByteArray(64).toBase64()))
        assertThrows(CryptoException.Invalid::class.java) { alice.crypto.processBundle(bob.accountId, forgedKyber) }
        assertFalse(alice.crypto.hasSession(bob.address))
    }

    @Test
    fun aChangedIdentityBlocksSendingUntilAccepted() {
        connect()
        val before = alice.crypto.safetyNumber("ALICE", bob.address)!!.digits
        bob.reset()
        bob.crypto.processBundle(alice.accountId, alice.bundle())

        // Incoming messages under the new key are readable, and the change is flagged.
        assertEquals("new phone", alice.receive(bob, bob.sendTo(alice, "new phone")))
        assertTrue(alice.crypto.hasPendingIdentityChange("BOB"))
        assertThrows(CryptoException.UntrustedIdentity::class.java) { alice.sendTo(bob, "secret") }

        alice.crypto.acceptIdentityChange("BOB")
        assertEquals("secret", bob.receive(alice, alice.sendTo(bob, "secret")))
        assertNotEquals(before, alice.crypto.safetyNumber("ALICE", bob.address)!!.digits)
    }

    @Test
    fun aSubstitutedBundleIsCaughtByTheIdentityCheck() {
        connect()
        val impostor = Device("BOB")
        alice.crypto.deleteSession(bob.address)
        assertThrows(CryptoException.UntrustedIdentity::class.java) { alice.crypto.processBundle("BOB", impostor.bundle()) }
        assertTrue(alice.crypto.hasPendingIdentityChange("BOB"))
    }

    @Test
    fun safetyNumbersAgreeBetweenTheTwoEnds() {
        connect()
        val mine = alice.crypto.safetyNumber("ALICE", bob.address)!!
        val theirs = bob.crypto.safetyNumber("BOB", alice.address)!!
        assertEquals(mine.digits, theirs.digits)
        assertEquals(60, mine.digits.length)
        assertTrue(alice.crypto.matchesScannedSafetyNumber("ALICE", bob.address, theirs.scannable))
        val unrelated = Device("EVE").also { it.crypto.processBundle("ALICE", alice.bundle()) }
        val wrong = unrelated.crypto.safetyNumber("EVE", alice.address)!!
        assertFalse(alice.crypto.matchesScannedSafetyNumber("ALICE", bob.address, wrong.scannable))
        assertFalse(alice.crypto.matchesScannedSafetyNumber("ALICE", bob.address, byteArrayOf(1, 2, 3)))
    }

    @Test
    fun anAbortedTransactionLeavesTheRatchetUntouched() {
        connect()
        val message = alice.sendTo(bob, "keep me")
        assertThrows(IllegalStateException::class.java) {
            bob.store.transaction {
                bob.receive(alice, message)
                error("saving the message failed")
            }
        }
        assertEquals("keep me", bob.receive(alice, message))
    }

    @Test
    fun senderKeysEncryptOnceForAGroup() {
        val carol = Device("CAROL")
        val distributionId = UUID.randomUUID()
        val distribution = alice.crypto.senderKeyDistribution(alice.address, distributionId)
        bob.crypto.processSenderKeyDistribution(alice.address, distribution)

        val message = alice.crypto.groupEncrypt(alice.address, distributionId, "to all".toByteArray())
        assertArrayEquals("to all".toByteArray(), bob.crypto.groupDecrypt(alice.address, message))
        assertThrows(CryptoException.Replay::class.java) { bob.crypto.groupDecrypt(alice.address, message) }
        assertThrows(CryptoException::class.java) { carol.crypto.groupDecrypt(alice.address, message) }
        val forged = message.copyOf().also { it[it.size - 1] = (it.last() + 1).toByte() }
        assertThrows(CryptoException::class.java) { bob.crypto.groupDecrypt(alice.address, forged) }
    }

    @Test
    fun paddingHidesExactLengths() {
        connect()
        val short = alice.sendTo(bob, "a").body.size
        val longer = alice.sendTo(bob, "a".repeat(150)).body.size
        assertTrue(kotlin.math.abs(short - longer) < Padding.BLOCK / 2)
        for (size in 0..600 step 13) {
            val data = Random.nextBytes(size)
            val padded = Padding.pad(data)
            assertEquals(0, padded.size % Padding.BLOCK)
            assertArrayEquals(data, Padding.unpad(padded))
        }
        assertThrows(CryptoException.Invalid::class.java) { Padding.unpad(ByteArray(Padding.BLOCK)) }
        assertThrows(CryptoException.Invalid::class.java) { Padding.unpad(ByteArray(0)) }
    }
}

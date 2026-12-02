package app.kithline.crypto

import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.protocol.DeviceKeys
import app.kithline.protocol.DevicePreKeyBundle
import app.kithline.protocol.EnvelopeType
import app.kithline.protocol.Protocol
import app.kithline.protocol.PublicPreKey
import app.kithline.protocol.SignedPublicKey
import app.kithline.protocol.UploadKeysRequest
import java.nio.ByteBuffer
import java.util.UUID
import org.signal.libsignal.protocol.DuplicateMessageException
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidVersionException
import org.signal.libsignal.protocol.LegacyMessageException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.SessionBuilder
import org.signal.libsignal.protocol.SessionCipher
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.UntrustedIdentityException
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.fingerprint.NumericFingerprintGenerator
import org.signal.libsignal.protocol.groups.GroupCipher
import org.signal.libsignal.protocol.groups.GroupSessionBuilder
import org.signal.libsignal.protocol.kem.KEMKeyPair
import org.signal.libsignal.protocol.kem.KEMKeyType
import org.signal.libsignal.protocol.kem.KEMPublicKey
import org.signal.libsignal.protocol.message.PreKeySignalMessage
import org.signal.libsignal.protocol.message.SenderKeyDistributionMessage
import org.signal.libsignal.protocol.message.SignalMessage
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyBundle
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SignedPreKeyRecord
import org.signal.libsignal.protocol.util.KeyHelper

class EncryptedPayload(val type: Int, val body: ByteArray, val registrationId: Int)

/** [digits] is compared by eye; [scannable] is compared by QR code. */
class SafetyNumber(val digits: String, val scannable: ByteArray)

private const val NEXT_PREKEY = "nextPreKeyId"
private const val NEXT_KYBER = "nextKyberId"
private const val NEXT_SIGNED = "nextSignedId"
private const val FINGERPRINT_ITERATIONS = 5200
private const val FINGERPRINT_VERSION = 2
private const val OLD_KEY_RETENTION_MS = 30L * 24 * 60 * 60 * 1000

/**
 * The only door to the cryptography of one device. All protocol work is done by Signal's libsignal:
 * PQXDH for session setup, the Triple Ratchet for messages, sender keys for groups.
 *
 * Every method is atomic with respect to [SecretStore].
 */
class DeviceCrypto(private val store: SecretStore, private val clock: () -> Long = System::currentTimeMillis) {
    private val signal = PersistentSignalStore(store)

    private fun PeerAddress.signal() = SignalProtocolAddress(accountId, deviceId)

    private inline fun <T> atomic(crossinline block: () -> T): T = store.transaction { block() }

    // --- Local identity and published keys ---

    fun hasIdentity(): Boolean = store.get(Namespaces.LOCAL, LOCAL_IDENTITY) != null

    fun createIdentity() = atomic {
        check(!hasIdentity()) { "identity already exists" }
        writeNewIdentity()
    }

    private fun writeNewIdentity() {
        store.put(Namespaces.LOCAL, LOCAL_IDENTITY, IdentityKeyPair.generate().serialize())
        store.put(Namespaces.LOCAL, LOCAL_REGISTRATION_ID, intBytes(KeyHelper.generateRegistrationId(false)))
    }

    fun identityKey(): ByteArray = atomic { signal.identityKeyPair.publicKey.serialize() }

    fun registrationId(): Int = atomic { signal.localRegistrationId }

    /** Generates and stores the private halves of everything a newly registered device publishes. */
    fun publishableKeys(oneTimeCount: Int = 100): DeviceKeys = atomic {
        DeviceKeys(
            registrationId = signal.localRegistrationId,
            identityKey = signal.identityKeyPair.publicKey.serialize().toBase64(),
            signedPreKey = newSignedPreKey(),
            lastResortKyberPreKey = newKyberKey(lastResort = true),
            oneTimePreKeys = List(oneTimeCount) { newPreKey() },
            oneTimeKyberPreKeys = List(oneTimeCount) { newKyberKey(lastResort = false) },
        )
    }

    fun newOneTimeKeys(preKeys: Int, kyberKeys: Int): UploadKeysRequest = atomic {
        UploadKeysRequest(
            oneTimePreKeys = List(preKeys) { newPreKey() },
            oneTimeKyberPreKeys = List(kyberKeys) { newKyberKey(lastResort = false) },
        )
    }

    /** Rotates the medium-term keys and erases ones old enough that no queued message needs them. */
    fun rotateSignedKeys(): UploadKeysRequest = atomic {
        val cutoff = clock() - OLD_KEY_RETENTION_MS
        signal.loadSignedPreKeys().filter { it.timestamp < cutoff }.forEach { signal.removeSignedPreKey(it.id) }
        store.keys(Namespaces.LAST_RESORT_KYBER).forEach { id ->
            val record = KyberPreKeyRecord(store.get(Namespaces.LAST_RESORT_KYBER, id)!!)
            if (record.timestamp < cutoff) store.delete(Namespaces.LAST_RESORT_KYBER, id)
        }
        UploadKeysRequest(signedPreKey = newSignedPreKey(), lastResortKyberPreKey = newKyberKey(lastResort = true))
    }

    fun newestSignedPreKeyAgeMillis(): Long = atomic {
        val newest = signal.loadSignedPreKeys().maxOfOrNull { it.timestamp } ?: 0
        clock() - newest
    }

    /** "Reset encryption keys": a new identity. All sessions and prekeys are erased. */
    fun resetIdentity(oneTimeCount: Int = 100): DeviceKeys = atomic {
        listOf(
            Namespaces.SESSION, Namespaces.PREKEY, Namespaces.SIGNED_PREKEY, Namespaces.KYBER_PREKEY,
            Namespaces.LAST_RESORT_KYBER, Namespaces.KYBER_BASE_KEYS, Namespaces.SENDER_KEY,
        ).forEach { namespace -> store.keys(namespace).forEach { store.delete(namespace, it) } }
        writeNewIdentity()
        publishableKeys(oneTimeCount)
    }

    private fun nextId(counter: String): Int {
        val id = store.get(Namespaces.LOCAL, counter)?.let { ByteBuffer.wrap(it).int } ?: 1
        store.put(Namespaces.LOCAL, counter, intBytes(if (id >= 0x7ffffffe) 1 else id + 1))
        return id
    }

    private fun newPreKey(): PublicPreKey {
        val id = nextId(NEXT_PREKEY)
        val pair = ECKeyPair.generate()
        signal.storePreKey(id, PreKeyRecord(id, pair))
        return PublicPreKey(id, pair.publicKey.serialize().toBase64())
    }

    private fun newSignedPreKey(): SignedPublicKey {
        val id = nextId(NEXT_SIGNED)
        val pair = ECKeyPair.generate()
        val signature = signal.identityKeyPair.privateKey.calculateSignature(pair.publicKey.serialize())
        signal.storeSignedPreKey(id, SignedPreKeyRecord(id, clock(), pair, signature))
        return SignedPublicKey(id, pair.publicKey.serialize().toBase64(), signature.toBase64())
    }

    private fun newKyberKey(lastResort: Boolean): SignedPublicKey {
        val id = nextId(NEXT_KYBER)
        val pair = KEMKeyPair.generate(KEMKeyType.KYBER_1024)
        val signature = signal.identityKeyPair.privateKey.calculateSignature(pair.publicKey.serialize())
        val record = KyberPreKeyRecord(id, clock(), pair, signature)
        if (lastResort) {
            store.put(Namespaces.LAST_RESORT_KYBER, "$id", record.serialize())
        } else {
            signal.storeKyberPreKey(id, record)
        }
        return SignedPublicKey(id, pair.publicKey.serialize().toBase64(), signature.toBase64())
    }

    // --- Sessions ---

    fun hasSession(address: PeerAddress): Boolean = atomic { signal.containsSession(address.signal()) }

    fun sessionDevices(accountId: String): List<Int> = atomic {
        store.keys(Namespaces.SESSION).mapNotNull(PeerAddress::parse).filter { it.accountId == accountId }
            .map { it.deviceId }.sorted()
    }

    fun deleteSession(address: PeerAddress) = atomic { signal.deleteSession(address.signal()) }

    /** Verifies the bundle's signatures and runs PQXDH. */
    fun processBundle(accountId: String, bundle: DevicePreKeyBundle) {
        val address = PeerAddress(accountId, bundle.deviceId)
        val identity = parseIdentity(bundle.identityKey)
        try {
            atomic {
                val preKey = bundle.preKey
                val libsignalBundle = PreKeyBundle(
                    bundle.registrationId,
                    bundle.deviceId,
                    preKey?.id ?: PreKeyBundle.NULL_PRE_KEY_ID,
                    preKey?.let { ECPublicKey(it.publicKey.fromBase64()) },
                    bundle.signedPreKey.id,
                    ECPublicKey(bundle.signedPreKey.publicKey.fromBase64()),
                    bundle.signedPreKey.signature.fromBase64(),
                    identity,
                    bundle.kyberPreKey.id,
                    KEMPublicKey(bundle.kyberPreKey.publicKey.fromBase64()),
                    bundle.kyberPreKey.signature.fromBase64(),
                )
                SessionBuilder(signal, address.signal()).process(libsignalBundle)
            }
        } catch (_: UntrustedIdentityException) {
            recordIdentity(address, identity.serialize())
            throw CryptoException.UntrustedIdentity(address, identity.serialize())
        } catch (e: CryptoException) {
            throw e
        } catch (e: Exception) {
            throw CryptoException.Invalid("prekey bundle rejected", e)
        }
    }

    fun encrypt(address: PeerAddress, plaintext: ByteArray): EncryptedPayload = try {
        atomic {
            val message = SessionCipher(signal, address.signal()).encrypt(Padding.pad(plaintext))
            val record = signal.loadSession(address.signal()) ?: throw CryptoException.NoSession()
            if (record.sessionVersion < Protocol.MIN_SIGNAL_SESSION_VERSION) throw CryptoException.Downgrade("old session")
            EncryptedPayload(message.type, message.serialize(), record.remoteRegistrationId)
        }
    } catch (_: NoSessionException) {
        throw CryptoException.NoSession()
    } catch (_: UntrustedIdentityException) {
        throw CryptoException.UntrustedIdentity(address, peerIdentity(address))
    }

    fun decrypt(address: PeerAddress, type: Int, body: ByteArray): ByteArray = translating(address) {
        atomic {
            val cipher = SessionCipher(signal, address.signal())
            val padded = when (type) {
                EnvelopeType.PREKEY -> {
                    val message = PreKeySignalMessage(body)
                    requireModern(message.messageVersion, message.whisperMessage.pqRatchet)
                    cipher.decrypt(message)
                }
                EnvelopeType.SIGNAL -> {
                    val message = SignalMessage(body)
                    requireModern(message.messageVersion, message.pqRatchet)
                    cipher.decrypt(message)
                }
                else -> throw CryptoException.Invalid("unknown message type")
            }
            Padding.unpad(padded)
        }
    }

    /** Refuses classical-only sessions: both PQXDH and the post-quantum ratchet must be present. */
    private fun requireModern(version: Int, pqRatchet: ByteArray?) {
        if (version < Protocol.MIN_SIGNAL_SESSION_VERSION) throw CryptoException.Downgrade("message version $version")
        if (pqRatchet == null || pqRatchet.isEmpty()) throw CryptoException.Downgrade("no post-quantum ratchet")
    }

    private fun <T> translating(address: PeerAddress, block: () -> T): T = try {
        block()
    } catch (e: CryptoException) {
        throw e
    } catch (_: DuplicateMessageException) {
        throw CryptoException.Replay()
    } catch (_: ReusedBaseKeyException) {
        throw CryptoException.Replay()
    } catch (_: NoSessionException) {
        throw CryptoException.NoSession()
    } catch (e: LegacyMessageException) {
        throw CryptoException.Downgrade("legacy message")
    } catch (e: InvalidVersionException) {
        throw CryptoException.Downgrade("unknown version")
    } catch (_: UntrustedIdentityException) {
        throw CryptoException.UntrustedIdentity(address, null)
    } catch (e: Exception) {
        throw CryptoException.Invalid(e.javaClass.simpleName, e)
    } catch (e: AssertionError) {
        throw CryptoException.Invalid("rejected by libsignal", e)
    }

    // --- Peer identities ---

    private fun parseIdentity(base64: String): IdentityKey = try {
        IdentityKey(base64.fromBase64())
    } catch (e: Exception) {
        throw CryptoException.Invalid("identity key", e)
    }

    fun peerIdentity(address: PeerAddress): ByteArray? = atomic { store.get(Namespaces.PEER_IDENTITY, address.toString()) }

    fun knownDevices(accountId: String): List<Int> = atomic {
        store.keys(Namespaces.PEER_IDENTITY).mapNotNull(PeerAddress::parse).filter { it.accountId == accountId }
            .map { it.deviceId }.sorted()
    }

    /** Notes a key seen outside a session (directory, QR). Returns true if it replaced another. */
    fun recordIdentity(address: PeerAddress, identityKey: ByteArray): Boolean = atomic {
        val before = store.get(Namespaces.PEER_IDENTITY, address.toString())
        signal.saveIdentity(address.signal(), IdentityKey(identityKey))
        before != null && !before.contentEquals(identityKey)
    }

    fun hasPendingIdentityChange(accountId: String): Boolean = atomic {
        store.keys(Namespaces.IDENTITY_CHANGE).any { PeerAddress.parse(it)?.accountId == accountId }
    }

    /** The user has seen the warning. Sessions made under the old key are discarded. */
    fun acceptIdentityChange(accountId: String) = atomic {
        store.keys(Namespaces.IDENTITY_CHANGE).mapNotNull(PeerAddress::parse).filter { it.accountId == accountId }.forEach {
            store.delete(Namespaces.IDENTITY_CHANGE, it.toString())
            val session = signal.loadSession(it.signal())
            val current = signal.getIdentity(it.signal())
            if (session != null && runCatching { session.remoteIdentityKey }.getOrNull() != current) {
                signal.deleteSession(it.signal())
            }
        }
    }

    fun forgetDevice(address: PeerAddress) = atomic {
        signal.deleteSession(address.signal())
        store.delete(Namespaces.PEER_IDENTITY, address.toString())
        store.delete(Namespaces.IDENTITY_CHANGE, address.toString())
    }

    fun safetyNumber(localAccountId: String, remote: PeerAddress): SafetyNumber? = atomic {
        val remoteKey = signal.getIdentity(remote.signal()) ?: return@atomic null
        val fingerprint = NumericFingerprintGenerator(FINGERPRINT_ITERATIONS).createFor(
            FINGERPRINT_VERSION,
            localAccountId.toByteArray(),
            signal.identityKeyPair.publicKey,
            remote.accountId.toByteArray(),
            remoteKey,
        )
        SafetyNumber(fingerprint.displayableFingerprint.displayText, fingerprint.scannableFingerprint.serialized)
    }

    fun matchesScannedSafetyNumber(localAccountId: String, remote: PeerAddress, scanned: ByteArray): Boolean = atomic {
        val remoteKey = signal.getIdentity(remote.signal()) ?: return@atomic false
        val fingerprint = NumericFingerprintGenerator(FINGERPRINT_ITERATIONS).createFor(
            FINGERPRINT_VERSION,
            localAccountId.toByteArray(),
            signal.identityKeyPair.publicKey,
            remote.accountId.toByteArray(),
            remoteKey,
        )
        runCatching { fingerprint.scannableFingerprint.compareTo(scanned) }.getOrDefault(false)
    }

    // --- Groups (sender keys) ---

    fun senderKeyDistribution(self: PeerAddress, distributionId: UUID): ByteArray = atomic {
        GroupSessionBuilder(signal).create(self.signal(), distributionId).serialize()
    }

    fun processSenderKeyDistribution(sender: PeerAddress, distribution: ByteArray) = translating(sender) {
        atomic { GroupSessionBuilder(signal).process(sender.signal(), SenderKeyDistributionMessage(distribution)) }
    }

    fun groupEncrypt(self: PeerAddress, distributionId: UUID, plaintext: ByteArray): ByteArray = try {
        atomic { GroupCipher(signal, self.signal()).encrypt(distributionId, Padding.pad(plaintext)).serialize() }
    } catch (_: NoSessionException) {
        throw CryptoException.NoSession()
    }

    fun groupDecrypt(sender: PeerAddress, body: ByteArray): ByteArray = translating(sender) {
        atomic { Padding.unpad(GroupCipher(signal, sender.signal()).decrypt(body)) }
    }

    private fun intBytes(value: Int): ByteArray = ByteBuffer.allocate(4).putInt(value).array()
}

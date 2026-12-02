package app.kithline.crypto

import java.nio.ByteBuffer
import java.util.UUID
import org.signal.libsignal.protocol.IdentityKey
import org.signal.libsignal.protocol.IdentityKeyPair
import org.signal.libsignal.protocol.InvalidKeyIdException
import org.signal.libsignal.protocol.NoSessionException
import org.signal.libsignal.protocol.ReusedBaseKeyException
import org.signal.libsignal.protocol.SignalProtocolAddress
import org.signal.libsignal.protocol.ecc.ECPublicKey
import org.signal.libsignal.protocol.groups.state.SenderKeyRecord
import org.signal.libsignal.protocol.state.IdentityKeyStore
import org.signal.libsignal.protocol.state.KyberPreKeyRecord
import org.signal.libsignal.protocol.state.PreKeyRecord
import org.signal.libsignal.protocol.state.SessionRecord
import org.signal.libsignal.protocol.state.SignalProtocolStore
import org.signal.libsignal.protocol.state.SignedPreKeyRecord

internal object Namespaces {
    const val LOCAL = "local"
    const val PEER_IDENTITY = "peerIdentity"
    const val IDENTITY_CHANGE = "identityChange"
    const val SESSION = "session"
    const val PREKEY = "preKey"
    const val SIGNED_PREKEY = "signedPreKey"
    const val KYBER_PREKEY = "kyberPreKey"
    const val LAST_RESORT_KYBER = "lastResortKyber"
    const val KYBER_BASE_KEYS = "kyberBaseKeys"
    const val SENDER_KEY = "senderKey"
}

internal const val LOCAL_IDENTITY = "identity"
internal const val LOCAL_REGISTRATION_ID = "registrationId"

/**
 * libsignal's stores on top of [SecretStore].
 *
 * Identity policy: the first key seen for a device is trusted (TOFU). A different key is accepted
 * for receiving, so that nothing is silently lost, but is recorded as an unacknowledged change that
 * blocks sending until the user accepts it.
 */
internal class PersistentSignalStore(private val store: SecretStore) : SignalProtocolStore {

    private fun SignalProtocolAddress.key() = "$name.$deviceId"

    override fun getIdentityKeyPair(): IdentityKeyPair =
        IdentityKeyPair(store.get(Namespaces.LOCAL, LOCAL_IDENTITY) ?: error("identity not created"))

    override fun getLocalRegistrationId(): Int =
        ByteBuffer.wrap(store.get(Namespaces.LOCAL, LOCAL_REGISTRATION_ID) ?: error("identity not created")).int

    override fun saveIdentity(address: SignalProtocolAddress, identityKey: IdentityKey): IdentityKeyStore.IdentityChange {
        val key = address.key()
        val previous = store.get(Namespaces.PEER_IDENTITY, key)
        val serialized = identityKey.serialize()
        if (previous != null && previous.contentEquals(serialized)) return IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        store.put(Namespaces.PEER_IDENTITY, key, serialized)
        return if (previous == null) {
            IdentityKeyStore.IdentityChange.NEW_OR_UNCHANGED
        } else {
            store.put(Namespaces.IDENTITY_CHANGE, key, previous)
            IdentityKeyStore.IdentityChange.REPLACED_EXISTING
        }
    }

    override fun isTrustedIdentity(
        address: SignalProtocolAddress,
        identityKey: IdentityKey,
        direction: IdentityKeyStore.Direction,
    ): Boolean {
        if (direction == IdentityKeyStore.Direction.RECEIVING) return true
        val key = address.key()
        val known = store.get(Namespaces.PEER_IDENTITY, key) ?: return true
        return known.contentEquals(identityKey.serialize()) && store.get(Namespaces.IDENTITY_CHANGE, key) == null
    }

    override fun getIdentity(address: SignalProtocolAddress): IdentityKey? =
        store.get(Namespaces.PEER_IDENTITY, address.key())?.let { IdentityKey(it) }

    override fun loadPreKey(preKeyId: Int): PreKeyRecord =
        PreKeyRecord(store.get(Namespaces.PREKEY, "$preKeyId") ?: throw InvalidKeyIdException("no prekey"))

    override fun storePreKey(preKeyId: Int, record: PreKeyRecord) = store.put(Namespaces.PREKEY, "$preKeyId", record.serialize())

    override fun containsPreKey(preKeyId: Int): Boolean = store.get(Namespaces.PREKEY, "$preKeyId") != null

    /** Consumed one-time keys are erased, which is part of forward secrecy. */
    override fun removePreKey(preKeyId: Int) = store.delete(Namespaces.PREKEY, "$preKeyId")

    override fun loadSignedPreKey(signedPreKeyId: Int): SignedPreKeyRecord =
        SignedPreKeyRecord(store.get(Namespaces.SIGNED_PREKEY, "$signedPreKeyId") ?: throw InvalidKeyIdException("no signed prekey"))

    override fun loadSignedPreKeys(): List<SignedPreKeyRecord> =
        store.keys(Namespaces.SIGNED_PREKEY).mapNotNull { id -> store.get(Namespaces.SIGNED_PREKEY, id)?.let { SignedPreKeyRecord(it) } }

    override fun storeSignedPreKey(signedPreKeyId: Int, record: SignedPreKeyRecord) =
        store.put(Namespaces.SIGNED_PREKEY, "$signedPreKeyId", record.serialize())

    override fun containsSignedPreKey(signedPreKeyId: Int): Boolean = store.get(Namespaces.SIGNED_PREKEY, "$signedPreKeyId") != null

    override fun removeSignedPreKey(signedPreKeyId: Int) = store.delete(Namespaces.SIGNED_PREKEY, "$signedPreKeyId")

    override fun loadKyberPreKey(kyberPreKeyId: Int): KyberPreKeyRecord {
        val bytes = store.get(Namespaces.KYBER_PREKEY, "$kyberPreKeyId")
            ?: store.get(Namespaces.LAST_RESORT_KYBER, "$kyberPreKeyId")
            ?: throw InvalidKeyIdException("no kyber prekey")
        return KyberPreKeyRecord(bytes)
    }

    override fun loadKyberPreKeys(): List<KyberPreKeyRecord> =
        listOf(Namespaces.KYBER_PREKEY, Namespaces.LAST_RESORT_KYBER).flatMap { namespace ->
            store.keys(namespace).mapNotNull { id -> store.get(namespace, id)?.let { KyberPreKeyRecord(it) } }
        }

    override fun storeKyberPreKey(kyberPreKeyId: Int, record: KyberPreKeyRecord) =
        store.put(Namespaces.KYBER_PREKEY, "$kyberPreKeyId", record.serialize())

    override fun containsKyberPreKey(kyberPreKeyId: Int): Boolean =
        store.get(Namespaces.KYBER_PREKEY, "$kyberPreKeyId") != null ||
            store.get(Namespaces.LAST_RESORT_KYBER, "$kyberPreKeyId") != null

    /**
     * A one-time Kyber key is erased once used. The last-resort key stays, so the base keys that
     * have used it are remembered and a replayed handshake is rejected.
     */
    override fun markKyberPreKeyUsed(kyberPreKeyId: Int, signedPreKeyId: Int, baseKey: ECPublicKey) {
        if (store.get(Namespaces.LAST_RESORT_KYBER, "$kyberPreKeyId") == null) {
            store.delete(Namespaces.KYBER_PREKEY, "$kyberPreKeyId")
            return
        }
        val record = "$kyberPreKeyId/$signedPreKeyId/${baseKey.serialize().joinToString("") { "%02x".format(it) }}"
        if (store.get(Namespaces.KYBER_BASE_KEYS, record) != null) throw ReusedBaseKeyException()
        store.put(Namespaces.KYBER_BASE_KEYS, record, byteArrayOf(1))
    }

    override fun loadSession(address: SignalProtocolAddress): SessionRecord? =
        store.get(Namespaces.SESSION, address.key())?.let { SessionRecord(it) }

    override fun loadExistingSessions(addresses: List<SignalProtocolAddress>): List<SessionRecord> =
        addresses.map { loadSession(it) ?: throw NoSessionException(it, "no session") }

    override fun getSubDeviceSessions(name: String): List<Int> =
        store.keys(Namespaces.SESSION).mapNotNull(PeerAddress::parse)
            .filter { it.accountId == name && it.deviceId != 1 }
            .map { it.deviceId }

    override fun storeSession(address: SignalProtocolAddress, record: SessionRecord) =
        store.put(Namespaces.SESSION, address.key(), record.serialize())

    override fun containsSession(address: SignalProtocolAddress): Boolean = loadSession(address)?.hasSenderChain() == true

    override fun deleteSession(address: SignalProtocolAddress) = store.delete(Namespaces.SESSION, address.key())

    override fun deleteAllSessions(name: String) {
        store.keys(Namespaces.SESSION).filter { PeerAddress.parse(it)?.accountId == name }
            .forEach { store.delete(Namespaces.SESSION, it) }
    }

    override fun storeSenderKey(sender: SignalProtocolAddress, distributionId: UUID, record: SenderKeyRecord) =
        store.put(Namespaces.SENDER_KEY, "${sender.key()}/$distributionId", record.serialize())

    override fun loadSenderKey(sender: SignalProtocolAddress, distributionId: UUID): SenderKeyRecord? =
        store.get(Namespaces.SENDER_KEY, "${sender.key()}/$distributionId")?.let { SenderKeyRecord(it) }
}

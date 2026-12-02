package app.kithline.crypto

import app.kithline.common.Bytes
import app.kithline.common.fromHex
import app.kithline.common.toHex
import fr.acinq.secp256k1.Secp256k1
import org.signal.libsignal.protocol.ecc.ECKeyPair
import org.signal.libsignal.protocol.ecc.ECPrivateKey
import org.signal.libsignal.protocol.ecc.ECPublicKey

/**
 * Keys used only to move messages through public relays. They protect who is talking to whom and
 * prove which account sent something; message secrecy comes from the libsignal session inside.
 */
class RelaySigningKey(private val secret: ByteArray) {
    init {
        require(Secp256k1.secKeyVerify(secret)) { "bad signing key" }
    }

    /** The x-only public key of BIP-340, in hex. */
    val publicKey: String = Secp256k1.pubKeyCompress(Secp256k1.pubkeyCreate(secret)).copyOfRange(1, 33).toHex()

    fun sign(hash: ByteArray): ByteArray = Secp256k1.signSchnorr(hash, secret, Bytes.random(32))

    companion object {
        fun newSecret(): ByteArray {
            while (true) {
                val candidate = Bytes.random(32)
                if (Secp256k1.secKeyVerify(candidate)) return candidate
            }
        }

        fun verify(publicKeyHex: String, hash: ByteArray, signature: ByteArray): Boolean = runCatching {
            signature.size == 64 && Secp256k1.verifySchnorr(signature, hash, publicKeyHex.fromHex())
        }.getOrDefault(false)
    }
}

/** Public-key encryption to one recipient (libsignal's HPKE), so relays cannot read routing details. */
object RelayBox {
    private val INFO = "kithline/relay-seal/v1".toByteArray()

    /** A new box key pair as (private, public). */
    fun newKeyPair(): Pair<ByteArray, ByteArray> = ECKeyPair.generate().let { it.privateKey.serialize() to it.publicKey.serialize() }

    fun seal(recipientPublicKey: ByteArray, plaintext: ByteArray, context: ByteArray): ByteArray = try {
        ECPublicKey(recipientPublicKey).seal(plaintext, INFO, context)
    } catch (e: Exception) {
        throw CryptoException.Invalid("could not seal", e)
    }

    fun open(privateKey: ByteArray, sealed: ByteArray, context: ByteArray): ByteArray = try {
        ECPrivateKey(privateKey).open(sealed, INFO, context)
    } catch (e: Exception) {
        throw CryptoException.Invalid("could not open", e)
    } catch (e: AssertionError) {
        throw CryptoException.Invalid("could not open", e)
    }
}

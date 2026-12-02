package app.kithline.crypto

/**
 * Persistence for secret protocol state (identity keys, prekeys, sessions). Implementations must
 * encrypt at rest. [transaction] must be atomic: a ratchet must never advance without the message
 * it decrypted being saved, and the reverse.
 */
interface SecretStore {
    fun get(namespace: String, key: String): ByteArray?
    fun put(namespace: String, key: String, value: ByteArray)
    fun delete(namespace: String, key: String)
    fun keys(namespace: String): List<String>
    fun clear()
    fun <T> transaction(block: () -> T): T
}

/** One device of one account. */
data class PeerAddress(val accountId: String, val deviceId: Int) {
    override fun toString() = "$accountId.$deviceId"

    companion object {
        fun parse(value: String): PeerAddress? {
            val device = value.substringAfterLast('.', "").toIntOrNull() ?: return null
            return PeerAddress(value.substringBeforeLast('.'), device)
        }
    }
}

sealed class CryptoException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The ciphertext was already decrypted once. */
    class Replay : CryptoException("message replayed")

    /** The peer's identity key differs from the one the user accepted. */
    class UntrustedIdentity(val address: PeerAddress, val identityKey: ByteArray?) : CryptoException("identity key changed")

    /** An older or unknown protocol version or suite was offered. */
    class Downgrade(detail: String) : CryptoException("protocol downgrade refused: $detail")

    class NoSession : CryptoException("no session")

    /** Corrupt, forged or otherwise unusable input. */
    class Invalid(detail: String, cause: Throwable? = null) : CryptoException("invalid ciphertext: $detail", cause)
}

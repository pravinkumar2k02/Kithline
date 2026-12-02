package app.kithline.protocol

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import kotlinx.serialization.Serializable

@Serializable
data class ChallengeResponse(val challengeId: String, val nonce: String, val expiresAt: Long)

@Serializable
data class PublicPreKey(val id: Int, val publicKey: String)

@Serializable
data class SignedPublicKey(val id: Int, val publicKey: String, val signature: String)

/** Public half of a device's cryptographic identity. Private keys never leave the device. */
@Serializable
data class DeviceKeys(
    val registrationId: Int,
    val identityKey: String,
    val signedPreKey: SignedPublicKey,
    val lastResortKyberPreKey: SignedPublicKey,
    val oneTimePreKeys: List<PublicPreKey>,
    val oneTimeKyberPreKeys: List<SignedPublicKey>,
)

@Serializable
data class DeviceDescriptor(val name: String, val platform: String)

/** [authPublicKey] is an X.509 SubjectPublicKeyInfo P-256 key; [signature] is ECDSA with SHA-256. */
@Serializable
data class RegisterRequest(
    val challengeId: String,
    val authPublicKey: String,
    val signature: String,
    val device: DeviceDescriptor,
    val keys: DeviceKeys,
)

@Serializable
data class LoginRequest(val challengeId: String, val accountId: String, val deviceId: Int, val signature: String)

@Serializable
data class SessionResponse(val accountId: String, val deviceId: Int, val accessToken: String, val expiresAt: Long)

/**
 * Canonical, domain-separated byte strings signed by the device authentication key. Every field is
 * length-prefixed, so two different field lists never produce the same bytes.
 */
object SigningPayloads {
    private fun encode(domain: String, vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            for (part in listOf(domain.toByteArray(Charsets.UTF_8), *parts)) {
                data.writeInt(part.size)
                data.write(part)
            }
        }
        return out.toByteArray()
    }

    fun register(nonce: ByteArray, authPublicKey: ByteArray, identityKey: ByteArray): ByteArray =
        encode("kithline/register/v1", nonce, authPublicKey, identityKey)

    fun login(nonce: ByteArray, accountId: String, deviceId: Int): ByteArray =
        encode("kithline/login/v1", nonce, accountId.toByteArray(), deviceId.toString().toByteArray())

    fun linkRequest(nonce: ByteArray, authPublicKey: ByteArray, identityKey: ByteArray): ByteArray =
        encode("kithline/link-request/v1", nonce, authPublicKey, identityKey)

    fun linkStatus(nonce: ByteArray, requestId: String): ByteArray =
        encode("kithline/link-status/v1", nonce, requestId.toByteArray())

    /** Covers every field of a message sent through public relays, binding it to the sender's account key. */
    fun relayEnvelope(
        to: String, from: String, boxKey: String, type: Int, suite: Int, messageId: String, groupId: String, content: ByteArray,
    ): ByteArray = encode(
        "kithline/relay-envelope/v1", to.toByteArray(), from.toByteArray(), boxKey.toByteArray(), type.toString().toByteArray(),
        suite.toString().toByteArray(), messageId.toByteArray(), groupId.toByteArray(), content,
    )

    fun replaceIdentity(nonce: ByteArray, identityKey: ByteArray): ByteArray =
        encode("kithline/replace-identity/v1", nonce, identityKey)
}

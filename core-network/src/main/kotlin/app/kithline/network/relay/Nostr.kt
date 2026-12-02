package app.kithline.network.relay

import app.kithline.common.Bytes
import app.kithline.common.fromHex
import app.kithline.common.toHex
import app.kithline.protocol.Protocol
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonArray

/** An event of the Nostr protocol (NIP-01), the format public relays accept. */
@Serializable
data class NostrEvent(
    val id: String,
    val pubkey: String,
    @SerialName("created_at") val createdAt: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val sig: String,
) {
    fun tag(name: String): String? = tags.firstOrNull { it.size >= 2 && it[0] == name }?.get(1)
}

@Serializable
data class NostrFilter(
    val kinds: List<Int>? = null,
    val authors: List<String>? = null,
    @SerialName("#p") val recipients: List<String>? = null,
    @SerialName("#d") val identifiers: List<String>? = null,
    val since: Long? = null,
    val limit: Int? = null,
)

/** Holds an account or one-time signing key. */
interface EventSigner {
    val publicKey: String
    fun sign(hash: ByteArray): ByteArray
}

fun interface SignatureVerifier {
    fun verify(publicKeyHex: String, hash: ByteArray, signature: ByteArray): Boolean
}

object Nostr {
    fun hash(publicKey: String, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): ByteArray {
        val canonical = buildJsonArray {
            add(0)
            add(publicKey)
            add(createdAt)
            add(kind)
            addJsonArray { tags.forEach { tag -> addJsonArray { tag.forEach { add(it) } } } }
            add(JsonPrimitive(content))
        }
        return Bytes.sha256(Protocol.json.encodeToString(JsonArray.serializer(), canonical).toByteArray(Charsets.UTF_8))
    }

    fun sign(signer: EventSigner, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): NostrEvent {
        val hash = hash(signer.publicKey, createdAt, kind, tags, content)
        return NostrEvent(hash.toHex(), signer.publicKey, createdAt, kind, tags, content, signer.sign(hash).toHex())
    }

    /** Relays are not trusted: the id must be the hash of the event and the signature must match. */
    fun isAuthentic(event: NostrEvent, verifier: SignatureVerifier): Boolean = runCatching {
        val hash = hash(event.pubkey, event.createdAt, event.kind, event.tags, event.content)
        hash.toHex() == event.id && verifier.verify(event.pubkey, hash, event.sig.fromHex())
    }.getOrDefault(false)
}

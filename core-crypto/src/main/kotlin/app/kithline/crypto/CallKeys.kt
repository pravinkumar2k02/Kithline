package app.kithline.crypto

import app.kithline.common.Bytes
import com.google.crypto.tink.subtle.Hkdf
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteBuffer

/** Key derivation for the media-frame encryption layered over DTLS-SRTP. */
object CallKeys {
    const val SECRET_BYTES = 32

    fun newSecret(): ByteArray = Bytes.random(SECRET_BYTES)

    /**
     * Both parties contribute a random secret sent inside their encrypted messaging session, and
     * the result is bound to the call and to both identity keys.
     */
    fun mediaKey(
        offerSecret: ByteArray,
        answerSecret: ByteArray,
        callId: String,
        identityA: ByteArray,
        identityB: ByteArray,
    ): ByteArray {
        require(offerSecret.size == SECRET_BYTES && answerSecret.size == SECRET_BYTES) { "bad secret length" }
        return Hkdf.computeHkdf(
            "HMACSHA256",
            offerSecret + answerSecret,
            callId.toByteArray(),
            labelled("kithline/call-media/v1", sorted(identityA, identityB)),
            32,
        )
    }

    /**
     * Six digits both people can read to each other. It covers the media key and both DTLS
     * certificate fingerprints, so it differs if anything sits between the two ends.
     */
    fun shortAuthString(mediaKey: ByteArray, fingerprintA: String, fingerprintB: String): String {
        val material = Hkdf.computeHkdf(
            "HMACSHA256",
            mediaKey,
            ByteArray(0),
            labelled("kithline/call-sas/v1", sorted(fingerprintA.lowercase().toByteArray(), fingerprintB.lowercase().toByteArray())),
            8,
        )
        val value = Math.floorMod(ByteBuffer.wrap(material).long, 1_000_000L)
        return "%06d".format(value).chunked(3).joinToString(" ")
    }

    private fun sorted(a: ByteArray, b: ByteArray): List<ByteArray> =
        listOf(a, b).sortedWith { x, y -> java.util.Arrays.compare(x, y) }

    private fun labelled(label: String, parts: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { data ->
            data.writeUTF(label)
            parts.forEach {
                data.writeInt(it.size)
                data.write(it)
            }
        }
        return out.toByteArray()
    }
}

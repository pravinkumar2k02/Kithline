package app.kithline.protocol

import kotlinx.serialization.json.Json

/** Version numbers and algorithm identifiers shared by client and server. */
object Protocol {
    const val API_VERSION = 1

    /**
     * Cipher suite carried on every envelope.
     * 1 = libsignal PQXDH (X25519 + CRYSTALS-Kyber-1024) followed by the Triple Ratchet
     * (Double Ratchet + ML-KEM-768 sparse post-quantum ratchet).
     */
    const val SUITE_PQXDH_TRIPLE_RATCHET = 1

    /** Receivers refuse anything below this, so a suite cannot be negotiated downwards. */
    const val MIN_SUITE = SUITE_PQXDH_TRIPLE_RATCHET

    /** libsignal message version that corresponds to PQXDH. Older (X3DH) sessions are refused. */
    const val MIN_SIGNAL_SESSION_VERSION = 4

    const val PLAINTEXT_VERSION = 1
    const val CALL_PROTOCOL_VERSION = 1
    const val MIN_CALL_PROTOCOL_VERSION = 1

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        classDiscriminator = "t"
    }
}

/** Ciphertext types on the wire; the numbers are libsignal's. */
object EnvelopeType {
    const val SIGNAL = 2
    const val PREKEY = 3
    const val SENDER_KEY = 7
}

/** Defaults and hard ceilings. The server may lower some of them through [ServerInfo]. */
object Limits {
    const val MAX_ENVELOPE_BYTES = 256 * 1024
    const val MAX_ENVELOPES_PER_SEND = 64
    const val MAX_PREKEYS_PER_UPLOAD = 200
    const val MAX_DEVICES_PER_ACCOUNT = 6
    const val DEFAULT_MAX_GROUP_MEMBERS = 64
    const val DEFAULT_MAX_ATTACHMENT_BYTES = 2L * 1024 * 1024 * 1024
    const val DEFAULT_PART_BYTES = 5 * 1024 * 1024
    const val MAX_PENDING_BATCH = 100
    const val MAX_ENVELOPE_TTL_SECONDS = 30L * 24 * 60 * 60
}

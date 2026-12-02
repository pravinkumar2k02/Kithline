package app.kithline.network

import app.kithline.common.toHex
import app.kithline.network.relay.Nostr
import org.junit.Assert.assertEquals
import org.junit.Test

class NostrTest {
    /** Public relays reject an event whose id differs by a byte. The expected value was computed separately, following NIP-01. */
    @Test
    fun idsMatchTheCanonicalFormOfNip01() {
        val tags = listOf(listOf("p", "b".repeat(64)), listOf("expiration", "1700000060"))
        val content = "line1\nline2 \"quoted\" back\\slash\ttab \u00e9 \u6f22 \ud83d\ude00 </a> {\"k\":1}\r"
        assertEquals(
            "242b8a544de75f550f8d7665864b208267d9a9a05f9c6b22d7296a292c9d0bb1",
            Nostr.hash("a".repeat(64), 1_700_000_000, 4944, tags, content).toHex(),
        )
    }
}

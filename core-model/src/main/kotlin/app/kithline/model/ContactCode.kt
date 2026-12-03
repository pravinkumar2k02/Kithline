package app.kithline.model

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * The contents of a contact's QR code or invite link: their account id and a fingerprint of one of
 * their identity keys. Scanned in person it verifies the key; received through a third party it is
 * only a convenient way to find them.
 */
data class ContactCode(
    val accountId: String,
    val identitySha256: String?,
    val relayKey: String? = null,
    /** The name its owner chose, so that they do not appear as a number until they first write. */
    val name: String? = null,
) {
    fun toUri(): String =
        "kithline://add?id=$accountId" + (identitySha256?.let { "&k=$it" } ?: "") + (relayKey?.let { "&p=$it" } ?: "") +
            (name?.takeIf { it.isNotBlank() }?.let { "&n=" + URLEncoder.encode(it, "UTF-8") } ?: "")

    companion object {
        private val ID = Regex("[0-9A-Z]{26}")
        private val FINGERPRINT = Regex("[0-9a-f]{64}")

        fun parse(input: String): ContactCode? {
            val text = input.trim()
            if (!text.startsWith("kithline://add?")) return null
            val values = text.substringAfter('?').split('&').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val id = values["id"]?.takeIf(ID::matches) ?: return null
            val fingerprint = values["k"]
            if (fingerprint != null && !FINGERPRINT.matches(fingerprint)) return null
            val relayKey = values["p"]
            if (relayKey != null && !FINGERPRINT.matches(relayKey)) return null
            // Only a label: anything unreadable is simply left out.
            val name = values["n"]?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrNull() }
                ?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }?.trim()?.take(64)?.takeIf { it.isNotEmpty() }
            return ContactCode(id, fingerprint, relayKey, name)
        }
    }
}

package app.kithline.protocol

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Where a server is and, for self-signed servers, the SHA-256 fingerprint of its certificate.
 * Written as `kithline://server?u=<url>&fp=<hex>` so it can be pasted or scanned as one QR code.
 */
data class ServerAddress(val url: String, val certificateSha256: String? = null) {
    fun toUri(): String = buildString {
        append("kithline://server?u=").append(URLEncoder.encode(url, "UTF-8"))
        if (certificateSha256 != null) append("&fp=").append(certificateSha256)
    }

    companion object {
        private val FINGERPRINT = Regex("[0-9a-f]{64}")

        /** Accepts either the `kithline://server` form or a bare `https://host:port` URL. */
        fun parse(input: String, fingerprint: String? = null): ServerAddress? {
            val text = input.trim()
            if (text.startsWith("kithline://server?")) {
                val values = text.substringAfter('?').split('&').associate {
                    it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
                }
                return parse(values["u"].orEmpty().takeUnless { it.startsWith("kithline:") }.orEmpty(), values["fp"])
            }
            val uri = runCatching { URI(text) }.getOrNull() ?: return null
            if (uri.scheme !in setOf("https", "http") || uri.host.isNullOrEmpty() || uri.userInfo != null) return null
            if (!uri.rawQuery.isNullOrEmpty() || !uri.rawFragment.isNullOrEmpty()) return null
            val normalized = text.trimEnd('/')
            val pin = fingerprint?.filterNot { it == ':' || it.isWhitespace() }?.lowercase()?.takeIf { it.isNotEmpty() }
            if (pin != null && !FINGERPRINT.matches(pin)) return null
            return ServerAddress(normalized, pin)
        }
    }
}

package app.kithline.engine

import java.net.URI

/**
 * ExpressTURN offers a free call relay. Accounts are made on its own website, by their owner; the
 * app only shows that website and, when asked, copies the credentials from the signed-in page.
 */
object ExpressTurn {
    const val HOME = "https://www.expressturn.com/"
    private const val FREE_SERVER = "free.expressturn.com:3478"
    private val ADDRESS = Regex("(turns?:)?([a-z0-9-]+\\.)*expressturn\\.com(:[0-9]{1,5})?(\\?transport=(udp|tcp))?")

    /** Only these pages are opened inside the app and read from. */
    fun isOwnPage(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        return uri.scheme == "https" && (host == "expressturn.com" || host.endsWith(".expressturn.com"))
    }

    /** [settings] with the call relay of the account just signed in to; null if no credentials were shown. */
    fun apply(settings: RelaySettings, username: String, password: String, servers: String): RelaySettings? {
        if (username.isBlank() || password.isBlank()) return null
        // Only the provider's own addresses are accepted, whatever else the page may say.
        val listed = servers.split(' ', ',', '\n', '\r', '\t').map { it.trim().lowercase() }.filter(ADDRESS::matches)
        val addresses = listed.ifEmpty { listOf(FREE_SERVER) }.distinct().take(2).flatMap { address ->
            if (address.startsWith("turn")) listOf(address) else listOf("turn:$address", "turn:$address?transport=tcp")
        }
        return settings.copy(
            turnEnabled = true, turnUrl = addresses.joinToString("\n"), turnUser = username.trim(), turnPassword = password.trim(),
        )
    }
}

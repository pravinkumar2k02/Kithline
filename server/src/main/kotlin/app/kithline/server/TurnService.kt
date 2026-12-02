package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.toBase64
import app.kithline.common.toBase64Url
import app.kithline.protocol.IceConfig
import app.kithline.protocol.IceServer
import java.time.Clock

/**
 * Short-lived TURN credentials in the form coturn's `use-auth-secret` expects:
 * username = "expiry:random", password = base64(HMAC-SHA1(shared secret, username)). The username
 * carries no account id, so the relay cannot tell who is calling.
 */
class TurnService(private val limiter: RateLimiter, private val config: ServerConfig, private val clock: Clock) {
    fun iceConfig(principal: Principal): IceConfig {
        limiter.require("turn:${principal.accountId}", 120, 3600)
        val servers = mutableListOf<IceServer>()
        if (config.stunUrls.isNotEmpty()) servers.add(IceServer(config.stunUrls))
        val secret = config.turnSecret
        if (secret != null && config.turnUrls.isNotEmpty()) {
            val username = "${clock.millis() / 1000 + config.turnTtlSeconds}:${Bytes.random(9).toBase64Url()}"
            val credential = Bytes.hmac("HmacSHA1", secret.toByteArray(), username.toByteArray()).toBase64()
            servers.add(IceServer(config.turnUrls, username, credential))
        }
        return IceConfig(servers, config.turnTtlSeconds)
    }
}

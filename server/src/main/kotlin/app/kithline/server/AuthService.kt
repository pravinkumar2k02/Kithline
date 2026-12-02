package app.kithline.server

import app.kithline.common.AccountIds
import app.kithline.common.Bytes
import app.kithline.common.toBase64
import app.kithline.common.toBase64Url
import app.kithline.protocol.ChallengeResponse
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.SessionResponse
import app.kithline.protocol.SigningPayloads
import java.security.KeyFactory
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.sql.Connection
import java.time.Clock

data class Principal(val accountId: String, val deviceId: Int)

private const val CHALLENGE_TTL_MS = 5 * 60 * 1000L
private const val SESSION_TTL_MS = 24 * 60 * 60 * 1000L

class AuthService(
    private val db: Database,
    private val limiter: RateLimiter,
    private val config: ServerConfig,
    private val clock: Clock,
) {
    suspend fun createChallenge(remote: String): ChallengeResponse {
        limiter.require("challenge:$remote", 120, 3600)
        val id = Bytes.random(18).toBase64Url()
        val nonce = Bytes.random(32)
        val expires = clock.millis() + CHALLENGE_TTL_MS
        db.tx { execute("insert into challenges (id, nonce, expires_at) values (?, ?, ?)", id, nonce, expires) }
        return ChallengeResponse(id, nonce.toBase64(), expires)
    }

    /** Challenges are single use: reading one deletes it. */
    fun consumeChallenge(connection: Connection, challengeId: String): ByteArray =
        connection.queryOne(
            "delete from challenges where id = ? and expires_at > ? returning nonce",
            challengeId, clock.millis(),
        ) { it.getBytes(1) } ?: unauthorized("challenge_invalid")

    fun verify(authPublicKey: ByteArray, payload: ByteArray, signature: ByteArray) {
        val ok = try {
            val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(authPublicKey)) as ECPublicKey
            require(key.params.curve.field.fieldSize == 256) { "not P-256" }
            Signature.getInstance("SHA256withECDSA").run {
                initVerify(key)
                update(payload)
                verify(signature)
            }
        } catch (_: Exception) {
            false
        }
        if (!ok) unauthorized("signature_invalid")
    }

    suspend fun register(request: RegisterRequest, remote: String): SessionResponse {
        limiter.require("register:$remote", config.registrationsPerHourPerIp, 3600)
        val device = DeviceMaterial.parse(request.authPublicKey, request.device, request.keys)
        val signature = decode(request.signature, "signature", 512)
        return db.tx {
            val nonce = consumeChallenge(this, request.challengeId)
            verify(device.authPublicKey, SigningPayloads.register(nonce, device.authPublicKey, device.identityKey), signature)
            val accountId = AccountIds.generate()
            execute("insert into accounts (id, created_at, next_device_id) values (?, ?, 2)", accountId, clock.millis())
            insertDevice(accountId, 1, device, clock.millis())
            issueSession(this, Principal(accountId, 1))
        }
    }

    suspend fun login(request: LoginRequest, remote: String): SessionResponse {
        limiter.require("login:$remote", 240, 3600)
        val signature = decode(request.signature, "signature", 512)
        return db.tx {
            val nonce = consumeChallenge(this, request.challengeId)
            val key = queryOne(
                "select auth_public_key from devices where account_id = ? and device_id = ?",
                request.accountId, request.deviceId,
            ) { it.getBytes(1) } ?: unauthorized("device_unknown")
            verify(key, SigningPayloads.login(nonce, request.accountId, request.deviceId), signature)
            issueSession(this, Principal(request.accountId, request.deviceId))
        }
    }

    fun issueSession(connection: Connection, principal: Principal): SessionResponse {
        val token = Bytes.random(32).toBase64Url()
        val expires = clock.millis() + SESSION_TTL_MS
        connection.execute(
            "insert into sessions (token_hash, account_id, device_id, expires_at) values (?, ?, ?, ?)",
            hashToken(token), principal.accountId, principal.deviceId, expires,
        )
        return SessionResponse(principal.accountId, principal.deviceId, token, expires)
    }

    suspend fun authenticate(authorizationHeader: String?): Principal {
        val token = authorizationHeader?.removePrefix("Bearer ")?.takeIf { it != authorizationHeader && it.length in 20..200 }
            ?: unauthorized()
        return db.tx {
            val principal = queryOne(
                "select account_id, device_id from sessions where token_hash = ? and expires_at > ?",
                hashToken(token), clock.millis(),
            ) { Principal(it.getString(1), it.getInt(2)) } ?: unauthorized()
            execute(
                "update devices set last_seen_at = ? where account_id = ? and device_id = ? and last_seen_at < ?",
                clock.millis(), principal.accountId, principal.deviceId, clock.millis() - 60_000,
            )
            principal
        }
    }

    suspend fun touch(principal: Principal) {
        db.tx {
            execute(
                "update devices set last_seen_at = ? where account_id = ? and device_id = ?",
                clock.millis(), principal.accountId, principal.deviceId,
            )
        }
    }

    suspend fun purgeExpired() {
        db.tx {
            execute("delete from challenges where expires_at <= ?", clock.millis())
            execute("delete from sessions where expires_at <= ?", clock.millis())
        }
    }

    private fun hashToken(token: String) = Bytes.sha256(token.toByteArray())
}

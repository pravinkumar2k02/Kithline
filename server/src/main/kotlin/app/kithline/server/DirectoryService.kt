package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.PhoneNumbers
import app.kithline.protocol.LookupResponse
import app.kithline.protocol.PhoneStatus
import app.kithline.protocol.SetPhoneRequest
import java.sql.Connection

private const val MAX_UNVERIFIED_MATCHES = 5

/**
 * Telephone numbers are discovery aliases, not identities. Only HMAC-SHA-256(pepper, number) is
 * stored. Numbers have little entropy, so this protects a leaked database only while the pepper,
 * which is kept outside the database, stays secret.
 */
class DirectoryService(
    private val db: Database,
    private val keys: KeyService,
    private val limiter: RateLimiter,
    private val config: ServerConfig,
) {
    fun token(e164: String): ByteArray =
        Bytes.hmac("HmacSHA256", config.phonePepper, "kithline/phone/v1:$e164".toByteArray())

    suspend fun setPhone(principal: Principal, request: SetPhoneRequest): PhoneStatus {
        val number = request.e164
        if (number != null && !PhoneNumbers.isCanonicalE164(number)) badRequest("invalid_number")
        if (number != null) limiter.require("alias:${principal.accountId}", 5, 86_400)
        return db.tx {
            if (number == null) {
                execute(
                    "update accounts set phone_token = null, phone_verified = false, phone_discoverable = false where id = ?",
                    principal.accountId,
                )
            } else {
                val token = token(number)
                val verifiedElsewhere = queryOne(
                    "select 1 from accounts where phone_token = ? and phone_verified and id <> ?", token, principal.accountId,
                ) { true } == true
                if (verifiedElsewhere) conflict("number_verified_elsewhere")
                execute(
                    "update accounts set phone_verified = (phone_verified and phone_token = ?), phone_token = ?, " +
                        "phone_discoverable = ? where id = ?",
                    token, token, request.discoverable, principal.accountId,
                )
            }
            status(this, principal.accountId)
        }
    }

    suspend fun status(accountId: String): PhoneStatus = db.tx { status(this, accountId) }

    fun status(connection: Connection, accountId: String): PhoneStatus = connection.queryOne(
        "select phone_token is not null, phone_verified, phone_discoverable from accounts where id = ?", accountId,
    ) { PhoneStatus(it.getBoolean(1), it.getBoolean(2), it.getBoolean(3)) } ?: notFound("account_unknown")

    suspend fun lookup(principal: Principal, e164: String, remote: String): LookupResponse {
        if (!PhoneNumbers.isCanonicalE164(e164)) badRequest("invalid_number")
        limiter.require("lookup:${principal.accountId}", config.lookupsPerHour, 3600)
        limiter.require("lookup:${principal.accountId}", config.lookupsPerDay, 86_400)
        limiter.require("lookup-ip:$remote", config.lookupsPerDay * 3, 86_400)
        val token = token(e164)
        return db.tx {
            val candidates = query(
                """
                select a.id, a.phone_verified from accounts a
                where a.phone_token = ? and a.phone_discoverable and a.id <> ?
                  and not exists (select 1 from blocks b where b.account_id = a.id and b.blocked_id = ?)
                order by a.phone_verified desc, a.created_at
                limit ?
                """,
                token, principal.accountId, principal.accountId, MAX_UNVERIFIED_MATCHES,
            ) { it.getString(1) to it.getBoolean(2) }
            // A proven owner hides every unproven claim on the same number.
            val shown = candidates.filter { it.second }.ifEmpty { candidates }
            LookupResponse(shown.mapNotNull { keys.view(this, it.first) })
        }
    }

    /**
     * Operator attestation: the person running the server has confirmed out of band that this
     * account owns its number. Other claims on the same number are removed.
     */
    suspend fun verifyNumber(accountId: String): Boolean = db.tx {
        val token = queryOne("select phone_token from accounts where id = ?", accountId) { it.getBytes(1) }
            ?: return@tx false
        execute(
            "update accounts set phone_token = null, phone_verified = false, phone_discoverable = false " +
                "where phone_token = ? and id <> ?",
            token, accountId,
        )
        execute("update accounts set phone_verified = true where id = ?", accountId) == 1
    }
}

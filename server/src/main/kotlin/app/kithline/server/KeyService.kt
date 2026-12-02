package app.kithline.server

import app.kithline.common.toBase64
import app.kithline.protocol.AccountView
import app.kithline.protocol.DeviceIdentity
import app.kithline.protocol.DevicePreKeyBundle
import app.kithline.protocol.KeyCountResponse
import app.kithline.protocol.Limits
import app.kithline.protocol.PreKeyBundleResponse
import app.kithline.protocol.PublicPreKey
import app.kithline.protocol.ReplaceIdentityRequest
import app.kithline.protocol.SignedPublicKey
import app.kithline.protocol.SigningPayloads
import app.kithline.protocol.UploadKeysRequest
import java.sql.Connection
import java.sql.ResultSet

class KeyService(
    private val db: Database,
    private val auth: AuthService,
    private val limiter: RateLimiter,
) {
    suspend fun upload(principal: Principal, request: UploadKeysRequest) {
        if (request.oneTimePreKeys.size > Limits.MAX_PREKEYS_PER_UPLOAD ||
            request.oneTimeKyberPreKeys.size > Limits.MAX_PREKEYS_PER_UPLOAD
        ) {
            badRequest("too_many_prekeys")
        }
        val signed = request.signedPreKey?.let(::parseSignedEcKey)
        val lastKyber = request.lastResortKyberPreKey?.let(::parseKyberKey)
        val preKeys = request.oneTimePreKeys.map(::parseEcPreKey)
        val kyberKeys = request.oneTimeKyberPreKeys.map(::parseKyberKey)
        db.tx {
            if (signed != null) {
                execute(
                    "update devices set signed_prekey_id = ?, signed_prekey = ?, signed_prekey_sig = ? " +
                        "where account_id = ? and device_id = ?",
                    signed.id, signed.publicKey, signed.signature, principal.accountId, principal.deviceId,
                )
            }
            if (lastKyber != null) {
                execute(
                    "update devices set last_kyber_id = ?, last_kyber = ?, last_kyber_sig = ? " +
                        "where account_id = ? and device_id = ?",
                    lastKyber.id, lastKyber.publicKey, lastKyber.signature, principal.accountId, principal.deviceId,
                )
            }
            insertOneTimeKeys(principal.accountId, principal.deviceId, preKeys, kyberKeys)
            val counts = count(this, principal)
            if (counts.oneTimePreKeys > 500 || counts.oneTimeKyberPreKeys > 500) badRequest("prekey_stock_too_large")
        }
    }

    suspend fun count(principal: Principal): KeyCountResponse = db.tx { count(this, principal) }

    fun count(connection: Connection, principal: Principal): KeyCountResponse {
        fun total(table: String) = connection.queryOne(
            "select count(*) from $table where account_id = ? and device_id = ?",
            principal.accountId, principal.deviceId,
        ) { it.getInt(1) } ?: 0
        return KeyCountResponse(total("one_time_prekeys"), total("one_time_kyber_prekeys"))
    }

    /**
     * Hands out one bundle per device and consumes one-time keys. When the one-time Kyber keys run
     * out, the signed last-resort key is used, so post-quantum agreement is never dropped.
     */
    suspend fun bundles(requester: Principal, target: String, onlyDevice: Int?): PreKeyBundleResponse {
        limiter.require("bundles:${requester.accountId}", 300, 3600)
        limiter.require("bundles:${requester.accountId}:$target", 30, 3600)
        return db.tx {
            requireReachable(requester.accountId, target)
            val devices = query(
                "select * from devices where account_id = ? order by device_id", target,
            ) { it.toDeviceRow() }
                .filter { onlyDevice == null || it.deviceId == onlyDevice }
                .filterNot { target == requester.accountId && it.deviceId == requester.deviceId }
            val bundles = devices.map { device ->
                val preKey = queryOne(
                    """
                    delete from one_time_prekeys where (account_id, device_id, key_id) in (
                        select account_id, device_id, key_id from one_time_prekeys
                        where account_id = ? and device_id = ? order by key_id limit 1 for update skip locked)
                    returning key_id, public_key
                    """,
                    target, device.deviceId,
                ) { PublicPreKey(it.getInt(1), it.getBytes(2).toBase64()) }
                val kyber = queryOne(
                    """
                    delete from one_time_kyber_prekeys where (account_id, device_id, key_id) in (
                        select account_id, device_id, key_id from one_time_kyber_prekeys
                        where account_id = ? and device_id = ? order by key_id limit 1 for update skip locked)
                    returning key_id, public_key, signature
                    """,
                    target, device.deviceId,
                ) { SignedPublicKey(it.getInt(1), it.getBytes(2).toBase64(), it.getBytes(3).toBase64()) }
                DevicePreKeyBundle(
                    deviceId = device.deviceId,
                    registrationId = device.registrationId,
                    identityKey = device.identityKey.toBase64(),
                    signedPreKey = device.signedPreKey,
                    preKey = preKey,
                    kyberPreKey = kyber ?: device.lastResortKyber,
                )
            }
            PreKeyBundleResponse(target, bundles)
        }
    }

    suspend fun accountView(requester: Principal, target: String): AccountView {
        limiter.require("account:${requester.accountId}", 600, 3600)
        return db.tx {
            requireReachable(requester.accountId, target)
            view(this, target) ?: notFound("account_unknown")
        }
    }

    fun view(connection: Connection, accountId: String): AccountView? {
        val verified = connection.queryOne("select phone_verified from accounts where id = ?", accountId) { it.getBoolean(1) }
            ?: return null
        val devices = connection.query(
            "select device_id, registration_id, identity_key from devices where account_id = ? order by device_id", accountId,
        ) { DeviceIdentity(it.getInt(1), it.getInt(2), it.getBytes(3).toBase64()) }
        return AccountView(accountId, verified, devices)
    }

    suspend fun replaceIdentity(principal: Principal, request: ReplaceIdentityRequest) {
        limiter.require("identity:${principal.accountId}", 5, 86_400)
        val signature = decode(request.signature, "signature", 512)
        db.tx {
            val current = queryOne(
                "select auth_public_key, name, platform from devices where account_id = ? and device_id = ?",
                principal.accountId, principal.deviceId,
            ) { Triple(it.getBytes(1), it.getString(2), it.getString(3)) } ?: unauthorized()
            val material = DeviceMaterial.parse(
                current.first.toBase64(),
                app.kithline.protocol.DeviceDescriptor(current.second, current.third),
                request.keys,
            )
            val nonce = auth.consumeChallenge(this, request.challengeId)
            auth.verify(current.first, SigningPayloads.replaceIdentity(nonce, material.identityKey), signature)
            for (table in listOf("one_time_prekeys", "one_time_kyber_prekeys")) {
                execute("delete from $table where account_id = ? and device_id = ?", principal.accountId, principal.deviceId)
            }
            // Queued messages were encrypted to the old identity and can no longer be read.
            execute(
                "delete from envelopes where recipient_account = ? and recipient_device = ?",
                principal.accountId, principal.deviceId,
            )
            execute(
                """
                update devices set registration_id = ?, identity_key = ?, signed_prekey_id = ?, signed_prekey = ?,
                    signed_prekey_sig = ?, last_kyber_id = ?, last_kyber = ?, last_kyber_sig = ?
                where account_id = ? and device_id = ?
                """,
                material.registrationId, material.identityKey, material.signedPreKey.id, material.signedPreKey.publicKey,
                material.signedPreKey.signature, material.lastResortKyber.id, material.lastResortKyber.publicKey,
                material.lastResortKyber.signature, principal.accountId, principal.deviceId,
            )
            insertOneTimeKeys(principal.accountId, principal.deviceId, material.preKeys, material.kyberKeys)
        }
    }

    private class DeviceRow(
        val deviceId: Int,
        val registrationId: Int,
        val identityKey: ByteArray,
        val signedPreKey: SignedPublicKey,
        val lastResortKyber: SignedPublicKey,
    )

    private fun ResultSet.toDeviceRow() = DeviceRow(
        getInt("device_id"),
        getInt("registration_id"),
        getBytes("identity_key"),
        SignedPublicKey(getInt("signed_prekey_id"), getBytes("signed_prekey").toBase64(), getBytes("signed_prekey_sig").toBase64()),
        SignedPublicKey(getInt("last_kyber_id"), getBytes("last_kyber").toBase64(), getBytes("last_kyber_sig").toBase64()),
    )
}

/** A blocked requester sees the same answer as for an account that does not exist. */
fun Connection.requireReachable(requester: String, target: String) {
    queryOne("select 1 from accounts where id = ?", target) { true } ?: notFound("account_unknown")
    if (isBlocked(owner = target, other = requester)) notFound("account_unknown")
}

fun Connection.isBlocked(owner: String, other: String): Boolean =
    queryOne("select 1 from blocks where account_id = ? and blocked_id = ?", owner, other) { true } == true

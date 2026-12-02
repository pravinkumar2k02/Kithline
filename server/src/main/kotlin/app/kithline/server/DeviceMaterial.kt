package app.kithline.server

import app.kithline.common.fromBase64
import app.kithline.protocol.DeviceDescriptor
import app.kithline.protocol.DeviceKeys
import app.kithline.protocol.Limits
import app.kithline.protocol.PublicPreKey
import app.kithline.protocol.SignedPublicKey
import java.sql.Connection

private const val EC_KEY_BYTES = 33
private const val SIGNATURE_BYTES = 64
private const val MAX_KEM_KEY_BYTES = 2048
private const val MAX_KEY_ID = 0x7fffffff

/** Decodes base64 input with a size ceiling, so that bad input is a 400 and never a crash. */
fun decode(value: String, field: String, maxBytes: Int): ByteArray {
    if (value.length > maxBytes * 2 + 8) badRequest("invalid_$field")
    val bytes = try {
        value.fromBase64()
    } catch (_: IllegalArgumentException) {
        badRequest("invalid_$field")
    }
    if (bytes.isEmpty() || bytes.size > maxBytes) badRequest("invalid_$field")
    return bytes
}

class EcPreKey(val id: Int, val publicKey: ByteArray)

class SignedKey(val id: Int, val publicKey: ByteArray, val signature: ByteArray)

/**
 * Structural checks only. Signatures over prekeys are verified by the clients that use them; the
 * server is not trusted to vouch for key material.
 */
fun parseEcPreKey(key: PublicPreKey): EcPreKey {
    if (key.id !in 1..MAX_KEY_ID) badRequest("invalid_key_id")
    val bytes = decode(key.publicKey, "prekey", EC_KEY_BYTES)
    if (bytes.size != EC_KEY_BYTES) badRequest("invalid_prekey")
    return EcPreKey(key.id, bytes)
}

fun parseSignedKey(key: SignedPublicKey, maxBytes: Int): SignedKey {
    if (key.id !in 1..MAX_KEY_ID) badRequest("invalid_key_id")
    val signature = decode(key.signature, "signature", SIGNATURE_BYTES)
    if (signature.size != SIGNATURE_BYTES) badRequest("invalid_signature")
    return SignedKey(key.id, decode(key.publicKey, "prekey", maxBytes), signature)
}

fun parseSignedEcKey(key: SignedPublicKey): SignedKey =
    parseSignedKey(key, EC_KEY_BYTES).also { if (it.publicKey.size != EC_KEY_BYTES) badRequest("invalid_prekey") }

fun parseKyberKey(key: SignedPublicKey): SignedKey =
    parseSignedKey(key, MAX_KEM_KEY_BYTES).also { if (it.publicKey.size < 1500) badRequest("invalid_kyber_prekey") }

class DeviceMaterial(
    val authPublicKey: ByteArray,
    val name: String,
    val platform: String,
    val registrationId: Int,
    val identityKey: ByteArray,
    val signedPreKey: SignedKey,
    val lastResortKyber: SignedKey,
    val preKeys: List<EcPreKey>,
    val kyberKeys: List<SignedKey>,
) {
    companion object {
        fun parse(authPublicKey: String, descriptor: DeviceDescriptor, keys: DeviceKeys): DeviceMaterial {
            if (keys.registrationId !in 1..0x3fff) badRequest("invalid_registration_id")
            if (keys.oneTimePreKeys.size > Limits.MAX_PREKEYS_PER_UPLOAD ||
                keys.oneTimeKyberPreKeys.size > Limits.MAX_PREKEYS_PER_UPLOAD
            ) {
                badRequest("too_many_prekeys")
            }
            val identity = decode(keys.identityKey, "identity_key", EC_KEY_BYTES)
            if (identity.size != EC_KEY_BYTES) badRequest("invalid_identity_key")
            return DeviceMaterial(
                authPublicKey = decode(authPublicKey, "auth_key", 200),
                name = descriptor.name.trim().take(64).ifEmpty { "Device" },
                platform = descriptor.platform.trim().take(64),
                registrationId = keys.registrationId,
                identityKey = identity,
                signedPreKey = parseSignedEcKey(keys.signedPreKey),
                lastResortKyber = parseKyberKey(keys.lastResortKyberPreKey),
                preKeys = keys.oneTimePreKeys.map(::parseEcPreKey),
                kyberKeys = keys.oneTimeKyberPreKeys.map(::parseKyberKey),
            )
        }
    }
}

fun Connection.insertDevice(accountId: String, deviceId: Int, device: DeviceMaterial, now: Long) {
    execute(
        """
        insert into devices (account_id, device_id, name, platform, auth_public_key, registration_id, identity_key,
            signed_prekey_id, signed_prekey, signed_prekey_sig, last_kyber_id, last_kyber, last_kyber_sig,
            created_at, last_seen_at)
        values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        accountId, deviceId, device.name, device.platform, device.authPublicKey, device.registrationId, device.identityKey,
        device.signedPreKey.id, device.signedPreKey.publicKey, device.signedPreKey.signature,
        device.lastResortKyber.id, device.lastResortKyber.publicKey, device.lastResortKyber.signature,
        now, now,
    )
    insertOneTimeKeys(accountId, deviceId, device.preKeys, device.kyberKeys)
}

fun Connection.insertOneTimeKeys(accountId: String, deviceId: Int, preKeys: List<EcPreKey>, kyberKeys: List<SignedKey>) {
    for (key in preKeys) {
        execute(
            "insert into one_time_prekeys (account_id, device_id, key_id, public_key) values (?, ?, ?, ?) on conflict do nothing",
            accountId, deviceId, key.id, key.publicKey,
        )
    }
    for (key in kyberKeys) {
        execute(
            "insert into one_time_kyber_prekeys (account_id, device_id, key_id, public_key, signature) " +
                "values (?, ?, ?, ?, ?) on conflict do nothing",
            accountId, deviceId, key.id, key.publicKey, key.signature,
        )
    }
}

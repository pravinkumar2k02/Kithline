package app.kithline.protocol

import kotlinx.serialization.Serializable

@Serializable
data class UploadKeysRequest(
    val signedPreKey: SignedPublicKey? = null,
    val lastResortKyberPreKey: SignedPublicKey? = null,
    val oneTimePreKeys: List<PublicPreKey> = emptyList(),
    val oneTimeKyberPreKeys: List<SignedPublicKey> = emptyList(),
)

@Serializable
data class KeyCountResponse(val oneTimePreKeys: Int, val oneTimeKyberPreKeys: Int)

/** Replaces a device's identity ("reset encryption keys"). Peers see a key-change warning. */
@Serializable
data class ReplaceIdentityRequest(val challengeId: String, val signature: String, val keys: DeviceKeys)

@Serializable
data class DevicePreKeyBundle(
    val deviceId: Int,
    val registrationId: Int,
    val identityKey: String,
    val signedPreKey: SignedPublicKey,
    val preKey: PublicPreKey? = null,
    val kyberPreKey: SignedPublicKey,
)

@Serializable
data class PreKeyBundleResponse(val accountId: String, val devices: List<DevicePreKeyBundle>)

@Serializable
data class DeviceIdentity(val deviceId: Int, val registrationId: Int, val identityKey: String)

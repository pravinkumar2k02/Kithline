package app.kithline.network

import app.kithline.protocol.AccountExport
import app.kithline.protocol.AccountView
import app.kithline.protocol.BlockListResponse
import app.kithline.protocol.ChallengeResponse
import app.kithline.protocol.DeviceListResponse
import app.kithline.protocol.IceConfig
import app.kithline.protocol.KeyCountResponse
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.LookupResponse
import app.kithline.protocol.PendingResponse
import app.kithline.protocol.PhoneStatus
import app.kithline.protocol.PreKeyBundleResponse
import app.kithline.protocol.PresenceResponse
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.ReplaceIdentityRequest
import app.kithline.protocol.ReportRequest
import app.kithline.protocol.SendRequest
import app.kithline.protocol.SendResponse
import app.kithline.protocol.ServerInfo
import app.kithline.protocol.SessionResponse
import app.kithline.protocol.SetPhoneRequest
import app.kithline.protocol.UploadKeysRequest
import app.kithline.protocol.UploadState
import java.io.InputStream
import kotlinx.coroutines.flow.Flow

/**
 * How a device reaches other devices: either a Kithline server, or public relays with direct
 * phone-to-phone transfer of large files. Everything above this interface is the same for both.
 */
interface Backend {
    /** True without a server: no phone directory or presence, and only small files can be left for later. */
    val serverless: Boolean get() = false

    /** Whether a file sent from phone to phone may go through the call relay. */
    val relayCarriesFiles: Boolean get() = false

    /** The key contacts need to reach this account when there is no server. */
    fun ownRelayKey(): String? = null

    /** Where a known account is reached through relays; null with a server. */
    fun relayKeyOf(accountId: String): String? = null

    /** A small file's ciphertext as left on the relays; null if it is not stored that way or not all there. */
    suspend fun fetchStored(id: String, size: Long): ByteArray? = null

    /** Learns how to reach a contact, from their code. */
    fun remember(accountId: String, relayKey: String) {}

    fun close() {}

    suspend fun info(): ServerInfo
    suspend fun challenge(): ChallengeResponse
    suspend fun register(request: RegisterRequest): SessionResponse
    suspend fun login(request: LoginRequest): SessionResponse

    suspend fun devices(): DeviceListResponse
    suspend fun removeDevice(deviceId: Int)
    suspend fun deleteAccount()
    suspend fun export(): AccountExport
    suspend fun privacy(): PrivacySettings
    suspend fun setPrivacy(settings: PrivacySettings)
    suspend fun phoneStatus(): PhoneStatus
    suspend fun setPhone(request: SetPhoneRequest): PhoneStatus
    suspend fun lookup(e164: String): LookupResponse
    suspend fun account(accountId: String): AccountView
    suspend fun presence(accountId: String): PresenceResponse
    suspend fun blocks(): BlockListResponse
    suspend fun block(accountId: String)
    suspend fun unblock(accountId: String)
    suspend fun report(request: ReportRequest)

    suspend fun uploadKeys(request: UploadKeysRequest)
    suspend fun keyCount(): KeyCountResponse
    suspend fun replaceIdentity(request: ReplaceIdentityRequest)
    suspend fun bundles(accountId: String, deviceId: Int? = null): PreKeyBundleResponse
    suspend fun send(accountId: String, request: SendRequest): SendResponse
    suspend fun pending(): PendingResponse
    suspend fun acknowledge(ids: List<String>)
    fun socket(): Flow<SocketEvent>

    suspend fun iceConfig(): IceConfig

    suspend fun createUpload(size: Long): UploadState
    suspend fun uploadState(id: String): UploadState
    suspend fun uploadPart(id: String, part: Int, bytes: ByteArray, sha256: ByteArray)
    suspend fun completeUpload(id: String): UploadState
    suspend fun deleteAttachment(id: String)
    suspend fun download(id: String, offset: Long, consume: suspend (InputStream, resumed: Boolean) -> Unit)
}

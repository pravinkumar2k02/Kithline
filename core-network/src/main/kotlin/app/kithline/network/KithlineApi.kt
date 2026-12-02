package app.kithline.network

import app.kithline.common.toBase64
import app.kithline.protocol.AccountExport
import app.kithline.protocol.AccountView
import app.kithline.protocol.AckRequest
import app.kithline.protocol.ApiError
import app.kithline.protocol.BlockListResponse
import app.kithline.protocol.ChallengeResponse
import app.kithline.protocol.ClientFrame
import app.kithline.protocol.CreateUploadRequest
import app.kithline.protocol.DeviceListResponse
import app.kithline.protocol.DeviceMismatch
import app.kithline.protocol.IceConfig
import app.kithline.protocol.KeyCountResponse
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.LookupRequest
import app.kithline.protocol.LookupResponse
import app.kithline.protocol.PendingResponse
import app.kithline.protocol.PhoneStatus
import app.kithline.protocol.PreKeyBundleResponse
import app.kithline.protocol.PresenceResponse
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.Protocol
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.ReplaceIdentityRequest
import app.kithline.protocol.ReportRequest
import app.kithline.protocol.SendRequest
import app.kithline.protocol.SendResponse
import app.kithline.protocol.ServerAddress
import app.kithline.protocol.ServerFrame
import app.kithline.protocol.ServerInfo
import app.kithline.protocol.SessionResponse
import app.kithline.protocol.SetPhoneRequest
import app.kithline.protocol.UploadKeysRequest
import app.kithline.protocol.UploadState
import java.io.IOException
import java.io.InputStream
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** Supplies access tokens; [refresh] asks for a new one after the old was rejected. */
fun interface TokenSource {
    suspend fun token(refresh: Boolean): String
}

sealed interface SocketEvent {
    /** [send] returns false once the socket is closing. */
    class Opened(val send: (ClientFrame) -> Boolean) : SocketEvent

    class Received(val frame: ServerFrame) : SocketEvent
}

/** The server ended the socket; 4401 means this device is no longer authorised. */
class SocketClosed(val code: Int, reason: String) : IOException("socket closed $code $reason")

private val JSON = "application/json".toMediaType()
private val BINARY = "application/octet-stream".toMediaType()

class KithlineApi(
    val address: ServerAddress,
    private val tokens: TokenSource,
    private val client: OkHttpClient = HttpClients.forServer(address),
) : Backend {
    private val base = address.url.trimEnd('/')

    // --- Without authentication ---

    override suspend fun info(): ServerInfo = get("/v1/info", ServerInfo.serializer(), authenticated = false)

    override suspend fun challenge(): ChallengeResponse =
        call("POST", "/v1/challenge", EMPTY, authenticated = false).decode(ChallengeResponse.serializer())

    override suspend fun register(request: RegisterRequest): SessionResponse =
        call("POST", "/v1/register", body(RegisterRequest.serializer(), request), authenticated = false)
            .decode(SessionResponse.serializer())

    override suspend fun login(request: LoginRequest): SessionResponse =
        call("POST", "/v1/login", body(LoginRequest.serializer(), request), authenticated = false)
            .decode(SessionResponse.serializer())

    // --- Account ---

    override suspend fun devices(): DeviceListResponse = get("/v1/devices", DeviceListResponse.serializer())

    override suspend fun removeDevice(deviceId: Int) = call("DELETE", "/v1/devices/$deviceId").discard()

    override suspend fun deleteAccount() = call("DELETE", "/v1/account").discard()

    override suspend fun export(): AccountExport = get("/v1/account/export", AccountExport.serializer())

    override suspend fun privacy(): PrivacySettings = get("/v1/account/privacy", PrivacySettings.serializer())

    override suspend fun setPrivacy(settings: PrivacySettings) =
        call("PUT", "/v1/account/privacy", body(PrivacySettings.serializer(), settings)).discard()

    override suspend fun phoneStatus(): PhoneStatus = get("/v1/account/phone", PhoneStatus.serializer())

    override suspend fun setPhone(request: SetPhoneRequest): PhoneStatus =
        call("PUT", "/v1/account/phone", body(SetPhoneRequest.serializer(), request)).decode(PhoneStatus.serializer())

    override suspend fun lookup(e164: String): LookupResponse =
        call("POST", "/v1/directory/lookup", body(LookupRequest.serializer(), LookupRequest(e164))).decode(LookupResponse.serializer())

    override suspend fun account(accountId: String): AccountView = get("/v1/accounts/${segment(accountId)}", AccountView.serializer())

    override suspend fun presence(accountId: String): PresenceResponse =
        get("/v1/accounts/${segment(accountId)}/presence", PresenceResponse.serializer())

    override suspend fun blocks(): BlockListResponse = get("/v1/blocks", BlockListResponse.serializer())

    override suspend fun block(accountId: String) = call("PUT", "/v1/blocks/${segment(accountId)}", EMPTY).discard()

    override suspend fun unblock(accountId: String) = call("DELETE", "/v1/blocks/${segment(accountId)}").discard()

    override suspend fun report(request: ReportRequest) = call("POST", "/v1/reports", body(ReportRequest.serializer(), request)).discard()

    // --- Keys and messages ---

    override suspend fun uploadKeys(request: UploadKeysRequest) = call("PUT", "/v1/keys", body(UploadKeysRequest.serializer(), request)).discard()

    override suspend fun keyCount(): KeyCountResponse = get("/v1/keys/count", KeyCountResponse.serializer())

    override suspend fun replaceIdentity(request: ReplaceIdentityRequest) =
        call("POST", "/v1/keys/identity", body(ReplaceIdentityRequest.serializer(), request)).discard()

    override suspend fun bundles(accountId: String, deviceId: Int?): PreKeyBundleResponse = get(
        "/v1/accounts/${segment(accountId)}/prekeys" + (deviceId?.let { "?device=$it" } ?: ""),
        PreKeyBundleResponse.serializer(),
    )

    override suspend fun send(accountId: String, request: SendRequest): SendResponse =
        call("POST", "/v1/accounts/${segment(accountId)}/messages", body(SendRequest.serializer(), request))
            .decode(SendResponse.serializer())

    override suspend fun pending(): PendingResponse = get("/v1/messages", PendingResponse.serializer())

    override suspend fun acknowledge(ids: List<String>) = call("POST", "/v1/messages/ack", body(AckRequest.serializer(), AckRequest(ids))).discard()

    // --- Calls ---

    override suspend fun iceConfig(): IceConfig = get("/v1/calls/ice", IceConfig.serializer())

    // --- Attachments ---

    override suspend fun createUpload(size: Long): UploadState =
        call("POST", "/v1/attachments", body(CreateUploadRequest.serializer(), CreateUploadRequest(size))).decode(UploadState.serializer())

    override suspend fun uploadState(id: String): UploadState = get("/v1/attachments/${segment(id)}/status", UploadState.serializer())

    override suspend fun uploadPart(id: String, part: Int, bytes: ByteArray, sha256: ByteArray) = call(
        "PUT", "/v1/attachments/${segment(id)}/parts/$part", bytes.toRequestBody(BINARY),
        headers = mapOf("X-Content-SHA256" to sha256.toBase64()),
    ).discard()

    override suspend fun completeUpload(id: String): UploadState =
        call("POST", "/v1/attachments/${segment(id)}/complete", EMPTY).decode(UploadState.serializer())

    override suspend fun deleteAttachment(id: String) = call("DELETE", "/v1/attachments/${segment(id)}").discard()

    /**
     * Streams an attachment from [offset]. [consume] receives the body and whether the server
     * honoured the offset; if not, it starts again from the beginning.
     */
    override suspend fun download(id: String, offset: Long, consume: suspend (InputStream, resumed: Boolean) -> Unit) {
        val headers = if (offset > 0) mapOf("Range" to "bytes=$offset-") else emptyMap()
        call("GET", "/v1/attachments/${segment(id)}", headers = headers).use { response ->
            withContext(Dispatchers.IO) {
                try {
                    consume(response.body.byteStream(), response.code == 206)
                } catch (e: IOException) {
                    throw NetworkFailure(e)
                }
            }
        }
    }

    // --- Real time ---

    /** One WebSocket session. The flow fails when the socket ends; the caller decides on reconnecting. */
    override fun socket(): Flow<SocketEvent> = callbackFlow {
        val request = Request.Builder().url("$base/v1/ws").header("Authorization", "Bearer ${tokens.token(false)}").build()
        val socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    trySend(
                        SocketEvent.Opened { frame ->
                            webSocket.send(Protocol.json.encodeToString(ClientFrame.serializer(), frame))
                        },
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val frame = runCatching { Protocol.json.decodeFromString(ServerFrame.serializer(), text) }.getOrNull() ?: return
                    // Delivery is acknowledged only after processing, so a full buffer loses nothing.
                    if (!trySend(SocketEvent.Received(frame)).isSuccess) webSocket.close(1001, "busy")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    close(SocketClosed(code, reason))
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    close(translate(t))
                }
            },
        )
        awaitClose { socket.cancel() }
    }.buffer(2048)

    // --- Plumbing ---

    private fun segment(value: String): String {
        require(value.matches(Regex("[A-Za-z0-9_-]{1,80}"))) { "unsafe path segment" }
        return value
    }

    private fun <T> body(serializer: KSerializer<T>, value: T): RequestBody =
        Protocol.json.encodeToString(serializer, value).toRequestBody(JSON)

    private suspend fun <T> get(path: String, serializer: KSerializer<T>, authenticated: Boolean = true): T =
        call("GET", path, authenticated = authenticated).decode(serializer)

    private fun <T> Response.decode(serializer: KSerializer<T>): T = use {
        try {
            Protocol.json.decodeFromString(serializer, it.body.string())
        } catch (e: IOException) {
            throw NetworkFailure(e)
        } catch (e: IllegalArgumentException) {
            throw ApiFailure(it.code, "malformed_response")
        }
    }

    private fun Response.discard() = close()

    private suspend fun call(
        method: String,
        path: String,
        body: RequestBody? = null,
        authenticated: Boolean = true,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        suspend fun attempt(refresh: Boolean): Response {
            val builder = Request.Builder().url((base + path).toHttpUrl()).method(method, body)
            headers.forEach { builder.header(it.key, it.value) }
            if (authenticated) builder.header("Authorization", "Bearer ${tokens.token(refresh)}")
            return client.newCall(builder.build()).await()
        }
        var response = attempt(refresh = false)
        if (authenticated && response.code == 401) {
            response.close()
            response = attempt(refresh = true)
        }
        if (response.isSuccessful) return response
        response.use {
            val text = runCatching { it.body.string() }.getOrDefault("")
            if (it.code == 409) {
                val mismatch = runCatching { Protocol.json.decodeFromString(DeviceMismatch.serializer(), text) }.getOrNull()
                if (mismatch != null && mismatch != DeviceMismatch()) throw MismatchFailure(mismatch)
            }
            val error = runCatching { Protocol.json.decodeFromString(ApiError.serializer(), text) }.getOrNull()
            throw ApiFailure(it.code, error?.code ?: "http_${it.code}")
        }
    }

    private suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (!continuation.isCancelled) continuation.resumeWithException(translate(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(response) { _, value, _ -> value.close() }
                }
            },
        )
    }

    private fun translate(error: Throwable): IOException {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is PinMismatchException || (cause is SSLException && cause.message?.contains("pin mismatch") == true)) {
                return CertificateMismatch()
            }
            cause = cause.cause
        }
        return NetworkFailure(error)
    }

    private companion object {
        val EMPTY: RequestBody = ByteArray(0).toRequestBody(JSON)
    }
}

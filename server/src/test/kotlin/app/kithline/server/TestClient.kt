package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.fromBase64
import app.kithline.common.toBase64
import app.kithline.protocol.ChallengeResponse
import app.kithline.protocol.DeviceDescriptor
import app.kithline.protocol.DeviceKeys
import app.kithline.protocol.EnvelopeType
import app.kithline.protocol.OutgoingEnvelope
import app.kithline.protocol.Protocol
import app.kithline.protocol.PublicPreKey
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.SendRequest
import app.kithline.protocol.ServerFrame
import app.kithline.protocol.SessionResponse
import app.kithline.protocol.SignedPublicKey
import app.kithline.protocol.SigningPayloads
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.KSerializer

/** Speaks the wire protocol with structurally valid but meaningless key material. */
class TestClient(private val base: String) {
    private val http = HttpClient.newHttpClient()
    val authKey: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    var token: String? = null
    var accountId: String = ""
    var deviceId: Int = 0
    var registrationId: Int = 1 + (Bytes.random(1)[0].toInt() and 0x7f)

    fun sign(payload: ByteArray): String = Signature.getInstance("SHA256withECDSA").run {
        initSign(authKey.private)
        update(payload)
        sign().toBase64()
    }

    fun keys(oneTime: Int = 2) = DeviceKeys(
        registrationId = registrationId,
        identityKey = Bytes.random(33).toBase64(),
        signedPreKey = SignedPublicKey(1, Bytes.random(33).toBase64(), Bytes.random(64).toBase64()),
        lastResortKyberPreKey = SignedPublicKey(999, Bytes.random(1569).toBase64(), Bytes.random(64).toBase64()),
        oneTimePreKeys = (1..oneTime).map { PublicPreKey(it, Bytes.random(33).toBase64()) },
        oneTimeKyberPreKeys = (1..oneTime).map { SignedPublicKey(it, Bytes.random(1569).toBase64(), Bytes.random(64).toBase64()) },
    )

    fun request(method: String, path: String, body: String? = null): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create(base + path))
        token?.let { builder.header("Authorization", "Bearer $it") }
        if (body != null) builder.header("Content-Type", "application/json")
        builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody())
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun <T> send(method: String, path: String, serializer: KSerializer<T>, body: T): HttpResponse<String> =
        request(method, path, Protocol.json.encodeToString(serializer, body))

    fun <T> fetch(path: String, serializer: KSerializer<T>): T {
        val response = request("GET", path)
        check(response.statusCode() == 200) { "$path -> ${response.statusCode()} ${response.body()}" }
        return Protocol.json.decodeFromString(serializer, response.body())
    }

    fun challenge(): ChallengeResponse =
        Protocol.json.decodeFromString(ChallengeResponse.serializer(), request("POST", "/v1/challenge").body())

    fun registerRequest(keys: DeviceKeys = keys()): RegisterRequest {
        val challenge = challenge()
        val publicKey = authKey.public.encoded
        return RegisterRequest(
            challenge.challengeId,
            publicKey.toBase64(),
            sign(SigningPayloads.register(challenge.nonce.fromBase64(), publicKey, keys.identityKey.fromBase64())),
            DeviceDescriptor("Test device", "test"),
            keys,
        )
    }

    fun register(keys: DeviceKeys = keys()): TestClient {
        val response = send("POST", "/v1/register", RegisterRequest.serializer(), registerRequest(keys))
        check(response.statusCode() == 200) { response.body() }
        val session = Protocol.json.decodeFromString(SessionResponse.serializer(), response.body())
        token = session.accessToken
        accountId = session.accountId
        deviceId = session.deviceId
        return this
    }

    fun message(to: TestClient, id: String, text: String = "ciphertext", suite: Int = Protocol.SUITE_PQXDH_TRIPLE_RATCHET) = send(
        "POST", "/v1/accounts/${to.accountId}/messages", SendRequest.serializer(),
        SendRequest(id, suite, envelopes = listOf(OutgoingEnvelope(to.deviceId, to.registrationId, EnvelopeType.SIGNAL, text.toByteArray().toBase64()))),
    )

    fun openSocket(): Socket {
        val frames = LinkedBlockingQueue<ServerFrame>()
        val closed = LinkedBlockingQueue<Int>()
        val listener = object : WebSocket.Listener {
            private val text = StringBuilder()
            override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                text.append(data)
                if (last) {
                    frames.add(Protocol.json.decodeFromString(ServerFrame.serializer(), text.toString()))
                    text.clear()
                }
                webSocket.request(1)
                return null
            }

            override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                closed.add(statusCode)
                return null
            }
        }
        val socket = http.newWebSocketBuilder()
            .header("Authorization", "Bearer $token")
            .buildAsync(URI.create(base.replaceFirst("http", "ws") + "/v1/ws"), listener)
            .get(10, TimeUnit.SECONDS)
        return Socket(socket, frames, closed)
    }

    class Socket(val socket: WebSocket, private val frames: LinkedBlockingQueue<ServerFrame>, private val closed: LinkedBlockingQueue<Int>) {
        fun next(): ServerFrame = frames.poll(10, TimeUnit.SECONDS) ?: error("no frame")
        inline fun <reified T : ServerFrame> nextOf(): T {
            while (true) {
                val frame = next()
                if (frame is T) return frame
            }
        }
        fun closeCode(): Int? = closed.poll(10, TimeUnit.SECONDS)
    }
}

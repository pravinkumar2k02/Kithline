package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.toHex
import app.kithline.protocol.AckRequest
import app.kithline.protocol.DeviceMismatch
import app.kithline.protocol.EnvelopeType
import app.kithline.protocol.LoginRequest
import app.kithline.protocol.LookupRequest
import app.kithline.protocol.LookupResponse
import app.kithline.protocol.OutgoingEnvelope
import app.kithline.protocol.PendingResponse
import app.kithline.protocol.PreKeyBundleResponse
import app.kithline.protocol.PresenceResponse
import app.kithline.protocol.PrivacySettings
import app.kithline.protocol.Protocol
import app.kithline.protocol.RegisterRequest
import app.kithline.protocol.SendRequest
import app.kithline.protocol.ServerFrame
import app.kithline.protocol.SetPhoneRequest
import app.kithline.protocol.SigningPayloads
import app.kithline.common.fromBase64
import java.nio.file.Files
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.runBlocking
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test

/** Runs the real server against a real PostgreSQL started for the test run. */
class ServerApiTest {
    companion object {
        private lateinit var server: KithlineServer
        private lateinit var base: String
        private var tlsPort = 0

        @BeforeClass
        @JvmStatic
        fun start() {
            val dir = Files.createTempDirectory("kl-server-test")
            val config = ServerConfig(
                dataDir = dir,
                host = "127.0.0.1",
                httpPort = 0,
                httpsPort = 0,
                phonePepper = Bytes.random(32),
                tlsKeystorePassword = "test-only",
                adminToken = "test-admin-token",
                registrationsPerHourPerIp = 10_000,
                lookupsPerHour = 8,
            )
            server = KithlineServer(config)
            val ports = server.start()
            base = "http://127.0.0.1:${ports[0]}"
            tlsPort = ports[1]
        }

        @AfterClass
        @JvmStatic
        fun stop() = server.close()
    }

    private fun client() = TestClient(base).register()

    private fun TestClient.pending() = fetch("/v1/messages", PendingResponse.serializer()).envelopes

    private fun TestClient.setPhone(number: String) =
        send("PUT", "/v1/account/phone", SetPhoneRequest.serializer(), SetPhoneRequest(number, true))

    private fun TestClient.lookup(number: String): LookupResponse {
        val response = send("POST", "/v1/directory/lookup", LookupRequest.serializer(), LookupRequest(number))
        check(response.statusCode() == 200) { response.body() }
        return Protocol.json.decodeFromString(LookupResponse.serializer(), response.body())
    }

    private fun verify(client: TestClient, token: String = "test-admin-token"): Int {
        val admin = TestClient(base).also { it.token = token }
        return admin.request("POST", "/admin/verify-number/${client.accountId}").statusCode()
    }

    @Test
    fun registrationLoginAndSignatureChecks() {
        val alice = client()
        assertEquals(200, alice.request("GET", "/v1/devices").statusCode())

        val challenge = alice.challenge()
        val signature = alice.sign(SigningPayloads.login(challenge.nonce.fromBase64(), alice.accountId, alice.deviceId))
        val login = LoginRequest(challenge.challengeId, alice.accountId, alice.deviceId, signature)
        assertEquals(200, alice.send("POST", "/v1/login", LoginRequest.serializer(), login).statusCode())
        // The same challenge cannot be used twice.
        assertEquals(401, alice.send("POST", "/v1/login", LoginRequest.serializer(), login).statusCode())

        val stranger = TestClient(base)
        val second = alice.challenge()
        val forged = stranger.sign(SigningPayloads.login(second.nonce.fromBase64(), alice.accountId, alice.deviceId))
        val bad = LoginRequest(second.challengeId, alice.accountId, alice.deviceId, forged)
        assertEquals(401, stranger.send("POST", "/v1/login", LoginRequest.serializer(), bad).statusCode())
    }

    @Test
    fun registrationRejectsAForeignSignatureAndMalformedKeys() {
        val honest = TestClient(base)
        val request = honest.registerRequest()
        val tampered = request.copy(keys = honest.keys())
        assertEquals(401, honest.send("POST", "/v1/register", RegisterRequest.serializer(), tampered).statusCode())

        val broken = honest.registerRequest().let { it.copy(keys = it.keys.copy(identityKey = "not base64!")) }
        assertEquals(400, honest.send("POST", "/v1/register", RegisterRequest.serializer(), broken).statusCode())
        assertEquals(400, honest.request("POST", "/v1/register", "{\"nonsense\":").statusCode())
        assertEquals(401, TestClient(base).request("GET", "/v1/devices").statusCode())
    }

    @Test
    fun oneTimeKeysAreConsumedAndTheLastResortKyberKeyRemains() {
        val alice = client()
        val bob = TestClient(base).register()
        val ids = (1..3).map {
            val bundle = alice.fetch("/v1/accounts/${bob.accountId}/prekeys", PreKeyBundleResponse.serializer()).devices.single()
            bundle.preKey?.id to bundle.kyberPreKey.id
        }
        assertEquals(listOf<Pair<Int?, Int>>(1 to 1, 2 to 2, null to 999), ids)
    }

    @Test
    fun envelopesQueueForAnOfflineDeviceAndAreRemovedOnAcknowledgement() {
        val alice = client()
        val bob = client()
        assertEquals(200, alice.message(bob, "message-0001").statusCode())
        // A retry of the same message is accepted but not queued again.
        assertEquals(200, alice.message(bob, "message-0001").statusCode())

        val socket = bob.openSocket()
        val delivered = socket.nextOf<ServerFrame.Delivery>().envelope
        assertEquals(alice.accountId, delivered.senderAccountId)
        socket.nextOf<ServerFrame.Drained>()

        alice.message(bob, "message-0002")
        assertEquals("message-0002", socket.nextOf<ServerFrame.Delivery>().envelope.clientMessageId)

        val ids = bob.pending().map { it.id }
        assertEquals(2, ids.size)
        bob.send("POST", "/v1/messages/ack", AckRequest.serializer(), AckRequest(ids))
        assertTrue(bob.pending().isEmpty())
        // Even after acknowledgement a retry does not resurrect the message.
        assertEquals(200, alice.message(bob, "message-0001").statusCode())
        assertTrue(bob.pending().isEmpty())
    }

    @Test
    fun sendsMustMatchTheDestinationDevicesAndSuite() {
        val alice = client()
        val bob = client()
        val wrong = SendRequest(
            "message-wrong", Protocol.SUITE_PQXDH_TRIPLE_RATCHET,
            envelopes = listOf(OutgoingEnvelope(7, bob.registrationId, EnvelopeType.SIGNAL, "AAAA")),
        )
        val response = alice.send("POST", "/v1/accounts/${bob.accountId}/messages", SendRequest.serializer(), wrong)
        assertEquals(409, response.statusCode())
        val mismatch = Protocol.json.decodeFromString(DeviceMismatch.serializer(), response.body())
        assertEquals(listOf(1), mismatch.missing)
        assertEquals(listOf(7), mismatch.extra)

        assertEquals(400, alice.message(bob, "message-downgrade", suite = 0).statusCode())
        assertTrue(bob.pending().isEmpty())
    }

    @Test
    fun blockedSendersLearnNothingAndDeliverNothing() {
        val alice = client()
        val bob = client()
        assertEquals(204, bob.request("PUT", "/v1/blocks/${alice.accountId}").statusCode())
        assertEquals(200, alice.message(bob, "message-blocked").statusCode())
        assertTrue(bob.pending().isEmpty())
        assertEquals(404, alice.request("GET", "/v1/accounts/${bob.accountId}/prekeys").statusCode())
        assertEquals(204, bob.request("DELETE", "/v1/blocks/${alice.accountId}").statusCode())
        assertEquals(200, alice.message(bob, "message-unblocked").statusCode())
        assertEquals(1, bob.pending().size)
    }

    @Test
    fun removingADeviceRevokesItImmediately() {
        val alice = client()
        val bob = client()
        val socket = alice.openSocket()
        socket.nextOf<ServerFrame.Drained>()
        assertEquals(204, alice.request("DELETE", "/v1/devices/1").statusCode())
        assertEquals(4401, socket.closeCode())
        assertEquals(401, alice.request("GET", "/v1/devices").statusCode())
        val challenge = alice.challenge()
        val signature = alice.sign(SigningPayloads.login(challenge.nonce.fromBase64(), alice.accountId, 1))
        val login = LoginRequest(challenge.challengeId, alice.accountId, 1, signature)
        assertEquals(401, alice.send("POST", "/v1/login", LoginRequest.serializer(), login).statusCode())
        assertEquals(404, bob.message(alice, "message-to-gone").statusCode())
    }

    @Test
    fun aProvenNumberCannotBeImpersonated() {
        val number = "+919876543210"
        val seeker = client()
        val first = client()
        val second = client()
        assertEquals(200, first.setPhone(number).statusCode())
        assertEquals(200, second.setPhone(number).statusCode())
        val claims = seeker.lookup(number).matches
        assertEquals(setOf(first.accountId, second.accountId), claims.map { it.accountId }.toSet())
        assertTrue(claims.none { it.numberVerified })

        assertEquals(401, verify(first, token = "wrong"))
        assertEquals(204, verify(first))
        val after = seeker.lookup(number).matches.single()
        assertEquals(first.accountId, after.accountId)
        assertTrue(after.numberVerified)
        assertEquals(409, second.setPhone(number).statusCode())
        assertEquals(409, client().setPhone(number).statusCode())
        assertEquals(400, second.setPhone("09876 543210").statusCode())

        // The number itself is nowhere in the database.
        val stored = server.services.db.blockingTx {
            query("select phone_token from accounts where id = ?", first.accountId) { it.getBytes(1) }.single()
        }
        assertEquals(32, stored.size)
        assertFalse(String(stored, Charsets.ISO_8859_1).contains("9876543210"))
    }

    @Test
    fun directoryLookupsAreThrottled() {
        val seeker = client()
        val statuses = (1..12).map {
            seeker.send("POST", "/v1/directory/lookup", LookupRequest.serializer(), LookupRequest("+1415555267$it".take(12)))
                .statusCode()
        }
        assertTrue(429 in statuses)
        assertEquals(401, TestClient(base).send("POST", "/v1/directory/lookup", LookupRequest.serializer(), LookupRequest("+14155552671")).statusCode())
    }

    @Test
    fun presenceIsSharedOnlyWhenBothSidesShareIt() {
        val alice = client()
        val bob = client()
        val hidden = alice.fetch("/v1/accounts/${bob.accountId}/presence", PresenceResponse.serializer())
        assertNull(hidden.online)
        val share = PrivacySettings(showOnline = true, showLastSeen = true)
        bob.send("PUT", "/v1/account/privacy", PrivacySettings.serializer(), share)
        assertNull(alice.fetch("/v1/accounts/${bob.accountId}/presence", PresenceResponse.serializer()).online)
        alice.send("PUT", "/v1/account/privacy", PrivacySettings.serializer(), share)
        val visible = alice.fetch("/v1/accounts/${bob.accountId}/presence", PresenceResponse.serializer())
        assertEquals(false, visible.online)
        assertNotNull(visible.lastSeenAt)
    }

    @Test
    fun tlsListenerPresentsTheAdvertisedCertificate() {
        var seen: X509Certificate? = null
        val recorder = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
            override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
                seen = chain.first()
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(recorder), null) }
        (context.socketFactory.createSocket("127.0.0.1", tlsPort) as SSLSocket).use { it.startHandshake() }
        assertEquals(server.tls!!.sha256, Bytes.sha256(seen!!.encoded).toHex())
    }

    @Test
    fun cleanupRemovesExpiredEnvelopes() = runBlocking {
        val alice = client()
        val bob = client()
        alice.send(
            "POST", "/v1/accounts/${bob.accountId}/messages", SendRequest.serializer(),
            SendRequest(
                "message-expiring", Protocol.SUITE_PQXDH_TRIPLE_RATCHET, ttlSeconds = 1,
                envelopes = listOf(OutgoingEnvelope(1, bob.registrationId, EnvelopeType.SIGNAL, "AAAA")),
            ),
        )
        Thread.sleep(1200)
        assertTrue(bob.pending().isEmpty())
        server.services.purgeExpired()
        val left = server.services.db.blockingTx {
            query("select count(*) from envelopes where recipient_account = ?", bob.accountId) { it.getInt(1) }.single()
        }
        assertEquals(0, left)
    }
}

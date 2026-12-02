package app.kithline.engine

import app.kithline.common.Bytes
import app.kithline.model.Message
import app.kithline.network.KithlineApi
import app.kithline.protocol.ServerAddress
import app.kithline.server.KithlineServer
import app.kithline.server.ServerConfig
import app.kithline.testing.DirectoryFileArea
import app.kithline.testing.FakeCallPlatform
import app.kithline.testing.InMemoryChatStore
import app.kithline.testing.InMemorySecretStore
import app.kithline.testing.SoftwareDeviceSigner
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** One real server with its real database, shared by the tests of a class. */
class TestServer(partBytes: Int = 64 * 1024) : AutoCloseable {
    private val directory = Files.createTempDirectory("kl-e2e").toFile()
    val server = KithlineServer(
        ServerConfig(
            dataDir = directory.resolve("server").toPath(),
            host = "127.0.0.1",
            httpPort = null,
            httpsPort = 0,
            phonePepper = Bytes.random(32),
            tlsKeystorePassword = "test-only",
            adminToken = "test-admin-token",
            partBytes = partBytes,
            registrationsPerHourPerIp = 10_000,
            turnUrls = listOf("turn:127.0.0.1:3478"),
            turnSecret = "test-turn-secret",
        ),
    )
    /** Clients connect over TLS, pinning the server's self-signed certificate. */
    val address: ServerAddress = ServerAddress("https://127.0.0.1:${server.start().single()}", server.tls!!.sha256)
    private val clients = mutableListOf<Client>()

    fun client(name: String, register: Boolean = true): Client {
        val client = Client(this, name, directory.resolve("client-${clients.size}"))
        clients.add(client)
        if (register) runBlocking { client.engine.register(address, name, "$name's phone") }
        return client
    }

    override fun close() {
        clients.forEach { it.close() }
        server.close()
        directory.deleteRecursively()
    }
}

class Client(private val world: TestServer, val name: String, val root: File) : AutoCloseable {
    val secrets = InMemorySecretStore()
    val chats = InMemoryChatStore()
    val signer = SoftwareDeviceSigner()
    val files = DirectoryFileArea(root)
    val clockOffset = AtomicLong()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val engine = KithlineEngine(secrets, chats, signer, files, clock = { System.currentTimeMillis() + clockOffset.get() }, scope = scope)
    val calls = FakeCallPlatform(Bytes.random(8).joinToString(":") { "%02X".format(it) })
    private var connection: Job? = null

    init {
        engine.calls.platform = calls
    }

    val id: String get() = engine.account!!.accountId

    fun connect() {
        connection = scope.launch { engine.run() }
        await("$name connected") { engine.connected.value }
    }

    fun disconnect() = runBlocking {
        connection?.cancel()
        connection?.join()
        connection = null
    }

    fun sync() = runBlocking { engine.syncOnce() }

    fun add(other: Client) = runBlocking { engine.contacts.add(other.id) }

    fun send(to: Client, text: String): Message = engine.messenger.sendText(to.id, text).also { flush() }

    fun flush() = runBlocking { engine.flushOutbox() }

    fun messages(with: Client): List<Message> = chats.messages(with.id).filter { it.system == null }

    fun notices(with: Client) = chats.messages(with.id).mapNotNull { it.system }

    fun api(): KithlineApi = engine.api

    override fun close() {
        disconnect()
        scope.cancel()
    }
}

fun await(what: String, timeoutMillis: Long = 15_000, condition: () -> Boolean) = runBlocking {
    try {
        withTimeout(timeoutMillis) { while (!condition()) delay(20) }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("timed out waiting for: $what", e)
    }
}

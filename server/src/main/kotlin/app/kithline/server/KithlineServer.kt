package app.kithline.server

import app.kithline.protocol.ApiError
import app.kithline.protocol.Protocol
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.metrics.micrometer.MicrometerMetrics
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import java.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.slf4j.LoggerFactory

private val log = LoggerFactory.getLogger("kithline")
private const val MAX_JSON_BYTES = 2L * 1024 * 1024

class Services(val config: ServerConfig, val db: Database, val clock: Clock) : AutoCloseable {
    val limiter: RateLimiter = config.redisUrl?.let { RedisRateLimiter(it) } ?: MemoryRateLimiter(clock)
    val hub = ConnectionHub()
    val metrics = Metrics(hub)
    val auth = AuthService(db, limiter, config, clock)
    val keys = KeyService(db, auth, limiter)
    val directory = DirectoryService(db, keys, limiter, config)
    val messages = MessageService(db, hub, limiter, metrics, clock)
    val attachments = AttachmentService(db, FileBlobStore(config.dataDir.resolve("blobs")), limiter, config, clock)
    val accounts = AccountService(db, directory, hub, attachments, limiter, clock)
    val turn = TurnService(limiter, config, clock)

    suspend fun purgeExpired() {
        auth.purgeExpired()
        messages.purgeExpired()
        attachments.purgeExpired()
    }

    override fun close() {
        limiter.close()
        db.close()
    }
}

fun Application.kithline(services: Services) {
    install(ContentNegotiation) { json(Protocol.json) }
    install(MicrometerMetrics) {
        registry = services.metrics.registry
        // Label requests by route template only, never by raw path (paths contain account ids).
        distinctNotRegisteredRoutes = false
    }
    services.metrics.registerGauges()
    install(RequestBodyLimit) {
        // Upload parts are the only large bodies.
        bodyLimit { call -> if (call.request.path().startsWith("/v1/attachments/")) services.config.partBytes.toLong() else MAX_JSON_BYTES }
    }
    install(WebSockets) {
        pingPeriod = 30.seconds
        timeout = 45.seconds
        maxFrameSize = 64 * 1024
    }
    install(StatusPages) {
        exception<ApiException> { call, error -> call.respond(error.status, apiError(error)) }
        exception<MismatchException> { call, error -> call.respond(HttpStatusCode.Conflict, error.mismatch) }
        exception<BadRequestException> { call, _ -> call.respond(HttpStatusCode.BadRequest, ApiError("bad_request", "Bad request")) }
        exception<SerializationException> { call, _ -> call.respond(HttpStatusCode.BadRequest, ApiError("bad_request", "Bad request")) }
        exception<io.ktor.server.plugins.PayloadTooLargeException> { call, _ ->
            call.respond(HttpStatusCode.PayloadTooLarge, ApiError("too_large", "Request too large"))
        }
        exception<Throwable> { call, error ->
            // The message of an unexpected exception may quote request data, so it is not logged.
            log.error("Unhandled {} on {}", error.javaClass.name, call.request.path().substringBeforeLast('/'))
            log.debug("Detail", error)
            call.respond(HttpStatusCode.InternalServerError, ApiError("internal", "Internal error"))
        }
    }
    routing {
        publicRoutes(services)
        accountRoutes(services)
        messagingRoutes(services)
        attachmentRoutes(services)
        socketRoutes(services)
    }
    launch {
        while (isActive) {
            runCatching { services.purgeExpired() }.onFailure { log.warn("Cleanup failed: {}", it.javaClass.name) }
            delay(10.minutes)
        }
    }
}

class KithlineServer(val config: ServerConfig, clock: Clock = Clock.systemUTC()) : AutoCloseable {
    val services = Services(config, Database.open(config), clock)
    val tls: TlsIdentity? = config.httpsPort?.let { Tls.loadOrCreate(config) }
    private var engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null

    /** Starts listening and returns the bound ports in the order HTTP, HTTPS (those enabled). */
    fun start(): List<Int> {
        val server = embeddedServer(
            Netty,
            configure = {
                config.httpPort?.let { port ->
                    connector {
                        host = config.host
                        this.port = port
                    }
                }
                tls?.let { identity ->
                    sslConnector(identity.keyStore, TLS_ALIAS, { identity.password }, { identity.password }) {
                        host = config.host
                        port = config.httpsPort!!
                    }
                }
            },
        ) { kithline(services) }
        server.start(wait = false)
        engine = server
        return runBlocking { server.engine.resolvedConnectors().map { it.port } }
    }

    override fun close() {
        engine?.stop(500, 3000)
        services.close()
    }
}
